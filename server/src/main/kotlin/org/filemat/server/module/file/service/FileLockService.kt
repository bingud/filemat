package org.filemat.server.module.file.service

import org.filemat.server.config.platform.PathPolicy
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock

enum class LockType {
    READ,
    WRITE
}

class LockResult<T>(private val value: T?, private val acquired: Boolean) {
    fun onFailure(block: () -> T): T {
        @Suppress("UNCHECKED_CAST")
        return if (acquired) value as T else block()
    }
}

data class FileLock(val successful: Boolean, val unlock: () -> Unit)

/**
 * In-process file locks, keyed by path key (`PathPolicy.pathKey`).
 * `Path` keys would ignore case on Windows, so `a.txt` and `A.txt` in a case-sensitive folder would share a lock.
 *
 * A lock that another thread holds is waited for up to [waitMillis]: a folder listing holds a read lock on its folder
 * for a moment, and a write inside it (an upload chunk) would otherwise fail at once. A conflict with a lock the calling thread
 * holds itself is never waited for, since only that thread could release it.
 */
@Service
class FileLockService(private val waitMillis: Long) {
    @Autowired
    constructor() : this(DEFAULT_WAIT_MILLIS)

    private val lockRegistry = ConcurrentHashMap<String, ReentrantReadWriteLock>()

    fun getLock(
        path: Path,
        type: LockType,
        checkChildren: Boolean = false
    ): FileLock {
        val key = PathPolicy.pathKey(path)
        return waitFor(listOf(key)) { tryLock(key, type, checkChildren) } ?: FileLock(false) {}
    }

    /**
     * Runs [attempt] until it returns a lock, until one of [keys] conflicts with a lock this thread holds, or until [waitMillis] pass
     */
    private fun <T : Any> waitFor(keys: List<String>, attempt: () -> T?): T? {
        val deadline = System.nanoTime() + waitMillis * 1_000_000
        var pause = 5L
        while (true) {
            attempt()?.let { return it }
            if (keys.any { isRelatedLockHeldByCurrentThread(it) }) return null
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) return null
            try {
                Thread.sleep(minOf(pause, left))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
            pause = minOf(pause * 2, 50)
        }
    }

    /**
     * One try at the lock of [key], without waiting. Null when it conflicts with another lock.
     */
    private fun tryLock(key: String, type: LockType, checkChildren: Boolean): FileLock? {
        if (isAncestorLocked(key, type)) return null
        if (type == LockType.WRITE && checkChildren && isChildLocked(key)) return null

        val lock = lockRegistry.computeIfAbsent(key) { ReentrantReadWriteLock() }
        val selectedLock = if (type == LockType.WRITE) lock.writeLock() else lock.readLock()

        if (!selectedLock.tryLock()) return null

        if (isAncestorLocked(key, type) || (type == LockType.WRITE && checkChildren && isChildLocked(key))) {
            selectedLock.unlock()
            cleanup(key, lock)
            return null
        }

        return FileLock(true) {
            selectedLock.unlock()
            cleanup(key, lock)
        }
    }

    fun <T> tryWithLock(
        path: Path,
        type: LockType,
        checkChildren: Boolean = false,
        action: () -> T
    ): LockResult<T> {
        val lock = getLock(path, type, checkChildren)
        if (!lock.successful) return LockResult(null, false)

        return try {
            LockResult(action(), true)
        } finally {
            lock.unlock()
        }
    }

    fun <T> tryWithLock(
        paths: List<Path>,
        type: LockType,
        checkChildren: Boolean = false,
        action: () -> T
    ): LockResult<T> {
        val locks = lockAll(paths.map { it to type }, checkChildren) ?: return LockResult(null, false)

        return try {
            LockResult(action(), true)
        } finally {
            locks.forEach { it.unlock() }
        }
    }

    fun <T> tryWithLock(
        vararg pairs: Pair<Path?, LockType>,
        checkChildren: Boolean = false,
        action: () -> T
    ): LockResult<T> {
        val locks = lockAll(pairs.mapNotNull { (path, type) -> path?.let { it to type } }, checkChildren) ?: return LockResult(null, false)

        return try {
            LockResult(action(), true)
        } finally {
            locks.forEach { it.unlock() }
        }
    }

    /**
     * Takes the locks of all [paths] at once, or none. Each try releases what it got before waiting, so two callers that want
     * the same paths in a different order never wait for each other.
     */
    private fun lockAll(paths: List<Pair<Path, LockType>>, checkChildren: Boolean): List<FileLock>? {
        val keys = paths.map { (path, type) -> PathPolicy.pathKey(path) to type }
        return waitFor(keys.map { it.first }) {
            val locks = mutableListOf<FileLock>()
            for ((key, type) in keys) {
                val lock = tryLock(key, type, checkChildren)
                if (lock == null) {
                    locks.forEach { it.unlock() }
                    return@waitFor null
                }
                locks += lock
            }
            locks
        }
    }

    /**
     * Whether this thread holds a lock on [key], one of its parents or one of its children
     */
    private fun isRelatedLockHeldByCurrentThread(key: String): Boolean = lockRegistry.entries.any { (lockKey, lock) ->
        (PathPolicy.isKeyWithin(key, lockKey) || PathPolicy.isKeyWithin(lockKey, key)) &&
            (lock.readHoldCount > 0 || lock.isWriteLockedByCurrentThread)
    }

    private fun isAncestorLocked(key: String, type: LockType): Boolean {
        val segments = PathPolicy.segments(key)
        for (depth in segments.lastIndex downTo 0) {
            val lock = lockRegistry[PathPolicy.join(segments.subList(0, depth))] ?: continue
            if (lock.isWriteLocked && !lock.isWriteLockedByCurrentThread) return true
            if (type == LockType.WRITE && lock.readLockCount > 0) return true
        }
        return false
    }

    private fun isChildLocked(key: String): Boolean {
        return lockRegistry.entries.any { (lockKey, lock) ->
            lockKey != key && PathPolicy.isKeyWithin(lockKey, key) && (lock.readLockCount > 0 || lock.isWriteLocked)
        }
    }

    private fun cleanup(key: String, lock: ReentrantReadWriteLock) {
        if (!lock.hasQueuedThreads() && lock.readLockCount == 0 && !lock.isWriteLocked) {
            lockRegistry.remove(key, lock)
        }
    }

    companion object {
        /** Long enough for a folder listing to finish, short enough that a request doesn't seem to hang */
        const val DEFAULT_WAIT_MILLIS = 2_000L
    }
}