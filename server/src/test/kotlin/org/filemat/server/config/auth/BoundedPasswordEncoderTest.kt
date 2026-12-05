package org.filemat.server.config.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.security.crypto.password.PasswordEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class BoundedPasswordEncoderTest {

    /** Hashes block until [release] opens, so a test can hold every slot */
    private class SlowEncoder : PasswordEncoder {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        override fun encode(rawPassword: CharSequence?): String {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            return "hash:$rawPassword"
        }
        override fun matches(rawPassword: CharSequence?, encodedPassword: String?) = encode(rawPassword) == encodedPassword
    }

    @Test
    fun `a hash is refused while every slot stays taken`() {
        val slow = SlowEncoder()
        val encoder = BoundedPasswordEncoder(slow, permits = 1, waitMs = 50)
        val first = thread { encoder.encode("a") }
        assertTrue(slow.started.await(5, TimeUnit.SECONDS))

        assertThrows<PasswordHashBusyException> { encoder.encode("b") }
        assertThrows<PasswordHashBusyException> { encoder.matches("b", "hash:b") }

        slow.release.countDown()
        first.join()
        // The slot is free again
        assertEquals("hash:c", encoder.encode("c"))
        assertTrue(encoder.matches("c", "hash:c"))
    }

    @Test
    fun `a failed hash gives its slot back`() {
        val failing = object : PasswordEncoder {
            override fun encode(rawPassword: CharSequence?): String = throw IllegalStateException("boom")
            override fun matches(rawPassword: CharSequence?, encodedPassword: String?) = false
        }
        val encoder = BoundedPasswordEncoder(failing, permits = 1, waitMs = 50)

        repeat(3) { assertThrows<IllegalStateException> { encoder.encode("a") } }
    }

    @Test
    fun `there are 2 to 4 slots`() {
        assertTrue(BoundedPasswordEncoder.defaultPermits() in 2..4)
    }
}
