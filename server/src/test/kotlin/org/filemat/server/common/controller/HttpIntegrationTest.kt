package org.filemat.server.common.controller

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.filemat.server.config.Props
import org.filemat.server.config.TrustedProxies
import org.filemat.server.module.permission.model.FilePermission
import org.filemat.server.module.user.model.UserAction
import org.filemat.server.testutil.IntegrationTest
import org.filemat.server.testutil.PathText
import org.filemat.server.testutil.json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import java.nio.file.Files
import java.nio.file.Path

/**
 * What the server answers over HTTP: which client address it believes, how files are served (types, ranges, names),
 * and how bad requests are answered. FM_TRUSTED_PROXIES is not set here, as on a server without a proxy.
 */
class HttpIntegrationTest : IntegrationTest() {

    private fun api(path: Path) = PathText.api(path)

    @Test
    fun `without a trusted proxy a made-up X-Forwarded-For neither escapes the login limit nor lands in the audit log`() {
        assertFalse(TrustedProxies.isTrusted("10.0.0.1"))
        val user = newUser(login = false)
        val attacker = client()

        val statuses = (1..9).map { attempt ->
            attacker.post("/api/v1/auth/login/initiate", "username" to user.username, "password" to "wrong-password-$attempt", headers = mapOf("X-Forwarded-For" to "203.0.113.$attempt"))
                .status
        }
        val withCorrectPassword = attacker.post("/api/v1/auth/login/initiate", "username" to user.username, "password" to user.password, headers = mapOf("X-Forwarded-For" to "198.51.100.1"))

        assertEquals(List(8) { 401 }, statuses.take(8))
        assertEquals(429, statuses.last())
        assertEquals(429, withCorrectPassword.status)
        assertFalse(attacker.cookies.containsKey(Props.Cookies.authToken))
        val rows = logRows(UserAction.LOGIN).filter { (it["metadata"] as String?)?.contains(user.username) == true }
        assertTrue(rows.isNotEmpty())
        rows.forEach { assertEquals(attacker.ip, it["initiator_ip"], it.toString()) }
    }

    @Test
    fun `without a trusted proxy X-Forwarded-Proto https doesn't make the session cookie Secure`() {
        val user = newUser(login = false)

        val response = user.client.post("/api/v1/auth/login/initiate", "username" to user.username, "password" to user.password, headers = mapOf("X-Forwarded-Proto" to "https"))

        assertEquals(200, response.status)
        assertFalse(response.getCookie(Props.Cookies.authToken)!!.secure)
    }

    private fun servedFolder(): Path {
        val folder = newFolder("served")
        Files.writeString(folder.resolve("page.html"), "<html><script>alert(1)</script></html>")
        Files.writeString(folder.resolve("image.svg"), "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>")
        Files.writeString(folder.resolve("data.xml"), "<?xml version=\"1.0\"?><a/>")
        Files.writeString(folder.resolve("digits.txt"), "0123456789")
        return folder
    }

    @Test
    fun `a file that a browser would run as a page is shown as plain text, and only a download keeps its type`() {
        val folder = servedFolder()

        listOf("page.html", "image.svg", "data.xml").forEach { name ->
            val inline = admin.content(folder.resolve(name))
            val ranged = admin.content(api(folder.resolve(name)), headers = mapOf("Range" to "bytes=0-5"))

            assertEquals(200, inline.status, name)
            assertTrue(inline.contentType!!.startsWith("text/plain"), "$name was served as ${inline.contentType}")
            assertTrue(ranged.contentType!!.startsWith("text/plain"), "$name in parts was served as ${ranged.contentType}")
            assertEquals("nosniff", inline.getHeader("X-Content-Type-Options"))
            assertTrue(inline.getHeader("Content-Disposition")!!.startsWith("inline"))
        }

        val download = admin.post("/api/v1/file/content", "path" to api(folder.resolve("page.html")), "download" to "true")
        assertTrue(download.contentType!!.startsWith("text/html"), download.contentType)
        assertTrue(download.getHeader("Content-Disposition")!!.startsWith("attachment"))
        assertEquals("private, no-store", download.getHeader("Cache-Control"))
    }

    @Test
    fun `byte ranges answer exactly the bytes asked for, and impossible ranges answer 416`() {
        val file = servedFolder().resolve("digits.txt")

        fun range(header: String) = admin.content(api(file), headers = mapOf("Range" to header))

        val middle = range("bytes=2-5")
        assertEquals(206, middle.status)
        assertEquals("2345", middle.contentAsString)
        assertEquals("bytes 2-5/10", middle.getHeader("Content-Range"))
        assertEquals("4", middle.getHeader("Content-Length"))
        assertEquals("789", range("bytes=-3").contentAsString)
        assertEquals("56789", range("bytes=5-").contentAsString)
        assertEquals("0123456789", range("bytes=0-1000").contentAsString)
        assertEquals("0123456789", range("bytes=-1000").contentAsString)

        listOf("bytes=10-", "bytes=5-2", "bytes=-0", "items=0-1", "bytes=a-b", "bytes=1-2,4-5", "bytes=-").forEach { header ->
            val response = range(header)
            assertEquals(416, response.status, "$header: ${response.contentAsString}")
            assertFalse(response.contentAsString.contains("0123"), header)
        }
    }

    @Test
    fun `a file name is sent encoded in Content-Disposition, so it can't add header parameters`() {
        val folder = newFolder("names")
        val name = "a; filename=evil.html ü.txt"
        Files.writeString(folder.resolve(name), "named")

        val response = admin.content(folder.resolve(name))

        assertEquals(200, response.status)
        val disposition = response.getHeader("Content-Disposition")!!
        assertEquals("inline; filename*=UTF-8''a%3B%20filename%3Devil.html%20%C3%BC.txt", disposition)
    }

    @Test
    fun `a missing parameter or a path the OS can't hold is a 400 with a message, not a server error`() {
        val user = newUser()

        val missing = user.client.post("/api/v1/file/content")
        val nul = user.client.post("/api/v1/folder/list", "path" to api(exposedRoot) + "/a\u0000b")

        assertEquals(400, missing.status)
        assertEquals("Request is missing the \"path\" field.", missing.json().jsonObject["message"]!!.jsonPrimitive.content)
        assertEquals(400, nul.status, nul.contentAsString)
        assertTrue(nul.json().jsonObject["message"]!!.jsonPrimitive.content.startsWith("Invalid path"), nul.contentAsString)
    }

    /**
     * A missing file in a folder the user can't read is refused like an existing one, as Linux does for a folder
     * without the search bit, so a user can't test which names exist in the exposed folders.
     * Anonymous requests are answered 401 before the path is looked at for the same reason (AnonymousFileRequestTest).
     */
    @Test
    fun `a missing file and a file without access answer alike, so a user can't probe for names`() {
        val folder = newFolder("probe")
        Files.writeString(folder.resolve("exists.txt"), "x")
        val user = newUser()

        val existing = user.client.content(folder.resolve("exists.txt"))
        val missing = user.client.content(folder.resolve("missing.txt"))
        val existingList = user.client.list(folder.resolve("exists.txt"))
        val missingList = user.client.list(folder.resolve("missing.txt"))

        assertEquals(missing.status, existing.status)
        assertEquals(missing.contentAsString, existing.contentAsString)
        assertEquals(missingList.status, existingList.status)
        assertEquals(missingList.contentAsString, existingList.contentAsString)
    }

    @Test
    fun `a missing file is not found where the user could read it`() {
        val folder = newFolder("readable")
        val user = newUser()
        grant(folder, user.userId, FilePermission.READ)

        assertEquals(404, user.client.content(folder.resolve("missing.txt")).status)
        assertEquals(404, user.client.list(folder.resolve("missing")).status)
    }

    @Test
    fun `pages are only read, other methods get 405 with the allowed ones`() {
        val post = client().send(MockMvcRequestBuilders.post("/index.html"))
        val delete = client().send(MockMvcRequestBuilders.delete("/"))

        assertEquals(405, post.status)
        assertEquals("GET, HEAD", post.getHeader("Allow"))
        assertEquals(405, delete.status)
    }
}
