package org.filemat.server.module.user

import org.filemat.server.config.Props
import org.filemat.server.module.permission.model.SystemPermission
import org.filemat.server.testutil.IntegrationTest
import org.filemat.server.testutil.PathText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * A home folder is where the file browser starts. It must never be a way into a folder.
 */
class HomeFolderIntegrationTest : IntegrationTest() {

    private fun homeOf(userId: Any) = jdbc.queryForObject("SELECT home_folder_path FROM users WHERE user_id = ?", String::class.java, userId.toString())

    @Test
    fun `a home folder set to a folder the user can't read opens nothing`() {
        val folder = newFolder("home")
        val secret = Files.writeString(folder.resolve("secret.txt"), "HOME-SECRET")
        val user = newUser(newRole(SystemPermission.CHANGE_OWN_HOME_FOLDER))

        val response = user.client.post("/api/v1/user/update-home-folder-path", "path" to PathText.api(folder))

        assertEquals(200, response.status, response.contentAsString)
        assertEquals(PathText.api(folder), homeOf(user.userId))
        assertNotEquals(200, user.client.list(folder).status)
        assertNotEquals(200, user.client.content(secret).status)
    }

    @Test
    fun `without the right a user can't change their home folder, and nobody else's in any case`() {
        val folder = newFolder("home")
        val restricted = newUser(newRole())
        val other = newUser()
        val withRight = newUser(newRole(SystemPermission.CHANGE_OWN_HOME_FOLDER))
        // Remove the default user role, which has the right
        admin.post("/api/v1/admin/user-role/remove", "userId" to restricted.userId.toString(), "roleIdList" to "[\"${Props.Roles.userRoleIdString}\"]")

        assertEquals(400, restricted.client.post("/api/v1/user/update-home-folder-path", "path" to PathText.api(folder)).status)
        assertNull(homeOf(restricted.userId))
        // The endpoint only ever changes the caller's own home folder: there is no user ID to send
        withRight.client.post("/api/v1/user/update-home-folder-path", "path" to PathText.api(folder), "userId" to other.userId.toString())
        assertNull(homeOf(other.userId))
    }

    /**
     * V7 gives the default user role this right on upgraded installs (docs/database.md). A new install's user role was once
     * made without it, so plain users of a new install couldn't set their home folder.
     */
    @Test
    fun `the default user role of a new install lets users change their own home folder, like an upgraded install's`() {
        val user = newUser()

        val response = user.client.post("/api/v1/user/update-home-folder-path", "path" to PathText.api(newFolder("home")))

        assertTrue(SystemPermission.CHANGE_OWN_HOME_FOLDER in state.auth.roleMap[Props.Roles.userRoleId]!!.permissions)
        assertEquals(200, response.status, response.contentAsString)
    }
}
