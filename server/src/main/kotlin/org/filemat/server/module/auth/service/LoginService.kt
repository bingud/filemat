package org.filemat.server.module.auth.service

import com.atlassian.onetime.model.TOTPSecret
import com.github.benmanes.caffeine.cache.Caffeine
import com.github.f4b6a3.ulid.Ulid
import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletResponse
import kotlinx.serialization.json.Json
import org.filemat.server.common.model.Result
import org.filemat.server.common.model.handle
import org.filemat.server.common.util.*
import org.filemat.server.common.util.controller.AController
import org.filemat.server.common.util.dto.RequestMeta
import org.filemat.server.config.Props
import org.filemat.server.module.auth.model.AuthToken
import org.filemat.server.module.auth.model.Principal
import org.filemat.server.module.log.model.LogLevel
import org.filemat.server.module.log.model.LogType
import org.filemat.server.module.log.service.LogService
import org.filemat.server.module.user.model.User
import org.filemat.server.module.user.model.UserAction
import org.filemat.server.module.user.service.UserService
import org.springframework.http.ResponseEntity
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import java.util.concurrent.TimeUnit

@Service
class LoginService(
    private val userService: UserService,
    private val passwordEncoder: PasswordEncoder,
    private val authTokenService: AuthTokenService,
    private val logService: LogService,
    private val authService: AuthService,
    private val mfaService: MfaService,
    private val rateLimiter: RateLimiter,
): AController() {

    private val tempTokenExpirationSeconds = 600

    /**
     * A hash an unknown username's password is checked against, so a login takes as long whether the account exists or not.
     * Made with the configured encoder on first use, so it costs what a real check costs. Nothing matches it.
     */
    private val dummyPasswordHash by lazy { passwordEncoder.encode(StringUtils.randomString(64)) }

    // Cache for temp login tokens
    val loginTokenCache = Caffeine.newBuilder()
        .expireAfterWrite(tempTokenExpirationSeconds.toLong(), TimeUnit.SECONDS)
        .maximumSize(100_000)
        .build<String, Ulid>()

    /**
     * Creates a response to a login request
     */
    fun login(
        existingPrincipal: Principal?,
        username: String?,
        password: String?,
        totp: String?,
        mfaCodes: List<String>?,
        ip: String,
        meta: Map<String, String>,
        userAgent: String,
        now: Long,
        response: HttpServletResponse,
    ): ResponseEntity<String> {
        // Rate limit
        val rateLimit = if (existingPrincipal != null) {
            rateLimiter.consume(RateLimitId.LOGIN_AUTHED, existingPrincipal.userId.toString())
        } else rateLimiter.consume(RateLimitId.LOGIN, ip)

        if (!rateLimit.isAllowed) return rateLimited(rateLimit.millisUntilRefill)

        // Validate inputs
        verifyLoginInputs(
            username = username,
            password = password,
            meta = meta,
            ip = ip
        )?.let { return it }

        // Check existing user account
        val user = let {
            val res: Result<User> = if (username!!.contains("@")) {
                userService.getUserByLoginEmail(username, UserAction.LOGIN)
            } else {
                userService.getUserByUsername(username, UserAction.LOGIN)
            }

            if (res.notFound) {
                passwordEncoder.matches(password, dummyPasswordHash)
                loginLog(LogLevel.WARN, "Failed login - Invalid account", "Account does not exist.", meta, ip)
                return unauthenticated("Password is incorrect.", "incorrect-password")
            }
            if (res.isNotSuccessful) return internal(res.error, "")
            return@let res.value
        }

        // Verify the login
        if (!passwordEncoder.matches(password, user.password)) return unauthenticated("Password is incorrect.", "incorrect-password")
            .also { loginLog(LogLevel.WARN, "Failed login - Incorrect password", "", meta, ip) }
        if (user.isBanned) return bad("This account is banned.", "banned")
            .also { loginLog(LogLevel.WARN, "Failed login - User banned", "", meta, ip) }

        // Check if TOTP MFA is enforced
        if (user.mfaTotpRequired && user.mfaTotpStatus == false) {
            if (totp != null && mfaCodes != null) {
                val requestMeta = RequestMeta(targetId = user.userId, action = UserAction.LOGIN)
                mfaService.enable_confirmSecret(requestMeta, totp, mfaCodes)
                    .handle {
                        if (it.hasError) return internal(it.error)
                        if (it.rejected) return bad(it.error)
                        if (it.isNotSuccessful) return internal("Failed to verify 2FA code.")

                        // Create auth token
                        val token = authTokenService.createToken(userId = user.userId, userAgent = userAgent, userAction = UserAction.LOGIN).let { result ->
                            if (result.isNotSuccessful) return internal(result.error, "")
                            return@let result.value
                        }

                        // Log user in
                        handleSuccessfulLogin(
                            response = response,
                            user = user,
                            token = token,
                            meta = meta,
                            ip = ip,
                            now = now
                        )
                        return ok("ok")
                    }
            }

            val principal = authService.createPrincipalFromUser(user, cacheInMemory = true)
                .handle {
                    if (it.hasError) return internal(it.error)
                }

            val mfa = mfaService.enable_generateSecret(principal)
            val serialized = Json.encodeToString(mfa)
            return forbidden(serialized, "mfa-enforced")
        }

        // Check 2FA
        if (user.mfaTotpStatus) {
            addMfaAuthTokenCookie(response, user)
            return ok("mfa-totp")
        }

        // Create auth token
        val token = authTokenService.createToken(userId = user.userId, userAgent = userAgent, userAction = UserAction.LOGIN).let { result ->
            if (result.isNotSuccessful) return internal(result.error, "")
            return@let result.value
        }

        handleSuccessfulLogin(
            response = response,
            user = user,
            token = token,
            meta = meta,
            ip = ip,
            now = now
        )

        return ok("ok")
    }

    private fun addMfaAuthTokenCookie(response: HttpServletResponse, user: User) {
        val loginToken = StringUtils.randomString(128)
        loginTokenCache.put(loginToken, user.userId)

        val cookie = createLoginTokenCookie(loginToken)
        response.addCookie(cookie)
    }

    private fun handleSuccessfulLogin(response: HttpServletResponse, user: User, token: AuthToken, meta: Map<String, String>, ip: String, now: Long) {
        val cookie = authTokenService.createCookie(token.authToken, token.maxAge)
        response.addCookie(cookie)

        loginLog(LogLevel.INFO, "Successful login", "", meta, ip)
        userService.setLastLoginDate(user.userId, now)
    }

    private fun verifyLoginInputs(username: String?, password: String?, meta: Map<String, String>, ip: String): ResponseEntity<String>? {
        if (username == null) return bad("The username is blank.", "username-invalid")
        if (username.contains("@")) {
            Validator.email(username)?.let {
                loginLog(LogLevel.WARN, "Failed login - Invalid email", it, meta, ip)
                return bad(it, "email-invalid")
            }
        } else {
            Validator.username(username, existing = true)?.let {
                loginLog(LogLevel.WARN, "Failed login - Invalid username", it, meta, ip)
                return bad(it, "username-invalid")
            }
        }

        Validator.password(password)?.let {
            loginLog(LogLevel.WARN, "Failed login - Invalid password", it, meta, ip)
            return bad(it, "password-invalid")
        }

        return null
    }

    /**
     * Creates a response for login 2FA verification
     */
    fun verifyTotpMfa(
        loginToken: String,
        totp: String,
        userAgent: String,
        ip: String,
        meta: Map<String, String>,
        now: Long,
        response: HttpServletResponse
    ): ResponseEntity<String> {
        val userId = loginTokenCache.getIfPresent(loginToken) ?: return unauthenticated("Login expired.", "login-expired")

        rateLimiter.consume(RateLimitId.VERIFY_TOTP, userId.toString()).let { result ->
            if (!result.isAllowed) return rateLimited(result.millisUntilRefill)
        }

        // Get user
        val user = userService.getUserByUserId(userId, UserAction.VERIFY_LOGIN_TOTP_MFA).let { result ->
            if (result.hasError) return internal(result.error)
            if (result.notFound) return bad("Login expired.", "login-expired")
            result.value
        }

        // Get MFA credentials
        if (!user.mfaTotpStatus) return bad("This account does not have 2FA enabled.")
        val totpSecretString = user.mfaTotpSecret ?: return internal("Failed to verify 2FA.")

        val totpSecret = TOTPSecret.fromBase32EncodedString(totpSecretString)
        val userMeta = meta + mapOf("target-userId" to user.userId.toString(), "target-username" to user.username)

        // Verify 2FA code
        val isValid = TotpUtil.verifyOnce(totpSecret, totp, user.userId)
        if (!isValid) {
            loginLog(LogLevel.WARN, "Failed login - Incorrect 2FA", "", userMeta, ip)
            return bad("2FA code is incorrect.", "invalid-totp")
        }

        // Create auth token
        val token = authTokenService.createToken(userId = user.userId, userAgent = userAgent, userAction = UserAction.LOGIN).let { result ->
            if (result.isNotSuccessful) return internal(result.error, "")
            return@let result.value
        }

        // Like a login without 2FA: cookie, audit row and last login date
        handleSuccessfulLogin(response = response, user = user, token = token, meta = userMeta, ip = ip, now = now)

        loginTokenCache.invalidate(loginToken)

        return ok("ok")
    }

    private fun createLoginTokenCookie(token: String): Cookie {
        return Cookie(Props.Cookies.tempLoginToken, token).apply {
            secure = isCurrentRequestHttps()
            isHttpOnly = true
            path = "/"
            maxAge = tempTokenExpirationSeconds
            setAttribute("SameSite", "Lax")
        }
    }

    private fun loginLog(
        level: LogLevel,
        description: String,
        message: String,
        meta: Map<String, String>,
        ip: String
    ) {
        logService.createLog(
            type = LogType.AUTH,
            level = level,
            createdDate = unixNow(),
            action = UserAction.LOGIN,
            description = description,
            message = message,
            meta = meta,
            initiatorIp = ip
        )
    }
}