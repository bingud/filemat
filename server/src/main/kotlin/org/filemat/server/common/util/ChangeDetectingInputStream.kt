package org.filemat.server.common.util

import org.filemat.server.config.platform.FileIdentity
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * Reads a file for a download, and fails when the file is changed in place while it is read, so a download never arrives
 * complete with old and new bytes mixed. Nothing waits for the download: an edit, a replace or a delete go ahead at once.
 *
 * A file that is replaced (a new file swapped onto its path) or deleted meanwhile is no change for the download: the open file is
 * the old one, which is read to its end. Only the same file with another size or modification time is.
 *
 * The file is looked at every [checkEveryBytes], and before the bytes that complete [expectedBytes] are returned.
 * When it can't be looked at when the stream starts, nothing is checked.
 */
class ChangeDetectingInputStream(
    input: InputStream,
    private val path: Path,
    private val expectedBytes: Long,
    private val checkEveryBytes: Long = DEFAULT_CHECK_EVERY_BYTES,
) : FilterInputStream(input) {

    private data class Stamp(val key: String?, val size: Long, val modified: FileTime)

    private val start: Stamp? = stampOf(path)
    private var isWatching = start != null
    private var readBytes = 0L
    private var nextCheck = checkEveryBytes

    override fun read(): Int {
        val byte = super.read()
        if (byte >= 0) afterRead(1)
        return byte
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val count = super.read(b, off, len)
        if (count > 0) afterRead(count)
        return count
    }

    private fun afterRead(count: Int) {
        readBytes += count
        if (!isWatching) return
        if (readBytes < nextCheck && readBytes < expectedBytes) return
        nextCheck = readBytes + checkEveryBytes

        val now = stampOf(path)
        // Replaced or deleted: what is read is the old file, whole
        if (now == null || now.key != start?.key) {
            isWatching = false
            return
        }
        if (now != start) throw IOException("The file was changed while it was downloaded.")
    }

    private fun stampOf(path: Path): Stamp? = runCatching {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        Stamp(key = FileIdentity.fileKey(path), size = attributes.size(), modified = attributes.lastModifiedTime())
    }.getOrNull()

    companion object {
        const val DEFAULT_CHECK_EVERY_BYTES = 4L * 1024 * 1024
    }
}
