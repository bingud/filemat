package org.filemat.server.module.user.controller

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.servlet.http.Cookie
import org.filemat.server.common.model.Result
import org.filemat.server.common.util.RateLimiter
import org.filemat.server.config.Props
import org.filemat.server.module.user.service.UserService
import org.filemat.server.testutil.testPrincipal
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest

class UserControllerTest {

    private val userService = mockk<UserService>()
    private val controller = UserController(mfaService = mockk(), userService = userService, rateLimiter = RateLimiter())
    private val user = testPrincipal()

    private fun request() = MockHttpServletRequest().apply {
        setAttribute("auth", user)
        setCookies(Cookie(Props.Cookies.authToken, "token"))
    }

    @Test
    fun `wrong current passwords are rate limited like a login`() {
        // Someone with a stolen session guessing the password, to change it and log the owner out
        every {
            userService.changePassword(principal = any(), rawCurrentPassword = any(), rawNewPassword = any(), mfaTotp = any(), logoutSessions = any(), authToken = any(), userAction = any())
        } returns Result.reject("Password is incorrect.")

        val codes = (1..20).map { controller.changePasswordMapping(request(), "guess-$it", "new-password-123", null, "false").statusCode.value() }

        assertTrue(429 in codes, codes.toString())
        verify(atMost = 10) {
            userService.changePassword(principal = any(), rawCurrentPassword = any(), rawNewPassword = any(), mfaTotp = any(), logoutSessions = any(), authToken = any(), userAction = any())
        }
    }
}
