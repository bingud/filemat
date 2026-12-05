package org.filemat.server.config.filter

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import org.filemat.server.common.State
import org.filemat.server.common.controller.ResourceController
import org.filemat.server.common.util.measureMillis
import org.filemat.server.common.util.print
import org.filemat.server.common.util.respond
import org.springframework.core.annotation.Order
import org.springframework.core.io.Resource
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Request filter for random utilities
 */
@Order(1)
@Component
class UtilityFilter(
    private val resourceController: ResourceController,
    private val state: State,
) : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        // Check if application has finished starting
        if (!state.app.isInitialized) return


        if (false == request.requestURI.startsWith("/api")) {
            // Pages and their files are only read. A POST used to get index.html with 200.
            val isHead = request.method == "HEAD"
            if (request.method != "GET" && !isHead) {
                response.status = HttpServletResponse.SC_METHOD_NOT_ALLOWED
                response.setHeader("Allow", "GET, HEAD")
                return
            }

            request.setAttribute("path", request.servletPath)

            val result: ResponseEntity<Resource> = resourceController.serveStaticFiles(request)
            response.status = result.statusCode.value()
            result.headers.forEach { (name, values) ->
                values.forEach { value -> response.addHeader(name, value) }
            }
            // A file under `_app/immutable` has its content hash in its name, so it never changes: no revalidation on every load
            if (result.statusCode.is2xxSuccessful && request.servletPath.startsWith(immutablePrefix)) {
                response.setHeader("Cache-Control", "public, max-age=31536000, immutable")
            }
            if (!isHead) result.body?.inputStream?.use { it.copyTo(response.outputStream) }

            return
        }

        val newServletPath = request.servletPath.removePrefix("/api")
        val wrappedRequest = object : HttpServletRequestWrapper(request) {
            override fun getServletPath(): String = newServletPath
            override fun getRequestURI(): String = request.requestURI.removePrefix("/api")
        }

        filterChain.doFilter(wrappedRequest, response)
    }

    companion object {
        const val immutablePrefix = "/_app/immutable/"
    }
}
