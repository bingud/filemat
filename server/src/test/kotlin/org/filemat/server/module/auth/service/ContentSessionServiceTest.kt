package org.filemat.server.module.auth.service

import com.github.f4b6a3.ulid.Ulid
import org.filemat.server.common.util.unixNow
import org.filemat.server.config.Props
import org.filemat.server.module.auth.model.AuthToken
import org.filemat.server.testutil.assertRejected
import org.filemat.server.testutil.assertSuccess
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ContentSessionServiceTest {

    private val service = ContentSessionService()

    private fun token(): AuthToken = AuthToken(
        authToken = "session-token-value",
        userId = Ulid.from("01ARZ3NDEKTSV4RRFFQ69G5FAV"),
        createdDate = unixNow(),
        userAgent = "test",
        maxAge = 86_400,
    )

    @Test
    fun `ticket is single use`() {
        val minted = service.createTicket(token(), "https://example.com")
        assertSuccess(minted)

        val first = service.consumeTicket(minted.value)
        val second = service.consumeTicket(minted.value)

        assertSuccess(first)
        assertEquals("session-token-value", first.value.authToken)
        assertEquals("https://example.com", first.value.origin)
        assertRejected(second)
    }

    @Test
    fun `unknown ticket is rejected`() {
        val result = service.consumeTicket("missing")
        assertRejected(result)
    }

    @Test
    fun `secure request gets an unpartitioned and a partitioned cookie`() {
        val (plain, partitioned) = service.buildSetCookieHeaders("abc", 3600, true)

        assertTrue(plain.startsWith("${Props.Cookies.contentToken}=abc;"))
        assertFalse(plain.contains("Partitioned"))
        assertTrue(partitioned.startsWith("${Props.Cookies.contentTokenPartitioned}=abc;"))
        assertTrue(partitioned.contains("; Partitioned"))
        for (cookie in listOf(plain, partitioned)) {
            assertTrue(cookie.contains("; Secure"))
            assertTrue(cookie.contains("SameSite=None"))
            assertTrue(cookie.contains("HttpOnly"))
            assertTrue(cookie.contains("Path=/"))
            assertTrue(cookie.contains("Max-Age=3600"))
            assertFalse(cookie.contains("Domain="), "__Host- cookies have no Domain")
        }
    }

    @Test
    fun `no cookies without HTTPS`() {
        assertTrue(service.buildSetCookieHeaders("abc", 3600, false).isEmpty())
    }

    @Test
    fun `cookie max age is capped by the session`() {
        val shortSession = token().copy(maxAge = 30, createdDate = unixNow())
        assertEquals(30, service.cookieMaxAgeSeconds(shortSession))
    }
}
