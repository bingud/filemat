package org.filemat.server.common.util.controller

import org.filemat.server.common.util.formatMillisecondsToReadableTime
import org.springframework.http.ResponseEntity
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody
import java.io.OutputStream

abstract class AController {

    fun ok(): ResponseEntity<String> = ResponseEntity.ok("ok")

    fun <T> ok(body: T): ResponseEntity<T> = ResponseEntity.ok(body)

    fun bad(body: String, error: String): ResponseEntity<String> = ResponseEntity.badRequest().body(ErrorResponse(body, error).serialize())
    fun bad(body: String): ResponseEntity<String> = ResponseEntity.badRequest().body(ErrorResponse(body, "").serialize())
    fun notFound(body: String? = null): ResponseEntity<String> = ResponseEntity.status(404).body(ErrorResponse(body ?: "", "").serialize())
    fun conflict(body: String, error: String = ""): ResponseEntity<String> = ResponseEntity.status(409).body(ErrorResponse(body, error).serialize())
    fun unauthenticated(body: String, error: String): ResponseEntity<String> = ResponseEntity.status(401).body(ErrorResponse(body, error).serialize())
    fun unauthenticated(body: String): ResponseEntity<String> = ResponseEntity.status(401).body(ErrorResponse(body, "").serialize())
    fun internal(body: String, error: String): ResponseEntity<String> = ResponseEntity.internalServerError().body(ErrorResponse(body, error).serialize())
    fun internal(body: String): ResponseEntity<String> = ResponseEntity.internalServerError().body(ErrorResponse(body, "").serialize())
    fun tooManyRequests(body: String): ResponseEntity<String> = ResponseEntity.status(429).body(ErrorResponse(body, "busy").serialize())
    fun unavailable(body: String): ResponseEntity<String> = ResponseEntity.status(503).body(ErrorResponse(body, "").serialize())

    fun forbidden(body: String, error: String): ResponseEntity<String> = ResponseEntity.status(403).body(ErrorResponse(body, error).serialize())
    fun forbidden(body: String): ResponseEntity<String> = ResponseEntity.status(403).body(ErrorResponse(body, "").serialize())

    fun rateLimited(millisUntilRefill: Long): ResponseEntity<String> =
        ResponseEntity.status(429).body(ErrorResponse("Too many requests. Try again in ${formatMillisecondsToReadableTime(millisUntilRefill)}", "ratelimit").serialize())

    fun streamRateLimited(millisUntilRefill: Long) =
        streamResponse(ErrorResponse("Too many requests. Try again in ${formatMillisecondsToReadableTime(millisUntilRefill)}", "ratelimit").serialize(), 429)

    fun streamBad(body: String, error: String = "") = streamResponse(ErrorResponse(body, error).serialize(), 400)
    fun streamForbidden(body: String, error: String = "") = streamResponse(ErrorResponse(body, error).serialize(), 403)
    fun streamNotFound() = ResponseEntity.status(404).build<StreamingResponseBody>()
    fun streamUnauthenticated(body: String, error: String = "") = streamResponse(ErrorResponse(body, error).serialize(), 401)
    fun streamInternal(body: String, error: String = "") = streamResponse(ErrorResponse(body, error).serialize(), 500)
    fun streamUnavailable(body: String, error: String = "") = streamResponse(ErrorResponse(body, error).serialize(), 503)
    fun streamOk(body: StreamingResponseBody): ResponseEntity<StreamingResponseBody> = ResponseEntity.ok().body(body)

    fun streamResponse(body: String, status: Int): ResponseEntity<StreamingResponseBody> {
        val streamBody = StreamingResponseBody { outputStream: OutputStream ->
            outputStream.write(body.toByteArray())
        }
        return ResponseEntity.status(status).body(streamBody)
    }
}