package org.filemat.server.module.sharedFile

import com.github.benmanes.caffeine.cache.Cache
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.filemat.server.module.permission.model.FilePermission.READ
import org.filemat.server.module.permission.model.FilePermission.SHARE
import org.filemat.server.module.permission.model.SystemPermission
import org.filemat.server.module.sharedFile.service.FileShareService
import org.filemat.server.testutil.IntegrationTest
import org.filemat.server.testutil.PathText
import org.filemat.server.testutil.TestClient
import org.filemat.server.testutil.directoryLinkOrSkip
import org.filemat.server.testutil.json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream

/**
 * Share links end to end: a user shares a folder, someone without an account opens the link, and the link follows
 * what happens to the share and the sharer. The link may never reach anything outside the shared folder.
 */
class ShareLinkIntegrationTest : IntegrationTest() {

    @Autowired
    lateinit var fileShareService: FileShareService

    /** shared/doc.txt, shared/sub/inner.txt, and secret.txt next to the shared folder */
    private inner class Tree {
        val root: Path = newFolder("share")
        val shared: Path = Files.createDirectories(root.resolve("shared"))
        val doc: Path = Files.writeString(shared.resolve("doc.txt"), "SHARED-DOC")
        val sub: Path = Files.createDirectories(shared.resolve("sub"))
        val inner: Path = Files.writeString(sub.resolve("inner.txt"), "SHARED-INNER")
        val secret: Path = Files.writeString(root.resolve("secret.txt"), "NEXT-TO-SHARE-SECRET")
    }

    private fun api(path: Path) = PathText.api(path)

    /** A user who may read and share the shared folder */
    private fun sharer(tree: Tree): TestUser = newUser().also { grant(tree.shared, it.userId, READ, SHARE) }

    private fun createShare(by: TestClient, path: Path, password: String? = null, maxAge: Long? = null): String {
        val response = by.post("/api/v1/file/share/create", "path" to api(path), "password" to password, "maxAge" to maxAge?.toString())
        assertEquals(200, response.status, response.contentAsString)
        return response.json().jsonObject["shareId"]!!.jsonPrimitive.content
    }

    private fun TestClient.sharedEntries(token: String, path: String = "/") =
        post("/api/v1/folder/file-and-folder-entries", "path" to path, "foldersOnly" to "false", "shareToken" to token)

    private fun TestClient.sharedContent(token: String, path: String) = content(path, shareToken = token)

    /** Whether [token] still opens its share: the listing and a file in it */
    private fun opens(token: String): Boolean {
        val visitor = client()
        val listing = visitor.sharedEntries(token).status == 200
        val content = visitor.sharedContent(token, "/doc.txt")
        if (content.status == 200) assertEquals("SHARED-DOC", content.contentAsString)
        assertEquals(listing, content.status == 200, "The listing and the content disagree")
        return listing
    }

    /** The sharer's right is checked again after a few seconds. Forgets the last check, as if they had passed. */
    private fun forgetSharerChecks() {
        val field = FileShareService::class.java.getDeclaredField("sharerAllowedCache").apply { isAccessible = true }
        (field.get(fileShareService) as Cache<*, *>).invalidateAll()
    }

    @Test
    fun `someone without an account lists and reads a shared folder through the link, with paths relative to it`() {
        val tree = Tree()
        val token = createShare(sharer(tree).client, tree.shared)
        val visitor = client()

        val listing = visitor.sharedEntries(token)
        val inner = visitor.sharedContent(token, "/sub/inner.txt")

        assertEquals(200, listing.status, listing.contentAsString)
        val entries = listing.json().jsonObject["entries"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }.toSet()
        assertEquals(setOf("/doc.txt", "/sub"), entries)
        assertEquals("SHARED-INNER", inner.contentAsString)
        // Nothing tells the visitor where the folder is on the server
        assertFalse(listing.contentAsString.contains(api(exposedRoot)), listing.contentAsString)
        assertFalse(inner.getHeader("Content-Disposition")!!.contains(exposedRoot.fileName.toString()))
        // Without the link, nothing
        assertEquals(401, visitor.content(tree.doc).status)
    }

    @Test
    fun `a share link never reaches outside the shared folder, whatever the path looks like`() {
        val tree = Tree()
        val token = createShare(sharer(tree).client, tree.shared)
        val visitor = client()
        val attempts = listOf(
            "/../secret.txt", "../secret.txt", "/sub/../../secret.txt", "/./../secret.txt", "/sub/./../../secret.txt",
            "\\..\\secret.txt", "/..\\secret.txt", "/sub\\..\\..\\secret.txt", "/%2e%2e/secret.txt", "/..%2fsecret.txt",
            "....//secret.txt", "/.../secret.txt", api(tree.secret), "file:" + api(tree.secret), "//localhost/" + api(tree.secret).replace(":", "$"),
            "/" + "sub/".repeat(200) + "../".repeat(201) + "secret.txt",
        )

        attempts.forEach { attempt ->
            val content = visitor.sharedContent(token, attempt)
            val listing = visitor.sharedEntries(token, attempt)
            val modified = visitor.post("/api/v1/file/last-modified-date", "path" to attempt, "shareToken" to token)
            val zip = visitor.post("/api/v1/file/zip-multiple-content", "pathList" to Json.encodeToString(listOf(attempt)), "shareToken" to token)

            assertNotEquals(200, content.status, attempt)
            assertFalse(content.contentAsString.contains("NEXT-TO-SHARE-SECRET"), attempt)
            assertNotEquals(200, listing.status, "$attempt: ${listing.contentAsString}")
            assertNotEquals(200, modified.status, attempt)
            assertFalse(zipEntries(zip.contentAsByteArray).values.any { it.contains("NEXT-TO-SHARE-SECRET") }, attempt)
        }
    }

    @Test
    fun `parent folders of the share are not listed through the link`() {
        val tree = Tree()
        val token = createShare(sharer(tree).client, tree.shared)

        listOf("/..", "/../", "..", "/sub/../..").forEach { attempt ->
            val response = client().sharedEntries(token, attempt)
            assertFalse(response.contentAsString.contains("secret.txt"), "$attempt: ${response.contentAsString}")
        }
    }

    @Test
    fun `a share link doesn't follow a link inside the shared folder to a place outside it`() {
        val tree = Tree()
        val outside = Files.createDirectories(tree.root.resolve("outside"))
        Files.writeString(outside.resolve("o.txt"), "OUTSIDE-THROUGH-LINK")
        directoryLinkOrSkip(tree.shared.resolve("escape"), outside)
        val token = createShare(sharer(tree).client, tree.shared)

        fun leaks(): Boolean {
            val visitor = client()
            val content = visitor.sharedContent(token, "/escape/o.txt")
            val listing = visitor.sharedEntries(token, "/escape")
            return content.contentAsString.contains("OUTSIDE-THROUGH-LINK") || listing.contentAsString.contains("o.txt")
        }

        assertFalse(leaks())
        // Not even when the admin lets links be followed everywhere else
        assertEquals(200, admin.post("/api/v1/admin/system/set/follow-symlinks", "new-state" to "true").status)
        try {
            assertFalse(leaks())
        } finally {
            assertEquals(200, admin.post("/api/v1/admin/system/set/follow-symlinks", "new-state" to "false").status)
        }
    }

    @Test
    fun `a single shared file is reached as the share root, and nothing else is`() {
        val tree = Tree()
        val token = createShare(sharer(tree).client, tree.doc)
        val visitor = client()

        val root = visitor.sharedContent(token, "/")
        assertEquals(200, root.status)
        assertEquals("SHARED-DOC", root.contentAsString)
        // Named after the file, not the empty root
        assertTrue(root.getHeader("Content-Disposition")!!.contains("doc.txt"))
        listOf("/../sub/inner.txt", "/../../secret.txt", "/sub/inner.txt").forEach { attempt ->
            assertNotEquals(200, visitor.sharedContent(token, attempt).status, attempt)
        }
    }

    @Test
    fun `sharing needs the share right, and a refused share stores nothing`() {
        val tree = Tree()
        val reader = newUser()
        grant(tree.shared, reader.userId, READ)

        val response = reader.client.post("/api/v1/file/share/create", "path" to api(tree.shared))

        assertEquals(400, response.status)
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM shared_files WHERE user_id = ?", Int::class.java, reader.userId.toString()))
    }

    @Test
    fun `a share ID is random behind the typed name, so the name alone opens nothing`() {
        val tree = Tree()
        val sharer = sharer(tree)
        val response = sharer.client.post("/api/v1/file/share/create", "path" to api(tree.shared), "sharePath" to "photos")
        val shareId = response.json().jsonObject["shareId"]!!.jsonPrimitive.content

        assertTrue(shareId.startsWith("photos-"), shareId)
        assertEquals("photos-".length + FileShareService.randomIdLength, shareId.length)
        assertFalse(opens("photos"))
        assertTrue(opens(shareId))
    }

    @Test
    fun `a plain link is the name alone, opens by it, and can't take a name in use`() {
        val tree = Tree()
        val sharer = sharer(tree)
        val create = { name: String? ->
            sharer.client.post("/api/v1/file/share/create", "path" to api(tree.shared), "sharePath" to name, "plain" to "true")
        }

        val response = create("photos")
        assertEquals(200, response.status, response.contentAsString)
        assertEquals("photos", response.json().jsonObject["shareId"]!!.jsonPrimitive.content)
        assertTrue(opens("photos"))

        assertEquals(400, create("photos").status)
        assertEquals(400, create(null).status)
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM shared_files WHERE user_id = ?", Int::class.java, sharer.userId.toString()))
    }

    /**
     * The web copies the link as `/share/<shareId>`, and SvelteKit hands the share page the decoded segment, which the page
     * sends back. A share ID that changes when decoded (`a%7Eb-...`, which the server once made from `a~b`) never opens.
     */
    @Test
    fun `a share named with any character the web allows opens through the link the web copies`() {
        val tree = Tree()
        val sharer = sharer(tree)
        // A name the link would have to encode is refused, so no share gets an ID its link can't name
        val encoded = sharer.client.post("/api/v1/file/share/create", "path" to api(tree.shared), "sharePath" to "my photos")
        assertEquals(400, encoded.status, encoded.contentAsString)

        listOf("photos", "my-photos_2024.v1", "a~b").forEach { name ->
            val shareId = sharer.client.post("/api/v1/file/share/create", "path" to api(tree.shared), "sharePath" to name)
                .json().jsonObject["shareId"]!!.jsonPrimitive.content
            // What the share page gets from the link `/share/<shareId>`: the path segment, decoded
            val fromLink = java.net.URI("http://filemat.local/share/$shareId").path.removePrefix("/share/")

            assertTrue(opens(fromLink), "$name: the link names $fromLink, the share is $shareId")
        }
    }

    @Test
    fun `a password share opens only with a token from a correct password, and never shows its hash`() {
        val tree = Tree()
        val sharer = sharer(tree)
        val created = sharer.client.post("/api/v1/file/share/create", "path" to api(tree.shared), "password" to "share-pass-1")
        val shareId = created.json().jsonObject["shareId"]!!.jsonPrimitive.content
        val visitor = client()

        assertFalse(opens(shareId), "The share ID alone opens a password share")
        assertEquals("true", visitor.post("/api/v1/file/share/get-password-status", "shareId" to shareId).contentAsString)
        assertEquals(400, visitor.post("/api/v1/file/share/login", "shareId" to shareId, "password" to "wrong").status)

        val login = visitor.post("/api/v1/file/share/login", "shareId" to shareId, "password" to "share-pass-1")
        assertEquals(200, login.status)
        val token = login.contentAsString
        assertNotEquals(shareId, token)
        assertTrue(opens(token))

        val listed = sharer.client.post("/api/v1/file/share/get", "path" to api(tree.shared))
        listOf(created, listed).forEach { response ->
            assertFalse(response.contentAsString.contains("argon2"), response.contentAsString)
            assertFalse(response.contentAsString.contains("share-pass-1"))
        }
        assertTrue(jdbc.queryForObject("SELECT password FROM shared_files WHERE share_id = ?", String::class.java, shareId)!!.startsWith("\$argon2"))
    }

    @Test
    fun `an empty share password is refused instead of making a share anyone opens`() {
        val tree = Tree()
        val response = sharer(tree).client.post("/api/v1/file/share/create", "path" to api(tree.shared), "password" to "  ")

        assertEquals(400, response.status)
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM shared_files WHERE file_id IN (SELECT entity_id FROM files WHERE path = ?)", Int::class.java, api(tree.shared)))
    }

    @Test
    fun `a link stops working once its sharer loses the right to share the folder`() {
        val tree = Tree()
        val sharer = newUser()
        val grant = grant(tree.shared, sharer.userId, READ, SHARE)
        val token = createShare(sharer.client, tree.shared)
        assertTrue(opens(token))

        assertEquals(200, admin.post("/api/v1/permission/update-entity", "permissionId" to grant.toString(), "newPermissionList" to "[\"READ\"]").status)
        forgetSharerChecks()

        assertFalse(opens(token))
        assertNotEquals(200, client().sharedContent(token, "/sub/inner.txt").status)
    }

    @Test
    fun `a link of a role grant stops when the sharer's role is taken away, and works again when it is back`() {
        val tree = Tree()
        val role = newRole()
        val sharer = newUser(role)
        grantRole(tree.shared, role, READ, SHARE)
        val token = createShare(sharer.client, tree.shared)
        assertTrue(opens(token))

        admin.post("/api/v1/admin/user-role/remove", "userId" to sharer.userId.toString(), "roleIdList" to Json.encodeToString(listOf(role.toString())))
        forgetSharerChecks()
        assertFalse(opens(token))

        admin.post("/api/v1/admin/user-role/assign", "userId" to sharer.userId.toString(), "roleId" to role.toString())
        forgetSharerChecks()
        assertTrue(opens(token))
    }

    @Test
    fun `deleting the sharer's account ends their links at once, password logins too`() {
        val tree = Tree()
        val sharer = sharer(tree)
        val publicToken = createShare(sharer.client, tree.shared)
        val shareId = createShare(sharer.client, tree.shared, password = "share-pass-1")
        val passwordToken = client().post("/api/v1/file/share/login", "shareId" to shareId, "password" to "share-pass-1").contentAsString
        assertTrue(opens(publicToken))
        assertTrue(opens(passwordToken))

        assertEquals(200, admin.post("/api/v1/admin/user/delete", "userId" to sharer.userId.toString()).status)

        assertFalse(opens(publicToken))
        assertFalse(opens(passwordToken))
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM shared_files WHERE user_id = ?", Int::class.java, sharer.userId.toString()))
    }

    @Test
    fun `a deleted share stops at once, and a password token of it does too`() {
        val tree = Tree()
        val sharer = sharer(tree)
        val shareId = createShare(sharer.client, tree.shared, password = "share-pass-1")
        val token = client().post("/api/v1/file/share/login", "shareId" to shareId, "password" to "share-pass-1").contentAsString
        assertTrue(opens(token))
        val entityId = jdbc.queryForObject("SELECT file_id FROM shared_files WHERE share_id = ?", String::class.java, shareId)

        val response = sharer.client.post("/api/v1/file/share/delete", "entityId" to entityId, "shareId" to shareId)

        assertEquals(200, response.status, response.contentAsString)
        assertFalse(opens(token))
        assertEquals(400, client().post("/api/v1/file/share/login", "shareId" to shareId, "password" to "share-pass-1").status)
    }

    @Test
    fun `an expired link opens nothing and is no longer listed`() {
        val tree = Tree()
        val sharer = sharer(tree)
        val token = createShare(sharer.client, tree.shared, maxAge = 3600)
        assertTrue(opens(token))

        // An hour and a second later
        jdbc.update("UPDATE shared_files SET created_date = created_date - 3601 WHERE share_id = ?", token)

        assertFalse(opens(token))
        assertEquals("[]", sharer.client.post("/api/v1/file/share/get", "path" to api(tree.shared)).contentAsString)
    }

    @Test
    fun `another user can neither see nor delete someone's share, a share manager can do both`() {
        val tree = Tree()
        val sharer = sharer(tree)
        val token = createShare(sharer.client, tree.shared)
        val entityId = jdbc.queryForObject("SELECT file_id FROM shared_files WHERE share_id = ?", String::class.java, token)
        val other = newUser()
        grant(tree.shared, other.userId, READ, SHARE)
        val manager = newUser(newRole(SystemPermission.MANAGE_ALL_FILE_SHARES))
        grant(tree.shared, manager.userId, READ)

        assertEquals("[]", other.client.post("/api/v1/file/share/get", "path" to api(tree.shared)).contentAsString)
        assertEquals(400, other.client.post("/api/v1/file/share/delete", "entityId" to entityId, "shareId" to token).status)
        assertTrue(opens(token))
        assertFalse(other.client.post("/api/v1/file/all-shared", "getAll" to "true").contentAsString.contains(api(tree.shared)))

        assertTrue(manager.client.post("/api/v1/file/share/get", "path" to api(tree.shared)).contentAsString.contains(token))
        assertEquals(200, manager.client.post("/api/v1/file/share/delete", "entityId" to entityId, "shareId" to token).status)
        assertFalse(opens(token))
    }

    @Test
    fun `a share follows its folder when it is moved, and a new folder at the old path doesn't take the link over`() {
        val tree = Tree()
        val token = createShare(sharer(tree).client, tree.shared)
        val moved = tree.root.resolve("moved")

        val response = admin.post("/api/v1/file/move", "path" to api(tree.shared), "newPath" to api(moved))
        assertEquals(200, response.status, response.contentAsString)
        Files.createDirectories(tree.shared)
        Files.writeString(tree.shared.resolve("doc.txt"), "IMPOSTOR")

        val content = client().sharedContent(token, "/doc.txt")
        assertEquals("SHARED-DOC", content.contentAsString)
    }

    @Test
    fun `a folder hidden inside the shared folder can't be reached through the link`() {
        val tree = Tree()
        val token = createShare(sharer(tree).client, tree.shared)
        setVisibility(tree.sub, isExposed = false)
        val visitor = client()

        val listing = visitor.sharedEntries(token)
        assertEquals(listOf("/doc.txt"), listing.json().jsonObject["entries"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content })
        assertNotEquals(200, visitor.sharedContent(token, "/sub/inner.txt").status)
        assertNotEquals(200, visitor.sharedEntries(token, "/sub").status)
        val zip = visitor.post("/api/v1/file/zip-multiple-content", "pathList" to Json.encodeToString(listOf("/")), "shareToken" to token)
        assertEquals(setOf("doc.txt"), zipEntries(zip.contentAsByteArray).keys.map { it.substringAfterLast('/') }.filter { it.isNotEmpty() }.toSet())
    }

    /**
     * The shared metadata endpoint once read a file's metadata without asking whether the path is blocked, so a file in
     * a folder the admin hid inside a share showed its size and dates through the link.
     */
    @Test
    fun `a file in a hidden folder inside the share shows no metadata through the link`() {
        val tree = Tree()
        val token = createShare(sharer(tree).client, tree.shared)
        setVisibility(tree.sub, isExposed = false)

        val response = client().sharedEntries(token, "/sub/inner.txt")

        assertNotEquals(200, response.status, response.contentAsString)
        assertFalse((response.json() as? JsonObject)?.containsKey("meta") == true, response.contentAsString)
    }

    @Test
    fun `through a link a hidden file answers exactly like a missing one, on every endpoint`() {
        val tree = Tree()
        val token = createShare(sharer(tree).client, tree.shared)
        setVisibility(tree.sub, isExposed = false)
        val visitor = client()

        fun answers(path: String) = listOf(
            visitor.sharedContent(token, path),
            visitor.sharedEntries(token, path),
            visitor.post("/api/v1/file/last-modified-date", "path" to path, "shareToken" to token),
        ).map { it.status to it.contentAsString }

        assertEquals(answers("/sub/missing.txt"), answers("/sub/inner.txt"))
        assertEquals(answers("/missing-folder"), answers("/sub"))
        assertTrue(answers("/sub/inner.txt").none { (status, _) -> status == 200 })
        // Search walks the shared folder but lists nothing hidden
        val search = visitor.post("/api/v1/file/search", "path" to "/", "text" to "inner", "shareToken" to token)
        assertFalse(search.contentAsString.contains("inner"), search.contentAsString)
    }

    @Test
    fun `the zip of a shared folder holds its files and nothing from outside`() {
        val tree = Tree()
        val token = createShare(sharer(tree).client, tree.shared)

        val zip = client().post("/api/v1/file/zip-multiple-content", "pathList" to Json.encodeToString(listOf("/", "/../secret.txt")), "shareToken" to token)

        assertEquals(200, zip.status)
        val files = zipEntries(zip.contentAsByteArray)
        assertEquals(setOf("SHARED-DOC", "SHARED-INNER"), files.values.filter { it.isNotEmpty() }.toSet())
    }

    @Test
    fun `share metadata names the shared folder only, and a made-up token gets nothing`() {
        val tree = Tree()
        val token = createShare(sharer(tree).client, tree.shared)

        val metadata = client().post("/api/v1/file/share/get-metadata", "shareToken" to token)
        val unknown = client().post("/api/v1/file/share/get-metadata", "shareToken" to "made-up-token")

        assertEquals(200, metadata.status)
        assertEquals("shared", metadata.json().jsonObject["topLevelFilename"]!!.jsonPrimitive.content)
        assertFalse(metadata.contentAsString.contains(api(exposedRoot)))
        assertNotEquals(200, unknown.status)
        assertEquals("false", client().post("/api/v1/file/share/get-password-status", "shareId" to "made-up-token").contentAsString)
    }

    private fun zipEntries(bytes: ByteArray): Map<String, String> {
        val entries = linkedMapOf<String, String>()
        runCatching {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries[entry.name] = zip.readAllBytes().toString(Charsets.UTF_8)
                }
            }
        }
        return entries
    }
}
