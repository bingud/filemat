package org.filemat.server.common.util

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime

/**
 * A download is never waited for, and fails instead of mixing old and new bytes when the file is edited in place under it
 */
class ChangeDetectingInputStreamTest {

    @TempDir
    lateinit var tempDir: Path

    private val old = "0123456789abcdef".toByteArray()

    /** A download of [file] that looks at it every 4 bytes, after its first 4 bytes are read */
    private fun startDownload(file: Path): Pair<ChangeDetectingInputStream, ByteArray> {
        val stream = ChangeDetectingInputStream(Files.newInputStream(file), file, expectedBytes = Files.size(file), checkEveryBytes = 4)
        val first = stream.readNBytes(4)
        return stream to first
    }

    @Test
    fun `a file nobody changes is read whole`() {
        val file = Files.write(tempDir.resolve("a.bin"), old)
        val (stream, first) = startDownload(file)

        stream.use { assertArrayEquals(old, first + it.readAllBytes()) }
    }

    @Test
    fun `a download fails when the file is edited in place under it, before it is complete`() {
        val file = Files.write(tempDir.resolve("a.bin"), old)
        val (stream, _) = startDownload(file)

        // Like the text editor: the same file, written over
        Files.write(file, "FEDCBA9876543210".toByteArray(), StandardOpenOption.WRITE)
        Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 10_000))

        stream.use { assertThrows(IOException::class.java) { it.readAllBytes() } }
    }

    @Test
    // Windows itself refuses to swap a file onto one that is open, so there an overwrite during a download answers "in use"
    @DisabledOnOs(OS.WINDOWS)
    fun `a download of a file that is replaced meanwhile finishes with the old file`() {
        val file = Files.write(tempDir.resolve("a.bin"), old)
        val (stream, first) = startDownload(file)

        // Like an overwrite by upload: a new file takes the path, the open one stays as it was
        val replacement = Files.write(tempDir.resolve("new.bin"), "a different, longer file".toByteArray())
        Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)

        stream.use { assertArrayEquals(old, first + it.readAllBytes()) }
    }

    @Test
    fun `a download of a file that is deleted meanwhile finishes with the old file`() {
        val file = Files.write(tempDir.resolve("a.bin"), old)
        val (stream, first) = startDownload(file)

        Files.delete(file)

        stream.use { assertArrayEquals(old, first + it.readAllBytes()) }
    }
}
