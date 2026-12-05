package org.filemat.server.common.util

import com.atlassian.onetime.core.TOTPGenerator
import com.atlassian.onetime.model.TOTPSecret
import com.atlassian.onetime.service.DefaultTOTPService
import com.github.f4b6a3.ulid.Ulid
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap


object TotpUtil {

    val totpService = DefaultTOTPService()
    val generator = TOTPGenerator()

    /** The time step of the newest code each user had accepted. A code at or before it is refused. */
    private val lastUsedStep = ConcurrentHashMap<Ulid, Long>()

    /**
     * Verifies a TOTP with 1 step tolerance
     */
    fun verify(secret: TOTPSecret, totp: String, now: Instant = Instant.now()): Boolean = matchingStep(secret, totp, now) != null

    /**
     * Verifies a TOTP with 1 step tolerance, and only once: a code [userId] had accepted, or an older one, is refused,
     * so a code seen by someone else can't be used again while it's still valid.
     * Kept in memory: after a restart the last code works once more until it expires (90 s at most).
     */
    fun verifyOnce(secret: TOTPSecret, totp: String, userId: Ulid, now: Instant = Instant.now()): Boolean {
        val step = matchingStep(secret, totp, now) ?: return false
        var accepted = false
        lastUsedStep.compute(userId) { _, last ->
            if (last != null && last >= step) {
                last
            } else {
                accepted = true
                step
            }
        }
        return accepted
    }

    /** The time step of [totp] among the previous, current and next code, or null when it is none of them */
    private fun matchingStep(secret: TOTPSecret, totp: String, now: Instant): Long? {
        val stepSeconds = generator.timeStepSeconds.toLong()
        val current = (now.epochSecond - generator.startTime) / stepSeconds
        return (current - 1..current + 1).firstOrNull { step ->
            val time = Instant.ofEpochSecond(generator.startTime + step * stepSeconds)
            val code = TOTPGenerator(clock = Clock.fixed(time, ZoneOffset.UTC)).generateCurrent(secret).value
            code == totp
        }
    }

    internal fun forgetUsedCodes() = lastUsedStep.clear()
}
