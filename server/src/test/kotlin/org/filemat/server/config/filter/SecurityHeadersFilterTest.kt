package org.filemat.server.config.filter

import com.github.f4b6a3.ulid.UlidCreator
import jakarta.servlet.http.Cookie
import org.filemat.server.config.CorsOriginRegistry
import org.filemat.server.config.Props
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class SecurityHeadersFilterTest {

    private val filter = SecurityHeadersFilter()

    @AfterEach
    fun unbind() = CorsOriginRegistry.unbind("headers-token")

    private fun responseTo(uri: String, token: String? = null): MockHttpServletResponse {
        val request = MockHttpServletRequest("GET", uri)
        if (token != null) request.setCookies(Cookie(Props.Cookies.authToken, token))
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        return response
    }

    @Test
    fun `the app and the API can't be framed`() {
        for (uri in listOf("/", "/files/a", "/api/v1/admin/user/list", "/api/v1/file/image-thumbnail")) {
            val response = responseTo(uri)
            assertEquals("DENY", response.getHeader("X-Frame-Options"), uri)
            assertEquals("frame-ancestors 'none'", response.getHeader("Content-Security-Policy"), uri)
            assertEquals("nosniff", response.getHeader("X-Content-Type-Options"), uri)
            assertEquals("no-referrer", response.getHeader("Referrer-Policy"), uri)
        }
    }

    @Test
    fun `file content may be framed by its own origin, for the PDF preview`() {
        val response = responseTo("/api/v1/file/content")
        assertNull(response.getHeader("X-Frame-Options"))
        assertEquals("frame-ancestors 'self'", response.getHeader("Content-Security-Policy"))
        assertEquals("no-referrer", response.getHeader("Referrer-Policy"))
    }

    @Test
    fun `file content on a content base URL may be framed by the app its session is for`() {
        CorsOriginRegistry.bind("headers-token", UlidCreator.getUlid(), "https://files.example:8443")

        assertEquals("frame-ancestors 'self' https://files.example:8443", responseTo("/api/v1/file/content", "headers-token").getHeader("Content-Security-Policy"))
        assertEquals("frame-ancestors 'self'", responseTo("/api/v1/file/content", "unknown-token").getHeader("Content-Security-Policy"))
    }
}
