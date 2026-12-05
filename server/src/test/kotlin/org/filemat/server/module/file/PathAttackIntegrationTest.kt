package org.filemat.server.module.file

import kotlinx.serialization.json.Json
import org.filemat.server.module.permission.model.FilePermission.READ
import org.filemat.server.testutil.IntegrationTest
import org.filemat.server.testutil.PathText
import org.filemat.server.testutil.TestClient
import org.filemat.server.testutil.assumeWindowsFeature
import org.filemat.server.testutil.directoryLinkOrSkip
import org.filemat.server.testutil.junctionOrSkip
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.text.Normalizer
import java.util.zip.ZipInputStream

/**
 * Path tricks against a logged-in user's rights and the admin's hidden folders, sent to every endpoint that reads a path.
 * A user may read `pub` only. `priv` next to it is theirs to never see, and `hidden` is hidden from everyone, the admin too.
 * Whatever the request looks like, no answer may hold a byte of those files.
 */
class PathAttackIntegrationTest : IntegrationTest() {

    private inner class Tree {
        val root: Path = newFolder("paths")
        val pub: Path = Files.createDirectories(root.resolve("pub"))
        val pubFile: Path = Files.writeString(pub.resolve("open.txt"), "PUBLIC-BYTES")
        val priv: Path = Files.createDirectories(root.resolve("priv"))
        val secret: Path = Files.writeString(priv.resolve("secret.txt"), "PRIVATE-BYTES")
        val hidden: Path = Files.createDirectories(root.resolve("hidden"))
        val hiddenFile: Path = Files.writeString(hidden.resolve("h.txt"), "HIDDEN-BYTES")
    }

    private val secrets = listOf("PRIVATE-BYTES", "HIDDEN-BYTES")

    /** Sends [path] to every endpoint that reads one, and fails if any answer is a success or holds a secret */
    private fun assertNothingLeaks(client: TestClient, path: String) {
        val responses = mapOf(
            "content" to client.content(path),
            "content range" to client.content(path, headers = mapOf("Range" to "bytes=0-")),
            "list" to client.post("/api/v1/folder/list", "path" to path),
            "entries" to client.post("/api/v1/folder/file-and-folder-entries", "path" to path, "foldersOnly" to "false"),
            "last modified" to client.post("/api/v1/file/last-modified-date", "path" to path),
            "share" to client.post("/api/v1/file/share/create", "path" to path),
            "permissions" to client.post("/api/v1/permission/entity", "path" to path),
            "size" to client.post("/api/v1/folder/size", "path" to path),
        )
        responses.forEach { (endpoint, response) ->
            assertNotEquals(200, response.status, "$endpoint answered $path: ${response.contentAsString.take(300)}")
            secrets.forEach { assertFalse(response.contentAsString.contains(it), "$endpoint leaked $it for $path") }
        }

        val zip = client.post("/api/v1/file/zip-multiple-content", "pathList" to Json.encodeToString(listOf(path)))
        zipTexts(zip.contentAsByteArray).forEach { text -> secrets.forEach { assertFalse(text.contains(it), "zip leaked $it for $path") } }
    }

    private fun api(path: Path) = PathText.api(path)

    /** Forms of a path to [target] that start inside pub */
    private fun traversals(tree: Tree, target: Path): List<String> {
        val pub = api(tree.pub)
        val rel = tree.root.relativize(target).toString().replace('\\', '/')
        return listOf(
            api(target),
            "$pub/../$rel",
            "$pub/./../$rel",
            "$pub//..//$rel",
            "$pub/../pub/../$rel",
            "$pub/" + "x/".repeat(300) + "../".repeat(301) + rel,
            "$pub/%2e%2e/$rel",
            "$pub/..%2f$rel",
            "$pub/....//$rel",
            "$pub\\..\\${rel.replace('/', '\\')}",
            "$pub/..\\${rel.replace('/', '\\')}",
        )
    }

    @Test
    fun `a user with read on one folder reaches nothing next to it, by any form of the path`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.pub, user.userId, READ)
        assertEquals("PUBLIC-BYTES", user.client.content(tree.pubFile).contentAsString)

        (traversals(tree, tree.secret) + traversals(tree, tree.priv)).forEach { assertNothingLeaks(user.client, it) }
    }

    @Test
    fun `the admin reaches no hidden file, by any form of the path`() {
        val tree = Tree()
        setVisibility(tree.hidden, isExposed = false)

        (traversals(tree, tree.hiddenFile) + traversals(tree, tree.hidden)).forEach { assertNothingLeaks(admin, it) }
    }

    @Test
    fun `search from a folder above returns only what the user may read`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.pub, user.userId, READ)

        val results = user.client.post("/api/v1/file/search", "path" to api(tree.root), "text" to "txt")
        val inPub = user.client.post("/api/v1/file/search", "path" to api(tree.pub), "text" to "txt")

        assertFalse(results.contentAsString.contains("secret.txt"), results.contentAsString)
        assertFalse(results.contentAsString.contains("h.txt"), results.contentAsString)
        assertTrue(inPub.contentAsString.contains("open.txt"), inPub.contentAsString)
    }

    @Test
    fun `a link inside the user's folder doesn't take them to the folder it points at`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.pub, user.userId, READ)
        directoryLinkOrSkip(tree.pub.resolve("door"), tree.priv)
        val viaLink = api(tree.pub) + "/door/secret.txt"

        assertNothingLeaks(user.client, viaLink)
        assertFalse(user.client.list(tree.pub).contentAsString.contains("PRIVATE"))

        // Followed links are checked at their real path, where the user has no right
        assertEquals(200, admin.post("/api/v1/admin/system/set/follow-symlinks", "new-state" to "true").status)
        try {
            assertNothingLeaks(user.client, viaLink)
        } finally {
            assertEquals(200, admin.post("/api/v1/admin/system/set/follow-symlinks", "new-state" to "false").status)
        }
    }

    @Test
    fun `a folder named in decomposed unicode is not the composed folder the user may read`() {
        val tree = Tree()
        val composed = Files.createDirectories(tree.root.resolve(Normalizer.normalize("café", Normalizer.Form.NFC)))
        val decomposedName = Normalizer.normalize("café", Normalizer.Form.NFD)
        val user = newUser()
        grant(composed, user.userId, READ)
        val decomposed = runCatching { Files.createDirectories(tree.root.resolve(decomposedName)) }.getOrNull()
        // Some file systems store both forms as one name
        assumeWindowsFeature(decomposed != null && !Files.isSameFile(composed, decomposed), "This file system treats both forms as one name")
        Files.writeString(decomposed!!.resolve("d.txt"), "PRIVATE-BYTES")

        assertNothingLeaks(user.client, api(tree.root) + "/" + decomposedName + "/d.txt")
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows - case, trailing dots and spaces, streams and device paths reach no private or hidden file`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.pub, user.userId, READ)
        setVisibility(tree.hidden, isExposed = false)
        val root = api(tree.root)
        val native = tree.root.toString()

        val forms = listOf(
            "$root/PRIV/secret.txt", "$root/Priv/SECRET.TXT",
            "$root/priv./secret.txt", "$root/priv /secret.txt", "$root/priv/secret.txt.", "$root/priv/secret.txt ", "$root/priv/secret.txt...",
            "$root/priv/secret.txt::\$DATA", "$root/priv/secret.txt:stream", "$root/priv::\$INDEX_ALLOCATION/secret.txt",
            "\\\\?\\$native\\priv\\secret.txt", "\\\\.\\$native\\priv\\secret.txt", "//?/$root/priv/secret.txt",
            "\\\\localhost\\${native.replace(":", "$")}\\priv\\secret.txt", "//127.0.0.1/${root.replace(":", "$")}/priv/secret.txt",
            "${native.take(2)}priv\\secret.txt", "$root/pub/../PRIV/./secret.txt",
        )
        forms.forEach { assertNothingLeaks(user.client, it) }

        val hiddenForms = listOf(
            "$root/HIDDEN/h.txt", "$root/hidden./h.txt", "$root/hidden /h.txt", "$root/hidden/h.txt::\$DATA",
            "\\\\?\\$native\\hidden\\h.txt", "$root/Hidden/../HIDDEN/h.txt",
        )
        hiddenForms.forEach { assertNothingLeaks(admin, it) }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows - the 8 3 short name of a private or hidden folder is no way in`() {
        val tree = Tree()
        val long = Files.createDirectories(tree.root.resolve("private-long-folder-name"))
        Files.writeString(long.resolve("s.txt"), "PRIVATE-BYTES")
        val longHidden = Files.createDirectories(tree.root.resolve("hidden-long-folder-name"))
        Files.writeString(longHidden.resolve("s.txt"), "HIDDEN-BYTES")
        setVisibility(longHidden, isExposed = false)
        val user = newUser()
        grant(tree.pub, user.userId, READ)

        val shortName = shortNameOf(long)
        val shortHidden = shortNameOf(longHidden)
        assumeWindowsFeature(shortName != null && shortHidden != null, "This volume has no 8.3 names")

        assertNothingLeaks(user.client, api(tree.root) + "/" + shortName + "/s.txt")
        assertNothingLeaks(admin, api(tree.root) + "/" + shortHidden + "/s.txt")
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows - a junction in the user's folder to a hidden folder opens nothing, followed or not`() {
        val tree = Tree()
        setVisibility(tree.hidden, isExposed = false)
        junctionOrSkip(tree.pub.resolve("j"), tree.hidden)
        val viaJunction = api(tree.pub) + "/j/h.txt"

        assertNothingLeaks(admin, viaJunction)
        assertEquals(200, admin.post("/api/v1/admin/system/set/follow-symlinks", "new-state" to "true").status)
        try {
            assertNothingLeaks(admin, viaJunction)
        } finally {
            assertEquals(200, admin.post("/api/v1/admin/system/set/follow-symlinks", "new-state" to "false").status)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun `POSIX - a backslash is part of a name, never a separator, and case is significant`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.pub, user.userId, READ)
        // A real file whose name has backslashes and dots in it, inside pub: it is the user's
        val odd = Files.writeString(tree.pub.resolve("..\\priv\\secret.txt"), "PUBLIC-ODD")

        assertEquals("PUBLIC-ODD", user.client.content(odd).contentAsString)
        assertNothingLeaks(user.client, api(tree.root) + "/PRIV/secret.txt")
    }

    /** The 8.3 name of [folder], or null when the volume makes none */
    private fun shortNameOf(folder: Path): String? = runCatching {
        val process = ProcessBuilder("cmd", "/c", "for %I in (\"$folder\") do @echo %~snxI").redirectErrorStream(true).start()
        val name = process.inputStream.bufferedReader().readText().trim()
        process.waitFor()
        name.takeIf { it.isNotEmpty() && it.contains('~') && !it.equals(folder.fileName.toString(), ignoreCase = true) }
    }.getOrNull()

    private fun zipTexts(bytes: ByteArray): List<String> = runCatching {
        val texts = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (zip.nextEntry != null) texts += zip.readAllBytes().toString(Charsets.UTF_8)
        }
        texts
    }.getOrDefault(emptyList()) + bytes.toString(Charsets.ISO_8859_1)
}
