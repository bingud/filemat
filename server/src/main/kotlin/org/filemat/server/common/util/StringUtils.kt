package org.filemat.server.common.util

import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

object StringUtils {

    private val secureRandom = SecureRandom()

    private val charPool: List<Char> = ('a'..'z') + ('A'..'Z') + ('0'..'9')
    private val uppercaseCharPool: List<Char> = ('A'..'Z').toList()

    fun randomString(length: Int) = (1..length)
        .map { secureRandom.nextInt(charPool.size).let { charPool[it] } }
        .joinToString("")

    fun randomLetterString(length: Int) = (1..length)
        .map { secureRandom.nextInt(uppercaseCharPool.size).let { uppercaseCharPool[it] } }
        .joinToString("")

    /**
     * An e-mail address as it is stored and looked up: trimmed, the domain lowercased, the rest as typed.
     * Domains ignore case; the part before the `@` is the mail server's to read, so dots and `+tags` stay.
     */
    fun normalizeEmail(email: String): String {
        val trimmed = email.trim()
        val at = trimmed.lastIndexOf('@')
        if (at < 0) return trimmed
        return trimmed.substring(0, at + 1) + trimmed.substring(at + 1).lowercase(java.util.Locale.ROOT)
    }

    /**
     * How admin user creation rewrote addresses in older versions: dots dropped for Gmail, `+tags` dropped for every domain.
     * Only for finding accounts made that way at login, since their owners were given the address as typed.
     */
    fun legacyRewrittenEmail(email: String): String {
        val domain = email.substringAfter("@")
        val local = email.substringBefore("@")

        val dots = if (domain.contains("googlemail") || domain.contains("gmail")) {
            local.replace(".", "")
        } else local

        val plus = if (dots.contains("+")) {
            dots.substringBefore("+")
        } else dots

        return "$plus@$domain"
    }

    fun measureByteSize(text: String): Long {
        return StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text)).limit().toLong()
    }
}

fun plural(text: String, count: Int) = if (count == 1) text else text + "s"
