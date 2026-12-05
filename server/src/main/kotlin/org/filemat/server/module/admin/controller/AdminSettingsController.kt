package org.filemat.server.module.admin.controller

import jakarta.servlet.http.HttpServletRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.filemat.server.common.State
import org.filemat.server.common.util.*
import org.filemat.server.common.util.controller.AController
import org.filemat.server.config.auth.Authenticated
import org.filemat.server.module.auth.service.SensitiveAuthService
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.file.model.FileVisibility
import org.filemat.server.module.file.service.FileVisibilityService
import org.filemat.server.module.file.service.file.ThumbnailService
import org.filemat.server.module.file.service.file.media.MediaPreviewService
import org.filemat.server.module.log.model.LogType
import org.filemat.server.module.log.service.LogService
import org.filemat.server.module.log.service.meta
import org.filemat.server.module.permission.model.SystemPermission
import org.filemat.server.module.setting.service.SettingService
import org.filemat.server.module.setting.service.component.ThumbCacheSettingService
import org.filemat.server.module.user.model.UserAction
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController


/**
 * Admin controller for system settings
 */
@Authenticated([SystemPermission.MANAGE_SYSTEM])
@RestController
@RequestMapping("/v1/admin/system")
class AdminSettingsController(
    private val logService: LogService,
    private val settingService: SettingService,
    private val fileVisibilityService: FileVisibilityService,
    private val sensitiveAuthService: SensitiveAuthService,
    private val thumbCacheSettingService: ThumbCacheSettingService,
    private val thumbnailService: ThumbnailService,
    private val mediaPreviewService: MediaPreviewService,
    private val state: State,
) : AController() {

    @PostMapping("/thumbnails/update")
    fun adminUpdateThumbnailSettingsMapping(
        request: HttpServletRequest,
        @RequestParam("isEnabled", required = false) isEnabledRaw: String?,
        @RequestParam("deleteCache", required = false) deleteCacheRaw: String?,
        @RequestParam("moveCache", required = false) moveCacheRaw: String?,
        @RequestParam("folderPath", required = false) folderPathRaw: String?,
        @RequestParam("maxSizeMb", required = false) maxSizeMbRaw: String?,
        @RequestParam("maxAge", required = false) maxAgeRaw: String?,
    ): ResponseEntity<String> {
        val user = request.getPrincipal()!!

        val isEnabled = isEnabledRaw?.toBooleanStrictOrNull()
        val deleteCache = deleteCacheRaw?.toBooleanStrictOrNull()
        val moveCache = moveCacheRaw?.toBooleanStrictOrNull()
        val folderPath = folderPathRaw?.let { FilePath.of(folderPathRaw) }
        val maxSizeMb = maxSizeMbRaw?.toIntOrNull()
        val maxAge = maxAgeRaw?.toLongOrNull()

        thumbCacheSettingService.set_thumbnail(
            user = user,
            isEnabled = isEnabled,
            deleteCache = deleteCache,
            moveCache = moveCache,
            folderPath = folderPath,
            maxSizeMb = maxSizeMb,
            maxAge = maxAge
        ).let {
            if (it.rejected) return bad(it.error)
            if (it.isNotSuccessful) return internal(it.errorOrNull ?: "Failed to update thumbnail settings.")
            return ok()
        }
    }

    @GetMapping("/thumbnails")
    fun adminGetThumbnailSettingsMapping(
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        return ok(json {
            put("isEnabled", state.thumbCache.isEnabled)
            put("folderPath", state.thumbCache.folderPath)
            put("maxSizeMb", state.thumbCache.maxSizeMb)
            put("maxAge", state.thumbCache.maxAge)
        })
    }

    /**
     * Whether video previews work, and with which FFmpeg
     */
    @GetMapping("/video-previews")
    fun adminGetVideoPreviewStatusMapping(): ResponseEntity<String> {
        val status = mediaPreviewService.status
        return ok(json {
            put("isAvailable", status.backend != null)
            put("source", JsonPrimitive(status.source))
            put("version", JsonPrimitive(status.version))
            put("problem", JsonPrimitive(status.problem))
        })
    }

    @PostMapping("/thumbnails/clear-cache")
    fun adminClearThumbnailCacheMapping(): ResponseEntity<String> {
        thumbnailService.clearCache()
        return ok()
    }

    @PostMapping("/remove-file-visibility")
    fun adminRemoveFileVisibilityMapping(
        request: HttpServletRequest,
        @RequestParam("auth_code") authCode: String,
        @RequestParam("path") path: String,
    ): ResponseEntity<String> {
        val principal = request.getPrincipal()!!
        val ip = request.realIp()

        sensitiveAuthService.verifyOtp(authCode).let {
            if (it.rejected) return unauthenticated(it.error, "invalid-code")
            if (it.hasError) return internal(it.error)
        }

        fileVisibilityService.removePath(path, UserAction.REMOVE_FILE_VISIBILITY_CONFIGURATION).let {
            if (it.isNotSuccessful) return internal(it.error)
        }

        logService.info(
            LogType.AUDIT,
            UserAction.REMOVE_FILE_VISIBILITY_CONFIGURATION,
            "File visibility configuration removed",
            "",
            initiatorId = principal.userId,
            initiatorIp = ip,
            meta = meta("path" to path)
        )

        return ok()
    }

    @PostMapping("/add-file-visibility")
    fun adminAddFileVisibilityMapping(
        request: HttpServletRequest,
        @RequestParam("auth_code") authCode: String,
        @RequestParam("path") path: String,
        @RequestParam("isExposed") isExposed: Boolean,
    ): ResponseEntity<String> {
        val principal = request.getPrincipal()!!
        val ip = request.realIp()

        sensitiveAuthService.verifyOtp(authCode).let {
            if (it.rejected) return unauthenticated(it.error, "invalid-code")
            if (it.hasError) return internal(it.error)
        }

        val fileVisibility = FileVisibility(
            path = path,
            isExposed = isExposed,
            createdDate = unixNow()
        )

        fileVisibilityService.insertPath(fileVisibility, UserAction.ADD_FILE_VISIBILITY_CONFIGURATION).let {
            if (it.rejected) return bad(it.error)
            if (it.isNotSuccessful) return internal(it.error)
        }

        val visibilityWord = if (isExposed) "exposed" else "hidden"
        logService.info(
            LogType.AUDIT,
            UserAction.ADD_FILE_VISIBILITY_CONFIGURATION,
            "File visibility configuration added: set to $visibilityWord",
            "File was set to $visibilityWord: \n$path",
            initiatorId = principal.userId,
            initiatorIp = ip,
        )

        return ok()
    }

    @PostMapping("/authenticate-sensitive-code")
    fun adminAuthenticateSensitiveCodeMapping(
        request: HttpServletRequest,
        @RequestParam("code") code: String,
    ): ResponseEntity<String> {
        sensitiveAuthService.verifyOtp(code).let {
            if (it.hasError) return internal(it.error)
            if (it.rejected) return bad(it.error)
            return ok(it.value.toString())
        }
    }

    @PostMapping("/generate-sensitive-code")
    fun adminGenerateSensitiveCodeMapping(
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        sensitiveAuthService.createOtp().let {
            if (it.hasError) return internal(it.error)
            if (it.rejected) return bad(it.error)
            return ok(it.value.toString())
        }
    }

    @GetMapping("/file-visibility-entries")
    fun adminGetFileVisibilityEntriesMapping(
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val visibilities: Map<String, Boolean> = fileVisibilityService.getAllFileVisibilities()
        val serialized = Json.encodeToString(visibilities)
        return ok(serialized)
    }

    /**
     * Set system setting `followSymLinks`
     */
    @PostMapping("/set/follow-symlinks")
    fun admin_setFollowSymlinksSetting(
        request: HttpServletRequest,
        @RequestParam("new-state") rawNewState: String,
    ): ResponseEntity<String> {
        val user = request.getPrincipal()!!
        val newState = rawNewState.toBooleanStrictOrNull()
            ?: return bad("Invalid new state. Follow Symlinks setting must be true or false.", "validation")

        settingService.set_followSymLinks(user, newState).let {
            if (it.hasError) return internal(it.error, "")
            if (it.isNotSuccessful) return bad(it.error, "")
            return ok()
        }
    }

    @PostMapping("/set/upload-folder-path")
    fun admin_setUploadFolderSetting(
        request: HttpServletRequest,
        @RequestParam("new-path") rawNewPath: String,
    ): ResponseEntity<String> {
        val user = request.getPrincipal()!!
        val path = FilePath.of(rawNewPath)

        settingService.set_uploadFolderPath(user, path).let {
            if (it.rejected) return bad(it.error)
            if (it.isNotSuccessful) return internal(it.errorOrNull ?: "Failed to update upload folder path.")
            return ok(json {
                put("path", it.value.path.pathString)
                it.value.warning?.let { warning -> put("warning", warning) }
            })
        }
    }

    @GetMapping("/state/get")
    fun adminGetSystemStateMapping(
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        return ok(json {
            put("uploadFolderPath", state.app.uploadFolderPath)
            put("contentBaseUrl", JsonBuilder().apply {
                put("url", state.app.contentBaseUrl.url)
                put("lockedByEnv", state.app.contentBaseUrl.lockedByEnv)
                put("forUnauthenticated", state.app.contentBaseUrl.forUnauthenticated)
                put("forUnauthenticatedLockedByEnv", state.app.contentBaseUrl.forUnauthenticatedLockedByEnv)
            }.build())
        })
    }

    @PostMapping("/set/content-base-url")
    fun adminSetContentBaseUrlMapping(
        request: HttpServletRequest,
        @RequestParam("auth_code") authCode: String,
        @RequestParam("url") url: String,
    ): ResponseEntity<String> {
        val user = request.getPrincipal()!!

        sensitiveAuthService.verifyOtp(authCode).let {
            if (it.rejected) return unauthenticated(it.error, "invalid-code")
            if (it.hasError) return internal(it.error)
        }

        settingService.set_contentBaseUrl(user, url).let {
            if (it.rejected) return bad(it.error)
            if (it.isNotSuccessful) return internal(it.errorOrNull ?: "Failed to update content base URL.")
            return ok(it.value)
        }
    }

    @PostMapping("/set/content-base-url-for-unauthenticated")
    fun adminSetContentBaseUrlForUnauthenticatedMapping(
        request: HttpServletRequest,
        @RequestParam("auth_code") authCode: String,
        @RequestParam("enabled") enabledRaw: String,
    ): ResponseEntity<String> {
        val user = request.getPrincipal()!!
        val enabled = enabledRaw.toBooleanStrictOrNull()
            ?: return bad("enabled must be true or false.", "validation")

        sensitiveAuthService.verifyOtp(authCode).let {
            if (it.rejected) return unauthenticated(it.error, "invalid-code")
            if (it.hasError) return internal(it.error)
        }

        settingService.set_contentBaseUrlForUnauthenticated(user, enabled).let {
            if (it.rejected) return bad(it.error)
            if (it.isNotSuccessful) return internal(it.errorOrNull ?: "Failed to update unauthenticated content URL setting.")
            return ok()
        }
    }
}
