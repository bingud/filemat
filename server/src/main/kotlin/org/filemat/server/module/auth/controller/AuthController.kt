package org.filemat.server.module.auth.controller

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.filemat.server.common.util.*
import org.filemat.server.common.util.controller.AController
import org.filemat.server.config.CorsOriginRegistry
import org.filemat.server.config.auth.Unauthenticated
import org.filemat.server.module.auth.service.AuthService
import org.filemat.server.module.auth.service.AuthTokenService
import org.filemat.server.module.auth.service.ContentSessionService
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController


@RestController
@RequestMapping("/v1/auth")
class AuthController(
    private val authTokenService: AuthTokenService,
    private val authService: AuthService,
    private val contentSessionService: ContentSessionService,
) : AController() {

    @Unauthenticated
    @PostMapping("/logout")
    fun logoutMapping(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ResponseEntity<String> {
        val token = request.getAuthToken()
        if (token == null) return ok("ok")

        authService.logoutUser(token).let {
            if (it.isNotSuccessful) return internal(it.errorOrNull ?: "Failed to logout.", "")
        }

        // The token is gone, so the browser can drop the cookie too
        response.addCookie(authTokenService.createCookie(token = "", maxAge = 0))
        return ok("ok")
    }

    @PostMapping("/content-session-ticket")
    fun createContentSessionTicketMapping(
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val origin = CorsOriginRegistry.spaOriginFrom(request)
            ?: return bad("Missing request origin.")

        val rawToken = request.getAuthToken() ?: return unauthenticated("unauthenticated")
        val authToken = authTokenService.getToken(rawToken).let {
            if (it.notFound) return unauthenticated("unauthenticated")
            if (it.isNotSuccessful) return internal(it.error)
            it.value
        }

        contentSessionService.createTicket(authToken, origin).let {
            if (it.rejected) return bad(it.error)
            if (it.isNotSuccessful) return internal(it.error)
            return ok(it.value)
        }
    }

    @Unauthenticated
    @PostMapping("/content-session")
    fun contentSessionMapping(
        request: HttpServletRequest,
        response: HttpServletResponse,
        @RequestParam("ticket", required = false) ticket: String?,
    ): ResponseEntity<String> {
        val origin = CorsOriginRegistry.spaOriginFrom(request)
        val secure = request.isHttps()
        if (!secure) {
            return bad("Content session cookies require HTTPS.")
        }

        val cookieToken = request.getAuthToken()
        if (!cookieToken.isNullOrBlank()) {
            val existing = authTokenService.getToken(cookieToken)
            if (existing.isSuccessful) {
                val maxAge = contentSessionService.cookieMaxAgeSeconds(existing.value)
                if (maxAge <= 0) return unauthenticated("unauthenticated")
                contentSessionService.buildSetCookieHeaders(existing.value.authToken, maxAge, secure)
                    .forEach { response.addHeader("Set-Cookie", it) }
                return ok()
            }
        }

        return redeemTicket(ticket, origin, response) ?: ok()
    }

    /**
     * Opens a content URL in the browser tab, from a form the app posts to this host.
     * The host is the page being opened here, so its cookie is first-party and is stored even when the browser
     * blocks third-party cookies. A form post sends `Origin`, which has to match the ticket's.
     *
     * [next] is the route below `/api/v1/`, such as `file/content?path=...`. The redirect is relative, so it works
     * under a content URL with a path prefix.
     */
    @Unauthenticated
    @PostMapping("/content-open")
    fun contentOpenMapping(
        request: HttpServletRequest,
        response: HttpServletResponse,
        @RequestParam("ticket", required = false) ticket: String?,
        @RequestParam("next", required = false) next: String?,
    ): ResponseEntity<String> {
        if (next == null || !contentOpenTarget.matches(next)) return bad("Invalid content route.")
        if (!request.isHttps()) return bad("Content session cookies require HTTPS.")

        redeemTicket(ticket, CorsOriginRegistry.spaOriginFrom(request), response)?.let { return it }
        return ResponseEntity.status(303).header("Location", "../$next").body("")
    }

    /** Sets the content cookies for the ticket's session. Null on success, otherwise the error response. */
    private fun redeemTicket(ticket: String?, origin: String?, response: HttpServletResponse): ResponseEntity<String>? {
        if (ticket.isNullOrBlank()) return unauthenticated("unauthenticated")
        val consumed = contentSessionService.consumeTicket(ticket)
        if (consumed.rejected) return unauthenticated(consumed.error)
        if (consumed.isNotSuccessful) return internal(consumed.error)

        val ticketData = consumed.value
        if (origin == null || ticketData.origin != origin) {
            return unauthenticated("Ticket origin mismatch.")
        }

        val authToken = authTokenService.getToken(ticketData.authToken).let {
            if (it.notFound) return unauthenticated("unauthenticated")
            if (it.isNotSuccessful) return internal(it.error)
            it.value
        }
        val maxAge = contentSessionService.cookieMaxAgeSeconds(authToken)
        if (maxAge <= 0) return unauthenticated("unauthenticated")
        contentSessionService.buildSetCookieHeaders(authToken.authToken, maxAge, secure = true)
            .forEach { response.addHeader("Set-Cookie", it) }
        return null
    }

}

/** A file route with an optional query: no `..`, no empty segment, nothing that leaves the path */
private val contentOpenTarget = Regex("""^file(/[A-Za-z0-9_-]+)+(\?[^\s#\\]*)?$""")