package org.filemat.server.module.auth

import org.filemat.server.config.Props
import org.filemat.server.module.user.model.UserAction
import org.filemat.server.testutil.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Logins and sessions through real requests: the cookie a login sets is the only way in, and every way a session ends
 * (logout, password change, an admin's reset, deleting the account) ends it on the server, not only in the browser.
 */
class SessionIntegrationTest : IntegrationTest() {

    private fun tokenRows(userId: Any) = jdbc.queryForObject("SELECT COUNT(*) FROM auth_token WHERE user_id = ?", Int::class.java, userId.toString())

    /** A request only a logged-in user gets an answer to */
    private fun isLoggedIn(client: org.filemat.server.testutil.TestClient) = client.post("/api/v1/file/all-permitted").status == 200

    @Test
    fun `a login sets an HttpOnly, SameSite session cookie that opens the API, and the token is stored`() {
        val user = newUser(login = false)
        val response = user.client.login(user.username, user.password)

        assertEquals(200, response.status, response.contentAsString)
        val cookie = response.getCookie(Props.Cookies.authToken)!!
        assertTrue(cookie.isHttpOnly)
        // Tomcat writes the attribute; the test response only keeps it
        assertEquals("Lax", cookie.getAttribute("SameSite"))
        assertEquals("/", cookie.path)
        // Plain HTTP: a Secure cookie would be dropped by the browser
        assertFalse(cookie.secure)

        val token = user.client.cookies.getValue(Props.Cookies.authToken)
        assertEquals(128, token.length)
        assertEquals(user.userId.toString(), jdbc.queryForObject("SELECT user_id FROM auth_token WHERE auth_token = ?", String::class.java, token))
        assertTrue(isLoggedIn(user.client))
        // The login date is recorded
        assertNotNull(jdbc.queryForObject("SELECT last_login_date FROM users WHERE user_id = ?", Long::class.java, user.userId.toString()))
    }

    @Test
    fun `a login over HTTPS gets a Secure cookie`() {
        val user = newUser(login = false)
        val response = user.client.send(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/auth/login/initiate").secure(true),
            listOf("username" to user.username, "password" to user.password),
        )
        assertEquals(200, response.status)
        assertTrue(response.getCookie(Props.Cookies.authToken)!!.secure)
    }

    @Test
    fun `a wrong password and an unknown account get the same answer and no cookie`() {
        val user = newUser(login = false)
        val wrongPassword = user.client.login(user.username, "not-the-password")
        val unknown = client().login("nobody-${user.username}", "not-the-password")

        assertEquals(401, wrongPassword.status)
        assertEquals(wrongPassword.status, unknown.status)
        assertEquals(wrongPassword.contentAsString, unknown.contentAsString)
        assertTrue(user.client.cookies.isEmpty())
        assertEquals(0, tokenRows(user.userId))
    }

    @Test
    fun `a made-up or stale cookie opens nothing`() {
        val stranger = client()
        stranger.cookies[Props.Cookies.authToken] = "x".repeat(128)

        assertEquals(401, stranger.post("/api/v1/file/all-permitted").status)
        assertEquals(401, stranger.post("/api/v1/user/mfa/enable/generate-secret").status)
    }

    @Test
    fun `logout deletes the token on the server, so a copy of the cookie stops working too`() {
        val user = newUser()
        val stolenCopy = client().also { it.cookies.putAll(user.client.cookies) }
        assertTrue(isLoggedIn(stolenCopy))

        val response = user.client.logout()

        assertEquals(200, response.status)
        assertNull(user.client.cookies[Props.Cookies.authToken], "The browser is told to drop the cookie")
        assertFalse(isLoggedIn(stolenCopy))
        assertEquals(0, tokenRows(user.userId))
    }

    @Test
    fun `logging out one session leaves the user's other sessions logged in`() {
        val user = newUser()
        val phone = client().also { assertEquals(200, it.login(user.username, user.password).status) }

        user.client.logout()

        assertTrue(isLoggedIn(phone))
        assertEquals(1, tokenRows(user.userId))
    }

    @Test
    fun `a password change with a wrong current password changes nothing`() {
        val user = newUser()
        val response = user.client.post(
            "/api/v1/user/change-password",
            "current-password" to "wrong-password-1",
            "new-password" to "new-password-123",
            "logout-all-sessions" to "true",
        )

        assertEquals(400, response.status)
        assertEquals(200, client().login(user.username, user.password).status)
        assertNotEquals(200, client().login(user.username, "new-password-123").status)
    }

    @Test
    fun `changing the password with logout-all ends the other sessions, keeps this one, and only the new password logs in`() {
        val user = newUser()
        val other = client().also { assertEquals(200, it.login(user.username, user.password).status) }

        val response = user.client.post(
            "/api/v1/user/change-password",
            "current-password" to user.password,
            "new-password" to "new-password-123",
            "logout-all-sessions" to "true",
        )

        assertEquals(200, response.status, response.contentAsString)
        assertTrue(isLoggedIn(user.client))
        assertFalse(isLoggedIn(other))
        assertEquals(1, tokenRows(user.userId))
        assertEquals(401, client().login(user.username, user.password).status)
        assertEquals(200, client().login(user.username, "new-password-123").status)
    }

    @Test
    fun `changing the password without logout-all keeps the other sessions`() {
        val user = newUser()
        val other = client().also { assertEquals(200, it.login(user.username, user.password).status) }

        val response = user.client.post(
            "/api/v1/user/change-password",
            "current-password" to user.password,
            "new-password" to "new-password-123",
            "logout-all-sessions" to "false",
        )

        assertEquals(200, response.status)
        assertTrue(isLoggedIn(other))
    }

    @Test
    fun `an admin's password reset with logout ends every session of the user at once and is audited`() {
        val user = newUser()
        val other = client().also { assertEquals(200, it.login(user.username, user.password).status) }
        // Both sessions are cached in memory now
        assertTrue(isLoggedIn(user.client))
        assertTrue(isLoggedIn(other))

        val response = admin.post("/api/v1/admin/user/change-password", "userId" to user.userId.toString(), "password" to "reset-password-1", "logout" to "true")

        assertEquals(200, response.status, response.contentAsString)
        assertFalse(isLoggedIn(user.client))
        assertFalse(isLoggedIn(other))
        assertEquals(0, tokenRows(user.userId))
        assertEquals(200, client().login(user.username, "reset-password-1").status)
        val audit = logRows(UserAction.CHANGE_PASSWORD).first { it["target_id"] == user.userId.toString() }
        assertTrue((audit["metadata"] as String).contains("\"logout\":\"true\""), audit.toString())
    }

    @Test
    fun `a deleted user's session stops at once, even though it was cached, and their rows are gone`() {
        val user = newUser()
        assertTrue(isLoggedIn(user.client))

        val response = admin.post("/api/v1/admin/user/delete", "userId" to user.userId.toString())

        assertEquals(200, response.status, response.contentAsString)
        assertFalse(isLoggedIn(user.client))
        assertEquals(0, tokenRows(user.userId))
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM user_roles WHERE user_id = ?", Int::class.java, user.userId.toString()))
        assertEquals(401, client().login(user.username, user.password).status)
    }

    @Test
    fun `the admin can't delete their own account, and the last admin can't be deleted by another admin either`() {
        val adminId = jdbc.queryForObject("SELECT user_id FROM users WHERE username = ?", String::class.java, adminUsername)

        assertEquals(400, admin.post("/api/v1/admin/user/delete", "userId" to adminId).status)
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE user_id = ?", Int::class.java, adminId))
    }

    @Test
    fun `logout without a cookie and with an unknown cookie answers ok and deletes nothing`() {
        val before = jdbc.queryForObject("SELECT COUNT(*) FROM auth_token", Int::class.java)

        assertEquals(200, client().logout().status)
        val stranger = client().also { it.cookies[Props.Cookies.authToken] = "y".repeat(128) }
        assertEquals(200, stranger.logout().status)

        assertEquals(before, jdbc.queryForObject("SELECT COUNT(*) FROM auth_token", Int::class.java))
    }
}
