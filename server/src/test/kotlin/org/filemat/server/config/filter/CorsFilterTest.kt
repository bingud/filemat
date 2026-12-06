package org.filemat.server.config.filter

import com.github.f4b6a3.ulid.UlidCreator
import io.mockk.mockk
import io.mockk.verify
import jakarta.servlet.FilterChain
import jakarta.servlet.http.Cookie
import org.filemat.server.config.CorsOriginRegistry
import org.filemat.server.config.Props
import org.filemat.server.config.TrustedProxies
import org.filemat.server.config.auth.corsOpenPaths
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

class CorsFilterTest {

    private val filter = CorsFilter()

    /** The filter reads [corsOpenPaths]; these tests do not start Spring to collect `@Cors`. */
    @BeforeEach
    fun registerOpenPaths() {
        corsOpenPaths.clear()
        corsOpenPaths.add("/v1/file/content")
        corsOpenPaths.add("/v1/file/image-thumbnail")
        corsOpenPaths.add("/v1/file/video-preview")
        corsOpenPaths.add("/v1/file/zip-multiple-content")
    }

    @AfterEach
    fun clearOpenPaths() {
        corsOpenPaths.clear()
    }

    @Test
    fun `unknown origin is forbidden`() {
        val request = MockHttpServletRequest("POST", "/api/v1/file/delete-list")
        request.addHeader("Origin", "https://evil.example")
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(403, response.status)
        assertNull(response.getHeader("Access-Control-Allow-Origin"))
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `allowlisted origin receives CORS headers on the content host`() {
        val origin = "https://cors-filter-allow.example"
        CorsOriginRegistry.bind("cors-filter-token", UlidCreator.getUlid(), origin)

        val request = MockHttpServletRequest("POST", "/api/v1/auth/content-session")
        request.addHeader("Origin", origin)
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(origin, response.getHeader("Access-Control-Allow-Origin"))
        assertEquals("true", response.getHeader("Access-Control-Allow-Credentials"))
        verify { chain.doFilter(any(), any()) }
    }

    @Test
    fun `content session without a cookie is unauthorized`() {
        val origin = "https://first-visit-spa.example"
        val request = MockHttpServletRequest("POST", "/api/v1/auth/content-session")
        request.addHeader("Origin", origin)
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(401, response.status)
        assertEquals(origin, response.getHeader("Access-Control-Allow-Origin"))
        assertEquals("true", response.getHeader("Access-Control-Allow-Credentials"))
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `anonymous content read is allowed from any origin`() {
        val request = MockHttpServletRequest("GET", "/api/v1/file/image-thumbnail")
        request.addHeader("Origin", "https://anonymous-share.example")
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals("*", response.getHeader("Access-Control-Allow-Origin"))
        assertNull(response.getHeader("Access-Control-Allow-Credentials"))
        verify { chain.doFilter(any(), any()) }
    }

    @Test
    fun `anonymous content read stays open when another session is bound`() {
        CorsOriginRegistry.bind("someone-elses-token", UlidCreator.getUlid(), "https://bound-spa.example")

        val request = MockHttpServletRequest("GET", "/api/v1/file/content")
        request.addHeader("Origin", "https://bound-spa.example")
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals("*", response.getHeader("Access-Control-Allow-Origin"))
        assertNull(response.getHeader("Access-Control-Allow-Credentials"))
        verify { chain.doFilter(any(), any()) }
    }

    @Test
    fun `open path preflight uses the bound origin when a session exists`() {
        val origin = "https://preflight-spa.example"
        CorsOriginRegistry.bind("preflight-token", UlidCreator.getUlid(), origin)

        val request = MockHttpServletRequest("OPTIONS", "/api/v1/file/content")
        request.addHeader("Origin", origin)
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(204, response.status)
        assertEquals(origin, response.getHeader("Access-Control-Allow-Origin"))
        assertEquals("true", response.getHeader("Access-Control-Allow-Credentials"))
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `open path preflight without a session allows any origin`() {
        val request = MockHttpServletRequest("OPTIONS", "/api/v1/file/zip-multiple-content")
        request.addHeader("Origin", "https://fresh-after-restart.example")
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(204, response.status)
        assertEquals("*", response.getHeader("Access-Control-Allow-Origin"))
        assertNull(response.getHeader("Access-Control-Allow-Credentials"))
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `content cookie missing from the allowlist is unauthorized`() {
        val request = MockHttpServletRequest("GET", "/api/v1/auth/content-session")
        request.addHeader("Origin", "https://restarted-spa.example")
        request.serverName = "203.0.113.10"
        request.setCookies(Cookie(Props.Cookies.authToken, "forgotten-token"))
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(401, response.status)
        assertNull(response.getHeader("Access-Control-Allow-Origin"))
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `content cookie from another session is forbidden`() {
        val victimOrigin = "https://victim-spa.example"
        val attackerOrigin = "https://attacker-spa.example"
        CorsOriginRegistry.bind("victim-token", UlidCreator.getUlid(), victimOrigin)
        CorsOriginRegistry.bind("attacker-token", UlidCreator.getUlid(), attackerOrigin)

        val request = MockHttpServletRequest("GET", "/api/v1/file/content")
        request.addHeader("Origin", attackerOrigin)
        request.serverName = "203.0.113.10"
        request.setCookies(Cookie(Props.Cookies.authToken, "victim-token"))
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(403, response.status)
        assertNull(response.getHeader("Access-Control-Allow-Origin"))
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `content cookie is allowed only for its own origin`() {
        val origin = "https://own-spa.example"
        CorsOriginRegistry.bind("own-token", UlidCreator.getUlid(), origin)

        val request = MockHttpServletRequest("GET", "/api/v1/file/content")
        request.addHeader("Origin", origin)
        request.serverName = "203.0.113.10"
        request.setCookies(Cookie(Props.Cookies.authToken, "own-token"))
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(origin, response.getHeader("Access-Control-Allow-Origin"))
        assertEquals("true", response.getHeader("Access-Control-Allow-Credentials"))
        verify { chain.doFilter(any(), any()) }
    }

    @Test
    fun `OPTIONS from an unknown origin is forbidden`() {
        val request = MockHttpServletRequest("OPTIONS", "/api/v1/state/select")
        request.addHeader("Origin", "https://unknown-cors.example")
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(403, response.status)
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `context path still matches an open CORS route`() {
        val filter = CorsFilter("/filemat")
        val request = MockHttpServletRequest("GET", "/filemat/api/v1/file/content")
        request.addHeader("Origin", "https://anonymous-share.example")
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals("*", response.getHeader("Access-Control-Allow-Origin"))
        verify { chain.doFilter(any(), any()) }
    }

    @Test
    fun `context path OPTIONS still returns no content`() {
        val filter = CorsFilter("/filemat")
        val request = MockHttpServletRequest("OPTIONS", "/filemat/api/v1/file/content")
        request.addHeader("Origin", "https://anonymous-share.example")
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(204, response.status)
        assertEquals("*", response.getHeader("Access-Control-Allow-Origin"))
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `context path still recognizes the content session route`() {
        val filter = CorsFilter("/filemat")
        val origin = "https://first-visit-spa.example"
        val request = MockHttpServletRequest("POST", "/filemat/api/v1/auth/content-session")
        request.addHeader("Origin", origin)
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(401, response.status)
        assertEquals(origin, response.getHeader("Access-Control-Allow-Origin"))
        assertEquals("true", response.getHeader("Access-Control-Allow-Credentials"))
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `same-origin request is not blocked`() {
        val origin = "https://spa-cors-remember.example"
        val appRequest = MockHttpServletRequest("POST", "/api/v1/state/select")
        appRequest.addHeader("Origin", origin)
        appRequest.scheme = "https"
        appRequest.serverName = "spa-cors-remember.example"
        appRequest.serverPort = 443
        appRequest.addHeader("Host", "spa-cors-remember.example")
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(appRequest, response, chain)

        assertNull(response.getHeader("Access-Control-Allow-Origin"))
        verify { chain.doFilter(any(), any()) }
    }

    /** A page at https://localhost:5173 whose proxy forwards to Filemat over HTTP, from [proxyAddress] */
    private fun throughHttpsProxy(proxyAddress: String = "::1"): MockHttpServletRequest {
        val request = MockHttpServletRequest("POST", "/api/v1/auth/login/initiate")
        request.remoteAddr = proxyAddress
        request.addHeader("Host", "localhost:5173")
        request.addHeader("Origin", "https://localhost:5173")
        request.addHeader("X-Forwarded-Proto", "https")
        return request
    }

    @Test
    fun `a page behind an untrusted HTTPS proxy is refused with an explanation`() {
        val request = throughHttpsProxy()
        request.setCookies(Cookie(Props.Cookies.authToken, "untrusted-proxy-token"))
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(401, response.status)
        assertTrue(response.contentAsString.contains("\"error\":\"untrusted-proxy\""), response.contentAsString)
        // The response doesn't name the proxy's address: only the server log does
        assertFalse(response.contentAsString.contains("::1"), response.contentAsString)
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `a page behind an untrusted HTTPS proxy is explained without a cookie too`() {
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(throughHttpsProxy(), response, chain)

        assertEquals(403, response.status)
        assertTrue(response.contentAsString.contains("\"error\":\"untrusted-proxy\""), response.contentAsString)
        verify(exactly = 0) { chain.doFilter(any(), any()) }
    }

    @Test
    fun `a page behind a trusted HTTPS proxy is same-origin`() {
        TrustedProxies.configure("127.0.0.1,::1")
        try {
            val request = throughHttpsProxy()
            request.setCookies(Cookie(Props.Cookies.authToken, "trusted-proxy-token"))
            val response = MockHttpServletResponse()
            val chain = mockk<FilterChain>(relaxed = true)

            filter.doFilter(request, response, chain)

            assertEquals(200, response.status)
            assertEquals("", response.contentAsString)
            verify { chain.doFilter(any(), any()) }
        } finally {
            TrustedProxies.configure(null)
        }
    }

    @Test
    fun `page files load behind an untrusted HTTPS proxy`() {
        listOf(CorsFilter() to "/_app/immutable/chunks/a.js", CorsFilter("/filemat") to "/filemat/_app/immutable/chunks/a.js").forEach { (filter, uri) ->
            // A logged-in browser loading a module script
            val request = throughHttpsProxy()
            request.method = "GET"
            request.requestURI = uri
            request.setCookies(Cookie(Props.Cookies.authToken, "untrusted-proxy-page-token"))
            val response = MockHttpServletResponse()
            val chain = mockk<FilterChain>(relaxed = true)

            filter.doFilter(request, response, chain)

            assertEquals(200, response.status, uri)
            assertNull(response.getHeader("Access-Control-Allow-Origin"), uri)
            verify { chain.doFilter(any(), any()) }
        }
    }

    @Test
    fun `a path that only starts like api is a page`() {
        val request = MockHttpServletRequest("GET", "/apiary")
        request.addHeader("Origin", "https://evil.example")
        request.serverName = "203.0.113.10"
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(200, response.status)
        verify { chain.doFilter(any(), any()) }
    }

    @Test
    fun `another site is refused without the proxy explanation`() {
        val request = throughHttpsProxy()
        request.removeHeader("Origin")
        request.addHeader("Origin", "https://evil.example")
        val response = MockHttpServletResponse()
        val chain = mockk<FilterChain>(relaxed = true)

        filter.doFilter(request, response, chain)

        assertEquals(403, response.status)
        assertEquals("", response.contentAsString)
    }
}
