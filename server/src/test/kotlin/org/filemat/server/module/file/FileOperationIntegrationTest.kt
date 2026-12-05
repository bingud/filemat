package org.filemat.server.module.file

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.filemat.server.module.file.service.FileLockService
import org.filemat.server.module.file.service.LockType
import org.filemat.server.module.permission.model.FilePermission.DELETE
import org.filemat.server.module.permission.model.FilePermission.MOVE
import org.filemat.server.module.permission.model.FilePermission.READ
import org.filemat.server.module.permission.model.FilePermission.SHARE
import org.filemat.server.module.permission.model.FilePermission.WRITE
import org.filemat.server.config.Props
import org.filemat.server.testutil.IntegrationTest
import org.filemat.server.testutil.PathText
import org.filemat.server.testutil.TestClient
import org.filemat.server.testutil.json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * Uploads, copies, moves and deletes through real requests, checked on disk and in the database:
 * what lands where, who owns it, and which grants and share links go with a file.
 */
class FileOperationIntegrationTest : IntegrationTest() {

    @Autowired
    lateinit var fileLockService: FileLockService

    private fun api(path: Path) = PathText.api(path)

    private fun b64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    /** Starts a tus upload of [bytes] to [target]. Returns the response; its Location names the upload. */
    private fun TestClient.startUpload(target: String, size: Int, vararg meta: Pair<String, String>): MockHttpServletResponse {
        val metadata = (listOf("path" to target) + meta).joinToString(",") { (key, value) -> "$key ${b64(value)}" }
        return send(
            MockMvcRequestBuilders.post("/api/v1/file/upload"),
            headers = mapOf("Tus-Resumable" to "1.0.0", "Upload-Length" to size.toString(), "Upload-Metadata" to metadata),
        )
    }

    /** Uploads [content] to [target] with tus, in one PATCH. Returns the PATCH response. */
    private fun TestClient.upload(target: String, content: String, vararg meta: Pair<String, String>): MockHttpServletResponse {
        val bytes = content.toByteArray()
        val created = startUpload(target, bytes.size, *meta)
        assertEquals(201, created.status, created.contentAsString)
        val location = created.getHeader("Location")!!.substringAfter("://").substringAfter('/').let { "/$it" }
        return send(
            MockMvcRequestBuilders.patch(location),
            headers = mapOf("Tus-Resumable" to "1.0.0", "Upload-Offset" to "0", "Content-Type" to "application/offset+octet-stream"),
            body = bytes,
            exactContentType = true,
        )
    }

    /** Folders of uploads in progress */
    private fun uploadsInProgress(): Set<String> = uploadFolder.resolve(Props.uploadSubfolderName).resolve("uploads").toFile().list()?.toSet() ?: emptySet()

    private fun ownerOf(path: Path) = jdbc.queryForObject("SELECT owner_user_id FROM files WHERE path = ?", String::class.java, api(path))

    @Test
    fun `an upload lands with its exact bytes, is owned by the uploader, and leaves no temp files`() {
        val folder = newFolder("upload")
        val user = newUser()
        grant(folder, user.userId, READ, WRITE)
        val before = uploadsInProgress()
        val content = "uploaded through tus ✓ " + "x".repeat(10_000)

        val response = user.client.upload(api(folder.resolve("up.txt")), content)

        assertEquals(204, response.status, response.contentAsString)
        assertEquals(content, Files.readString(folder.resolve("up.txt")))
        assertEquals(user.userId.toString(), ownerOf(folder.resolve("up.txt")))
        assertEquals(before, uploadsInProgress())
        assertEquals(content, user.client.content(folder.resolve("up.txt")).contentAsByteArray.toString(Charsets.UTF_8))
    }

    @Test
    fun `an upload needs write on the folder, and a refused one starts nothing`() {
        val folder = newFolder("upload")
        val sub = Files.createDirectories(folder.resolve("sub"))
        val user = newUser()
        grant(folder, user.userId, READ)
        grant(sub, user.userId, READ, WRITE)
        val before = uploadsInProgress()

        val targets = listOf(
            api(folder.resolve("x.txt")),
            api(sub) + "/../x.txt",
            api(sub) + "/a/../../x.txt",
            api(folder) + "/missing/x.txt",
        )
        targets.forEach { target ->
            val response = user.client.startUpload(target, 4)
            assertEquals(400, response.status, "$target: ${response.contentAsString}")
            assertEquals(null, response.getHeader("Location"), target)
        }

        assertFalse(Files.exists(folder.resolve("x.txt")))
        assertEquals(before, uploadsInProgress())
    }

    @Test
    fun `an upload without a target path or with bad metadata is refused`() {
        val user = newUser()

        val noMetadata = user.client.send(MockMvcRequestBuilders.post("/api/v1/file/upload"), headers = mapOf("Tus-Resumable" to "1.0.0", "Upload-Length" to "4"))
        val noPath = user.client.send(
            MockMvcRequestBuilders.post("/api/v1/file/upload"),
            headers = mapOf("Tus-Resumable" to "1.0.0", "Upload-Length" to "4", "Upload-Metadata" to "filename ${b64("x.txt")}"),
        )

        assertEquals(400, noMetadata.status)
        assertEquals(400, noPath.status)
    }

    @Test
    fun `an upload never replaces a file of the same name unless asked, and replacing needs delete on it`() {
        val folder = newFolder("upload")
        val existing = Files.writeString(folder.resolve("same.txt"), "ORIGINAL")
        val writer = newUser()
        grant(folder, writer.userId, READ, WRITE)

        val keepBoth = writer.client.upload(api(existing), "SECOND")
        assertEquals(204, keepBoth.status, keepBoth.contentAsString)
        assertEquals("ORIGINAL", Files.readString(existing))
        assertEquals("SECOND", Files.readString(folder.resolve("same (1).txt")))

        val refused = writer.client.upload(api(existing), "OVERWRITE", "resolution" to "overwrite")
        assertNotEquals(204, refused.status)
        assertEquals("ORIGINAL", Files.readString(existing))

        val deleter = newUser()
        grant(folder, deleter.userId, READ, WRITE, DELETE)
        val replaced = deleter.client.upload(api(existing), "OVERWRITE", "resolution" to "overwrite")
        assertEquals(204, replaced.status, replaced.contentAsString)
        assertEquals("OVERWRITE", Files.readString(existing))
    }

    @Test
    fun `a file replaced by an upload keeps its grants and share links`() {
        val folder = newFolder("upload")
        val existing = Files.writeString(folder.resolve("doc.txt"), "VERSION-1")
        val reader = newUser()
        grant(existing, reader.userId, READ)
        val shareId = admin.post("/api/v1/file/share/create", "path" to api(existing)).json().jsonObject["shareId"]!!.jsonPrimitive.content

        assertEquals(204, admin.upload(api(existing), "VERSION-2", "resolution" to "overwrite").status)

        assertEquals("VERSION-2", reader.client.content(existing).contentAsString)
        assertEquals("VERSION-2", client().content("/", shareToken = shareId).contentAsString)
    }

    @Test
    fun `a copy belongs to the copier and carries none of the source's grants`() {
        val folder = newFolder("copy")
        val source = Files.createDirectories(folder.resolve("source"))
        val doc = Files.writeString(source.resolve("doc.txt"), "COPIED")
        val target = Files.createDirectories(folder.resolve("target"))
        val copier = newUser()
        val friend = newUser()
        grant(source, copier.userId, READ)
        grant(target, copier.userId, READ, WRITE)
        grant(doc, friend.userId, READ)

        val response = copier.client.post("/api/v1/file/copy", "path" to api(doc), "newPath" to api(target.resolve("doc.txt")))

        assertEquals(200, response.status, response.contentAsString)
        assertEquals("COPIED", Files.readString(target.resolve("doc.txt")))
        assertEquals(copier.userId.toString(), ownerOf(target.resolve("doc.txt")))
        assertNotEquals(200, friend.client.content(target.resolve("doc.txt")).status)
        assertEquals(200, friend.client.content(doc).status)
    }

    @Test
    fun `copying needs read on the source and write on the destination`() {
        val folder = newFolder("copy")
        val source = Files.createDirectories(folder.resolve("source"))
        val doc = Files.writeString(source.resolve("doc.txt"), "COPIED")
        val readOnly = Files.createDirectories(folder.resolve("read-only"))
        val target = Files.createDirectories(folder.resolve("target"))
        val user = newUser()
        grant(readOnly, user.userId, READ)
        grant(target, user.userId, READ, WRITE)

        val unreadable = user.client.post("/api/v1/file/copy", "path" to api(doc), "newPath" to api(target.resolve("doc.txt")))
        grant(source, user.userId, READ)
        val unwritable = user.client.post("/api/v1/file/copy", "path" to api(doc), "newPath" to api(readOnly.resolve("doc.txt")))

        assertNotEquals(200, unreadable.status)
        assertNotEquals(200, unwritable.status)
        assertFalse(Files.exists(target.resolve("doc.txt")))
        assertFalse(Files.exists(readOnly.resolve("doc.txt")))
    }

    @Test
    fun `a file's grants and share links go with it when it is moved`() {
        val folder = newFolder("move")
        val from = Files.createDirectories(folder.resolve("from"))
        val to = Files.createDirectories(folder.resolve("to"))
        val doc = Files.writeString(from.resolve("doc.txt"), "MOVING")
        val reader = newUser()
        grant(doc, reader.userId, READ)
        val shareId = admin.post("/api/v1/file/share/create", "path" to api(doc)).json().jsonObject["shareId"]!!.jsonPrimitive.content

        assertEquals(200, admin.post("/api/v1/file/move", "path" to api(doc), "newPath" to api(to.resolve("doc.txt"))).status)

        assertEquals("MOVING", reader.client.content(to.resolve("doc.txt")).contentAsString)
        assertEquals("MOVING", client().content("/", shareToken = shareId).contentAsString)
        assertEquals(api(to.resolve("doc.txt")), jdbc.queryForObject("SELECT path FROM files WHERE entity_id = (SELECT entity_id FROM permissions WHERE user_id = ?)", String::class.java, reader.userId.toString()))
    }

    @Test
    fun `a new file at the path of a deleted one gets none of its grants or share links`() {
        val folder = newFolder("replace")
        val doc = Files.writeString(folder.resolve("doc.txt"), "OLD-FILE")
        val reader = newUser()
        grant(doc, reader.userId, READ)
        val shareId = admin.post("/api/v1/file/share/create", "path" to api(doc)).json().jsonObject["shareId"]!!.jsonPrimitive.content
        assertEquals(200, reader.client.content(doc).status)

        val deleted = admin.post("/api/v1/file/delete-list", "pathList" to Json.encodeToString(listOf(api(doc))))
        assertEquals(1, deleted.json().jsonObject["deleted"]!!.jsonArray.size, deleted.contentAsString)
        Files.writeString(doc, "NEW-FILE")

        assertNotEquals(200, reader.client.content(doc).status)
        assertNotEquals(200, client().content("/", shareToken = shareId).status)
    }

    @Test
    fun `a file deleted and made again outside the app doesn't inherit the old file's grants`() {
        val folder = newFolder("outside")
        val doc = Files.writeString(folder.resolve("doc.txt"), "OLD-FILE")
        val reader = newUser()
        grant(doc, reader.userId, READ)
        assertEquals(200, reader.client.content(doc).status)
        // Another program replaces the file. On NTFS the new file gets a new file ID.
        Files.delete(doc)
        Files.writeString(doc, "NEW-FILE")

        val response = reader.client.content(doc)

        if (response.status == 200) {
            // Only acceptable if the file system gave the new file the old identity (POSIX inode reuse)
            val oldKey = jdbc.queryForObject("SELECT file_key FROM files WHERE path = ?", String::class.java, api(doc))
            assertNotNull(oldKey)
            assertEquals(oldKey, org.filemat.server.config.platform.FileIdentity.fileKey(doc), "A new file got the old file's grant")
        }
    }

    @Test
    fun `moving a folder moves what the user may move and leaves the rest where it was`() {
        val folder = newFolder("partial")
        val box = Files.createDirectories(folder.resolve("box"))
        Files.writeString(box.resolve("free.txt"), "FREE")
        val locked = Files.createDirectories(box.resolve("locked"))
        Files.writeString(locked.resolve("stay.txt"), "STAY")
        val target = Files.createDirectories(folder.resolve("target"))
        val user = newUser()
        grant(box, user.userId, READ, WRITE, MOVE, DELETE)
        grant(locked, user.userId, READ)
        grant(target, user.userId, READ, WRITE)

        val response = user.client.post("/api/v1/file/move-multiple", "newParent" to api(target), "paths" to Json.encodeToString(listOf(api(box))))

        assertEquals(200, response.status, response.contentAsString)
        assertEquals(1, response.json().jsonObject["failed"]!!.jsonArray.size, response.contentAsString)
        assertEquals("FREE", Files.readString(target.resolve("box").resolve("free.txt")))
        assertEquals("STAY", Files.readString(locked.resolve("stay.txt")))
        assertFalse(Files.exists(box.resolve("free.txt")))
        assertFalse(Files.exists(target.resolve("box").resolve("locked").resolve("stay.txt")))
    }

    @Test
    fun `a folder can't be moved into itself or onto an existing name, and nothing moves`() {
        val folder = newFolder("into")
        val box = Files.createDirectories(folder.resolve("box"))
        val inner = Files.createDirectories(box.resolve("inner"))
        Files.writeString(box.resolve("a.txt"), "A")
        val other = Files.createDirectories(folder.resolve("other"))

        val intoItself = admin.post("/api/v1/file/move", "path" to api(box), "newPath" to api(inner.resolve("box")))
        val ontoExisting = admin.post("/api/v1/file/move", "path" to api(box), "newPath" to api(other))

        assertEquals(400, intoItself.status, intoItself.contentAsString)
        assertEquals(400, ontoExisting.status, ontoExisting.contentAsString)
        assertEquals("A", Files.readString(box.resolve("a.txt")))
        assertTrue(Files.isDirectory(inner))
        assertEquals(0, other.toFile().list()!!.size)
    }

    @Test
    fun `a file being written is not edited at the same time`() {
        val folder = newFolder("lock")
        val doc = Files.writeString(folder.resolve("doc.txt"), "BEFORE")
        // Another request writing the file, on its own thread: a lock of this thread would be reentrant
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = thread {
            val lock = fileLockService.getLock(doc, LockType.WRITE)
            locked.countDown()
            release.await()
            lock.unlock()
        }
        locked.await()
        try {
            // Waits the lock service's 2 s for the lock, then gives up
            val response = admin.post("/api/v1/file/edit", "path" to api(doc), "content" to "DURING")
            assertNotEquals(200, response.status)
            assertEquals("BEFORE", Files.readString(doc))
        } finally {
            release.countDown()
            writer.join()
        }
        assertEquals(200, admin.post("/api/v1/file/edit", "path" to api(doc), "content" to "AFTER").status)
        assertEquals("AFTER", Files.readString(doc))
    }

    @Test
    fun `deleting a folder deletes its files' grants and share links with it`() {
        val folder = newFolder("cascade")
        val box = Files.createDirectories(folder.resolve("box"))
        val doc = Files.writeString(box.resolve("doc.txt"), "IN-BOX")
        val reader = newUser()
        grant(box, reader.userId, READ)
        grant(doc, reader.userId, READ, SHARE)
        val shareId = reader.client.post("/api/v1/file/share/create", "path" to api(doc)).json().jsonObject["shareId"]!!.jsonPrimitive.content

        val response = admin.post("/api/v1/file/delete-list", "pathList" to Json.encodeToString(listOf(api(box))))

        assertEquals(1, response.json().jsonObject["deleted"]!!.jsonArray.size, response.contentAsString)
        assertFalse(Files.exists(box))
        // A folder made again at the same place starts with no grants
        Files.createDirectories(box)
        Files.writeString(box.resolve("doc.txt"), "NEW")
        assertNotEquals(200, reader.client.content(box.resolve("doc.txt")).status)
        assertNotEquals(200, client().content("/", shareToken = shareId).status)
    }
}
