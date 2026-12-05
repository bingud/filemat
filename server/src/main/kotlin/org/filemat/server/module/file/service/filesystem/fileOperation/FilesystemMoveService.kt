package org.filemat.server.module.file.service.filesystem.fileOperation

import org.filemat.server.common.InternalFolder
import org.filemat.server.common.State
import org.filemat.server.common.model.Result
import org.filemat.server.common.util.CaseSensitiveFolderException
import org.filemat.server.common.util.FileErrors
import org.filemat.server.common.util.FileFailure
import org.filemat.server.common.util.FileFailures
import org.filemat.server.common.util.createFoldersLike
import org.filemat.server.common.util.isCaseOnlyRename
import org.filemat.server.common.util.isFileStoreMatching
import org.filemat.server.common.util.plural
import org.filemat.server.common.util.resolvePath
import org.filemat.server.config.Props
import org.filemat.server.config.platform.LinkInspector
import org.filemat.server.config.platform.PathPolicy
import org.filemat.server.module.auth.model.Principal
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.file.service.EntityService
import org.filemat.server.module.file.service.FileLockService
import org.filemat.server.module.file.service.LockType
import org.filemat.server.module.file.service.file.FileService
import org.filemat.server.module.file.service.file.ThumbnailService
import org.filemat.server.module.log.model.LogType
import org.filemat.server.module.log.service.LogService
import org.filemat.server.module.user.model.UserAction
import org.springframework.stereotype.Service
import java.io.IOException
import java.nio.file.*
import kotlin.io.path.exists


interface FilesystemMoveOperations {
    /**
     * Moves a file (recursively)
     *
     * Checks all permissions (MOVE or RENAME)
     *
     * Changes the entity path in DB
     *
     * [internalFolder]: Filemat moves one of its own working files out of this folder, such as a finished upload.
     * The source must be inside it (`State.isInInternalFolder`) and is not checked against the user, even in the data folder.
     * The destination is checked like for any move.
     */
    fun moveFile(
        source: FilePath,
        destination: FilePath,
        user: Principal,
        ignorePermissions: Boolean? = null,
        isRename: Boolean? = null,
        internalFolder: InternalFolder? = null,
    ): Result<Unit>
}

@Service
class FilesystemMoveService(
    private val logService: LogService,
    private val fileService: FileService,
    private val fileLockService: FileLockService,
    private val entityService: EntityService,
    private val thumbnailService: ThumbnailService,
    private val state: State,
) : FilesystemMoveOperations {

    override fun moveFile(
        source: FilePath,
        destination: FilePath,
        user: Principal,
        ignorePermissions: Boolean?,
        isRename: Boolean?,
        internalFolder: InternalFolder?,
    ): Result<Unit> = fileLockService.tryWithLock(
        listOf(source.path, destination.path), LockType.WRITE,
        checkChildren = true
    ) {
        val isWriteDataFolderProtected = state.app.allowWriteDataFolder == false

        // A link whose target is gone still exists itself
        if (!source.path.exists(LinkOption.NOFOLLOW_LINKS)) return@tryWithLock Result.notFound()
        val isFilematFile = internalFolder != null
        if (internalFolder != null && !state.isInInternalFolder(internalFolder, source.path)) {
            return@tryWithLock Result.reject("Only ${Props.appName}'s own working files can be moved this way.")
        }
        // `photo.jpg` to `Photo.jpg` names the same file, so it "exists" and is "inside" the source
        val isCaseOnlyRename = isCaseOnlyRename(source, destination)
        if (!isCaseOnlyRename) {
            if (PathPolicy.isKeyWithin(destination.pathKey, source.pathKey)) return@tryWithLock Result.reject("Cannot move folder into itself.")
            if (destination.path.exists(LinkOption.NOFOLLOW_LINKS)) return@tryWithLock Result.reject("A file or folder already exists at the destination.")
        }

        // Cannot move INTO the protected data folder. Compared on the real path, so a link into it is caught too.
        val realDestination = resolvePath(destination, followSymlinks = true, allowNonExistent = true).valueOrNull ?: destination
        if (state.app.isInDataFolder(realDestination.path) && isWriteDataFolderProtected) {
            return@tryWithLock Result.reject("Cannot move files into ${Props.appName} data folder.")
        }

        // Cannot move protected data folder itself or files inside it if protected, except Filemat's own working files
        if (isWriteDataFolderProtected && !isFilematFile) {
            if (state.app.isInDataFolder(source.path)) {
                return@tryWithLock Result.reject("Cannot move ${Props.appName} data folder contents.")
            }
            // A folder that holds the data folder, like delete. It can't move in one rename, and the file-by-file move
            // would move everything else out of it and leave the data folder behind.
            if (state.app.dataFolderPath.startsWith(source.path)) {
                val verb = if (isRename ?: (source.path.parent == destination.path.parent)) "renamed" else "moved"
                return@tryWithLock Result.reject("This folder cannot be $verb because it holds the ${Props.appName} data folder.")
            }
        }

        val isRenameCheck = isRename ?: (source.path.parent == destination.path.parent)

        // System folders (`C:\Windows`, `/etc`) are refused before anything moves: the recursive move
        // below moves a folder's contents first and checks the folder itself last
        if (!isFilematFile) {
            fileService.isPathMovable(source, if (isRenameCheck || isCaseOnlyRename) "renamed" else "moved").let {
                if (it.isNotSuccessful) return@tryWithLock it
            }
        }

        if (isCaseOnlyRename) return@tryWithLock renameCaseOnly(source, destination, user, ignorePermissions)

        // The destination is free, so entities at or below it belong to files that are gone. The moved files are new there
        // and must not take them over with their grants and share links.
        entityService.orphanMissingBelow(destination, UserAction.MOVE_FILE).let {
            if (it.isNotSuccessful) return@tryWithLock Result.error("Failed to move file.")
        }

        val isFolder = isRealFolder(source.path)
        val protectedPath = if (isWriteDataFolderProtected) state.app.dataFolderPath else null
        // Each file is checked once, though a folder that can't move in one rename is walked again file by file
        val checks = MoveChecks(user, ignorePermissions, isRenameCheck)
        if (isFolder) {
            moveFolderInOneRename(source, destination, isFilematFile, protectedPath, checks)?.let { return@tryWithLock it }
        }
        val failures = FileFailures()
        val failedCount = FileErrors.withRetryBudget {
            moveRecursiveSafe(
                sourceRoot = source.path,
                currentSource = source.path,
                currentDest = destination.path,
                user = user,
                protectedPath = protectedPath,
                ignorePermissions = ignorePermissions,
                isRename = isRenameCheck,
                isFilematFile = isFilematFile,
                failures = failures,
                checks = checks,
            )
        }

        // Every file that stayed was refused by Filemat's checks (rights, system folders): the request is refused, not failed
        val refusal = checks.firstRefusal
        if (failedCount > 0 && failedCount == checks.refusedCount && refusal != null && refusal.rejected) {
            return@tryWithLock if (!isFolder) refusal else Result.reject("${failedSummary(isRename, failedCount)} ${refusal.error}")
        }

        return@tryWithLock if (failedCount == 0) {
            Result.ok()
        } else {
            failures.toResult(failedSummary(isRename, failedCount), isSingleFile = !isFolder)
        }
    }.onFailure { Result.reject("Could not move. The file is currently being modified.") }

    private fun failedSummary(isRename: Boolean?, failedCount: Int) = if (isRename == true) {
        if (failedCount == 1) "Failed to rename file." else "Failed to rename $failedCount ${plural("file", failedCount)}."
    } else {
        "Failed to move $failedCount ${plural("file", failedCount)}."
    }

    private fun moveRecursiveSafe(
        sourceRoot: Path,
        currentSource: Path,
        currentDest: Path,
        user: Principal,
        protectedPath: Path?,
        ignorePermissions: Boolean?,
        isRename: Boolean = false,
        isFilematFile: Boolean = false,
        failures: FileFailures,
        checks: MoveChecks,
    ): Int {
        var failedCount = 0

        // Explicit protection check: Do not move the protected path
        if (protectedPath != null && currentSource == protectedPath) return 1

        // Junctions are moved as links, never recursed into
        val isDirectory = Files.isDirectory(currentSource, LinkOption.NOFOLLOW_LINKS) && !LinkInspector.isDirectoryLink(currentSource)

        if (isDirectory) {
            try {
                // Recurse first so nested MOVE grants can still succeed.
                // Do not create dest yet: an unused folder should not appear at the destination.
                Files.newDirectoryStream(currentSource).use { stream ->
                    for (child in stream) {
                        failedCount += moveRecursiveSafe(
                            sourceRoot = sourceRoot,
                            currentSource = child,
                            currentDest = currentDest.resolve(child.fileName),
                            user = user,
                            protectedPath = protectedPath,
                            ignorePermissions = ignorePermissions,
                            isRename = isRename,
                            isFilematFile = isFilematFile,
                            failures = failures,
                            checks = checks,
                        )
                    }
                }
            } catch (e: Exception) {
                // A folder the account running Filemat can't open
                if (FileErrors.isAccessDenied(e)) failures.add(FileFailure.MOVE_DENIED)
                return failedCount + 1
            }
        }

        // Check permissions (MOVE or RENAME). Filemat's own working files are not the user's.
        // Links are never followed, so everything below a checked working file is inside its folder too.
        val allowed = isFilematFile || checks.isAllowed(currentSource)
        if (!allowed) {
            checks.countRefusal()
            // Children with their own MOVE grant may already be in it
            if (isDirectory) keepPartialDestination(currentSource, currentDest)
            return failedCount + 1
        }

        // Move file OR Delete empty source folder
        // If we had failures in children, we cannot delete this folder, so we count this folder as failed
        if (isDirectory && failedCount > 0) {
            keepPartialDestination(currentSource, currentDest)
            return failedCount // Don't increment, just return existing failures
        }

        try {
            // Folders keep their case sensitivity, so names that differ only in case still fit
            if (isDirectory) {
                if (Files.notExists(currentDest)) {
                    createFoldersLike(currentDest, currentSource, sourceRoot)
                }
            } else {
                currentDest.parent?.let { parent ->
                    if (Files.notExists(parent)) {
                        createFoldersLike(parent, currentSource.parent.takeIf { currentSource != sourceRoot }, sourceRoot)
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CaseSensitiveFolderException) failures.add(FileErrors.caseSensitiveFailure(isMove = true))
            if (FileErrors.isAccessDenied(e) || FileErrors.isCreateBlocked(e)) failures.add(FileFailure.MOVE_DENIED)
            return failedCount + 1
        }

        val moveResult = internal_moveOrCleanup(
            source = currentSource,
            dest = currentDest,
            isDirectory = isDirectory,
            failures = failures,
        )

        // Move the entity path
        if (moveResult.isSuccessful) {
            val sourcePath = FilePath.ofAlreadyNormalized(currentSource)
            val destinationPath = FilePath.ofAlreadyNormalized(currentDest)

            entityService.move(path = sourcePath, newPath = destinationPath, userAction = UserAction.MOVE_FILE).let {
                if (it.isNotSuccessful) {
                    internal_moveOrCleanup(
                        source = currentDest,
                        dest = currentSource,
                        isDirectory = isDirectory,
                        failures = FileFailures(),
                    )
                    return failedCount + 1
                }
            }

            thumbnailService.moveCacheForPath(oldPath = sourcePath, newPath = destinationPath)
        } else {
            failedCount++
        }

        return failedCount
    }

    /**
     * Handles the destination of a folder that was moved only in part, so it stays in both places.
     *
     * The files that were moved into [dest] are only there now, so it is never deleted unless it's empty
     * (a folder made only as scaffolding for a file that then failed).
     * When the source folder has an entity (a permission, share or saved entry), it and its permissions are copied to [dest],
     * so the moved files keep the folder's permissions. Most folders have none, and then there is nothing to copy.
     * When the copy fails, [dest] stays as it is and the error is logged.
     */
    private fun keepPartialDestination(source: Path, dest: Path) {
        if (!Files.isDirectory(dest, LinkOption.NOFOLLOW_LINKS)) return
        if (deleteIfEmpty(dest)) return

        val sourcePath = FilePath.ofAlreadyNormalized(source)
        val destinationPath = FilePath.ofAlreadyNormalized(dest)
        val sourceEntity = entityService.getByPath(sourcePath.pathKey, UserAction.DUPLICATE_ENTITY)
        if (sourceEntity.notFound) return

        val copied = if (sourceEntity.isSuccessful) {
            entityService.duplicateEntity(
                canonicalPath = sourcePath,
                canonicalDestinationPath = destinationPath,
                userAction = UserAction.DUPLICATE_ENTITY,
            )
        } else {
            sourceEntity
        }
        if (copied.isNotSuccessful) {
            logService.error(
                type = LogType.SYSTEM,
                action = UserAction.MOVE_FILE,
                description = "A folder was moved only in part, and its ${Props.appName} permissions could not be copied to the destination.",
                message = "Source: $source\nDestination: $dest\n${copied.errorOrNull ?: "Not found."}",
            )
        }
    }

    /**
     * Deletes [folder] when nothing is in it. Returns whether it was deleted.
     */
    private fun deleteIfEmpty(folder: Path): Boolean = try {
        val isEmpty = Files.newDirectoryStream(folder).use { stream -> !stream.iterator().hasNext() }
        if (isEmpty) Files.delete(folder)
        isEmpty
    } catch (_: Exception) {
        // A leftover empty folder is better than failing the whole move
        false
    }

    /**
     * Moves a folder on the same drive with one rename. The folder itself moves, so it keeps its own permissions
     * (explicit ACL entries on Windows, mode, owner and ACLs on Linux), its file ID, dates and case-sensitivity flag,
     * and nobody sees it half moved.
     * Returns null when one rename can't do it (another drive, a missing destination folder, the data folder inside,
     * a file the user may not move, a file in use), and the folder is then moved file by file.
     */
    private fun moveFolderInOneRename(
        source: FilePath,
        destination: FilePath,
        isFilematFile: Boolean,
        protectedPath: Path?,
        checks: MoveChecks,
    ): Result<Unit>? {
        val destinationParent = destination.path.parent ?: return null
        if (!Files.isDirectory(destinationParent) || !isSameVolume(source.path, destination.path)) return null
        if (protectedPath != null && protectedPath.startsWith(source.path)) return null
        if (!isFilematFile && !canMoveAll(source.path, checks)) return null

        val files = filesBelow(source.path)
        try {
            FileErrors.retryWhenInUse { Files.move(source.path, destination.path, StandardCopyOption.ATOMIC_MOVE) }
        } catch (e: Exception) {
            return null
        }

        entityService.move(path = source, newPath = destination, userAction = UserAction.MOVE_FILE).let {
            if (it.isNotSuccessful) {
                runCatching { Files.move(destination.path, source.path, StandardCopyOption.ATOMIC_MOVE) }
                return Result.error("Failed to move file.")
            }
        }
        for (file in files) {
            thumbnailService.moveCacheForPath(
                oldPath = FilePath.ofAlreadyNormalized(file),
                newPath = FilePath.ofAlreadyNormalized(destination.path.resolve(source.path.relativize(file))),
            )
        }
        return Result.ok()
    }

    /**
     * The files and links in [folder] and the folders inside it. Links are not followed.
     */
    private fun filesBelow(folder: Path): List<Path> = runCatching {
        Files.newDirectoryStream(folder).use { stream -> stream.flatMap { if (isRealFolder(it)) filesBelow(it) else listOf(it) } }
    }.getOrDefault(emptyList())

    private fun isRealFolder(path: Path) = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && !LinkInspector.isDirectoryLink(path)

    /**
     * Renames a file or folder to a name that differs only in case.
     * `Files.move` does nothing when source and target are the same file, but an atomic move renames it.
     */
    private fun renameCaseOnly(source: FilePath, destination: FilePath, user: Principal, ignorePermissions: Boolean?): Result<Unit> {
        val checks = MoveChecks(user, ignorePermissions, isRename = true)
        if (!canMoveAll(source.path, checks)) {
            return checks.firstRefusal?.takeIf { it.rejected } ?: Result.error("Failed to rename file.")
        }

        try {
            FileErrors.retryWhenInUse { Files.move(source.path, destination.path, StandardCopyOption.ATOMIC_MOVE) }
        } catch (e: FileSystemException) {
            FileErrors.failureOf(e, source.path)?.let { return FileErrors.resultOf(it) }
            return Result.error("Failed to rename file.")
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = UserAction.MOVE_FILE,
                description = "Error when renaming a file.",
                message = e.stackTraceToString(),
            )
            return Result.error("Failed to rename file.")
        }

        entityService.move(path = source, newPath = destination, userAction = UserAction.MOVE_FILE).let {
            if (it.isNotSuccessful) {
                runCatching { Files.move(destination.path, source.path, StandardCopyOption.ATOMIC_MOVE) }
                return Result.error("Failed to rename file.")
            }
        }
        thumbnailService.moveCacheForPath(oldPath = source, newPath = destination)
        return Result.ok()
    }

    /**
     * Returns whether the user may move (or rename) [path] and everything inside it, like a recursive move requires.
     * Stops at the first file that may not.
     */
    private fun canMoveAll(path: Path, checks: MoveChecks): Boolean {
        if (!checks.isAllowed(path)) return false
        if (!isRealFolder(path)) return true

        return runCatching {
            Files.newDirectoryStream(path).use { stream -> stream.all { canMoveAll(it, checks) } }
        }.getOrDefault(false)
    }

    /**
     * The MOVE (or RENAME, with [isRename]) check of each file of one move, made once per file. A folder that can't move
     * in one rename is walked again file by file, which then reuses the answers of the first walk.
     */
    private inner class MoveChecks(private val user: Principal, private val ignorePermissions: Boolean?, private val isRename: Boolean) {
        private val answers = HashMap<Path, Boolean>()

        /** Why the first file that may not move was refused, so the answer can say it */
        var firstRefusal: Result<Unit>? = null
            private set

        /** Files the move left in place because a check refused them */
        var refusedCount = 0
            private set

        fun countRefusal() {
            refusedCount++
        }

        fun isAllowed(path: Path): Boolean = answers.getOrPut(path) {
            val filePath = FilePath.ofAlreadyNormalized(path)
            val result = if (isRename) {
                fileService.isAllowedToRenameFile(user = user, canonicalPath = filePath, ignorePermissions = ignorePermissions)
            } else {
                fileService.isAllowedToMoveFile(user = user, canonicalPath = filePath, ignorePermissions = ignorePermissions)
            }
            if (result.isNotSuccessful && firstRefusal == null) firstRefusal = result
            result.isSuccessful
        }
    }

    private fun internal_moveOrCleanup(
        source: Path,
        dest: Path,
        isDirectory: Boolean,
        failures: FileFailures,
    ): Result<Unit> {
        return try {
            if (isDirectory) {
                // For directories, content is already moved. We just remove the empty shell.
                FileErrors.retryWhenInUse { Files.delete(source) }
            } else {
                val isJunction = LinkInspector.isDirectoryLink(source)
                val isReadOnly = FileErrors.isReadOnlyFile(source)
                if ((isJunction || isReadOnly) && !isSameVolume(source, dest)) {
                    // Moving to another drive is a copy, then a delete. A junction would become an empty folder.
                    if (isJunction) return Result.reject("Links to folders cannot be moved to another drive.")
                    // The read-only file could not be deleted after the copy
                    failures.add(FileFailure.READ_ONLY)
                    return FileErrors.resultOf(FileFailure.READ_ONLY)
                }

                try {
                    FileErrors.retryWhenInUse { Files.move(source, dest, LinkOption.NOFOLLOW_LINKS) }
                } catch (e: Exception) {
                    // Copying would fail the same way
                    if (FileErrors.failureOf(e, source) != null) throw e
                    try {
                        copyThenDelete(source, dest)
                    } catch (copyError: NoSuchFileException) {
                        // Controlled folder access refuses the rename as denied and the copy as "not found"
                        if (FileErrors.isCopyBlocked(copyError, source, dest)) {
                            throw AccessDeniedException(dest.toString()).apply { addSuppressed(copyError) }
                        }
                        throw copyError
                    }
                }
            }
            Result.ok()
        } catch (e: NoSuchFileException) {
            Result.notFound()
        } catch (e: DirectoryNotEmptyException) {
            // This happens if recursion skipped a protected file.
            // The folder is legitimately not empty and should stay.
            Result.reject("Folder not empty.")
        } catch (e: FileSystemException) {
            FileErrors.failureOf(e, source)?.let {
                failures.add(it)
                return FileErrors.resultOf(it)
            }
            if (FileErrors.isAccessDenied(e)) {
                failures.add(FileFailure.MOVE_DENIED)
                FileErrors.resultOf(FileFailure.MOVE_DENIED)
            } else {
                Result.error("Failed to move file due to filesystem error.")
            }
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = UserAction.MOVE_FILE,
                description = "Error when moving a file.",
                message = e.stackTraceToString(),
            )
            Result.error("Failed to move file.")
        }
    }

    /**
     * Fallback for moves that `Files.move` can't do. Removes the copy when the source can't be deleted, so no duplicate is left.
     */
    private fun copyThenDelete(source: Path, dest: Path) {
        try {
            Files.copy(source, dest, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES)
        } catch (e: IOException) {
            // If copying attributes fails, retry without them
            Files.copy(source, dest, LinkOption.NOFOLLOW_LINKS)
        }

        try {
            FileErrors.retryWhenInUse { Files.delete(source) }
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(dest) }
            throw e
        }
    }

    /**
     * Returns whether the folders of [source] and [dest] are on the same drive. Unknown counts as the same, as before.
     */
    private fun isSameVolume(source: Path, dest: Path): Boolean {
        val sourceFolder = source.parent ?: return true
        val destFolder = dest.parent ?: return true
        return isFileStoreMatching(sourceFolder, destFolder) ?: true
    }
}