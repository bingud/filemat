package org.filemat.server.module.auth

import com.atlassian.onetime.core.TOTPGenerator
import com.atlassian.onetime.model.TOTPSecret
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.filemat.server.config.Props
import org.filemat.server.module.user.model.UserAction
import org.filemat.server.testutil.IntegrationTest
import org.filemat.server.testutil.TestClient
import org.filemat.server.testutil.json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * 2FA through real requests: turning it on, logging in with it, and what an admin can force.
 *
 * A code is accepted once per user and only codes after it, so each test makes its own user and asks for codes of
 * consecutive time steps ([code]), all within the one step of drift the server allows around the current step.
 */
class MfaIntegrationTest : IntegrationTest() {

    private val stepSeconds = TOTPGenerator().timeStepSeconds.toLong()
    private val currentStep = Instant.now().epochSecond / stepSeconds

    /** The code of the current time step plus [offset] */
    private fun code(secret: String, offset: Int = 0): String {
        val time = Instant.ofEpochSecond((currentStep + offset) * stepSeconds)
        return TOTPGenerator(clock = Clock.fixed(time, ZoneOffset.UTC)).generateCurrent(TOTPSecret.fromBase32EncodedString(secret)).value
    }

    private fun userRow(userId: Any) = jdbc.queryForMap("SELECT * FROM users WHERE user_id = ?", userId.toString())

    private fun isLoggedIn(client: TestClient) = client.post("/api/v1/file/all-permitted").status == 200

    private data class Setup(val secret: String, val codes: List<String>)

    private fun generateSecret(client: TestClient): Setup {
        val response = client.post("/api/v1/user/mfa/enable/generate-secret")
        assertEquals(200, response.status, response.contentAsString)
        val body = response.json().jsonObject
        return Setup(body["secret"]!!.jsonPrimitive.content, body["codes"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    /** Turns 2FA on with the code of the current step */
    private fun enable(user: TestUser): Setup {
        val setup = generateSecret(user.client)
        val response = user.client.post("/api/v1/user/mfa/enable/confirm", "totp" to code(setup.secret), "codes" to Json.encodeToString(setup.codes))
        assertEquals(200, response.status, response.contentAsString)
        return setup
    }

    @Test
    fun `2FA is turned on only with a correct code and every backup code, and the secret is stored`() {
        val user = newUser()
        val setup = generateSecret(user.client)

        val wrongCode = user.client.post("/api/v1/user/mfa/enable/confirm", "totp" to "000000", "codes" to Json.encodeToString(setup.codes))
        val missingBackupCode = user.client.post("/api/v1/user/mfa/enable/confirm", "totp" to code(setup.secret), "codes" to Json.encodeToString(setup.codes.drop(1)))
        assertEquals(400, wrongCode.status)
        assertEquals(400, missingBackupCode.status)
        assertEquals(0, userRow(user.userId)["mfa_totp_status"])

        val response = user.client.post("/api/v1/user/mfa/enable/confirm", "totp" to code(setup.secret, 1), "codes" to Json.encodeToString(setup.codes))

        assertEquals(200, response.status, response.contentAsString)
        val row = userRow(user.userId)
        assertEquals(1, row["mfa_totp_status"])
        assertEquals(setup.secret, row["mfa_totp_secret"])
        assertTrue(logRows(UserAction.ENABLE_TOTP_MFA).any { it["initiator_user_id"] == user.userId.toString() })
    }

    @Test
    fun `with 2FA a password alone gives no session, only a short temporary login cookie`() {
        val user = newUser()
        enable(user)
        val browser = client()

        val response = browser.login(user.username, user.password)

        assertEquals(200, response.status)
        assertEquals("mfa-totp", response.contentAsString)
        assertNull(browser.cookies[Props.Cookies.authToken])
        assertNotNull(browser.cookies[Props.Cookies.tempLoginToken])
        assertTrue(response.getCookie(Props.Cookies.tempLoginToken)!!.isHttpOnly)
        assertFalse(isLoggedIn(browser))
    }

    @Test
    fun `the second step logs in once with a new code, and neither the temporary cookie nor the code works again`() {
        val user = newUser()
        val setup = enable(user)
        val browser = client()
        browser.login(user.username, user.password)
        val tempToken = browser.cookies.getValue(Props.Cookies.tempLoginToken)

        val wrong = browser.post("/api/v1/auth/login/verify-totp-mfa", "totp" to "123456")
        assertEquals(400, wrong.status)
        assertFalse(isLoggedIn(browser))

        // The code that turned 2FA on was already used, so it can't log in
        val reused = browser.post("/api/v1/auth/login/verify-totp-mfa", "totp" to code(setup.secret))
        assertEquals(400, reused.status)

        val response = browser.post("/api/v1/auth/login/verify-totp-mfa", "totp" to code(setup.secret, 1))
        assertEquals(200, response.status, response.contentAsString)
        assertTrue(isLoggedIn(browser))

        // A copy of the temporary cookie, used again
        val replay = client().also { it.cookies[Props.Cookies.tempLoginToken] = tempToken }
        assertEquals(401, replay.post("/api/v1/auth/login/verify-totp-mfa", "totp" to code(setup.secret, 1)).status)
        assertNull(replay.cookies[Props.Cookies.authToken])

        // The same code on a new login
        val second = client().also { it.login(user.username, user.password) }
        assertEquals(400, second.post("/api/v1/auth/login/verify-totp-mfa", "totp" to code(setup.secret, 1)).status)
        assertFalse(isLoggedIn(second))
    }

    @Test
    fun `a temporary login cookie of the wrong length or unknown is refused before any code is checked`() {
        val stranger = client().also { it.cookies[Props.Cookies.tempLoginToken] = "short" }
        assertEquals(401, stranger.post("/api/v1/auth/login/verify-totp-mfa", "totp" to "123456").status)

        val unknown = client().also { it.cookies[Props.Cookies.tempLoginToken] = "z".repeat(128) }
        assertEquals(401, unknown.post("/api/v1/auth/login/verify-totp-mfa", "totp" to "123456").status)
    }

    @Test
    fun `2FA is turned off only with a valid code`() {
        val user = newUser()
        val setup = enable(user)

        assertEquals(400, user.client.post("/api/v1/user/mfa/disable/confirm", "totp" to "000000").status)
        assertEquals(1, userRow(user.userId)["mfa_totp_status"])

        assertEquals(200, user.client.post("/api/v1/user/mfa/disable/confirm", "totp" to code(setup.secret, 1)).status)
        val row = userRow(user.userId)
        assertEquals(0, row["mfa_totp_status"])
        assertNull(row["mfa_totp_secret"])
        // A password logs in again
        assertEquals("ok", client().login(user.username, user.password).contentAsString)
    }

    @Test
    fun `with 2FA a password change needs a valid code`() {
        val user = newUser()
        val setup = enable(user)

        val withoutCode = user.client.post("/api/v1/user/change-password", "current-password" to user.password, "new-password" to "new-password-123", "logout-all-sessions" to "false")
        val wrongCode = user.client.post("/api/v1/user/change-password", "current-password" to user.password, "new-password" to "new-password-123", "mfa-totp" to "000000", "logout-all-sessions" to "false")
        assertEquals(400, withoutCode.status)
        assertEquals(400, wrongCode.status)
        assertEquals(200, client().login(user.username, user.password).status)

        val response = user.client.post("/api/v1/user/change-password", "current-password" to user.password, "new-password" to "new-password-123", "mfa-totp" to code(setup.secret, 1), "logout-all-sessions" to "false")
        assertEquals(200, response.status, response.contentAsString)
    }

    @Test
    fun `when an admin requires 2FA, the next login hands out the setup instead of a session, and finishing it logs in`() {
        val user = newUser(login = false)
        assertEquals(200, admin.post("/api/v1/admin/user/set-totp-mfa-required", "userId" to user.userId.toString(), "required" to "true").status)

        val browser = client()
        val response = browser.login(user.username, user.password)

        assertEquals(403, response.status)
        assertTrue(response.contentAsString.contains("mfa-enforced"))
        assertNull(browser.cookies[Props.Cookies.authToken])
        // The body carries the new secret and backup codes for the authenticator app
        val details = Json.parseToJsonElement(response.json().jsonObject["message"]!!.jsonPrimitive.content).jsonObject
        val secret = details["secret"]!!.jsonPrimitive.content
        val codes = details["codes"]!!.jsonArray.map { it.jsonPrimitive.content }

        val wrong = browser.login(user.username, user.password, "totp" to "000000", "mfa-codes" to Json.encodeToString(codes))
        assertEquals(400, wrong.status)
        assertNull(browser.cookies[Props.Cookies.authToken])

        val finished = browser.login(user.username, user.password, "totp" to code(secret), "mfa-codes" to Json.encodeToString(codes))
        assertEquals(200, finished.status, finished.contentAsString)
        assertTrue(isLoggedIn(browser))
        val row = userRow(user.userId)
        assertEquals(1, row["mfa_totp_status"])
        assertEquals(1, row["mfa_totp_required"])
    }

    @Test
    fun `required 2FA can't be skipped with the backup codes of another user's setup`() {
        val victim = newUser(login = false)
        val attacker = newUser()
        assertEquals(200, admin.post("/api/v1/admin/user/set-totp-mfa-required", "userId" to victim.userId.toString(), "required" to "true").status)
        val attackerSetup = generateSecret(attacker.client)

        val browser = client()
        val response = browser.login(victim.username, victim.password, "totp" to code(attackerSetup.secret), "mfa-codes" to Json.encodeToString(attackerSetup.codes))

        // The setup is kept per user: the victim has none, so nothing is confirmed
        assertEquals(400, response.status, response.contentAsString)
        assertNull(browser.cookies[Props.Cookies.authToken])
        assertEquals(0, userRow(victim.userId)["mfa_totp_status"])
        assertEquals(null, userRow(victim.userId)["mfa_totp_secret"])
    }

    @Test
    fun `an admin's 2FA reset turns it off, ends every session, and with enforce asks for a new setup at the next login`() {
        val user = newUser()
        enable(user)
        assertTrue(isLoggedIn(user.client))

        val response = admin.post("/api/v1/admin/user/reset-totp-mfa", "userId" to user.userId.toString(), "enforce" to "true")

        assertEquals(200, response.status, response.contentAsString)
        assertFalse(isLoggedIn(user.client))
        val row = userRow(user.userId)
        assertEquals(0, row["mfa_totp_status"])
        assertNull(row["mfa_totp_secret"])
        assertEquals(403, client().login(user.username, user.password).status)
        assertTrue(logRows(UserAction.RESET_TOTP_MFA).any { it["target_id"] == user.userId.toString() })
    }
}
