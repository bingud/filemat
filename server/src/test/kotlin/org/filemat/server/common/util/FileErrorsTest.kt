package org.filemat.server.common.util

import org.filemat.server.config.platform.WindowsNative
import org.filemat.server.testutil.setReadOnly
import org.filemat.server.testutil.withFileOpen
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

class FileErrorsTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `other errors are not files in use`() {
        assertFalse(FileErrors.isInUse(AccessDeniedException("a")))
        assertFalse(FileErrors.isInUse(NoSuchFileException("a")))
        assertFalse(FileErrors.isInUse(IllegalStateException("a")))
        assertFalse(FileErrors.isInUse(FileSystemException("a", null, "Some other reason")))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a write refused by Windows is a denied write`() {
        // What FileChannel throws for a write that Controlled folder access refuses, in the system's language
        val message = WindowsNative.errorMessage(5)?.trim()
        assertTrue(message != null)

        assertTrue(FileErrors.isWriteDenied(IOException(message)))
        assertFalse(FileErrors.isWriteDenied(AccessDeniedException("a")))
        assertFalse(FileErrors.isWriteDenied(IOException("Some other reason")))
        assertFalse(FileErrors.isWriteDenied(FileErrors.lockViolation(tempDir)))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `writes are never taken as denied on Linux`() {
        assertFalse(FileErrors.isWriteDenied(IOException("Permission denied")))
    }

    @Test
    fun `other errors are not retried`() {
        var calls = 0
        assertThrows<NoSuchFileException> {
            FileErrors.retryWhenInUse {
                calls++
                throw NoSuchFileException("a")
            }
        }
        assertEquals(1, calls)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a file another program has open is in use`() {
        val file = Files.writeString(tempDir.resolve("a.txt"), "x")

        val error = withFileOpen(file) { runCatching { Files.delete(file) }.exceptionOrNull() }

        assertTrue(error != null && FileErrors.isInUse(error), "Got $error")
        assertEquals(FileFailure.IN_USE, error?.let { FileErrors.failureOf(it, file) })
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a delete is retried until the other program closes the file`() {
        val file = Files.writeString(tempDir.resolve("a.txt"), "x")
        val stream = FileInputStream(file.toFile())
        var calls = 0

        FileErrors.retryWhenInUse {
            calls++
            // The other program closes the file after the first try failed, not after some time
            if (calls == 2) stream.close()
            Files.delete(file)
        }

        assertEquals(2, calls)
        assertFalse(Files.exists(file))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `retries give up after three tries`() {
        val file = Files.writeString(tempDir.resolve("a.txt"), "x")
        var calls = 0

        withFileOpen(file) {
            assertThrows<FileSystemException> {
                FileErrors.retryWhenInUse {
                    calls++
                    Files.delete(file)
                }
            }
        }

        assertEquals(4, calls)
        assertTrue(Files.exists(file))
    }

    @Test
    fun `retries of one operation stop at its budget`() {
        val callsPerFile = IntArray(10)

        val startedAt = System.nanoTime()
        FileErrors.withRetryBudget(totalMs = 250) {
            for (file in callsPerFile.indices) {
                assertThrows<IOException> {
                    FileErrors.retryWhenInUse({ true }) {
                        callsPerFile[file]++
                        throw IOException("in use")
                    }
                }
            }
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        // The first file takes the whole budget (two waits), every later file fails at once
        assertEquals(3, callsPerFile[0])
        assertEquals(List(9) { 1 }, callsPerFile.drop(1))
        assertTrue(elapsedMs < 1_000, "Took $elapsedMs ms")
    }

    @Test
    fun `retries are not capped outside a budget and the budget ends with the operation`() {
        FileErrors.withRetryBudget(totalMs = 0) {
            var calls = 0
            assertThrows<IOException> { FileErrors.retryWhenInUse({ true }) { calls++; throw IOException("in use") } }
            assertEquals(1, calls)
        }

        var calls = 0
        assertThrows<IOException> { FileErrors.retryWhenInUse({ true }) { calls++; throw IOException("in use") } }
        assertEquals(4, calls)
    }

    @Test
    fun `a nested budget keeps the outer one`() {
        var calls = 0
        FileErrors.withRetryBudget(totalMs = 0) {
            FileErrors.withRetryBudget(totalMs = 10_000) {
                assertThrows<IOException> { FileErrors.retryWhenInUse({ true }) { calls++; throw IOException("in use") } }
            }
        }
        assertEquals(1, calls)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a read-only file fails to delete as read-only`() {
        val file = Files.writeString(tempDir.resolve("a.txt"), "x")
        setReadOnly(file)

        val error = runCatching { Files.delete(file) }.exceptionOrNull()

        assertTrue(error is AccessDeniedException, "Got $error")
        assertEquals(FileFailure.READ_ONLY, error?.let { FileErrors.failureOf(it, file) })
        assertTrue(Files.exists(file))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `folders are never read-only`() {
        val folder = Files.createDirectory(tempDir.resolve("folder"))
        setReadOnly(folder)

        assertFalse(FileErrors.isReadOnlyFile(folder))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `nothing is read-only on Linux`() {
        val file = Files.writeString(tempDir.resolve("a.txt"), "x")

        assertFalse(FileErrors.isReadOnlyFile(file))
        assertFalse(FileErrors.isReadOnly(AccessDeniedException(file.toString()), file))
    }

    @Test
    fun `a single file reports only its reason`() {
        val inUse = FileFailures().apply { add(FileFailure.IN_USE) }.toResult<Unit>("1 items could not be deleted.", isSingleFile = true)
        assertTrue(inUse.isConflict)
        assertEquals("File is in use.", inUse.error)

        val readOnly = FileFailures().apply { add(FileFailure.READ_ONLY) }.toResult<Unit>("1 items could not be deleted.", isSingleFile = true)
        assertTrue(readOnly.rejected)
        assertFalse(readOnly.isConflict)
        assertEquals("File is read-only.", readOnly.error)
    }

    @Test
    fun `a folder reports how many items failed and why`() {
        val failures = FileFailures().apply {
            add(FileFailure.READ_ONLY)
            add(FileFailure.IN_USE)
            add(FileFailure.READ_ONLY)
        }

        val result = failures.toResult<Unit>("3 items could not be deleted.")

        assertTrue(result.isConflict)
        assertEquals("3 items could not be deleted. Read-only files were left in place. Some files are in use by another program.", result.error)
    }

    @Test
    fun `failures without a known reason are errors as before`() {
        val result = FileFailures().apply { add(null) }.toResult<Unit>("2 items could not be deleted.", isSingleFile = true)

        assertTrue(result.hasError)
        assertEquals("2 items could not be deleted.", result.error)
    }

    @Test
    fun `a file the system refuses reports the permission message`() {
        val single = FileFailures().apply { add(FileFailure.COPY_DENIED) }.toResult<Unit>(failedItemsSummary(1, "copied"), isSingleFile = true)
        assertTrue(single.rejected)
        assertEquals("Missing permission to copy file.", single.error)

        // Last, where the web finds it to add the Windows hint
        val folder = FileFailures().apply {
            add(FileFailure.DELETE_DENIED)
            add(FileFailure.READ_ONLY)
        }.toResult<Unit>(failedItemsSummary(2, "deleted"))
        assertEquals("2 items could not be deleted. Read-only files were left in place. Missing permission to delete file.", folder.error)
    }

    @Test
    fun `access denied is found when suppressed`() {
        val wrapped = java.io.IOException("x").apply { addSuppressed(AccessDeniedException("a")) }
        assertTrue(FileErrors.isAccessDenied(AccessDeniedException("a")))
        assertTrue(FileErrors.isAccessDenied(wrapped))
        assertFalse(FileErrors.isAccessDenied(java.io.IOException("x")))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `not found for a new file in a folder that exists is a blocked create`() {
        val target = tempDir.resolve("new.txt")
        val existing = Files.writeString(tempDir.resolve("a.txt"), "x")

        // What Controlled folder access gives for a new file or folder
        assertTrue(FileErrors.isCreateBlocked(NoSuchFileException(target.toString()), target))
        assertTrue(FileErrors.isCreateBlocked(NoSuchFileException(target.toString())))
        assertTrue(FileErrors.isCopyBlocked(NoSuchFileException(existing.toString(), target.toString(), null), existing, target))

        // A folder that is really missing, a source that is gone, a file that exists, or another error
        val inMissingFolder = tempDir.resolve("missing").resolve("new.txt")
        assertFalse(FileErrors.isCreateBlocked(NoSuchFileException(inMissingFolder.toString()), inMissingFolder))
        assertFalse(FileErrors.isCopyBlocked(NoSuchFileException("gone"), tempDir.resolve("gone.txt"), target))
        assertFalse(FileErrors.isCreateBlocked(NoSuchFileException(existing.toString()), existing))
        assertFalse(FileErrors.isCreateBlocked(AccessDeniedException(target.toString()), target))
        assertFalse(FileErrors.isCreateBlocked(NoSuchFileException(null as String?)))
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun `a create is never taken as blocked on other systems`() {
        val target = tempDir.resolve("new.txt")
        assertFalse(FileErrors.isCreateBlocked(NoSuchFileException(target.toString()), target))
    }

    @Test
    fun `the summary counts items in the singular and plural`() {
        assertEquals("1 item could not be copied.", failedItemsSummary(1, "copied"))
        assertEquals("3 items could not be deleted.", failedItemsSummary(3, "deleted"))
    }
}
