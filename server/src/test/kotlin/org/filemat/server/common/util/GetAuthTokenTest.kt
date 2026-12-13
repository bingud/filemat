package org.filemat.server.common.util

import jakarta.servlet.http.Cookie
import org.filemat.server.config.Props
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest

class GetAuthTokenTest {

    private fun request(vararg cookies: Cookie) = MockHttpServletRequest().apply {
        if (cookies.isNotEmpty()) setCookies(*cookies)
    }

    @Test
    fun `no cookies gives null`() {
        assertNull(request().getAuthToken())
        assertNull(request(Cookie("other", "x")).getAuthToken())
    }

    @Test
    fun `login cookie wins over content cookies`() {
        val result = request(
            Cookie(Props.Cookies.contentTokenPartitioned, "partitioned"),
            Cookie(Props.Cookies.contentToken, "content"),
            Cookie(Props.Cookies.authToken, "login"),
        ).getAuthToken()
        assertEquals("login", result)
    }

    @Test
    fun `unpartitioned content cookie wins over the partitioned one`() {
        val result = request(
            Cookie(Props.Cookies.contentTokenPartitioned, "partitioned"),
            Cookie(Props.Cookies.contentToken, "content"),
        ).getAuthToken()
        assertEquals("content", result)
    }

    @Test
    fun `partitioned cookie alone is read`() {
        assertEquals("partitioned", request(Cookie(Props.Cookies.contentTokenPartitioned, "partitioned")).getAuthToken())
    }

    @Test
    fun `blank cookie is skipped`() {
        val result = request(
            Cookie(Props.Cookies.authToken, ""),
            Cookie(Props.Cookies.contentToken, "content"),
        ).getAuthToken()
        assertEquals("content", result)
    }
}
