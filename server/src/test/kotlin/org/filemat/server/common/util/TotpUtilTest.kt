package org.filemat.server.common.util

import com.atlassian.onetime.model.TOTPSecret
import com.github.f4b6a3.ulid.UlidCreator
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Verifies the 2FA code check: the current code and one step either side are accepted, nothing else. */
class TotpUtilTest {

    private val secret = TOTPSecret.fromBase32EncodedString("JBSWY3DPEHPK3PXP")
    private val otherSecret = TOTPSecret.fromBase32EncodedString("GEZDGNBVGY3TQOJQ")

    private fun codes(secret: TOTPSecret, past: Int, future: Int) =
        TotpUtil.generator.generate(secret, delaySteps = past, futureSteps = future).map { it.value }.toSet()

    @Test
    fun `current code is accepted`() {
        val current = TotpUtil.generator.generateCurrent(secret).value

        assertTrue(TotpUtil.verify(secret, current))
    }

    @Test
    fun `codes one step before and after the current one are accepted for clock drift`() {
        val allowed = codes(secret, past = 1, future = 1)

        assertTrue(allowed.size >= 2)
        allowed.forEach { assertTrue(TotpUtil.verify(secret, it), "Expected $it to be accepted") }
    }

    @Test
    fun `codes two or more steps away are rejected`() {
        val tooFar = codes(secret, past = 3, future = 3) - codes(secret, past = 1, future = 1)

        assertTrue(tooFar.isNotEmpty())
        tooFar.forEach { assertFalse(TotpUtil.verify(secret, it), "Expected $it to be rejected") }
    }

    @Test
    fun `code generated for another secret is rejected`() {
        val foreign = codes(otherSecret, past = 1, future = 1) - codes(secret, past = 1, future = 1)

        assertTrue(foreign.isNotEmpty())
        foreign.forEach { assertFalse(TotpUtil.verify(secret, it)) }
    }

    @Test
    fun `malformed codes are rejected`() {
        listOf("", " ", "12345", "1234567", "abcdef").forEach {
            assertFalse(TotpUtil.verify(secret, it), "Expected '$it' to be rejected")
        }
    }

    @BeforeEach
    fun forget() = TotpUtil.forgetUsedCodes()

    private fun codeAt(time: Instant) =
        com.atlassian.onetime.core.TOTPGenerator(clock = java.time.Clock.fixed(time, java.time.ZoneOffset.UTC)).generateCurrent(secret).value

    @Test
    fun `a code works once per user`() {
        val user = UlidCreator.getUlid()
        val now = Instant.now()
        val code = codeAt(now)

        assertTrue(TotpUtil.verifyOnce(secret, code, user, now))
        assertFalse(TotpUtil.verifyOnce(secret, code, user, now), "the same code again")
        assertFalse(TotpUtil.verifyOnce(secret, code, user, now.plusSeconds(30)), "still valid for clock drift, but used")
        // Another user's codes are their own
        assertTrue(TotpUtil.verifyOnce(secret, code, UlidCreator.getUlid(), now))
    }

    @Test
    fun `after a code, an older one is refused and the next one works`() {
        val user = UlidCreator.getUlid()
        val now = Instant.now()

        assertTrue(TotpUtil.verifyOnce(secret, codeAt(now), user, now))
        assertFalse(TotpUtil.verifyOnce(secret, codeAt(now.minusSeconds(30)), user, now))
        assertTrue(TotpUtil.verifyOnce(secret, codeAt(now.plusSeconds(30)), user, now.plusSeconds(30)))
    }
}
