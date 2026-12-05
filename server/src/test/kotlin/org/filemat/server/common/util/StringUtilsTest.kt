package org.filemat.server.common.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Field
import java.security.SecureRandom

class StringUtilsTest {

    @Test
    fun `randomString returns a string of the requested length from the expected character pool`() {
        val result = StringUtils.randomString(32)
        assertEquals(32, result.length)
        assertTrue(result.all { it.isLetterOrDigit() })
    }

    @Test
    fun `randomString does not repeat across calls`() {
        val first = StringUtils.randomString(32)
        val second = StringUtils.randomString(32)
        assertNotEquals(first, second)
    }

    @Test
    fun `an address is stored as typed, with only the domain lowercased`() {
        assertEquals("John.Doe+news@example.com", StringUtils.normalizeEmail("  John.Doe+news@Example.COM "))
        assertEquals("john.doe@gmail.com", StringUtils.normalizeEmail("john.doe@gmail.com"))
        assertEquals("a+b@googlemail.com", StringUtils.normalizeEmail("a+b@GoogleMail.com"))
        // A quoted part before the domain may hold an @ of its own; only the last one starts the domain
        assertEquals("\"x@Y\"@host.org", StringUtils.normalizeEmail("\"x@Y\"@HOST.org"))
        assertEquals("not-an-address", StringUtils.normalizeEmail(" not-an-address "))
    }

    @Test
    fun `the old rewrite drops Gmail dots and plus tags, for finding accounts made with it`() {
        assertEquals("johndoe@gmail.com", StringUtils.legacyRewrittenEmail("john.doe@gmail.com"))
        assertEquals("a@example.com", StringUtils.legacyRewrittenEmail("a+tag@example.com"))
        assertEquals("first.last@example.com", StringUtils.legacyRewrittenEmail("first.last@example.com"))
    }
}
