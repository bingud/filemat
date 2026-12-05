package org.filemat.server.common.util

import jakarta.mail.internet.InternetAddress

object Validator {

    fun email(e: String): String? {
        val valid = runCatching {
            InternetAddress(e).apply { validate() }
            true
        }.getOrElse { false }

        if (!valid) return "Email is invalid."
        return null
    }

    /**
     * A new or changed username: ASCII letters, digits, `-` and `_`, like the web, so `аdmin` (Cyrillic а) can't pass for `admin`.
     * [existing] is for a login: names made before this rule may have any letters, and still log in.
     */
    fun username(u: String, existing: Boolean = false): String? {
        if (u.isBlank()) return "Username is blank."
        if (u.length > 48) return "Username is too long."

        u.forEach { c ->
            val allowed = if (existing) c.isLetterOrDigit() else (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9')
            if (!allowed && c != '-' && c != '_') return "Username contains invalid characters."
        }

        return null
    }

    fun password(p: String?): String? {
        if (p.isNullOrBlank()) return "Password is blank."
        if (p.length < 4) return "Password is too short."
        if (p.length > 256) return "Password is too long."

        return null
    }

    fun roleName(s: String): String? {
        if (s.isBlank()) return "Role name is blank."
        if (s.length > 128) return "Role name is too long."
        return null
    }

    fun totp(s: String?): String? {
        if (s.isNullOrBlank()) return "2FA code is blank."
        if (s.length != 6) return "2FA code must be 6 digits long."
        if (s.any { !it.isDigit() }) return "2FA code must be 6 digits."
        return null
    }
}