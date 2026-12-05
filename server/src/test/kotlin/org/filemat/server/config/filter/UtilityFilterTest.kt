package org.filemat.server.config.filter

import io.mockk.every
import io.mockk.mockk
import org.filemat.server.common.State
import org.filemat.server.common.controller.ResourceController
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.core.io.ByteArrayResource
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.io.ByteArrayInputStream
import java.io.InputStream

class UtilityFilterTest {

    @Test
    fun `closes the static file stream after copying it`() {
        var closed = false
        val resource = object : ByteArrayResource("<html></html>".toByteArray()) {
            override fun getInputStream(): InputStream = object : ByteArrayInputStream(byteArray) {
                override fun close() {
                    closed = true
                    super.close()
                }
            }
        }
        val resourceController = mockk<ResourceController>()
        every { resourceController.serveStaticFiles(any()) } returns ResponseEntity.ok(resource)
        val state = State(env = emptyMap()).apply { app.isInitialized = true }
        val filter = UtilityFilter(resourceController, state)

        val request = MockHttpServletRequest("GET", "/files").apply { servletPath = "/files" }
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())

        assertEquals("<html></html>", response.contentAsString)
        assertTrue(closed)
    }

    private fun filter(): UtilityFilter {
        val resourceController = mockk<ResourceController>()
        every { resourceController.serveStaticFiles(any()) } returns ResponseEntity.ok(ByteArrayResource("x".toByteArray()))
        return UtilityFilter(resourceController, State(env = emptyMap()).apply { app.isInitialized = true })
    }

    private fun send(method: String, path: String) = MockHttpServletResponse().also {
        filter().doFilter(MockHttpServletRequest(method, path).apply { servletPath = path }, it, MockFilterChain())
    }

    @Test
    fun `a page answers only GET and HEAD`() {
        assertEquals(200, send("GET", "/files").status)
        send("HEAD", "/files").let {
            assertEquals(200, it.status)
            assertEquals("", it.contentAsString)
        }
        listOf("POST", "PUT", "DELETE", "PATCH").forEach { method ->
            send(method, "/files").let {
                assertEquals(405, it.status, method)
                assertEquals("GET, HEAD", it.getHeader("Allow"))
            }
        }
    }

    @Test
    fun `hashed app files are cached as immutable, pages are not`() {
        assertEquals("public, max-age=31536000, immutable", send("GET", "/_app/immutable/chunks/abc123.js").getHeader("Cache-Control"))
        assertEquals(null, send("GET", "/files").getHeader("Cache-Control"))
    }
}
