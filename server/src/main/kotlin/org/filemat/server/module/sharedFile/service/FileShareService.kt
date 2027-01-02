package org.filemat.server.module.sharedFile.service

import java.nio.file.Files
import java.nio.file.LinkOption
import com.github.benmanes.caffeine.cache.Caffeine
import org.filemat.server.common.State
import com.github.f4b6a3.ulid.Ulid
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import org.filemat.server.common.model.Result
import org.filemat.server.common.model.cast
import org.filemat.server.common.model.toResult
import org.filemat.server.common.util.*
import org.filemat.server.common.util.dto.ArgonHash
import org.filemat.server.module.auth.model.Principal
import org.filemat.server.module.auth.model.Principal.Companion.hasPermission
import org.filemat.server.module.auth.service.AuthService
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.file.service.EntityService
import org.filemat.server.module.file.service.file.FileService
import org.filemat.server.module.log.model.LogType
import org.filemat.server.module.log.service.LogService
import org.filemat.server.module.log.service.meta
import org.filemat.server.module.permission.model.SystemPermission
import org.filemat.server.module.sharedFile.model.FileShare
import org.filemat.server.module.sharedFile.model.isExpired
import org.filemat.server.module.sharedFile.repository.FileShareRepository
import org.filemat.server.module.user.model.UserAction
import org.springframework.context.annotation.Lazy
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import java.util.concurrent.TimeUnit

@Service
class FileShareService(
    private val fileShareRepository: FileShareRepository,
    private val logService: LogService,
    private val entityService: EntityService,
    @Lazy private val fileService: FileService,
    private val passwordEncoder: PasswordEncoder,
    private val state: State,
    private val rateLimiter: RateLimiter,
    @Lazy private val authService: AuthService,
) {
    private final val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ShareId  ->  whether its sharer may still share the file. Short, so a removed right stops the link soon.
    private val sharerAllowedCache = Caffeine.newBuilder()
        .expireAfterWrite(sharerCheckSeconds, TimeUnit.SECONDS)
        .maximumSize(100_000)
        .build<String, Boolean>()

    // ShareToken  ->  ShareId
    private val tokenMap = Caffeine.newBuilder()
        .expireAfterWrite(8, TimeUnit.HOURS)
        .maximumSize(1_000_000)
        .build<String, String>()


    @PostConstruct
    fun clearExpiredFileShares() {
        scope.launch {
            var errorLogged = false

            while (true) {
                delay(300_000) // 5 Minutes

                try {
                    fileShareRepository.deleteExpired(unixNow())
                    errorLogged = false
                } catch (e: Exception) {
                    if (!errorLogged) {
                        errorLogged = true
                        logService.error(
                            type = LogType.SYSTEM,
                            action = UserAction.CLEAR_EXPIRED_FILE_SHARES,
                            description = "Failed to clear expired file shares.",
                            message = e.stackTraceToString(),
                        )
                    }
                }
            }
        }
    }

    @PreDestroy
    fun stop() {
        scope.cancel()
    }

    val incorrectPasswordResult = Result.reject<String>("Incorrect password.")
    /**
     * Returns share token for a password-protected shared file. It is used to find share instead of using shareID directly
     */
    fun login(shareId: String, password: String, principal: Principal?, ip: String, userAction: UserAction): Result<String> {
        val rateLimit = if (principal != null) {
            rateLimiter.consume(RateLimitId.SHARED_FILE_LOGIN, principal.userId.toString())
        } else rateLimiter.consume(RateLimitId.SHARED_FILE_LOGIN_ANON, ip)

        if (!rateLimit.isAllowed) return Result.reject("Try again in ${rateLimit.millisUntilRefill / 1000} seconds")

         val share = getSharesByShareId(shareId, userAction).let {
             if (it.notFound) return incorrectPasswordResult
             if (it.isNotSuccessful) return it.cast()
             it.value
         }

        if (share.isPassword == false) return shareId.toResult()
        val passwordMatches = passwordEncoder.matches(password, share.password)
        if (!passwordMatches) return incorrectPasswordResult

        val token = StringUtils.randomString(32)
        tokenMap.put(token, shareId)

        return token.toResult()
    }

    fun getPasswordStatus(
        shareId: String,
        userAction: UserAction,
    ): Result<Boolean> {
        try {
            val int = fileShareRepository.getPasswordStatus(shareId)
                ?: return Result.notFound()
            val bool = if (int == 1) true else false
            return bool.toResult()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction,
                description = "Failed to get share file password status",
                message = e.stackTraceToString(),
            )
            return Result.error("Failed to check if shared file has a password.")
        }
    }

    fun deleteShare(
        principal: Principal,
        entityId: Ulid,
        shareId: String,
        userAction: UserAction,
    ): Result<Unit> {
        val entity = entityService.getById(entityId, userAction)
            .let {
                if (it.isNotSuccessful) return it.cast()
                it.value
            }

        val share = getShareByShareIdAndEntityId(shareId, entityId, userAction)
            .let {
                if (it.isNotSuccessful) return it.cast()
                it.value
            }

        // A share whose file is gone (its entity has no path, or nothing is there) can still be deleted by its owner
        val path = entity.path?.let { FilePath.of(it) }
        if (path != null && Files.exists(path.path, LinkOption.NOFOLLOW_LINKS)) {
            fileService.isAllowedToAccessFile(principal, path)
                .let {
                    if (it.isNotSuccessful) return it.cast()
                }
        }

        val canManageAll = principal.hasPermission(state, SystemPermission.MANAGE_ALL_FILE_SHARES)

        if (canManageAll == false && share.userId != principal.userId) {
            return Result.reject("You do not have permission to delete this share.")
        }

        db_deleteShare(shareId, entityId, userAction).let {
            if (it.isNotSuccessful) return it
        }

        logService.info(
            type = LogType.AUDIT,
            action = UserAction.DELETE_FILE_SHARE,
            description = "Public file share deleted",
            message = "",
            initiatorId = principal.userId,
            meta = meta(
                "share_id" to shareId,
            )
        )

        return Result.ok()
    }

    private fun db_deleteShare(shareId: String, entityId: Ulid, userAction: UserAction): Result<Unit> {
        try {
            fileShareRepository.delete(shareId, entityId)
            return Result.ok()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction,
                description = "Failed to delete file share from the database.",
                message = e.stackTraceToString(),
            )
            return Result.error("Failed to delete file share.")
        }
    }

    companion object {
        /** How long a check of the sharer's rights is reused */
        const val sharerCheckSeconds = 15L

        /** Random part of a share ID: 22 characters of 62, about 131 bits */
        const val randomIdLength = 22
        const val maxPrefixLength = 64

        /** Characters a URL never encodes, the ones the web lets users type: the ID reads the same in the link and decoded from it */
        private val prefixCharacters = Regex("[A-Za-z0-9._~-]+")

        /**
         * New share ID: the typed name (if any), stored as typed, plus a random part so the link can't be guessed.
         * A [plain] link is the name alone, which anyone who guesses it can open, so it needs a name.
         */
        fun newShareId(prefix: String?, plain: Boolean = false): Result<String> {
            val trimmed = prefix?.trim().orEmpty()
            if (trimmed.length > maxPrefixLength) return Result.reject("The link name can be $maxPrefixLength characters at most.")
            if (trimmed.isNotEmpty() && !prefixCharacters.matches(trimmed)) {
                return Result.reject("The link name can only have letters, digits, and the characters - _ . ~")
            }
            if (plain) {
                if (trimmed.isEmpty()) return Result.reject("A plain link needs a link name.")
                return Result.ok(trimmed)
            }
            val random = StringUtils.randomString(randomIdLength)
            return Result.ok(if (trimmed.isEmpty()) random else "$trimmed-$random")
        }
    }

    fun createShare(
        principal: Principal,
        rawPath: FilePath,
        sharePath: String,
        rawPassword: String?,
        maxAge: Long?
    ): Result<FileShare> {
        // An empty password would make a "protected" share anyone can open
        if (rawPassword != null && rawPassword.isBlank()) return Result.reject("The share password can't be empty.")

        val canonicalResult = fileService.resolvePathFor(principal, rawPath)
        val canonicalPath = canonicalResult.let {
            if (it.isNotSuccessful) return canonicalResult.cast()
            it.value
        }

        // Check permissions to read and share file
        fileService.isAllowedToShareFile(principal, canonicalPath).let {
            if (it.isNotSuccessful) return it.cast()
        }

        // Check if share ID is taken. An expired share keeps its row until the cleanup, so it is deleted here to free the ID.
        val existingShare = try {
            fileShareRepository.getSharesByShareId(sharePath)
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = UserAction.SHARE_FILE,
                description = "Failed to get file share from the database by share ID.",
                message = e.stackTraceToString(),
            )
            return Result.error("Failed to check if share link is already used.")
        }
        if (existingShare != null) {
            if (!existingShare.isExpired()) return Result.reject("This share link is already used.")
            db_deleteShare(existingShare.shareId, existingShare.fileId, UserAction.SHARE_FILE).let {
                if (it.isNotSuccessful) return it.cast()
            }
        }

        // Get entity
        fileService.ensureEntityIndexed(
            path = canonicalPath,
            ownerId = null,
            userAction = UserAction.SHARE_FILE,
            reusePathEntity = true,
        ).let {
            if (it.isNotSuccessful) return it.cast()
        }
        val entity = entityService.getByPath(canonicalPath.pathKey, UserAction.SHARE_FILE).let {
            if (it.isNotSuccessful) return it.cast()
            it.value
        }

        // Hashed only now: a refused request must not cost an Argon2 hash
        val password = rawPassword?.let { ArgonHash(passwordEncoder.encode(it)) }

        val share = FileShare(
            shareId = sharePath,
            fileId = entity.entityId,
            userId = principal.userId,
            createdDate = unixNow(),
            maxAge = maxAge ?: 0,
            isPassword = password != null,
            password = password?.password
        )

        insertFileShare(share, UserAction.SHARE_FILE).let {
            if (it.isNotSuccessful) return it.cast()
        }

        logService.info(
            type = LogType.AUDIT,
            action = UserAction.SHARE_FILE,
            description = "Public file share created",
            message = "",
            initiatorId = principal.userId,
            meta = meta(
                "share_id" to sharePath,
                "file_path" to canonicalPath.pathString,
                "max_age" to maxAge.toString(),
            )
        )

        return share.toResult()
    }

    private fun insertFileShare(share: FileShare, userAction: UserAction): Result<Unit> {
        try {
            fileShareRepository.insert(
                shareId = share.shareId,
                fileId = share.fileId,
                userId = share.userId,
                createdDate = share.createdDate,
                maxAge = share.maxAge,
                isPassword = share.isPassword,
                password = share.password
            )
            return Result.ok()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction,
                description = "Failed to insert file share into database.",
                message = e.stackTraceToString(),
            )
            return Result.error("Failed to save file share.")
        }
    }

    fun getSharesByPath(principal: Principal, rawPath: FilePath): Result<List<FileShare>> {
        val canonicalResult = fileService.resolvePathFor(principal, rawPath)
        val canonicalPath = canonicalResult.let {
            if (it.isNotSuccessful) return canonicalResult.cast()
            it.value
        }

        // Check READ permission for file
        fileService.isAllowedToAccessFile(principal, canonicalPath).let {
            if (it.isNotSuccessful) return it.cast()
        }

        val canManageAll = principal.hasPermission(state, SystemPermission.MANAGE_ALL_FILE_SHARES)

        // Shares are made on the resolved file, so they are looked up there too
        val entityId = entityService.getEntityIdByPath(canonicalPath, UserAction.GET_FILE_SHARES).let {
            if (it.notFound) return Result.ok(emptyList())
            if (it.isNotSuccessful) return it.cast()
            it.value
        }

        val allShares = getSharesByEntityId(entityId, UserAction.GET_FILE_SHARES).let {
            if (it.isNotSuccessful) return it.cast()
            it.value
        }

        // Get user's own shares
        val userShares = if (canManageAll) allShares else allShares.filter { it.userId == principal.userId }
        return userShares.toResult()
    }

    fun getSharesByEntityId(entityId: Ulid, userAction: UserAction): Result<List<FileShare>> {
        try {
            val all = fileShareRepository.getSharesByFileId(entityId)
            val valid = all.filter { !it.isExpired() }
            return valid.toResult()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction ,
                description = "Failed to get file shares from the database by file ID.",
                message = e.stackTraceToString(),
            )
            return Result.error("Failed to get file shares.")
        }
    }

    fun getSharesByShareId(shareId: String, userAction: UserAction): Result<FileShare> {
        try {
            val result = fileShareRepository.getSharesByShareId(shareId)
                ?: return Result.notFound()
            if (result.isExpired()) return Result.notFound()
            return result.toResult()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction ,
                description = "Failed to get file share from the database by share ID.",
                message = e.stackTraceToString(),
            )
            return Result.error("Failed to get file shares.")
        }
    }

    fun getShareByShareIdAndEntityId(shareId: String, entityId: Ulid, userAction: UserAction): Result<FileShare> {
        try {
            val result = fileShareRepository.getShareByShareIdAndFileId(shareId, entityId)
                ?: return Result.notFound()

            return result.toResult()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction ,
                description = "Failed to get file share from the database.",
                message = e.stackTraceToString(),
            )
            return Result.error("Failed to get file share.")
        }
    }

    fun getSharesByUserId(userId: Ulid, userAction: UserAction): Result<List<FileShare>> {
        try {
            val result = fileShareRepository.getSharesByUserId(userId)
                .filter { !it.isExpired() }
            return result.toResult()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction ,
                description = "Failed to get file shares from the database by user ID.",
                message = e.stackTraceToString(),
            )
            return Result.error("Failed to get file shares.")
        }
    }

    fun getAllShares(userAction: UserAction): Result<List<FileShare>> {
        try {
            val result = fileShareRepository.findAll()
                .filter { !it.isExpired() }
            return result.toResult()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = userAction ,
                description = "Failed to get all file shares from the database.",
                message = e.stackTraceToString(),
            )
            return Result.error("Failed to get file shares.")
        }
    }

    fun getByShareToken(shareToken: String, userAction: UserAction): Result<FileShare> {
        val shareId = tokenMap.getIfPresent(shareToken)

        val shareResult = getSharesByShareId(shareId ?: shareToken, userAction)
        val share = shareResult.valueOrNull

        // If share not found, or token does not match, reject
        if (share == null || share.isPassword && shareId == null) {
            return Result.reject("File does not exist, or your login expired.")
        }

        // The same answer as a missing share, so a link doesn't tell why it stopped
        if (!isSharerStillAllowed(share, userAction)) return Result.reject("File does not exist, or your login expired.")

        return shareResult
    }

    /**
     * Whether the user who made [share] may still share its file: not banned, and still allowed to read and share it.
     * A link stops working once a permission, role or `SHARE` right is taken away, within [sharerCheckSeconds].
     * A file that is gone is left to the caller, which answers "not found" as before. A failed lookup refuses the link and is tried again next time.
     */
    private fun isSharerStillAllowed(share: FileShare, userAction: UserAction): Boolean {
        sharerAllowedCache.getIfPresent(share.shareId)?.let { return it }
        return when (checkSharer(share, userAction)) {
            SharerCheck.ALLOWED -> true.also { sharerAllowedCache.put(share.shareId, true) }
            SharerCheck.DENIED -> false.also { sharerAllowedCache.put(share.shareId, false) }
            SharerCheck.FILE_GONE -> true
            SharerCheck.FAILED -> false
        }
    }

    private enum class SharerCheck { ALLOWED, DENIED, FILE_GONE, FAILED }

    private fun checkSharer(share: FileShare, userAction: UserAction): SharerCheck {
        val sharer = authService.getPrincipalByUserId(share.userId, cacheInMemory = true)
        if (sharer.notFound) return SharerCheck.DENIED
        if (sharer.isNotSuccessful) return SharerCheck.FAILED
        if (sharer.value.isBanned) return SharerCheck.DENIED

        val entity = entityService.getById(share.fileId, userAction)
        if (entity.notFound) return SharerCheck.FILE_GONE
        if (entity.isNotSuccessful) return SharerCheck.FAILED
        val path = entity.value.path ?: return SharerCheck.FILE_GONE

        val canonicalPath = resolvePath(FilePath.of(path), state.app.followSymlinks)
        if (canonicalPath.notFound) return SharerCheck.FILE_GONE
        if (canonicalPath.hasError) return SharerCheck.FAILED
        if (canonicalPath.isNotSuccessful) return SharerCheck.DENIED

        val allowed = fileService.isAllowedToShareFile(sharer.value, canonicalPath.value)
        return when {
            allowed.isSuccessful -> SharerCheck.ALLOWED
            allowed.notFound -> SharerCheck.FILE_GONE
            allowed.hasError -> SharerCheck.FAILED
            else -> SharerCheck.DENIED
        }
    }

    @Serializable
    data class FileShareMetadata(
        val shareId: String,
        val topLevelFilename: String,
    )
    fun getMetadata(shareToken: String, userAction: UserAction): Result<FileShareMetadata> {
        val share = getByShareToken(shareToken, userAction)
            .let {
                if (it.isNotSuccessful) return it.cast()
                it.value
            }

        val entity = entityService.getByShareId(share.shareId, userAction)
            .let {
                if (it.isNotSuccessful) return it.cast()
                it.value
            }

        val rawSharePath = FilePath.of(entity.path ?: return Result.notFound())

        // Resolve entity path
        val canonicalSharePathResult = resolvePath(rawSharePath, state.app.followSymlinks)
        if (canonicalSharePathResult.isNotSuccessful) return canonicalSharePathResult.cast()
        val canonicalSharePath = canonicalSharePathResult.value

        return Result.ok(FileShareMetadata(
            shareId = share.shareId,
            topLevelFilename = canonicalSharePath.filename
        ))
    }
}