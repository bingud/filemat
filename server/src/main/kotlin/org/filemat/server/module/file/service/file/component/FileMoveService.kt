package org.filemat.server.module.file.service.file.component

import org.filemat.server.common.model.Result
import org.filemat.server.common.State
import org.filemat.server.common.model.cast
import org.filemat.server.common.util.isCaseOnlyRename
import org.filemat.server.common.util.resolvePath
import org.filemat.server.common.util.withRealNames
import org.filemat.server.config.platform.PathPolicy
import org.filemat.server.module.auth.model.Principal
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.file.service.file.FileService
import org.filemat.server.module.file.service.filesystem.FilesystemService
import org.filemat.server.module.savedFile.SavedFileService
import kotlinx.serialization.Serializable
import org.springframework.stereotype.Service

@Service
class FileMoveService(
    private val fileService: FileService,
    private val savedFileService: SavedFileService,
    private val filesystemService: FilesystemService,
    private val state: State,
) {

    fun moveFile(user: Principal, rawPath: FilePath, rawDestinationPath: FilePath): Result<Unit> {
        // Resolve the target path
        val rawParent = FilePath.ofAlreadyNormalized(rawPath.path.parent ?: return Result.reject("Cannot move root folder."))

        val sourceParent = resolvePath(rawParent, state.app.followSymlinks)
            .let { canonicalResult ->
                if (canonicalResult.isNotSuccessful) return canonicalResult.cast()
                canonicalResult.value
            }

        // The moved name itself is not resolved, so a link is moved as a link. Its real name is checked, not an 8.3 short name.
        val canonicalPath = withRealNames(FilePath.ofAlreadyNormalized(sourceParent.path.resolve(rawPath.path.fileName)))

        // Safety checks
        if (PathPolicy.isRoot(canonicalPath.path)) return Result.reject("Cannot move root folder.")

        // Get the target parent folder
        val rawDestinationParentPath = FilePath.ofAlreadyNormalized(rawDestinationPath.path.parent ?: return Result.reject("A file can't be moved here."))

        // Resolve the target path
        val destinationParentPath = resolvePath(rawDestinationParentPath, state.app.followSymlinks)
            .let { destinationParentPathResult ->
                if (destinationParentPathResult.isNotSuccessful) return destinationParentPathResult.cast()
                destinationParentPathResult.value
            }

        // Get the target path
        val canonicalDestinationPath = FilePath.ofAlreadyNormalized(destinationParentPath.path.resolve(rawDestinationPath.path.fileName))

        // Check if file is being moved into itself. A change of case only (`photo.jpg` to `Photo.jpg`) is a rename.
        val isIntoItself = PathPolicy.isKeyWithin(canonicalDestinationPath.pathKey, canonicalPath.pathKey)
        if (isIntoItself && !isCaseOnlyRename(canonicalPath, canonicalDestinationPath)) return Result.reject("File cannot be moved into itself.")

        val isRename = destinationParentPath.pathKey == sourceParent.pathKey

        if (!isRename) {
            // Check target parent folder `WRITE` permission
            fileService.isAllowedToEditFile(user = user, canonicalPath = destinationParentPath).let {
                if (it.isNotSuccessful) return it.cast()
            }
        }

        // Move the file in filesystem
        // Checks file permissions
        // Updates the entity paths
        filesystemService.moveFile(user = user, source = canonicalPath, destination = canonicalDestinationPath, isRename = isRename).let {
            if (it.isNotSuccessful) return it.cast()
        }

        // Update saved files
        savedFileService.changePath(path = canonicalPath, newPath = canonicalDestinationPath)

        return Result.ok()
    }

    /**
     * Moves multiple files into [rawNewParentPath]
     * @return The moved paths as they were given, and why the others were not moved
     */
    fun moveMultipleFiles(user: Principal, rawPaths: List<FilePath>, rawNewParentPath: FilePath): Result<MoveFilesResult> {
        val canonicalResult = resolvePath(rawNewParentPath, state.app.followSymlinks)
        if (canonicalResult.isNotSuccessful) return canonicalResult.cast()
        val newParentPath = canonicalResult.value

        val moved = mutableListOf<String>()
        val failed = mutableListOf<MoveFailure>()
        rawPaths.forEach { rawPath ->
            val apiPath = PathPolicy.toApiString(rawPath.originalInputPath)
            // `/` and drive roots have no name to move under the new folder
            val name = rawPath.path.fileName
            if (name == null) {
                failed += MoveFailure(path = apiPath, message = "Cannot move root folder.")
                return@forEach
            }

            val result = moveFile(user, rawPath, FilePath.ofAlreadyNormalized(newParentPath.path.resolve(name)))
            if (result.isSuccessful) {
                moved += apiPath
            } else {
                failed += MoveFailure(path = apiPath, message = result.errorOrNull ?: "File was not found.")
            }
        }

        return Result.ok(MoveFilesResult(moved = moved, failed = failed))
    }
}

@Serializable
data class MoveFilesResult(val moved: List<String>, val failed: List<MoveFailure>)

@Serializable
data class MoveFailure(val path: String, val message: String)
