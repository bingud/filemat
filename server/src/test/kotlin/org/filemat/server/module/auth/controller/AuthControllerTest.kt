package org.filemat.server.module.auth.controller

import com.github.f4b6a3.ulid.Ulid
import io.mockk.every
import io.mockk.mockk
import jakarta.servlet.http.Cookie
import org.filemat.server.common.model.Result
import org.filemat.server.common.util.unixNow
import org.filemat.server.config.CorsOriginRegistry
import org.filemat.server.config.Props
import org.filemat.server.module.auth.model.AuthToken
import org.filemat.server.module.auth.service.AuthService
import org.filemat.server.module.auth.service.AuthTokenService
import org.filemat.server.module.auth.service.ContentSessionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class AuthControllerTest {

    private val authTokenService = mockk<AuthTokenService>()
    private val contentSessionService = ContentSessionService()
    private val controller = AuthController(
        authTokenService,
        mockk<AuthService>(relaxed = true),
        contentSessionService,
    )

    private val token = AuthToken(
        authToken = "session-token-value",
        userId = Ulid.from("01ARZ3NDEKTSV4RRFFQ69G5FAV"),
        createdDate = unixNow(),
        userAgent = "test",
        maxAge = 86_400,
    )

    @Test
    fun `ticket is bound to the SPA origin`() {
        every { authTokenService.getToken(token.authToken) } returns Result.ok(token)

        val mintRequest = spaRequest("https://example.com")
        mintRequest.setCookies(Cookie(Props.Cookies.authToken, token.authToken))
        val ticket = controller.createContentSessionTicketMapping(mintRequest).body!!
        val secondTicket = controller.createContentSessionTicketMapping(mintRequest).body!!

        val mismatch = MockHttpServletRequest()
        mismatch.addHeader("Origin", "https://evil.example")
        mismatch.isSecure = true
        val mismatchResponse = MockHttpServletResponse()
        val mismatchResult = controller.contentSessionMapping(mismatch, mismatchResponse, ticket)
        assertEquals(401, mismatchResult.statusCode.value())

        val match = MockHttpServletRequest()
        match.addHeader("Origin", "https://example.com")
        match.isSecure = true
        val matchResponse = MockHttpServletResponse()
        val matchResult = controller.contentSessionMapping(match, matchResponse, secondTicket)
        assertEquals(200, matchResult.statusCode.value())
        val cookies = matchResponse.getHeaders("Set-Cookie")
        assertEquals(2, cookies.size)
        assertTrue(cookies.any { it.startsWith("${Props.Cookies.contentToken}=${token.authToken};") && !it.contains("Partitioned") })
        assertTrue(cookies.any { it.startsWith("${Props.Cookies.contentTokenPartitioned}=${token.authToken};") && it.contains("Partitioned") })
        assertTrue(cookies.none { it.startsWith("${Props.Cookies.authToken}=") }, "The login cookie is never replaced")
        for (cookie in cookies) {
            assertTrue(cookie.contains("SameSite=None"))
            assertTrue(cookie.contains("Secure"))
            assertTrue(cookie.contains("Max-Age="))
        }
    }

    @Test
    fun `content session cookie is not set on HTTP`() {
        every { authTokenService.getToken(token.authToken) } returns Result.ok(token)

        val mintRequest = spaRequest("https://example.com")
        mintRequest.setCookies(Cookie(Props.Cookies.authToken, token.authToken))
        val ticket = controller.createContentSessionTicketMapping(mintRequest).body!!

        val request = MockHttpServletRequest()
        request.addHeader("Origin", "https://example.com")
        request.isSecure = false
        val response = MockHttpServletResponse()
        val result = controller.contentSessionMapping(request, response, ticket)

        assertEquals(400, result.statusCode.value())
        assertNull(response.getHeader("Set-Cookie"))

        val httpsRequest = MockHttpServletRequest()
        httpsRequest.addHeader("Origin", "https://example.com")
        httpsRequest.isSecure = true
        val httpsResponse = MockHttpServletResponse()
        val httpsResult = controller.contentSessionMapping(httpsRequest, httpsResponse, ticket)

        assertEquals(200, httpsResult.statusCode.value())
        assertEquals(2, httpsResponse.getHeaders("Set-Cookie").size)
    }

    @Test
    fun `successful ticket mint records the SPA origin for CORS`() {
        every { authTokenService.getToken(token.authToken) } returns Result.ok(token)

        val origin = "https://ticket-mint-cors.example"
        val mintRequest = spaRequest(origin)
        mintRequest.setCookies(Cookie(Props.Cookies.authToken, token.authToken))

        val result = controller.createContentSessionTicketMapping(mintRequest)

        assertEquals(200, result.statusCode.value())
        assertTrue(CorsOriginRegistry.isAllowed(origin))
    }

    @Test
    fun `unauthenticated ticket mint does not record Origin`() {
        val origin = "https://unauth-ticket-cors.example"
        val mintRequest = spaRequest(origin)

        val result = controller.createContentSessionTicketMapping(mintRequest)

        assertEquals(401, result.statusCode.value())
        assertFalse(CorsOriginRegistry.isAllowed(origin))
    }

    @Test
    fun `untrusted origin is not enrolled in the CORS allowlist`() {
        every { authTokenService.getToken(token.authToken) } returns Result.ok(token)

        val origin = "https://cors-poison.example"
        val request = MockHttpServletRequest()
        request.addHeader("Origin", origin)
        request.addHeader("Referer", "$origin/from-referer")
        request.setCookies(Cookie(Props.Cookies.authToken, token.authToken))

        val result = controller.createContentSessionTicketMapping(request)

        assertEquals(400, result.statusCode.value())
        assertFalse(CorsOriginRegistry.isAllowed(origin))
    }

    @Test
    fun `existing content cookie refreshes without a ticket`() {
        every { authTokenService.getToken(token.authToken) } returns Result.ok(token)

        val request = MockHttpServletRequest()
        request.addHeader("Origin", "https://example.com")
        request.isSecure = true
        request.setCookies(Cookie(Props.Cookies.authToken, token.authToken))
        val response = MockHttpServletResponse()

        val result = controller.contentSessionMapping(request, response, null)

        assertEquals(200, result.statusCode.value())
        val cookies = response.getHeaders("Set-Cookie")
        assertEquals(2, cookies.size)
        assertTrue(cookies.all { it.contains("Max-Age=") })
    }

    @Test
    fun `partitioned content cookie alone refreshes without a ticket`() {
        every { authTokenService.getToken(token.authToken) } returns Result.ok(token)

        val request = MockHttpServletRequest()
        request.addHeader("Origin", "https://example.com")
        request.isSecure = true
        request.setCookies(Cookie(Props.Cookies.contentTokenPartitioned, token.authToken))
        val response = MockHttpServletResponse()

        val result = controller.contentSessionMapping(request, response, null)

        assertEquals(200, result.statusCode.value())
        assertEquals(2, response.getHeaders("Set-Cookie").size)
    }

    @Test
    fun `content open sets the cookies and redirects to the file`() {
        every { authTokenService.getToken(token.authToken) } returns Result.ok(token)
        val ticket = mintTicket("https://example.com")

        val response = MockHttpServletResponse()
        val result = controller.contentOpenMapping(contentOpenRequest("https://example.com"), response, ticket, "file/content?path=%2Fa%20b.txt")

        assertEquals(303, result.statusCode.value())
        assertEquals("../file/content?path=%2Fa%20b.txt", result.headers.location.toString())
        val cookies = response.getHeaders("Set-Cookie")
        assertEquals(2, cookies.size)
        assertTrue(cookies.any { it.startsWith("${Props.Cookies.contentToken}=${token.authToken};") })
    }

    @Test
    fun `content open refuses a ticket from another origin`() {
        every { authTokenService.getToken(token.authToken) } returns Result.ok(token)
        val ticket = mintTicket("https://example.com")

        val response = MockHttpServletResponse()
        val result = controller.contentOpenMapping(contentOpenRequest("https://evil.example"), response, ticket, "file/content?path=x")

        assertEquals(401, result.statusCode.value())
        assertTrue(response.getHeaders("Set-Cookie").isEmpty())
    }

    @Test
    fun `content open refuses routes outside the file API`() {
        every { authTokenService.getToken(token.authToken) } returns Result.ok(token)
        val ticket = mintTicket("https://example.com")
        val bad = listOf(
            "", "file", "file/", "/file/content", "file//content", "file/../admin/x", "file/content/..",
            "admin/system", "//evil.example/file/content", "https://evil.example", "file/content#x",
            "file/content?path=a b", "file/content?x=\\evil", "file/content\r\nX: y",
        )

        for (next in bad) {
            val result = controller.contentOpenMapping(contentOpenRequest("https://example.com"), MockHttpServletResponse(), ticket, next)
            assertEquals(400, result.statusCode.value(), next)
        }

        // A refused route doesn't use up the ticket
        val ok = controller.contentOpenMapping(contentOpenRequest("https://example.com"), MockHttpServletResponse(), ticket, "file/image-thumbnail?size=64&path=x")
        assertEquals(303, ok.statusCode.value())
    }

    @Test
    fun `content open needs HTTPS`() {
        every { authTokenService.getToken(token.authToken) } returns Result.ok(token)
        val ticket = mintTicket("https://example.com")
        val request = contentOpenRequest("https://example.com").apply { isSecure = false }

        val result = controller.contentOpenMapping(request, MockHttpServletResponse(), ticket, "file/content?path=x")

        assertEquals(400, result.statusCode.value())
    }

    private fun mintTicket(origin: String): String {
        val mintRequest = spaRequest(origin)
        mintRequest.setCookies(Cookie(Props.Cookies.authToken, token.authToken))
        return controller.createContentSessionTicketMapping(mintRequest).body!!
    }

    private fun contentOpenRequest(origin: String) = MockHttpServletRequest().apply {
        addHeader("Origin", origin)
        isSecure = true
    }

    @Test
    fun `logout clears the auth cookie`() {
        every { authTokenService.createCookie(any(), any()) } answers { callOriginal() }
        val request = MockHttpServletRequest().apply { setCookies(Cookie(Props.Cookies.authToken, token.authToken)) }
        val response = MockHttpServletResponse()

        val result = controller.logoutMapping(request, response)

        assertEquals(200, result.statusCode.value())
        val cookie = response.getCookie(Props.Cookies.authToken)!!
        assertEquals("", cookie.value)
        assertEquals(0, cookie.maxAge)
        assertEquals("/", cookie.path)
    }

    private fun spaRequest(origin: String): MockHttpServletRequest {
        val request = MockHttpServletRequest()
        request.addHeader("Origin", origin)
        val https = origin.startsWith("https://")
        val host = origin.substringAfter("://")
        request.scheme = if (https) "https" else "http"
        request.serverName = host
        request.serverPort = if (https) 443 else 80
        request.isSecure = https
        request.addHeader("Host", host)
        return request
    }
}
