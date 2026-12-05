package org.filemat.server.module.file.service.file.component

import org.filemat.server.common.State
import org.filemat.server.common.model.Result
import org.filemat.server.common.model.cast
import org.filemat.server.common.util.isFileStoreMatching
import org.filemat.server.common.util.resolvePath
import org.filemat.server.common.util.withRealNames
import org.filemat.server.config.platform.PathPolicy
import org.filemat.server.module.auth.model.Principal
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.file.model.FullFileMetadata
import org.filemat.server.module.file.service.file.FileService
import org.filemat.server.module.file.service.filesystem.FilesystemService
import org.filemat.server.module.user.model.UserAction
import org.springframework.stereotype.Service
import kotlin.io.path.isSymbolicLink

@Service
class FileCopyService(private val fileService: FileService, private val filesystemService: FilesystemService, private val state: State) {

    fun copyFile(user: Principal, rawPath: FilePath, rawDestinationPath: FilePath): Result<FullFileMetadata> {
        // Resolve the copied path. First, because it refuses a path through a link to a network folder before anything opens it.
        val canonicalPath: FilePath = resolvePath(rawPath, state.app.followSymlinks)
            .let { result: Result<FilePath> ->
                if (result.notFound) return Result.reject("Copied file was not found.")
                if (result.isNotSuccessful) return result.cast()
                result.value
            }
        val isSymlink = rawPath.path.isSymbolicLink()

        if (PathPolicy.isRoot(canonicalPath.path)) return Result.reject("Cannot copy root folder.")

        val rawParentDestinationPath = FilePath.ofAlreadyNormalized(rawDestinationPath.path.parent ?: return Result.reject("A file can't be copied here."))

        // Resolve parent of destination path
        val canonicalParentDestinationPath: FilePath = resolvePath(rawParentDestinationPath, state.app.followSymlinks)
            .let { result: Result<FilePath> ->
                if (result.notFound) return Result.reject("Destination folder was not found.")
                if (result.isNotSuccessful) return result.cast()
                result.value
            }

        val isFileStoreMatching = if (state.app.followSymlinks) {
            isFileStoreMatching(canonicalPath.path, canonicalParentDestinationPath.path)
                ?: return Result.error("Failed to check if copied file path is on the same filesystem.")
        } else null

        val copyResolvedSymlinks = state.app.followSymlinks && isSymlink && isFileStoreMatching == false

        // The copied name itself is not resolved, so a link is copied as a link. Its folder is resolved, like move and delete do:
        // with links on, a file reached through a linked folder is checked where it really is, not under the link's path.
        // Its real names are checked, not 8.3 short names.
        val actualCanonicalPath = if (copyResolvedSymlinks) {
            canonicalPath
        } else {
            val rawParent = FilePath.ofAlreadyNormalized(rawPath.path.parent ?: return Result.reject("Cannot copy root folder."))
            val sourceParent = resolvePath(rawParent, state.app.followSymlinks).let { result ->
                if (result.notFound) return Result.reject("Copied file was not found.")
                if (result.isNotSuccessful) return result.cast()
                result.value
            }
            withRealNames(FilePath.ofAlreadyNormalized(sourceParent.path.resolve(rawPath.path.fileName)))
        }

        // Check if user is permitted to copy the file
        fileService.isAllowedToAccessFile(user = user, canonicalPath = actualCanonicalPath).let {
            if (it.isNotSuccessful) return it.cast()
        }

        // Check if user is permitted to write to destination folder
        fileService.isAllowedToEditFile(user = user, canonicalPath = canonicalParentDestinationPath).let {
            if (it.isNotSuccessful) return it.cast()
        }

        // Get destination path
        val canonicalDestinationPath = FilePath.ofAlreadyNormalized(
            canonicalParentDestinationPath.path.resolve(rawDestinationPath.path.fileName)
        )

        // Move the file
        filesystemService.copyFile(
            user = user,
            canonicalSource = actualCanonicalPath,
            canonicalDestination = canonicalDestinationPath,
            copyResolvedSymlinks = copyResolvedSymlinks
        ).let {
            if (it.isNotSuccessful) return it.cast()
        }

        fileService.ensureEntityIndexed(
            path = canonicalDestinationPath,
            ownerId = user.userId,
            userAction = UserAction.COPY_FILE,
            reusePathEntity = false,
        ).let {
            if (it.isNotSuccessful) return it.cast()
        }

        val fileMeta = fileService.getFullMetadata(
            user = user,
            rawPath = rawDestinationPath,
            canonicalPath = canonicalDestinationPath,
        ).let {
            if (it.isNotSuccessful) return Result.error("File was copied. Server failed to provide file metadata.")
            it.value
        }

        return Result.ok(fileMeta)
    }

}