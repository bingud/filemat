package org.filemat.server.module.admin

import kotlinx.serialization.json.Json
import org.filemat.server.config.Props
import org.filemat.server.module.permission.model.SystemPermission
import org.filemat.server.module.user.model.UserAction
import org.filemat.server.testutil.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Who may change whose account, and how fast a change of roles reaches a user who is already logged in.
 * A user manager who could set the super admin's password, e-mail or 2FA could sign in as them.
 */
class AccountRankIntegrationTest : IntegrationTest() {

    private val adminId: String get() = jdbc.queryForObject("SELECT user_id FROM users WHERE username = ?", String::class.java, adminUsername)!!

    private fun userRow(userId: String) = jdbc.queryForMap("SELECT * FROM users WHERE user_id = ?", userId)

    private fun rolesOf(userId: String) = jdbc.queryForList("SELECT role_id FROM user_roles WHERE user_id = ?", String::class.java, userId).toSet()

    @Test
    fun `a user manager can't take over the super admin's account in any way`() {
        val manager = newUser(newRole(SystemPermission.MANAGE_USERS))
        val before = userRow(adminId)

        val attempts = mapOf(
            "password" to manager.client.post("/api/v1/admin/user/change-password", "userId" to adminId, "password" to "taken-over-1", "logout" to "true"),
            "email" to manager.client.post("/api/v1/admin/user/edit-property", "userId" to adminId, "property" to "email", "value" to "manager@evil.example"),
            "username" to manager.client.post("/api/v1/admin/user/edit-property", "userId" to adminId, "property" to "username", "value" to "renamed"),
            "2FA reset" to manager.client.post("/api/v1/admin/user/reset-totp-mfa", "userId" to adminId, "enforce" to "false"),
            "2FA required" to manager.client.post("/api/v1/admin/user/set-totp-mfa-required", "userId" to adminId, "required" to "true"),
            "delete" to manager.client.post("/api/v1/admin/user/delete", "userId" to adminId),
        )

        attempts.forEach { (what, response) -> assertEquals(400, response.status, "$what: ${response.contentAsString}") }
        assertEquals(before, userRow(adminId))
        assertEquals(200, client().login(adminUsername, adminPassword).status, "The admin's password still works")
        assertTrue(admin.post("/api/v1/file/all-permitted").status == 200, "The admin's session was not ended")
    }

    @Test
    fun `a user manager can change the account of a plain user, and it is audited`() {
        val manager = newUser(newRole(SystemPermission.MANAGE_USERS))
        val target = newUser()

        val password = manager.client.post("/api/v1/admin/user/change-password", "userId" to target.userId.toString(), "password" to "managed-password-1", "logout" to "false")
        val email = manager.client.post("/api/v1/admin/user/edit-property", "userId" to target.userId.toString(), "property" to "email", "value" to "New@Example.COM")

        assertEquals(200, password.status, password.contentAsString)
        assertEquals(200, email.status, email.contentAsString)
        assertEquals(200, client().login(target.username, "managed-password-1").status)
        // Stored as typed, with the domain lowercased
        assertEquals("New@example.com", userRow(target.userId.toString())["email"])
        val audit = logRows(UserAction.UPDATE_ACCOUNT_PROPERTY).first { it["target_id"] == target.userId.toString() }
        assertEquals(manager.userId.toString(), audit["initiator_user_id"])
    }

    @Test
    fun `an e-mail or username that another account has is refused`() {
        val first = newUser()
        val second = newUser()

        val email = admin.post("/api/v1/admin/user/edit-property", "userId" to second.userId.toString(), "property" to "email", "value" to "${first.username}@EXAMPLE.com")
        val username = admin.post("/api/v1/admin/user/edit-property", "userId" to second.userId.toString(), "property" to "username", "value" to first.username)
        val created = admin.post("/api/v1/admin/user/create", "email" to "${first.username}@example.com", "username" to "someone-new", "password" to "password-12345")

        assertEquals(400, email.status)
        assertEquals(400, username.status)
        assertEquals(400, created.status)
        assertEquals("${second.username}@example.com", userRow(second.userId.toString())["email"])
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE username = 'someone-new'", Int::class.java))
    }

    @Test
    fun `a user manager can't give anyone, themselves included, a role above their own rank`() {
        val manager = newUser(newRole(SystemPermission.MANAGE_USERS))
        val target = newUser()

        val self = manager.client.post("/api/v1/admin/user-role/assign", "userId" to manager.userId.toString(), "roleId" to Props.Roles.adminRoleIdString)
        val other = manager.client.post("/api/v1/admin/user-role/assign", "userId" to target.userId.toString(), "roleId" to Props.Roles.adminRoleIdString)

        assertEquals(403, self.status)
        assertEquals(403, other.status)
        assertTrue(Props.Roles.adminRoleIdString !in rolesOf(manager.userId.toString()))
        assertTrue(Props.Roles.adminRoleIdString !in rolesOf(target.userId.toString()))
        // Still no admin pages
        assertEquals(403, manager.client.get("/api/v1/admin/system/state/get").status)
    }

    @Test
    fun `a user manager can't take the admin role away from the admin`() {
        val manager = newUser(newRole(SystemPermission.MANAGE_USERS))

        val response = manager.client.post("/api/v1/admin/user-role/remove", "userId" to adminId, "roleIdList" to Json.encodeToString(listOf(Props.Roles.adminRoleIdString)))

        // Answered with the roles that were removed: none
        assertEquals(200, response.status, response.contentAsString)
        assertEquals("[]", response.contentAsString)
        assertTrue(Props.Roles.adminRoleIdString in rolesOf(adminId))
    }

    @Test
    fun `the last admin keeps the admin role`() {
        val response = admin.post("/api/v1/admin/user-role/remove", "userId" to adminId, "roleIdList" to Json.encodeToString(listOf(Props.Roles.adminRoleIdString)))

        assertEquals(400, response.status)
        assertTrue(Props.Roles.adminRoleIdString in rolesOf(adminId))
        assertEquals(200, admin.get("/api/v1/admin/system/state/get").status)
    }

    @Test
    fun `a role taken away stops working on the user's open session at once`() {
        val role = newRole(SystemPermission.MANAGE_USERS)
        val manager = newUser(role)
        assertEquals(200, manager.client.post("/api/v1/admin/user/list").status)

        val response = admin.post("/api/v1/admin/user-role/remove", "userId" to manager.userId.toString(), "roleIdList" to Json.encodeToString(listOf(role.toString())))

        assertEquals(200, response.status, response.contentAsString)
        assertEquals(403, manager.client.post("/api/v1/admin/user/list").status)
    }

    @Test
    fun `a permission taken out of a role stops working on open sessions at once, and so does a deleted role`() {
        val firstRole = newRole(SystemPermission.MANAGE_USERS)
        val secondRole = newRole(SystemPermission.MANAGE_USERS)
        val first = newUser(firstRole)
        val second = newUser(secondRole)
        assertEquals(200, first.client.post("/api/v1/admin/user/list").status)
        assertEquals(200, second.client.post("/api/v1/admin/user/list").status)

        assertEquals(200, admin.post("/api/v1/admin/role/update-permissions", "roleId" to firstRole.toString(), "newPermissionList" to "[]").status)
        assertEquals(200, admin.post("/api/v1/admin/role/delete", "roleId" to secondRole.toString()).status)

        assertEquals(403, first.client.post("/api/v1/admin/user/list").status)
        assertEquals(403, second.client.post("/api/v1/admin/user/list").status)
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM user_roles WHERE role_id = ?", Int::class.java, secondRole.toString()))
    }

    @Test
    fun `a role editor can't make or edit a role with more than they have, nor touch the system roles`() {
        val editorRole = newRole(SystemPermission.EDIT_ROLES)
        val editor = newUser(editorRole)
        val custom = newRole()

        val superRole = editor.client.post("/api/v1/admin/role/create", "name" to "sneaky", "permissions" to Json.encodeToString(listOf(SystemPermission.SUPER_ADMIN.name)))
        val grantMissing = editor.client.post("/api/v1/admin/role/update-permissions", "roleId" to custom.toString(), "newPermissionList" to Json.encodeToString(listOf(SystemPermission.MANAGE_SYSTEM.name)))
        val ownRole = editor.client.post("/api/v1/admin/role/update-permissions", "roleId" to editorRole.toString(), "newPermissionList" to Json.encodeToString(listOf(SystemPermission.EDIT_ROLES.name, SystemPermission.ACCESS_ALL_FILES.name)))
        val adminRole = editor.client.post("/api/v1/admin/role/update-permissions", "roleId" to Props.Roles.adminRoleIdString, "newPermissionList" to "[]")
        val deleteAdmin = editor.client.post("/api/v1/admin/role/delete", "roleId" to Props.Roles.adminRoleIdString)
        val deleteUser = editor.client.post("/api/v1/admin/role/delete", "roleId" to Props.Roles.userRoleIdString)

        listOf(superRole, grantMissing, ownRole, adminRole, deleteAdmin, deleteUser).forEach { assertEquals(400, it.status, it.contentAsString) }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM role WHERE name = 'sneaky'", Int::class.java))
        assertEquals("[]", jdbc.queryForObject("SELECT permissions FROM role WHERE role_id = ?", String::class.java, custom.toString()))
        assertEquals("[${SystemPermission.EDIT_ROLES.index}]", jdbc.queryForObject("SELECT permissions FROM role WHERE role_id = ?", String::class.java, editorRole.toString()))
        assertEquals(SystemPermission.entries.size, state.auth.roleMap[Props.Roles.adminRoleId]!!.permissions.size)
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM role WHERE role_id IN (?, ?)", Int::class.java, Props.Roles.adminRoleIdString, Props.Roles.userRoleIdString))
    }
}
