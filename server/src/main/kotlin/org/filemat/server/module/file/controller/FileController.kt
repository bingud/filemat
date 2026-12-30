package org.filemat.server.module.file.controller

import jakarta.servlet.http.HttpServletRequest
import org.filemat.server.common.util.RateLimitId
import org.filemat.server.common.util.RateLimiter
import jakarta.servlet.http.HttpServletResponse
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import org.filemat.server.common.model.Result
import org.filemat.server.common.util.*
import org.filemat.server.common.util.controller.AController
import org.filemat.server.config.Props
import org.filemat.server.config.auth.Cors
import org.filemat.server.config.auth.Unauthenticated
import org.filemat.server.config.platform.PathPolicy
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.file.model.FullFileMetadata
import org.filemat.server.module.file.service.file.FileService
import org.filemat.server.module.file.service.file.component.FileContentService
import org.filemat.server.module.file.service.filesystem.FilesystemService
import org.filemat.server.module.file.service.FileLockService
import org.filemat.server.module.file.service.LockType
import org.filemat.server.module.file.service.TusService
import org.filemat.server.module.user.model.UserAction
import org.springframework.http.*
import org.springframework.web.bind.annotation.*
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Instant
import java.util.zip.Deflater
import java.util.zip.ZipOutputStream
import kotlin.io.path.pathString
import kotlin.time.Duration.Companion.milliseconds


@RestController
@RequestMapping("/v1/file")
class FileController(
    private val fileService: FileService,
    private val tusService: TusService,
    private val filesystemService: FilesystemService,
    private val fileLockService: FileLockService,
    private val rateLimiter: RateLimiter,
) : AController() {

    @PostMapping("/create-blank")
    fun createBlankFileMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
    ): ResponseEntity<String> {
        val user = request.getPrincipal()!!
        val path = FilePath.of(rawPath)

        fileService.createBlankFile(user, path).let {
            if (it.rejected) return bad(it.error)
            if (it.isNotSuccessful) return internal(it.error)
            val serialized = Json.encodeToString(it.value)
            return ok(serialized)
        }
    }

    @Unauthenticated
    @PostMapping("/search", produces = [ "application/x-ndjson" ])
    fun searchFilesMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
        @RequestParam("shareToken") shareToken: String?,
        @RequestParam("text") text: String,
    ): ResponseEntity<StreamingResponseBody> {
        val user = request.getPrincipal()
        // Unauthenticated only for share links. Without one, search is for signed-in users like every other file endpoint.
        if (shareToken != null) {
            val ip = request.realIp()
            rateLimiter.consume(RateLimitId.SHARED_FILE_ACCESS, ip).let { if (!it.isAllowed) return streamRateLimited(it.millisUntilRefill) }
        } else {
            if (user == null) return streamUnauthenticated("Unauthenticated")
            rateLimiter.consume(RateLimitId.FILE_SEARCH, user.userId.toString()).let { if (!it.isAllowed) return streamRateLimited(it.millisUntilRefill) }
        }
        val path = FilePath.of(rawPath)

        val resolvedPath = fileService.resolvePathWithOptionalShare(path, shareToken, user = user).let {
            if (it.notFound) return streamBad("This file was not found.")
            if (it.rejected) return streamBad(it.error)
            if (it.hasError) return streamInternal(it.error)
            it.value
        }

        val resultFlow: Flow<Result<FullFileMetadata>> = fileService.searchFiles(
            user = user,
            canonicalPath = resolvedPath,
            text = text,
            userAction = UserAction.SEARCH_FILE,
            isShared = shareToken != null,
            shareRelativePath = if (shareToken != null) path else null,
            shareToken = shareToken,
        ).let {
            if (it.hasError) return streamInternal(it.error)
            if (it.isNotSuccessful) return streamBad(it.errorOrNull ?: "This file was not found.")
            it.value
        }

        val body = StreamingResponseBody { out ->
            out.bufferedWriter().use { writer ->
                runBlocking {
                    // Start Heartbeat (runs concurrently)
                    val heartbeatJob = launch(Dispatchers.IO) {
                        while (isActive) { // Checks for cancellation
                            delay(8_000.milliseconds)
                            synchronized(writer) {
                                writer.write("\n")
                                writer.flush()
                            }
                        }
                    }

                    try {
                        // Collect the Flow (blocks runBlocking until done)
                        resultFlow.collect { result ->
                            if (result.isSuccessful) {
                                synchronized(writer) {
                                    writer.write(JsonNonNull.encodeToString(result.value))
                                    writer.write("\n")
                                    writer.flush()
                                }
                            }
                        }
                    } finally {
                        // Stop heartbeat when collection finishes
                        heartbeatJob.cancelAndJoin()
                    }
                }
            }
        }

        return streamOk(body)
    }

    @PostMapping("/edit")
    fun editFileMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
        @RequestParam("content") newContent: String,
    ): ResponseEntity<String> {
        val user = request.getPrincipal()!!
        val path = FilePath.of(rawPath)

        fileService.editFile(user = user, rawPath = path, newContent = newContent)
            .let {
                if (it.hasError) return internal(it.error)
                if (it.notFound) return bad("This file does not exist.")
                if (it.isConflict) return conflict(it.error, "in-use")
                if (it.isForbidden) return forbidden(it.error)
                if (it.rejected) return bad(it.error)

                val result = it.value
                val json = json {
                    put("modifiedDate", result.modifiedDate)
                    put("size", result.size)
                }
                return ok(json)
            }
    }

    @PostMapping("/all-shared")
    fun getAllSharedFilesMapping(
        request: HttpServletRequest,
        @RequestParam("getAll") rawGetAll: String
    ): ResponseEntity<String> {
        val principal = request.getPrincipal()!!
        val getAll = rawGetAll.toBooleanStrictOrNull() ?: return bad("Parameter 'getAll' is invalid (should be true or false).")

        val result = fileService.getSharedFileList(principal, getAll, UserAction.GET_FILE_SHARES).let {
            if (it.hasError) return internal(it.error, "")
            if (it.rejected) return bad(it.error)
            it.value
        }
        val serialized = JsonNonNull.encodeToString(result)

        return ok(serialized)
    }

    /**
     * The shares whose file is gone, which `/all-shared` can't list
     */
    @PostMapping("/missing-shares")
    fun getMissingSharesMapping(
        request: HttpServletRequest,
        @RequestParam("getAll") rawGetAll: String
    ): ResponseEntity<String> {
        val principal = request.getPrincipal()!!
        val getAll = rawGetAll.toBooleanStrictOrNull() ?: return bad("Parameter 'getAll' is invalid (should be true or false).")

        val result = fileService.getMissingSharedFiles(principal, getAll, UserAction.GET_FILE_SHARES).let {
            if (it.hasError) return internal(it.error, "")
            if (it.rejected) return bad(it.error)
            it.value
        }
        return ok(JsonNonNull.encodeToString(result))
    }

    @PostMapping("/all-permitted")
    fun getAllPermittedFilesMapping(
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val principal = request.getPrincipal()!!

        val result = fileService.getPermittedFileList(principal).let {
            if (it.hasError) return internal(it.error, "")
            it.value
        }
        val serialized = JsonNonNull.encodeToString(result)

        return ok(serialized)
    }

    @Unauthenticated
    @PostMapping("/last-modified-date")
    fun getFileLastModifiedDateMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
        @RequestParam("shareToken", required = false) shareToken: String?
    ): ResponseEntity<String> {
        if (shareToken != null) {
            val ip = request.realIp()
            rateLimiter.consume(RateLimitId.SHARED_FILE_ACCESS, ip).let { if (!it.isAllowed) return rateLimited(it.millisUntilRefill) }
        }
        val principal = request.getPrincipal()
        // Before the path is looked at, so the answer doesn't tell whether it exists
        if (shareToken == null && principal == null) return unauthenticated("Unauthenticated", "")
        val path = FilePath.of(rawPath)

        val resolvedPath = fileService.resolvePathWithOptionalShare(path, shareToken, user = principal).let {
            if (it.notFound) return bad("This file was not found.")
            if (it.rejected) return bad(it.error)
            if (it.hasError) return internal(it.error)
            it.value
        }

        return fileLockService.tryWithLock(resolvedPath.path, LockType.READ) {
            fileService.getMetadata(
                principal,
                resolvedPath,
                isPathCanonical = shareToken != null,
                ignorePermissions = shareToken != null,
            ).let {
                if (it.notFound) return@tryWithLock notFound()
                if (it.isForbidden) return@tryWithLock forbidden(it.error)
                if (it.hasError) return@tryWithLock internal(it.error, "")
                if (it.isNotSuccessful) return@tryWithLock bad(it.error, "")
                return@tryWithLock ok(it.value.modifiedDate.toString())
            }
        }.onFailure { bad("This file is currently being modified.") }
    }

    @PostMapping("/copy")
    fun copyFileMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
        @RequestParam("newPath") rawNewPath: String,
    ): ResponseEntity<String> {
        val user = request.getPrincipal()!!
        val path = FilePath.of(rawPath)
        val newPath = FilePath.of(rawNewPath)

        fileService.copyFile(
            user = user,
            rawPath = path,
            rawDestinationPath = newPath
        ).let {
            if (it.notFound) return notFound()
            if (it.isConflict) return conflict(it.error, "in-use")
            if (it.rejected) return bad(it.error, "")
            if (it.hasError) return internal(it.error, "")
            return ok(JsonNonNull.encodeToString(it.value))
        }
    }

    @PostMapping("/move")
    fun moveFileMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
        @RequestParam("newPath") rawNewPath: String,
    ): ResponseEntity<String> {
        val user = request.getPrincipal()!!
        val path = FilePath.of(rawPath)
        val newPath = FilePath.of(rawNewPath)

        fileService.moveFile(user = user, rawPath = path, rawNewPath = newPath).let {
            if (it.notFound) return notFound()
            if (it.isConflict) return conflict(it.error, "in-use")
            if (it.rejected) return bad(it.error, "")
            if (it.hasError) return internal(it.error, "")
            return ok("ok")
        }
    }

    @PostMapping("/move-multiple")
    fun moveMultipleFileMapping(
        request: HttpServletRequest,
        @RequestParam("newParent") rawNewParent: String,
        @RequestParam("paths") rawPathList: String,
    ): ResponseEntity<String> {
        val user = request.getPrincipal()!!
        val paths = Json.decodeFromStringOrNull<List<String>>(rawPathList)?.map { FilePath.of(it) }
            ?: return bad("Invalid list of file paths to move.", "validation")
        val newParentPath = FilePath.of(rawNewParent)

        fileService.moveMultipleFiles(user = user, paths, newParentPath).let {
            if (it.notFound) return notFound()
            if (it.rejected) return bad(it.error, "")
            if (it.hasError) return internal(it.error, "")

            // The moved paths as given, and each failed one with why, like delete-list
            return ok(Json.encodeToString(it.value))
        }
    }

    @PostMapping("/delete-list")
    fun deleteFileMapping(
        request: HttpServletRequest,
        @RequestParam("pathList") rawList: String
    ): ResponseEntity<String> {
        val user = request.getPrincipal()!!
        val stringList = rawList.parseJsonOrNull<List<String>>()
            ?: return bad("List of file paths is invalid.", "validation")
        val pathList = stringList.map { FilePath.of(it) }

        fileService.deleteFiles(user, pathList).let {
            return ok(Json.encodeToString(it))
        }
    }

    @RequestMapping(value = ["/upload", "/upload/{uploadId}"], method = [RequestMethod.OPTIONS, RequestMethod.POST, RequestMethod.HEAD, RequestMethod.PATCH, RequestMethod.DELETE])
    fun handleTusRequest(
        request: HttpServletRequest,
        response: HttpServletResponse,
        @PathVariable("uploadId", required = false) uploadId: String?
    ) {
        tusService.handleTusUpload(
            request = request,
            response = response,
        )
    }

    /**
     * Returns stream of content of a file
     *
     * Optionally returns a byte range
     */
    @Unauthenticated
    @Cors
    @RequestMapping("/content")
    fun streamFileContentMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
        @RequestParam("shareToken", required = false) shareToken: String?,
        @RequestParam("download", required = false) rawDownload: String?,
    ): ResponseEntity<StreamingResponseBody> {
        if (shareToken != null) {
            val ip = request.realIp()
            rateLimiter.consume(RateLimitId.SHARED_FILE_ACCESS, ip).let { if (!it.isAllowed) return streamRateLimited(it.millisUntilRefill) }
        }
        val principal = request.getPrincipal()
        // Before the path is looked at, so the answer doesn't tell whether it exists
        if (shareToken == null && principal == null) return streamUnauthenticated("Unauthenticated")
        val path = FilePath.of(rawPath)
        val rawRangeHeader: String? = request.getHeader("Range")

        val canonicalPath = fileService.resolvePathWithOptionalShare(path, shareToken = shareToken, user = principal).let {
            if (it.notFound) return streamNotFound()
            // An expired share password login
            if (it.rejected) return streamBad(it.error, "")
            if (it.isNotSuccessful) {
                return streamInternal(it.error, "")
            }
            it.value
        }
        // Access is checked before the file is read at all
        fileService.isAllowedToAccessFile(principal, canonicalPath, ignorePermissions = shareToken != null).let {
            if (it.hasError) return streamInternal(it.error, "")
            if (it.isNotSuccessful) return streamBad(it.error, "")
        }
        val fileSize = filesystemService.getSize(canonicalPath).let {
            if (it.notFound) return streamBad("This file was not found.", "")
            if (it.isNotSuccessful) return streamInternal(it.error, "")
            it.value
        }

        val download = rawDownload?.toBooleanStrictOrNull() == true
        val range = if (rawRangeHeader != null) {
            val parsed = parseRangeHeaderToLongRange(rawRangeHeader, length = fileSize)
                ?: return streamResponse("Invalid byte range.", HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value())
            if (!download && isOpenEndedByteRange(rawRangeHeader)) {
                val cappedEnd = minOf(parsed.last, parsed.first + OPEN_ENDED_RANGE_LIMIT_BYTES - 1)
                parsed.first..cappedEnd
            } else parsed
        } else null

        // Get the file content
        val inputStream = fileService.getFileContent(
            principal,
            path,
            existingCanonicalPath = canonicalPath,
            range = range,
            ignorePermissions = shareToken != null
        ).let {
            if (it.notFound) return streamBad("This file was not found.", "")
            if (it.isForbidden) return streamForbidden(it.error)
            if (it.rejected && it.error == FileContentService.RANGE_PAST_END) {
                return streamResponse(it.error, HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value())
            }
            if (it.rejected) return streamBad(it.error, "")
            if (it.isNotSuccessful) return streamInternal(it.error, "")
            BufferedInputStream(it.value)
        }

        // A single-file share is requested as `/`, which has no name, so the shared file's own name is used
        val namedPath = if (path.path.fileName == null) canonicalPath else path
        val filename = namedPath.filename

        // Get mimetype from either byte stream or filename extension
        val mimeType = if (range == null) {
            // Mark the stream at the beginning
            inputStream.mark(4096)

            // Guess the MIME type using Apache Tika
            // A download also goes by the name, because browsers change the saved file's extension to match the type.
            // The bytes alone make an APK or a DOCX a ZIP. The name is only used when its type is a subtype of what the bytes show.
            val type = (if (download) tika.detect(inputStream, filename) else tika.detect(inputStream))
                ?: MediaType.APPLICATION_OCTET_STREAM_VALUE

            // Reset to the beginning after reading
            inputStream.reset()
            type
        } else tika.detect(namedPath.pathString)
        val servedType = if (download) mimeType else inlineSafeMimeType(mimeType)

        // Add byte stream to response
        val responseBody = StreamingResponseBody { outputStream ->
            inputStream.use { stream ->
                val buffer = ByteArray(8192)
                var bytesRead: Int
                while (stream.read(buffer).also { bytesRead = it } != -1) {
                    outputStream.write(buffer, 0, bytesRead)
                    outputStream.flush()
                }
            }
        }

        val encodedFilename = URLEncoder.encode(filename, StandardCharsets.UTF_8)
            .replace("+", "%20")
        val disposition = if (download) "attachment" else "inline"

        // Construct response headers
        val headers = HttpHeaders().apply {
            set(HttpHeaders.ACCEPT_RANGES, "bytes")
            set(HttpHeaders.CACHE_CONTROL, "private, no-store")
            set(HttpHeaders.CONTENT_DISPOSITION, "$disposition; filename*=UTF-8''$encodedFilename")
            // The browser must not guess a type that runs scripts from the bytes
            set("X-Content-Type-Options", "nosniff")

            if (range != null) {
                set(HttpHeaders.CONTENT_RANGE, "bytes ${range.first}-${range.last}/${fileSize}")
                set(HttpHeaders.CONTENT_LENGTH, ((range.last - range.first) + 1).toString())
            } else {
                set(HttpHeaders.CONTENT_LENGTH, fileSize.toString())
            }
        }

        val response = if (range == null) ResponseEntity.ok() else ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
        return response
            .headers(headers)
            .contentType(MediaType.parseMediaType(servedType))
            .body(responseBody)
    }

    /**
     * Returns a stream of ZIP file of multiple selected files
     */
    @Unauthenticated
    @Cors
    @PostMapping("/zip-multiple-content")
    fun streamMultipleContentZipMapping(
        request: HttpServletRequest,
        @RequestParam("pathList") rawPathList: String,
        @RequestParam("shareToken", required = false) shareToken: String?,
    ): ResponseEntity<StreamingResponseBody> {
        if (shareToken != null) {
            val ip = request.realIp()
            rateLimiter.consume(RateLimitId.SHARED_FILE_ACCESS, ip).let { if (!it.isAllowed) return streamRateLimited(it.millisUntilRefill) }
        }
        val principal = request.getPrincipal()
        val pathStrings = rawPathList.parseJsonOrNull<List<String>>()
            ?: return streamBad("List of file paths is invalid.", "validation")
        val paths = pathStrings.map { FilePath.of(it) }

        val responseBody = StreamingResponseBody { out: OutputStream ->
            ZipOutputStream(out).use { zip: ZipOutputStream ->
                zip.setLevel(Deflater.NO_COMPRESSION)
                paths.forEach { path ->
                    val zipRootName: Path? = path.path.fileName
                    fileService.addFileToZip(zip, path, zipRootName, principal, shareToken)
                }
            }
        }

        val filename = "${Props.appName.lowercase()}-download-${formatUnixToFilename(Instant.now())}.zip"
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"$filename\"")
            .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .body(responseBody)
    }

}

private const val OPEN_ENDED_RANGE_LIMIT_BYTES = 30L * 1024 * 1024

/** `bytes=start-`. A suffix range (`bytes=-n`) and a range with an end are left alone. */
private fun isOpenEndedByteRange(rangeHeader: String): Boolean {
    if (!rangeHeader.startsWith("bytes=")) return false
    val value = rangeHeader.removePrefix("bytes=").trim()
    val dash = value.indexOf('-')
    if (dash <= 0) return false
    return value.substring(dash + 1).isBlank()
}
























/**
 * Types a browser runs scripts in when it opens them (HTML, XML with XHTML or XSLT inside, SVG).
 * Opened inline from the app's own origin, such a file could act as the user who opened it.
 */
private val scriptCapableTypes = setOf("text/html", "application/xhtml+xml", "text/xml", "application/xml", "text/xsl", "image/svg+xml")

/**
 * The type to serve a file inline as: [mimeType], or `text/plain` for a type that can run scripts (see [scriptCapableTypes]),
 * so the raw text shows instead of a page. Downloads keep their type.
 */
internal fun inlineSafeMimeType(mimeType: String): String {
    val base = mimeType.substringBefore(';').trim().lowercase()
    val isScriptCapable = base in scriptCapableTypes || base.endsWith("+xml")
    return if (isScriptCapable) "text/plain;charset=UTF-8" else mimeType
}
