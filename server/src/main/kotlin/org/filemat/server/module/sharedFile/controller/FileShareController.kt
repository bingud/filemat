package org.filemat.server.module.sharedFile.controller

import jakarta.servlet.http.HttpServletRequest
import org.filemat.server.common.util.RateLimitId
import org.filemat.server.common.util.RateLimiter
import kotlinx.serialization.json.Json
import org.filemat.server.common.util.controller.AController
import org.filemat.server.common.util.getPrincipal
import org.filemat.server.common.util.parseUlidOrNull
import org.filemat.server.common.util.realIp
import org.filemat.server.config.auth.Unauthenticated
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.sharedFile.service.FileShareService
import org.filemat.server.module.user.model.UserAction
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/v1/file/share")
class FileShareController(
    private val fileShareService: FileShareService,
    private val rateLimiter: RateLimiter,
) : AController() {

    @Unauthenticated
    @PostMapping("/login")
    fun loginToSharedFileMapping(
        request: HttpServletRequest,
        @RequestParam("shareId") shareId: String,
        @RequestParam("password") password: String,
    ): ResponseEntity<String> {
        val principal = request.getPrincipal()
        val ip = request.realIp()

        fileShareService.login(shareId, password, principal, ip, UserAction.SHARED_FILE_LOGIN)
            .let {
                if (it.rejected) return bad(it.error)
                if (it.hasError) return internal(it.error)
                return ok(it.value)
            }
    }

    @Unauthenticated
    @PostMapping("/get-metadata")
    fun getFileShareMetadataMapping(
        request: HttpServletRequest,
        @RequestParam("shareToken") shareToken: String,
    ): ResponseEntity<String> {
        val ip = request.realIp()
        rateLimiter.consume(RateLimitId.SHARED_FILE_PROBE, ip).let { if (!it.isAllowed) return rateLimited(it.millisUntilRefill) }

        fileShareService.getMetadata(shareToken, UserAction.GET_FILE_SHARE_METADATA).let {
            if (it.notFound) return notFound("This shared file was not found.")
            if (it.rejected) return bad(it.error)
            if (it.isNotSuccessful) return internal(it.error)
            val serialized = Json.encodeToString(it.value)
            return ok(serialized)
        }
    }

    @Unauthenticated
    @PostMapping("/get-password-status")
    fun getSharedFilePasswordStatusMapping(
        request: HttpServletRequest,
        @RequestParam("shareId") shareId: String,
    ): ResponseEntity<String> {
        val ip = request.realIp()
        rateLimiter.consume(RateLimitId.SHARED_FILE_PROBE, ip).let { if (!it.isAllowed) return rateLimited(it.millisUntilRefill) }

        fileShareService.getPasswordStatus(shareId, UserAction.GET_SHARED_FILE).let {
            if (it.notFound) return ok("false")
            if (it.isNotSuccessful) return internal(it.error)
            val status = it.value
            return ok(status.toString())
        }
    }

    @PostMapping("/delete")
    fun deleteFileShareMapping(
        request: HttpServletRequest,
        @RequestParam("entityId") rawEntityId: String,
        @RequestParam("shareId") shareId: String,
    ): ResponseEntity<String> {
        val principal = request.getPrincipal()!!

        val entityId = parseUlidOrNull(rawEntityId)
            ?: return bad("File ID is invalid.")

        fileShareService.deleteShare(
            principal = principal,
            entityId = entityId,
            shareId = shareId,
            userAction = UserAction.DELETE_FILE_SHARE
        ).let {
            if (it.notFound) return bad("This file was not found.")
            if (it.rejected) return bad(it.error)
            if (it.hasError) return internal(it.error)
        }

        return ok("ok")
    }

    @PostMapping("/get")
    fun getFileSharesMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
    ): ResponseEntity<String> {
        val principal = request.getPrincipal()!!
        val path = FilePath.of(rawPath)

        val shares = fileShareService.getSharesByPath(principal, path).let {
            if (it.hasError) return internal(it.error)
            if (it.rejected) return bad(it.error)
            if (it.notFound) return bad("This file was not found.")
            it.value
        }

        val serialized = Json.encodeToString(shares)
        return ok(serialized)
    }

    @PostMapping("/create")
    fun createFileShareMapping(
        request: HttpServletRequest,
        @RequestParam("path") rawPath: String,
        @RequestParam("sharePath", required = false) rawSharePath: String?,
        @RequestParam("password", required = false) rawPassword: String?,
        @RequestParam("maxAge", required = false) rawMaxAge: String?,
        @RequestParam("plain", required = false) rawPlain: String?,
    ): ResponseEntity<String> {
        val principal = request.getPrincipal()!!

        val path = FilePath.of(rawPath)
        // The typed name is only a prefix; a random part makes the link unguessable, unless the sharer asks for a plain link
        val plain = rawPlain == "true"
        val sharePath = FileShareService.newShareId(rawSharePath, plain).let {
            if (it.isNotSuccessful) return bad(it.error)
            it.value
        }
        val maxAge = rawMaxAge?.toLongOrNull()

        val share = fileShareService.createShare(
            principal = principal,
            rawPath = path,
            sharePath = sharePath,
            rawPassword = rawPassword,
            maxAge = maxAge
        ).let {
            if (it.notFound) return bad("This file was not found.")
            if (it.rejected) return bad(it.error)
            if (it.hasError) return internal(it.error)
            it.value
        }

        val serialized = Json.encodeToString(share)
        return ok(serialized)
    }
}