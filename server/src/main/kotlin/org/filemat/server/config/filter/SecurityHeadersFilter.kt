package org.filemat.server.config.filter

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.filemat.server.common.util.getAuthToken
import org.filemat.server.config.CorsOriginRegistry
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Security headers on every response.
 *
 * Nothing may frame the app, so no other site can lay it under a fake page and trick a signed-in user into clicks.
 * File content is the exception: the PDF preview shows it in an `<iframe>`. It may be framed by its own origin, and on a
 * content base URL by the app origin its content session was made for.
 * `Referrer-Policy: no-referrer` keeps share tokens in query strings out of other sites' logs.
 */
@Order(-1)
@Component
class SecurityHeadersFilter : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.setHeader("Referrer-Policy", "no-referrer")

        if (isFramedContent(request)) {
            val appOrigin = CorsOriginRegistry.boundOrigin(request.getAuthToken())
            response.setHeader("Content-Security-Policy", listOfNotNull("frame-ancestors 'self'", appOrigin).joinToString(" "))
        } else {
            response.setHeader("X-Frame-Options", "DENY")
            response.setHeader("Content-Security-Policy", "frame-ancestors 'none'")
        }

        filterChain.doFilter(request, response)
    }

    private fun isFramedContent(request: HttpServletRequest) = request.requestURI == contentPath

    companion object {
        /** The file content endpoint, which the PDF preview frames */
        const val contentPath = "/api/v1/file/content"
    }
}
