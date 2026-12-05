package org.filemat.server.common.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * `Range` headers of file downloads and media players (RFC 9110 14.1.2). A wrong range sends wrong bytes: a video
 * that seeks to the wrong place, a resumed download with a hole in it.
 */
class RangeHeaderTest {

    private val length = 10L

    @Test
    fun `ranges inside the file give exactly those bytes`() {
        val cases = mapOf(
            "bytes=0-0" to 0L..0L,
            "bytes=2-5" to 2L..5L,
            "bytes=0-9" to 0L..9L,
            "bytes=9-9" to 9L..9L,
            "bytes=5-" to 5L..9L,
            "bytes= 3 - 4" to 3L..4L,
        )
        cases.forEach { (header, range) -> assertEquals(range, parseRangeHeaderToLongRange(header, length), header) }
    }

    @Test
    fun `an end past the file is cut to the last byte`() {
        assertEquals(0L..9L, parseRangeHeaderToLongRange("bytes=0-1000", length))
        assertEquals(4L..9L, parseRangeHeaderToLongRange("bytes=4-10", length))
    }

    @Test
    fun `a suffix range gives the last bytes, and the whole file when it is as long or longer`() {
        val cases = mapOf(
            "bytes=-1" to 9L..9L,
            "bytes=-3" to 7L..9L,
            "bytes=-9" to 1L..9L,
            "bytes=-10" to 0L..9L,
            "bytes=-11" to 0L..9L,
            "bytes=-1000" to 0L..9L,
        )
        cases.forEach { (header, range) -> assertEquals(range, parseRangeHeaderToLongRange(header, length), header) }
    }

    @Test
    fun `impossible or malformed ranges give no range`() {
        val headers = listOf(
            "bytes=10-", "bytes=10-12", "bytes=5-2", "bytes=-0", "bytes=-", "bytes=", "items=0-1", "bytes=a-b", "bytes=1-x",
            "bytes=-1-2", "bytes=1-2,4-5", "bytes=-5-", "0-1", "",
        )
        headers.forEach { header -> assertEquals(null, parseRangeHeaderToLongRange(header, length), header) }
    }

    @Test
    fun `an empty file has no ranges`() {
        listOf("bytes=0-0", "bytes=0-", "bytes=-1").forEach { assertEquals(null, parseRangeHeaderToLongRange(it, 0), it) }
    }
}
