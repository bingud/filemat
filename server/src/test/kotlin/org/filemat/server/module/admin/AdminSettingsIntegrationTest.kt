package org.filemat.server.module.admin

import org.filemat.server.module.permission.model.FilePermission.READ
import org.filemat.server.module.permission.model.FilePermission.SHARE
import org.filemat.server.testutil.IntegrationTest
import org.filemat.server.testutil.PathText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.filemat.server.testutil.json
import java.nio.file.Files

/**
 * Admin settings that decide what the server exposes and where it writes, and the secrets that must never reach the log.
 */
class AdminSettingsIntegrationTest : IntegrationTest() {

    private fun api(path: java.nio.file.Path) = PathText.api(path)

    @Test
    fun `exposing or hiding a folder needs the code from the server's file, a session alone is not enough`() {
        val outside = Files.createTempDirectory("filemat-it-unexposed").toRealPath()
        Files.writeString(outside.resolve("x.txt"), "UNEXPOSED")
        try {
            val noCode = admin.post("/api/v1/admin/system/add-file-visibility", "auth_code" to "", "path" to api(outside), "isExposed" to "true")
            val wrongCode = admin.post("/api/v1/admin/system/add-file-visibility", "auth_code" to "WRONGCODE0000000", "path" to api(outside), "isExposed" to "true")
            val removal = admin.post("/api/v1/admin/system/remove-file-visibility", "auth_code" to "WRONGCODE0000000", "path" to api(exposedRoot))

            assertEquals(401, noCode.status)
            assertEquals(401, wrongCode.status)
            assertEquals(401, removal.status)
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM folder_visibility WHERE path = ?", Int::class.java, api(outside)))
            assertNotEquals(200, admin.content(outside.resolve("x.txt")).status)
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM folder_visibility WHERE path = ?", Int::class.java, api(exposedRoot)))
        } finally {
            outside.toFile().deleteRecursively()
        }
    }

    @Test
    fun `the upload folder can't be a root, the data folder or a folder inside it, and a refusal changes nothing`() {
        val before = state.app.uploadFolderPath
        val data = state.app.dataFolderPath
        val refused = listOf(
            api(exposedRoot.root),
            api(data),
            api(data.resolve("backups")),
            api(data.parent),
        )

        refused.forEach { path ->
            val response = admin.post("/api/v1/admin/system/set/upload-folder-path", "new-path" to path)
            assertEquals(400, response.status, "$path: ${response.contentAsString}")
            assertEquals(before, state.app.uploadFolderPath, path)
        }
        assertFalse(Files.exists(data.resolve("backups").resolve(".filemat-uploads")))
    }

    @Test
    fun `follow links must be exactly true or false`() {
        listOf("yes", "1", "TRUE", "").forEach { value ->
            assertEquals(400, admin.post("/api/v1/admin/system/set/follow-symlinks", "new-state" to value).status, value)
        }
        assertFalse(state.app.followSymlinks)
    }

    @Test
    fun `no password, share password or 2FA secret that passed through the server is in the log`() {
        val user = newUser(password = "Probe-Initial-Pass-1")
        client().login(user.username, "Probe-Wrong-Pass-2")
        client().login("nobody-at-all", "Probe-Unknown-Pass-3")
        user.client.post("/api/v1/user/change-password", "current-password" to "Probe-Initial-Pass-1", "new-password" to "Probe-New-Pass-4", "logout-all-sessions" to "false")
        admin.post("/api/v1/admin/user/change-password", "userId" to user.userId.toString(), "password" to "Probe-Admin-Set-5", "logout" to "false")
        admin.post("/api/v1/admin/user/create", "email" to "probe@example.com", "username" to "probe-user", "password" to "Probe-Created-Pass-6")
        val folder = newFolder("log")
        grant(folder, user.userId, READ, SHARE)
        val share = user.client.post("/api/v1/file/share/create", "path" to api(folder), "password" to "Probe-Share-Pass-7")
        val shareId = share.json().jsonObject["shareId"]!!.jsonPrimitive.content
        client().post("/api/v1/file/share/login", "shareId" to shareId, "password" to "Probe-Share-Wrong-8")
        val secret = user.client.post("/api/v1/user/mfa/enable/generate-secret").json().jsonObject["secret"]!!.jsonPrimitive.content

        val logText = allLogText()
        // The flows above were logged
        assertTrue(logText.contains(user.username))

        listOf("Probe-Initial-Pass-1", "Probe-Wrong-Pass-2", "Probe-Unknown-Pass-3", "Probe-New-Pass-4", "Probe-Admin-Set-5", "Probe-Created-Pass-6", "Probe-Share-Pass-7", "Probe-Share-Wrong-8", secret)
            .forEach { assertFalse(logText.contains(it), "The log holds $it") }
    }
}
