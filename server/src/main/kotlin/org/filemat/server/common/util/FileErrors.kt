package org.filemat.server.common.util

import org.filemat.server.common.model.Result
import org.filemat.server.config.Props
import org.filemat.server.config.platform.Platform
import org.filemat.server.config.platform.WindowsNative
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.DosFileAttributes

/**
 * Why a file operation failed, when the reason is worth telling the user
 */
enum class FileFailure(val message: String, val detail: String) {
    IN_USE("File is in use.", "Some files are in use by another program."),
    READ_ONLY("File is read-only.", "Read-only files were left in place."),
    FOLDER_LINK("Links to folders cannot be copied.", "Links to folders were not copied."),

    // The operating system refused access to a file or folder. The web adds the Windows hint to messages ending like these.
    COPY_DENIED("Missing permission to copy file.", "Missing permission to copy file."),
    DELETE_DENIED("Missing permission to delete file.", "Missing permission to delete file."),
    MOVE_DENIED("Missing permission to move file.", "Missing permission to move file."),

    // Making a new folder case-sensitive needs "Delete subfolders and files" on it, which Full control has and Modify doesn't
    CASE_SENSITIVE_COPY(
        "Copying a case-sensitive folder needs the account running ${Props.appName} to have Full control of the destination folder.",
        "Copying a case-sensitive folder needs the account running ${Props.appName} to have Full control of the destination folder.",
    ),
    CASE_SENSITIVE_MOVE(
        "Moving a case-sensitive folder to another drive, or only part of it, needs the account running ${Props.appName} to have Full control of the destination folder.",
        "Moving a case-sensitive folder to another drive, or only part of it, needs the account running ${Props.appName} to have Full control of the destination folder.",
    ),
    CASE_SENSITIVE_UNSUPPORTED(
        "A case-sensitive folder can't be created at the destination.",
        "A case-sensitive folder can't be created at the destination.",
    ),
}

/**
 * Windows file errors: files held open by other programs and the read-only attribute
 */
object FileErrors {
    private const val retries = 3
    private const val retryDelayMs = 100L
    private const val retryBudgetMs = 3_000L
    private val retryBudget = ThreadLocal<RetryBudget?>()

    // ERROR_SHARING_VIOLATION, ERROR_LOCK_VIOLATION
    private val inUseReasons: Set<String> by lazy {
        listOf(32, 33).mapNotNull { WindowsNative.errorMessage(it)?.let(::normalizeReason) }.toSet()
    }

    /**
     * Returns whether [e] means another program has the file open or locked.
     * The JDK maps these errors to a plain `FileSystemException` (opening, moving) or `IOException` (reading, writing)
     * whose text is the system message, which is localized.
     */
    fun isInUse(e: Throwable): Boolean {
        if (!Platform.isWindows) return false
        // Subclasses such as AccessDeniedException come from other error codes
        val reason = when (e.javaClass) {
            FileSystemException::class.java -> (e as FileSystemException).reason
            IOException::class.java -> e.message
            else -> null
        } ?: return false
        return normalizeReason(reason) in inUseReasons
    }

    // ERROR_ACCESS_DENIED
    private val accessDeniedReason: String? by lazy { WindowsNative.errorMessage(5)?.let(::normalizeReason) }

    /**
     * Returns whether [e], from locking, writing or truncating an open file, means Windows refused the write.
     * The JDK gives a plain `IOException` there, not `AccessDeniedException`. Controlled folder access lets a protected
     * file be opened for writing and refuses each write after that.
     */
    fun isWriteDenied(e: Throwable): Boolean {
        if (!Platform.isWindows || e.javaClass != IOException::class.java) return false
        val reason = e.message?.let(::normalizeReason) ?: return false
        return reason == accessDeniedReason
    }

    /**
     * Returns whether [e] from replacing [target] means another program has it open.
     * Windows reports that as access denied, so a target that isn't read-only and that the account may write to counts as in use.
     * Only for the step that replaces the target: access denied while making the replacement file is a missing right.
     */
    fun isTargetInUse(e: Throwable, target: Path): Boolean {
        if (isInUse(e)) return true
        if (!Platform.isWindows || e !is AccessDeniedException) return false
        return !isReadOnlyFile(target) && Files.isWritable(target)
    }

    /**
     * The error Windows gives for a file that another program has locked part of, so [isInUse] counts it.
     * For a lock found by asking (`FileChannel.tryLock`), where no call failed.
     */
    fun lockViolation(path: Path): IOException {
        val windowsMessage = if (Platform.isWindows) WindowsNative.errorMessage(33)?.trim() else null
        return IOException(windowsMessage ?: "Another program has locked part of $path.")
    }

    /**
     * Returns whether [e] was caused by the read-only attribute of [path]
     */
    fun isReadOnly(e: Throwable, path: Path): Boolean {
        if (e !is AccessDeniedException) return false
        return isReadOnlyFile(path)
    }

    /**
     * Returns whether [path] is a file with the Windows read-only attribute. Folders are never read-only.
     */
    fun isReadOnlyFile(path: Path): Boolean {
        if (!Platform.isWindows) return false
        return runCatching {
            val attributes = Files.readAttributes(path, DosFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            attributes.isReadOnly && !attributes.isDirectory
        }.getOrDefault(false)
    }

    /**
     * Returns the reason [e] failed on [path], or null for other errors
     */
    fun failureOf(e: Throwable, path: Path): FileFailure? = when {
        isInUse(e) -> FileFailure.IN_USE
        isReadOnly(e, path) -> FileFailure.READ_ONLY
        else -> null
    }

    /**
     * Runs [action] and retries it 3 × 100 ms while the file is in use. Antivirus and indexer locks are usually brief.
     * Inside [withRetryBudget] the waits of all files together stop at the budget, then a file in use fails at once.
     */
    fun <T> retryWhenInUse(shouldRetry: (IOException) -> Boolean = ::isInUse, action: () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return action()
            } catch (e: IOException) {
                if (attempt >= retries || !shouldRetry(e) || !takeRetryTime()) throw e
                attempt++
                Thread.sleep(retryDelayMs)
            }
        }
    }

    /**
     * Runs [action], a whole file operation that holds a lock, so that its retries wait [totalMs] at most.
     * Without it a folder of locked files would hold the lock for 300 ms per file. A nested call keeps the outer budget.
     */
    fun <T> withRetryBudget(totalMs: Long = retryBudgetMs, action: () -> T): T {
        if (retryBudget.get() != null) return action()
        retryBudget.set(RetryBudget(totalMs))
        try {
            return action()
        } finally {
            retryBudget.remove()
        }
    }

    /**
     * Takes one retry delay from the budget of the running operation. Without a budget, a retry is always allowed.
     */
    private fun takeRetryTime(): Boolean {
        val budget = retryBudget.get() ?: return true
        if (budget.remainingMs < retryDelayMs) return false
        budget.remainingMs -= retryDelayMs
        return true
    }

    private class RetryBudget(var remainingMs: Long)

    /**
     * Result for a single file that failed for [failure]. A file in use is a conflict (409), the rest are rejected.
     */
    fun <T> resultOf(failure: FileFailure): Result<T> = when (failure) {
        FileFailure.IN_USE -> Result.conflict(failure.message)
        else -> Result.reject(failure.message)
    }

    /**
     * Why a case-sensitive folder could not be made for a copy, or for a move ([isMove]) that rebuilds folders.
     * An elevated process has Full control through Administrators, so there the destination is the reason (FAT, or Windows without WSL).
     */
    fun caseSensitiveFailure(isMove: Boolean): FileFailure = when {
        WindowsNative.isElevatedOrSystem() == true -> FileFailure.CASE_SENSITIVE_UNSUPPORTED
        isMove -> FileFailure.CASE_SENSITIVE_MOVE
        else -> FileFailure.CASE_SENSITIVE_COPY
    }

    /**
     * Returns whether the operating system refused access, as [e] or as one of the errors it suppressed
     */
    fun isAccessDenied(e: Throwable): Boolean = e is AccessDeniedException || e.suppressed.any { it is AccessDeniedException }

    /**
     * Returns whether making [path] failed with [e] because Windows refused it. Controlled folder access makes a new file or
     * folder fail as "not found" although its folder exists, and only a rename into the folder as access denied.
     */
    fun isCreateBlocked(e: Throwable, path: Path): Boolean {
        if (!Platform.isWindows || e !is NoSuchFileException) return false
        val parent = path.parent ?: return false
        return runCatching { Files.isDirectory(parent) && !Files.exists(path, LinkOption.NOFOLLOW_LINKS) }.getOrDefault(false)
    }

    /**
     * [isCreateBlocked] for the path the error names, for steps that make several folders
     */
    fun isCreateBlocked(e: Throwable): Boolean {
        val file = (e as? NoSuchFileException)?.file ?: return false
        return runCatching { Path.of(file) }.getOrNull()?.let { isCreateBlocked(e, it) } ?: false
    }

    /**
     * Returns whether [e] from copying or moving [source] to [dest] means Windows refused to make [dest], see [isCreateBlocked]
     */
    fun isCopyBlocked(e: Throwable, source: Path, dest: Path): Boolean =
        isCreateBlocked(e, dest) && Files.exists(source, LinkOption.NOFOLLOW_LINKS)

    private fun normalizeReason(reason: String) = reason.trim().trimEnd('.')
}

/**
 * Reasons collected while a recursive file operation runs
 */
class FileFailures {
    private val reasons = linkedSetOf<FileFailure>()

    fun add(failure: FileFailure?) {
        if (failure != null) reasons += failure
    }

    /**
     * Result for failed items. [summary] says how many failed, and the reasons are appended to it.
     * When one file failed for a known reason, the message is that reason only.
     * A permission reason goes last, where the web looks for it to add the Windows hint.
     */
    fun <T> toResult(summary: String, isSingleFile: Boolean = false): Result<T> {
        if (isSingleFile && reasons.size == 1) return FileErrors.resultOf(reasons.first())

        val (denied, other) = reasons.partition { it in accessDenied }
        val message = (listOf(summary) + (other + denied).map { it.detail }).joinToString(" ")
        return when {
            FileFailure.IN_USE in reasons -> Result.conflict(message)
            reasons.isNotEmpty() -> Result.reject(message)
            else -> Result.error(message)
        }
    }

    private companion object {
        val accessDenied = setOf(FileFailure.COPY_DENIED, FileFailure.DELETE_DENIED, FileFailure.MOVE_DENIED)
    }
}

/**
 * Says how many items a file operation could not handle, for example "1 item could not be copied."
 */
fun failedItemsSummary(count: Int, verb: String) = "$count ${plural("item", count)} could not be $verb."
