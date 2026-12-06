package org.filemat.server.module.file.controller

import jakarta.servlet.http.HttpServletRequest
import org.filemat.server.common.util.realIp
import org.filemat.server.common.util.RateLimitId
import org.filemat.server.common.util.RateLimiter
import kotlinx.serialization.json.Json
import org.filemat.server.common.util.JsonNonNull
import org.filemat.server.common.util.RateLimitedLog
import org.filemat.server.common.util.controller.AController
import org.filemat.server.common.util.decodeFromStringOrNull
import org.filemat.server.common.util.getPrincipal
import org.filemat.server.config.auth.Cors
import org.filemat.server.config.auth.Unauthenticated
import org.filemat.server.config.platform.LinkInspector
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.file.service.file.FileService
import org.filemat.server.module.file.service.file.ThumbnailService
import org.filemat.server.module.file.service.file.media.FfmpegBusyException
import org.filemat.server.module.log.model.LogType
import org.filemat.server.module.log.service.LogService
import org.filemat.server.module.user.model.UserAction
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files

@RestController
@RequestMapping("/v1/file")
class FileUtilController(
    private val fileService: FileService,
    private val thumbnailService: ThumbnailService,
    private val logService: LogService,
    private val rateLimiter: RateLimiter,
) : AController() {

    /**
     * Large thumbnails are neither stored in the disk cache nor the service worker cache,
     * so the browser's own cache is allowed to keep them for a while. The `modified` query
     * parameter changes the URL when the file changes.
     */
    // A preview that failed for a file the operating system denies the server's account
    private val unreadableMessage = "Missing permission to read file."

    private fun HttpHeaders.applyLargeThumbnailCacheControl(targetSize: Int) {
        if (targetSize <= ThumbnailService.MAX_CACHED_THUMBNAIL_SIZE) return
        set(HttpHeaders.CACHE_CONTROL, "private, max-age=86400")
    }

    @Unauthenticated
    @Cors
    @GetMapping("/image-thumbnail")
    fun imageThumbnailMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
        @RequestParam("size", required = false) rawSize: String?,
        @RequestParam("shareToken", required = false) shareToken: String?,
    ): ResponseEntity<*> {
        if (shareToken != null) {
            val ip = request.realIp()
            rateLimiter.consume(RateLimitId.SHARED_FILE_ACCESS, ip).let { if (!it.isAllowed) return rateLimited(it.millisUntilRefill) }
        }
        val principal = request.getPrincipal()
        // Before the path is looked at, so the answer doesn't tell whether it exists
        if (shareToken == null && principal == null) return streamUnauthenticated("Unauthenticated")
        val path = FilePath.of(rawPath)
        val targetSize = rawSize?.toIntOrNull()?.coerceIn(1, ThumbnailService.MAX_THUMBNAIL_SIZE) ?: 100
        val ignorePermissions = shareToken != null

        val canonicalPathResult = fileService.resolvePathWithOptionalShare(path, shareToken, user = principal)
        val canonicalPath = canonicalPathResult.let {
            if (it.notFound) return streamBad("This file was not found.", "")
            if (it.rejected) return streamBad(it.error, "")
            if (it.isNotSuccessful) return streamInternal(it.error, "")
            it.value
        }

        val meta = fileService.getMetadata(principal, canonicalPath, true, ignorePermissions = ignorePermissions).let {
            if (it.isForbidden) return streamForbidden(it.error)
            if (it.notFound) return streamBad("This file was not found.", "")
            if (it.rejected) return streamBad(it.error, "")
            if (it.isNotSuccessful) return streamInternal(it.errorOrNull ?: "Failed to get file metadata to generate a preview.")
            it.value
        }

        if (LinkInspector.isNotStoredLocally(canonicalPath.path)) return streamBad("No preview for this file.", "")
        // A pipe or device would make the reader wait forever, so only a file with data is opened, as for its content
        if (!LinkInspector.isRegularFile(canonicalPath.path)) return streamBad("No preview for this file.", "")

        val filename = path.filename + "_${targetSize}p.jpg"
        val cd = ContentDisposition.inline()
            .filename(filename, StandardCharsets.UTF_8)
            .build()

        val headers = HttpHeaders().apply {
            set(HttpHeaders.CONTENT_DISPOSITION, cd.toString())
            applyLargeThumbnailCacheControl(targetSize)
        }

        val baos = ByteArrayOutputStream(512 * 1024)
        try {
            thumbnailService.streamImageThumbnail(
                canonicalPath = canonicalPath,
                targetSize = targetSize,
                modifiedDate = meta.modifiedDate,
                fileSize = meta.size,
                inputStreamProvider = {
                    val fileContentResult = fileService.getFileContent(
                        principal,
                        path,
                        existingCanonicalPath = canonicalPath,
                        ignorePermissions = ignorePermissions
                    )
                    if (fileContentResult.isNotSuccessful) {
                        throw Exception(fileContentResult.errorOrNull ?: "Cannot access file content")
                    }
                    fileContentResult.value
                },
                outputStream = baos,
            )
        } catch (e: FfmpegBusyException) {
            return streamUnavailable(FfmpegBusyException.MESSAGE)
        } catch (e: Exception) {
            if (!Files.isReadable(canonicalPath.path)) return streamForbidden(unreadableMessage)
            RateLimitedLog.ifDue("file_util_image_thumbnail") {
                logService.error(
                    type = LogType.SYSTEM,
                    action = UserAction.NONE,
                    description = "Image thumbnail generation failed.",
                    message = e.stackTraceToString(),
                )
            }
            return streamInternal("Error generating thumbnail", "")
        }

        val bytes = baos.toByteArray()
        if (bytes.isEmpty()) {
            RateLimitedLog.ifDue("file_util_image_thumbnail_empty") {
                logService.error(
                    type = LogType.SYSTEM,
                    action = UserAction.NONE,
                    description = "Image thumbnail generation produced no bytes.",
                    message = "",
                )
            }
            return streamInternal("Error generating thumbnail", "")
        }

        return ResponseEntity.ok()
            .headers(headers)
            .contentLength(bytes.size.toLong())
            .contentType(MediaType.IMAGE_JPEG)
            .body(bytes)
    }

    @Unauthenticated
    @Cors
    @GetMapping("/video-preview")
    fun videoPreviewMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
        @RequestParam("size", required = false) rawSize: String?,
        @RequestParam("shareToken", required = false) shareToken: String?,
    ): ResponseEntity<*> {
        if (shareToken != null) {
            val ip = request.realIp()
            rateLimiter.consume(RateLimitId.SHARED_FILE_ACCESS, ip).let { if (!it.isAllowed) return rateLimited(it.millisUntilRefill) }
        }
        val principal = request.getPrincipal()
        // Before the path is looked at, so the answer doesn't tell whether it exists
        if (shareToken == null && principal == null) return streamUnauthenticated("Unauthenticated")
        val path = FilePath.of(rawPath)
        val targetSize = rawSize?.toIntOrNull()?.coerceIn(1, ThumbnailService.MAX_THUMBNAIL_SIZE) ?: 100

        val canonicalPathResult = fileService.resolvePathWithOptionalShare(path, shareToken, user = principal)
        val canonicalPath = canonicalPathResult.let {
            if (it.notFound) return streamBad("This file was not found.", "")
            if (it.rejected) return streamBad(it.error, "")
            if (it.isNotSuccessful) return streamInternal(it.error, "")
            it.value
        }

        val ignorePermissions = shareToken != null
        fileService.isAllowedToAccessFile(
            user = principal,
            canonicalPath = canonicalPath,
            ignorePermissions = ignorePermissions,
        ).let {
            if (it.hasError) return streamInternal(it.error, "")
            if (it.isNotSuccessful) return streamBad(it.errorOrNull ?: "Cannot access this file.", "")
        }

        if (LinkInspector.isNotStoredLocally(canonicalPath.path)) return streamBad("No preview for this file.", "")
        // A pipe or device would make the reader wait forever, so only a file with data is opened, as for its content
        if (!LinkInspector.isRegularFile(canonicalPath.path)) return streamBad("No preview for this file.", "")

        val videoFile = canonicalPath.path.toFile()
        val modifiedDate = videoFile.lastModified()
        val fileSize = videoFile.length()

        val filename = path.filename + "_preview.jpg"
        val cd = ContentDisposition.inline()
            .filename(filename, StandardCharsets.UTF_8)
            .build()

        val headers = HttpHeaders().apply {
            set(HttpHeaders.CONTENT_DISPOSITION, cd.toString())
            applyLargeThumbnailCacheControl(targetSize)
        }

        val baos = ByteArrayOutputStream(512 * 1024)
        try {
            thumbnailService.streamVideoPreview(
                canonicalPath = canonicalPath,
                targetSize = targetSize,
                modifiedDate = modifiedDate,
                fileSize = fileSize,
                outputStream = baos,
            )
        } catch (e: FfmpegBusyException) {
            return streamUnavailable(FfmpegBusyException.MESSAGE)
        } catch (e: Exception) {
            if (!Files.isReadable(canonicalPath.path)) return streamForbidden(unreadableMessage)
            RateLimitedLog.ifDue("file_util_video_preview") {
                logService.error(
                    type = LogType.SYSTEM,
                    action = UserAction.NONE,
                    description = "Video preview generation failed.",
                    message = e.stackTraceToString(),
                )
            }
            return streamInternal("Error generating video preview", "")
        }

        val bytes = baos.toByteArray()
        if (bytes.isEmpty()) {
            RateLimitedLog.ifDue("file_util_video_preview_empty") {
                logService.error(
                    type = LogType.SYSTEM,
                    action = UserAction.NONE,
                    description = "Video preview generation produced no bytes.",
                    message = "",
                )
            }
            return streamInternal("Error generating video preview", "")
        }

        return ResponseEntity.ok()
            .headers(headers)
            .contentLength(bytes.size.toLong())
            .contentType(MediaType.IMAGE_JPEG)
            .body(bytes)
    }

    @Unauthenticated
    @Cors
    @GetMapping("/content-metadata")
    fun contentMetadataMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
        @RequestParam("shareToken", required = false) shareToken: String?,
    ): ResponseEntity<String> {
        if (shareToken != null) {
            val ip = request.realIp()
            rateLimiter.consume(RateLimitId.SHARED_FILE_ACCESS, ip).let { if (!it.isAllowed) return rateLimited(it.millisUntilRefill) }
        }
        val principal = request.getPrincipal()
        // Before the path is looked at, so the answer doesn't tell whether it exists
        if (shareToken == null && principal == null) return unauthenticated("Unauthenticated", "")
        val path = FilePath.of(rawPath)

        return fileService.getContentMetadata(principal, path, shareToken).let {
            if (it.notFound) return notFound("This file was not found.")
            if (it.rejected) return bad(it.error)
            if (it.hasError) return internal(it.error)
            ok(JsonNonNull.encodeToString(it.value))
        }
    }

    @Unauthenticated
    @Cors
    @PostMapping("/content-metadata-batch")
    fun contentMetadataBatchMapping(
        request: HttpServletRequest,
        @RequestParam("paths") rawPathList: String,
        @RequestParam("shareToken", required = false) shareToken: String?,
    ): ResponseEntity<String> {
        if (shareToken != null) {
            val ip = request.realIp()
            rateLimiter.consume(RateLimitId.SHARED_FILE_ACCESS, ip).let { if (!it.isAllowed) return rateLimited(it.millisUntilRefill) }
        }
        val principal = request.getPrincipal()
        // Before the paths are looked at, so the answer doesn't tell whether they exist
        if (shareToken == null && principal == null) return unauthenticated("Unauthenticated", "")
        // A share link's visitor is anonymous, and each path can start an FFmpeg probe for one unit of the rate limit
        val maxPaths = if (principal == null) MAX_ANONYMOUS_BATCH_PATHS else MAX_BATCH_PATHS
        val paths = Json.decodeFromStringOrNull<List<String>>(rawPathList)
            ?.take(maxPaths)
            ?.map { FilePath.of(it) }
            ?: return bad("Parameter 'paths' is invalid.")

        val result = fileService.getContentMetadataBatch(principal, paths, shareToken)
        return ok(JsonNonNull.encodeToString(result))
    }

    companion object {
        // Paths per batch for a logged-in user
        const val MAX_BATCH_PATHS = 2500
        // Paths per batch for a share link's anonymous visitor. The web asks for 100 at a time.
        const val MAX_ANONYMOUS_BATCH_PATHS = 150
    }
}
