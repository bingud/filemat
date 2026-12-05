package org.filemat.server.module.file.service

import org.filemat.server.testutil.createCaseSensitiveFolder
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Assertions.assertEquals
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class FileLockServiceTest {

    private val service = FileLockService(waitMillis = 0)

    @TempDir
    lateinit var dir: Path

    /**
     * Tries a lock on another thread, because the locks are reentrant for the thread that holds them
     */
    private fun canLockElsewhere(path: Path, type: LockType = LockType.WRITE, checkChildren: Boolean = false): Boolean {
        var successful = false
        thread {
            val lock = service.getLock(path, type, checkChildren)
            successful = lock.successful
            lock.unlock()
        }.join()
        return successful
    }

    @Test
    fun `a write lock blocks the same path and its children`() {
        val lock = service.getLock(dir.resolve("a"), LockType.WRITE)

        assertFalse(canLockElsewhere(dir.resolve("a")))
        assertFalse(canLockElsewhere(dir.resolve("a").resolve("b"), LockType.READ))
        assertTrue(canLockElsewhere(dir.resolve("ab")))

        lock.unlock()
        assertTrue(canLockElsewhere(dir.resolve("a")))
    }

    @Test
    fun `read locks are shared`() {
        val lock = service.getLock(dir.resolve("a"), LockType.READ)

        assertTrue(canLockElsewhere(dir.resolve("a"), LockType.READ))
        assertFalse(canLockElsewhere(dir.resolve("a")))

        lock.unlock()
    }

    @Test
    fun `checkChildren finds locked children by whole segments`() {
        val lock = service.getLock(dir.resolve("a").resolve("b"), LockType.READ)

        assertFalse(canLockElsewhere(dir.resolve("a"), checkChildren = true))
        assertTrue(canLockElsewhere(dir.resolve("a"), checkChildren = false))
        assertTrue(canLockElsewhere(dir.resolve("a").resolve("bc"), checkChildren = true))

        lock.unlock()
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `names that differ in case share a lock in a normal Windows folder`() {
        val lock = service.getLock(dir.resolve("file.txt"), LockType.WRITE)

        assertFalse(canLockElsewhere(dir.resolve("FILE.TXT")))

        lock.unlock()
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `names that differ in case have separate locks in a case-sensitive folder`() {
        val folder = createCaseSensitiveFolder(dir, "proj")
        val lock = service.getLock(folder.resolve("file.txt"), LockType.WRITE)

        assertTrue(canLockElsewhere(folder.resolve("FILE.TXT")))
        assertFalse(canLockElsewhere(dir.resolve("PROJ").resolve("file.txt")))

        lock.unlock()
    }

    // A lock that another thread holds is waited for, up to waitMillis

    /**
     * Holds a [type] lock on [path] on another thread until the returned function is called
     */
    private fun holdElsewhere(locks: FileLockService, path: Path, type: LockType): () -> Unit {
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = thread {
            val lock = locks.getLock(path, type)
            assertTrue(lock.successful)
            locked.countDown()
            release.await()
            lock.unlock()
        }
        assertTrue(locked.await(5, TimeUnit.SECONDS))
        return {
            release.countDown()
            holder.join()
        }
    }

    private fun millisOf(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return (System.nanoTime() - start) / 1_000_000
    }

    @Test
    fun `a write waits for a listing's read lock on its folder to end`() {
        val locks = FileLockService(waitMillis = 5_000)
        val release = holdElsewhere(locks, dir.resolve("folder"), LockType.READ)
        val releaser = thread {
            Thread.sleep(200)
            release()
        }

        var lock: FileLock? = null
        val waited = millisOf { lock = locks.getLock(dir.resolve("folder").resolve("upload.bin"), LockType.WRITE) }
        releaser.join()

        assertTrue(lock!!.successful)
        assertTrue(waited in 150..4_000, "waited $waited ms")
        lock!!.unlock()
    }

    @Test
    fun `a read waits for a write to end`() {
        val locks = FileLockService(waitMillis = 5_000)
        val release = holdElsewhere(locks, dir.resolve("a.txt"), LockType.WRITE)
        val releaser = thread {
            Thread.sleep(100)
            release()
        }

        val lock = locks.getLock(dir.resolve("a.txt"), LockType.READ)
        releaser.join()

        assertTrue(lock.successful)
        lock.unlock()
    }

    @Test
    fun `a lock that stays taken is given up after the wait`() {
        val locks = FileLockService(waitMillis = 300)
        val release = holdElsewhere(locks, dir.resolve("folder"), LockType.READ)
        try {
            var lock: FileLock? = null
            val waited = millisOf { lock = locks.getLock(dir.resolve("folder").resolve("a.txt"), LockType.WRITE) }

            assertFalse(lock!!.successful)
            assertTrue(waited in 250..3_000, "waited $waited ms")
        } finally {
            release()
        }
        // Nothing is left behind: the folder and the file can be locked again
        assertTrue(locks.getLock(dir.resolve("folder"), LockType.WRITE, checkChildren = true).also { it.unlock() }.successful)
    }

    @Test
    fun `a conflict with a lock this thread holds is not waited for`() {
        val locks = FileLockService(waitMillis = 10_000)
        val folderLock = locks.getLock(dir.resolve("folder"), LockType.READ)
        val fileLock = locks.getLock(dir.resolve("a.txt"), LockType.READ)

        var child: FileLock? = null
        var same: FileLock? = null
        var parent: FileLock? = null
        val waited = millisOf {
            child = locks.getLock(dir.resolve("folder").resolve("b.txt"), LockType.WRITE)
            same = locks.getLock(dir.resolve("a.txt"), LockType.WRITE)
            parent = locks.getLock(dir, LockType.WRITE, checkChildren = true)
        }

        assertFalse(child!!.successful)
        assertFalse(same!!.successful)
        assertFalse(parent!!.successful)
        assertTrue(waited < 2_000, "waited $waited ms")
        folderLock.unlock()
        fileLock.unlock()
    }

    @Test
    fun `several paths are locked all at once or not at all while waiting`() {
        val locks = FileLockService(waitMillis = 5_000)
        val first = dir.resolve("source.txt")
        val second = dir.resolve("dest.txt")
        val release = holdElsewhere(locks, second, LockType.WRITE)
        val ran = AtomicBoolean(false)
        val mover = thread {
            locks.tryWithLock(listOf(first, second), LockType.WRITE) { ran.set(true) }.onFailure { }
        }

        // While the mover waits for the second path, it doesn't keep the first one
        Thread.sleep(100)
        assertFalse(ran.get())
        val firstLock = locks.getLock(first, LockType.WRITE)
        assertTrue(firstLock.successful)
        firstLock.unlock()

        release()
        mover.join(5_000)
        assertTrue(ran.get())
    }

    @Test
    fun `callers that lock the same paths in the opposite order never block each other for good`() {
        val locks = FileLockService(waitMillis = 5_000)
        val a = dir.resolve("a")
        val b = dir.resolve("b")
        val succeeded = AtomicInteger()
        val workers = listOf(listOf(a, b), listOf(b, a)).map { order ->
            thread {
                repeat(200) {
                    locks.tryWithLock(order, LockType.WRITE) { succeeded.incrementAndGet() }.onFailure { 0 }
                }
            }
        }
        workers.forEach { it.join(30_000) }

        assertEquals(400, succeeded.get())
    }

    @Test
    fun `writes in a folder that is listed again and again get through`() {
        val locks = FileLockService(waitMillis = 2_000)
        val folder = dir.resolve("folder")
        val stop = AtomicBoolean(false)
        // Two clients list the folder all the time, each listing holding its read lock for a few milliseconds
        val listers = (1..2).map {
            thread {
                while (!stop.get()) {
                    val lock = locks.getLock(folder, LockType.READ)
                    if (lock.successful) {
                        Thread.sleep(3)
                        lock.unlock()
                    }
                    Thread.sleep(3)
                }
            }
        }
        try {
            val written = (1..12).count { i ->
                val lock = locks.getLock(folder.resolve("file$i.bin"), LockType.WRITE)
                lock.successful.also { if (it) lock.unlock() }
            }
            assertEquals(12, written)
        } finally {
            stop.set(true)
            listers.forEach { it.join() }
        }
    }
}
