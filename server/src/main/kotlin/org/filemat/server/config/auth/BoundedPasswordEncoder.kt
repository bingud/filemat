package org.filemat.server.config.auth

import org.springframework.security.crypto.password.PasswordEncoder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * A password hash is refused because every hashing slot stayed taken. Answered with 429.
 */
class PasswordHashBusyException : RuntimeException(MESSAGE) {
    companion object {
        const val MESSAGE = "The server is busy checking other passwords. Try again in a moment."
    }
}

/**
 * Runs at most [permits] hashes of [delegate] at once. Each Argon2 hash takes 64 MB, and without a cap a few
 * hundred parallel logins exhaust the heap. A hash waits up to [waitMs] for a slot, then fails with [PasswordHashBusyException].
 */
class BoundedPasswordEncoder(
    private val delegate: PasswordEncoder,
    permits: Int,
    private val waitMs: Long = 5_000,
) : PasswordEncoder {
    private val slots = Semaphore(permits, true)

    override fun encode(rawPassword: CharSequence?): String = bounded { delegate.encode(rawPassword) }

    override fun matches(rawPassword: CharSequence?, encodedPassword: String?): Boolean = bounded { delegate.matches(rawPassword, encodedPassword) }

    override fun upgradeEncoding(encodedPassword: String?): Boolean = delegate.upgradeEncoding(encodedPassword)

    private fun <T> bounded(hash: () -> T): T {
        if (!slots.tryAcquire(waitMs, TimeUnit.MILLISECONDS)) throw PasswordHashBusyException()
        try {
            return hash()
        } finally {
            slots.release()
        }
    }

    companion object {
        /** One slot per processor, 2 to 4: 128 to 256 MB of hashing memory at most */
        fun defaultPermits() = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    }
}
