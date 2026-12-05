package org.filemat.server.module.user.service

import com.atlassian.onetime.model.TOTPSecret
import org.filemat.server.common.State
import com.github.f4b6a3.ulid.Ulid
import org.filemat.server.common.model.Result
import org.filemat.server.common.model.cast
import org.filemat.server.common.model.onFailure
import org.filemat.server.common.model.toResult
import org.filemat.server.common.util.TotpUtil
import org.filemat.server.common.util.StringUtils
import org.filemat.server.common.util.Validator
import org.filemat.server.common.util.dto.ArgonHash
import org.filemat.server.common.util.dto.RequestMeta
import org.filemat.server.common.util.toJsonOrNull
import org.filemat.server.module.auth.model.Principal
import org.filemat.server.module.auth.model.Principal.Companion.hasPermission
import org.filemat.server.module.auth.service.AuthService
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.log.model.LogType
import org.filemat.server.module.log.service.LogService
import org.filemat.server.module.permission.model.SystemPermission
import org.filemat.server.module.user.model.User
import org.filemat.server.module.user.model.UserAction
import org.filemat.server.module.user.repository.UserRepository
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service

@Service
class UserService(
    private val userRepository: UserRepository,
    private val logService: LogService,
    private val authService: AuthService,
    private val passwordEncoder: PasswordEncoder,
    private val state: State,
) {
    fun changePassword(
        principal: Principal,
        rawCurrentPassword: String,
        rawNewPassword: String,
        mfaTotp: String?,
        logoutSessions: Boolean,
        authToken: String,
        userAction: UserAction = UserAction.CHANGE_PASSWORD
    ): Result<Unit> {
        Validator.password(rawNewPassword)?.let { return Result.reject(it) }

        val user = getUserByUserId(principal.userId, userAction).let {
            if (it.isNotSuccessful) return it.cast()
            it.value
        }

        if (passwordEncoder.matches(rawCurrentPassword, user.password) == false) return Result.reject("Password is incorrect.")

        if (user.mfaTotpStatus) {
            val secret = TOTPSecret.fromBase32EncodedString(user.mfaTotpSecret ?: return Result.error("Server failed to load 2FA secret."))
            val mfaMatches = TotpUtil.verifyOnce(secret, userId = user.userId, totp = mfaTotp ?: return Result.reject("2FA code is missing."))
            if (mfaMatches == false) return Result.reject("2FA code is incorrect.")
        }

        val newPassword = ArgonHash(passwordEncoder.encode(rawNewPassword))
        changePassword(principal.userId, newPassword, userAction).let {
            if (it.isNotSuccessful) return it.cast()
        }

        logService.info(
            type = LogType.AUDIT,
            action = userAction,
            description = "User has changed account password.",
            initiatorId = principal.userId,
        )

        if (logoutSessions) {
            authService.logoutUserByUserId(principal.userId, excludedToken = authToken).onFailure { return it }
        }

        return Result.ok()
    }

    fun changeHomeFolderPath(meta: RequestMeta, newPath: FilePath, ignorePermissions: Boolean = false): Result<String> {
        if (!ignorePermissions) {
            if (meta.principal == null) return Result.reject("User must not be null.")

            if (!meta.principal.hasPermission(state, SystemPermission.CHANGE_OWN_HOME_FOLDER)) return Result.reject("Missing permission to change home folder.")
        }

        try {
            userRepository.updateHomeFolderPath(newPath.pathString, meta.targetUserId)
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = UserAction.UPDATE_HOME_FOLDER_PATH,
                description = "Failed to update home folder path in the database.",
                message = e.stackTraceToString(),
                initiatorId = meta.initiatorId
            )
            return Result.error("Failed to update home folder path.")
        }

        authService.updatePrincipal(meta.targetUserId) { existingPrincipal ->
            existingPrincipal.copy(homeFolderPath = newPath.pathString)
        }

        return Result.ok(newPath.pathString)
    }

    fun changeEmail(meta: RequestMeta, rawEmail: String): Result<Unit> {
        // Stored as typed, with the domain lowercased
        val email = StringUtils.normalizeEmail(rawEmail)
        Validator.email(email)
            ?.let { return Result.reject(it) }

        getUserByEmail(email, meta.action).let {
            if (it.isSuccessful) return Result.reject("This email is already used.")
            if (it.hasError) return Result.error("Failed to check if this email is already used.")
        }

        try {
            userRepository.updateEmail(meta.targetUserId, email)
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = meta.action,
                description = "Failed to update email in the database.",
                message = e.stackTraceToString(),
                targetId = meta.targetId,
                initiatorIp = meta.ip,
                initiatorId = meta.initiatorId
            )
            return Result.error("Failed to update email.")
        }

        authService.updatePrincipal(userId = meta.targetUserId) {
            it.copy(email = email)
        }

        return Result.ok()
    }

    fun changeUsername(meta: RequestMeta, username: String): Result<Unit> {
        Validator.username(username)
            ?.let { return Result.reject(it) }

        getUserByUsername(username, meta.action).let {
            if (it.isSuccessful) return Result.reject("This username is already used.")
            if (it.hasError) return Result.error("Failed to check if this username is already used.")
        }

        try {
            userRepository.updateUsername(meta.targetUserId, username)
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = meta.action,
                description = "Failed to update username in the database.",
                message = e.stackTraceToString(),
                targetId = meta.targetId,
                initiatorIp = meta.ip,
                initiatorId = meta.initiatorId
            )
            return Result.error("Failed to update username.")
        }

        authService.updatePrincipal(userId = meta.targetUserId) {
            it.copy(username = username)
        }

        return Result.ok()
    }

    /**
     * @return Email existence, Username existence
     */
    fun checkExistsByEmailOrUsername(email: String, username: String): Result<Pair<Boolean, Boolean>> {
        try {
            return userRepository.exists(email = email, username = username).let { r ->
                if (r == "email") return@let true to false
                if (r == "username") return@let false to true
                return@let false to false
            }.toResult()
        } catch (e: Exception) {
            logService.util.logServiceException("Failed to check whether user exists by email or username", e, UserAction.CHECK_USER_EXISTENCE)
            return Result.error("Failed to check whether user exists already.")
        }
    }

    fun setLastLoginDate(userId: Ulid, date: Long) {
        try {
            userRepository.updateLastLoginDate(userId, date)
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = UserAction.LOGIN,
                description = "Failed to set last login date",
                message = e.stackTraceToString()
            )
        }
    }

    fun createUser(user: User, action: UserAction?): Result<Unit> {
        try {
            userRepository.createUser(
                userId = user.userId,
                email = user.email,
                username = user.username,
                password = user.password,
                mfaTotpSecret = user.mfaTotpSecret,
                mfaTotpStatus = user.mfaTotpStatus,
                mfaTotpCodes = user.mfaTotpCodes.toJsonOrNull(),
                mfaTotpRequired = user.mfaTotpRequired,
                createdDate = user.createdDate,
                lastLoginDate = user.lastLoginDate,
                isBanned = user.isBanned,
            )

            return Result.ok()
        } catch (e: Exception) {
            logService.error(type = LogType.SYSTEM, action = action ?: UserAction.GENERIC_ACCOUNT_CREATION, description = "Failed to insert user to database", message = e.stackTraceToString())
            return Result.error("Failed to save user account.")
        }
    }

    fun getUserByUsername(username: String, userAction: UserAction?): Result<User> {
        try {
            return userRepository.getByUsername(username)?.toResult() ?: Result.notFound()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction ?: UserAction.NONE,
                description = "Failed to get user from database by username",
                message = e.stackTraceToString()
            )
            return Result.error("Failed to load user.")
        }
    }

    /**
     * The account a login names by e-mail. Tried in order: the address as stored now (domain lowercased),
     * as typed (an account stored before, with capitals in its domain), and as admin user creation rewrote it in older versions
     * (Gmail dots and `+tags` dropped), so those accounts still log in with the address they were given.
     */
    fun getUserByLoginEmail(typed: String, userAction: UserAction?): Result<User> {
        val normalized = StringUtils.normalizeEmail(typed)
        val candidates = listOf(normalized, typed.trim(), StringUtils.legacyRewrittenEmail(normalized), StringUtils.legacyRewrittenEmail(typed.trim())).distinct()
        for (candidate in candidates) {
            val result = getUserByEmail(candidate, userAction)
            if (!result.notFound) return result
        }
        return Result.notFound()
    }

    fun getUserByEmail(email: String, userAction: UserAction?): Result<User> {
        try {
            return userRepository.getByEmail(email)?.toResult() ?: Result.notFound()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction ?: UserAction.NONE,
                description = "Failed to get user from by email",
                message = e.stackTraceToString()
            )
            return Result.error("Failed to load user.")
        }
    }

    fun getUserByUserId(userId: Ulid, userAction: UserAction?): Result<User> {
        try {
            return userRepository.getByUserId(userId)?.toResult() ?: Result.notFound()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction ?: UserAction.NONE,
                description = "Failed to get user from by user ID",
                message = e.stackTraceToString()
            )
            return Result.error("Failed to load user.")
        }
    }

    fun changePassword(userId: Ulid, password: ArgonHash, userAction: UserAction?): Result<Unit> {
        try {
            userRepository.updatePassword(userId, password.password)
            return Result.ok()

        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction ?: UserAction.CHANGE_PASSWORD,
                description = "Failed to change user account password",
                message = e.stackTraceToString()
            )
            return Result.error("Failed change password.")
        }
    }
}