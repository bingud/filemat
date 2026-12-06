package org.filemat.server.module.file.service.file

import kotlinx.coroutines.flow.Flow
import org.filemat.server.common.State
import com.github.f4b6a3.ulid.Ulid
import org.filemat.server.common.model.Result
import org.filemat.server.common.model.cast
import org.filemat.server.common.model.onFailure
import org.filemat.server.common.util.*
import org.filemat.server.module.auth.model.Principal
import org.filemat.server.module.file.model.*
import org.filemat.server.module.file.service.EntityService
import org.filemat.server.module.file.service.file.component.*
import org.filemat.server.module.file.service.file.component.FileContentService.EditFileResult
import org.filemat.server.module.permission.model.FilePermission
import org.filemat.server.module.sharedFile.model.FileShare
import org.filemat.server.module.sharedFile.model.MissingFileShare
import org.filemat.server.module.sharedFile.resolveSharedFilePath
import org.filemat.server.module.user.model.UserAction
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import java.io.InputStream
import java.nio.file.Path
import java.util.zip.ZipOutputStream


/**
 * Service to interact with files.
 */
@Service
class FileService(
    private val entityService: EntityService,
    @Lazy private val fileContentService: FileContentService,
    @Lazy private val fileMoveService: FileMoveService,
    @Lazy private val fileCopyService: FileCopyService,
    @Lazy private val fileDeletionService: FileDeletionService,
    @Lazy private val fileFolderEntriesService: FileFolderEntriesService,
    @Lazy private val fileSecurityService: FileSecurityService,
    @Lazy private val fileMetadataService: FileMetadataService,
    @Lazy private val fileContentMetadataService: FileContentMetadataService,
    @Lazy private val fileEntryListsService: FileEntryListsService,
    private val state: State,
) {

    // --- File Content operations ---

    fun addFileToZip(
        zip: ZipOutputStream,
        rawPath: FilePath,
        existingBaseZipPath: Path?,
        principal: Principal?,
        shareToken: String?
    ) = fileContentService.addFileToZip(
        zip = zip,
        rawPath = rawPath,
        existingBaseZipPath = existingBaseZipPath,
        principal = principal,
        shareToken = shareToken
    )

    fun getFileContent(
        user: Principal?,
        rawPath: FilePath,
        existingCanonicalPath: FilePath? = null,
        existingPathContainsSymlink: Boolean? = false,
        range: LongRange? = null,
        ignorePermissions: Boolean = false
    ): Result<InputStream> = fileContentService.getFileContent(
        user = user,
        rawPath = rawPath,
        existingCanonicalPath = existingCanonicalPath,
        range = range,
        ignorePermissions = ignorePermissions,
    )

    fun createFolder(user: Principal, rawPath: FilePath): Result<FullFileMetadata>
            = fileContentService.createFolder(user = user, rawPath = rawPath)

    fun createBlankFile(user: Principal, rawPath: FilePath): Result<FullFileMetadata>
             = fileContentService.createBlankFile(user, rawPath)

    // --- File Operations ---

    fun moveFile(user: Principal, rawPath: FilePath, rawNewPath: FilePath): Result<Unit>
            = fileMoveService.moveFile(user = user, rawPath = rawPath, rawDestinationPath = rawNewPath)

    fun moveMultipleFiles(user: Principal, rawPaths: List<FilePath>, rawNewParentPath: FilePath): Result<MoveFilesResult>
            = fileMoveService.moveMultipleFiles(user = user, rawPaths = rawPaths, rawNewParentPath = rawNewParentPath)

    fun copyFile(user: Principal, rawPath: FilePath, rawDestinationPath: FilePath): Result<FullFileMetadata>
            = fileCopyService.copyFile(user = user, rawPath = rawPath, rawDestinationPath = rawDestinationPath)

    fun editFile(user: Principal, rawPath: FilePath, newContent: String): Result<EditFileResult>
            = fileContentService.editFile(user = user, rawPath = rawPath, newContent = newContent)

    /**
     * @return The deleted paths, and the paths that failed with why
     */
    fun deleteFiles(user: Principal, rawPathList: List<FilePath>): DeleteFilesResult = fileDeletionService.deleteFiles(user = user, rawPathList = rawPathList)

    // --- Folder Entries ---

    fun <T : AbstractFileMetadata> getFolderEntries(
        user: Principal?,
        canonicalPath: FilePath,
        foldersOnly: Boolean = false,
        ignorePermissions: Boolean = false,
        metaMapper: (meta: FileMetadata, getFull: (meta: FileMetadata) -> FullFileMetadata?) -> T?
    ): Result<List<T>> = fileFolderEntriesService.getFolderEntries(
        user = user,
        canonicalPath = canonicalPath,
        foldersOnly = foldersOnly,
        ignorePermissions = ignorePermissions,
        metaMapper = metaMapper
    )

    fun getFolderEntries(
        user: Principal?,
        canonicalPath: FilePath,
        foldersOnly: Boolean = false,
        ignorePermissions: Boolean = false,
    ): Result<List<FullFileMetadata>> = fileFolderEntriesService.getFolderEntries(user = user, canonicalPath = canonicalPath, foldersOnly = foldersOnly, ignorePermissions = ignorePermissions)

    suspend fun calculateFolderSize(user: Principal, rawPath: FilePath): Result<FolderSize>
            = fileFolderEntriesService.calculateFolderSize(user = user, rawPath = rawPath)

    fun prepareFolderSize(user: Principal, rawPath: FilePath): Result<FilePath>
            = fileFolderEntriesService.prepareFolderSize(user = user, rawPath = rawPath)

    suspend fun measurePreparedFolderSize(canonicalPath: FilePath): Result<FolderSize>
            = fileFolderEntriesService.measurePreparedFolderSize(canonicalPath = canonicalPath)

    // --- Metadata ---

    fun getFileOrFolderEntries(user: Principal, rawPath: FilePath, foldersOnly: Boolean = false): Result<Pair<FullFileMetadata, List<FullFileMetadata>?>>
            = fileMetadataService.getFileOrFolderEntries(user = user, rawPath = rawPath, foldersOnly = foldersOnly)

    fun getSharedFileOrFolderEntries(rawPath: FilePath, foldersOnly: Boolean = false, shareToken: String): Result<Pair<FileMetadata, List<FileMetadata>?>>
            = fileMetadataService.getSharedFileOrFolderEntries(rawPath = rawPath, foldersOnly = foldersOnly, shareToken = shareToken)

    fun getFullMetadata(user: Principal?, rawPath: FilePath, canonicalPath: FilePath, ignorePermissions: Boolean = false): Result<FullFileMetadata>
            = fileMetadataService.getFullMetadata(user = user, rawPath = rawPath, canonicalPath = canonicalPath, ignorePermissions = ignorePermissions)

    fun getMetadata(user: Principal?, rawPath: FilePath, isPathCanonical: Boolean = false, ignorePermissions: Boolean = false): Result<FileMetadata>
            = fileMetadataService.getMetadata(
            user = user,
            rawPath = rawPath,
            isPathCanonical = isPathCanonical,
            ignorePermissions = ignorePermissions,
        )

    fun getContentMetadata(user: Principal?, rawPath: FilePath, shareToken: String?): Result<FileContentMetadata>
            = fileContentMetadataService.getContentMetadata(user = user, rawPath = rawPath, shareToken = shareToken)

    fun getContentMetadataBatch(user: Principal?, rawPaths: List<FilePath>, shareToken: String?): Map<String, FileContentMetadata>
            = fileContentMetadataService.getContentMetadataBatch(user = user, rawPaths = rawPaths, shareToken = shareToken)

    // --- Entry lists ---

    fun searchFiles(
        user: Principal?,
        canonicalPath: FilePath,
        text: String,
        isShared: Boolean = false,
        shareRelativePath: FilePath? = null,
        shareToken: String? = null,
        userAction: UserAction
    ): Result<Flow<Result<FullFileMetadata>>> = fileEntryListsService.searchFiles(
        user = user,
        canonicalPath = canonicalPath,
        text = text,
        isShared = isShared,
        shareRelativePath = shareRelativePath,
        shareToken = shareToken,
        userAction = userAction
    )

    fun getPermittedFileList(user: Principal): Result<List<FullFileMetadata>>
             = fileEntryListsService.getPermittedFileList(user = user)

    fun getSharedFileList(user: Principal, getAll: Boolean, userAction: UserAction): Result<List<FullFileMetadata>>
            = fileEntryListsService.getSharedFileList(user = user, getAll = getAll, userAction = userAction)

    fun getMissingSharedFiles(user: Principal, getAll: Boolean, userAction: UserAction): Result<List<MissingFileShare>>
            = fileEntryListsService.getMissingSharedFiles(user = user, getAll = getAll, userAction = userAction)

    // --- File security ---

    fun getActualFilePermissions(user: Principal, canonicalPath: FilePath): Set<FilePermission>
            = fileSecurityService.getActualFilePermissions(user = user, canonicalPath = canonicalPath)

    fun resolvePathFor(user: Principal?, rawPath: FilePath): Result<FilePath>
            = fileSecurityService.resolvePathFor(user = user, rawPath = rawPath)

    fun hasPermissionToAccessFile(user: Principal?, canonicalPath: FilePath): Result<Unit>
            = fileSecurityService.hasPermissionToAccessFile(user = user, canonicalPath = canonicalPath)

    fun isAllowedToAccessFile(user: Principal?, canonicalPath: FilePath, ignorePermissions: Boolean? = null): Result<Unit>
        = fileSecurityService.isAllowedToAccessFile(user = user, canonicalPath = canonicalPath, ignorePermissions = ignorePermissions)

    fun isAllowedToEditFile(user: Principal, canonicalPath: FilePath, ignorePermissions: Boolean? = null): Result<Unit>
            = fileSecurityService.isAllowedToEditFile(user = user, canonicalPath = canonicalPath, ignorePermissions = ignorePermissions)

    fun isAllowedToMoveFile(user: Principal, canonicalPath: FilePath, ignorePermissions: Boolean? = null): Result<Unit>
            = fileSecurityService.isAllowedToMoveFile(user = user, canonicalPath = canonicalPath, ignorePermissions = ignorePermissions)

    fun isPathMovable(canonicalPath: FilePath, verb: String = "moved"): Result<Unit>
            = fileSecurityService.isPathMovable(canonicalPath = canonicalPath, verb = verb)

    fun isAllowedToRenameFile(user: Principal, canonicalPath: FilePath, ignorePermissions: Boolean? = null): Result<Unit>
            = fileSecurityService.isAllowedToRenameFile(user = user, canonicalPath = canonicalPath, ignorePermissions = ignorePermissions)

    fun isAllowedToDeleteFile(user: Principal, canonicalPath: FilePath, ignorePermissions: Boolean? = null): Result<Unit>
            = fileSecurityService.isAllowedToDeleteFile(user = user, canonicalPath = canonicalPath, ignorePermissions = ignorePermissions)

    fun isAllowedToShareFile(user: Principal, canonicalPath: FilePath, ignorePermissions: Boolean? = null): Result<Unit>
            = fileSecurityService.isAllowedToShareFile(user = user, canonicalPath = canonicalPath, ignorePermissions = ignorePermissions)

    fun hasAdminAccess(user: Principal): Boolean = fileSecurityService.hasAdminAccess(user = user)

    fun verifyEntityIdentity(path: FilePath, userAction: UserAction): Result<Unit>
            = fileSecurityService.verifyEntityIdentity(path = path, userAction = userAction)

    fun ensureEntityIndexed(
        path: FilePath,
        ownerId: Ulid?,
        userAction: UserAction,
        reusePathEntity: Boolean = false,
    ): Result<Unit> = fileSecurityService.ensureEntityIndexed(
        path = path,
        ownerId = ownerId,
        userAction = userAction,
        reusePathEntity = reusePathEntity,
    )

    // --- Utilities ---

    /**
     * Resolves a client path, scoping it under the shared root when [shareToken] is present.
     *
     * Every shared-file operation (listing, content, zip, search, thumbnails, last-modified, and future IO)
     * must obtain filesystem paths through this function so share symlink policy is applied once:
     * outbound targets are followed only when [FileShare.followSymlinks] is true; in-tree targets still
     * require the system-wide follow-symlinks setting. Recursive walks must re-check descendants with
     * [org.filemat.server.module.sharedFile.resolveSharedDescendant].
     * Without a share, a missing path is answered for [user] as by [resolvePathFor].
     */
    fun resolvePathWithOptionalShare(path: FilePath, shareToken: String?, existingEntity: FilesystemEntity? = null, user: Principal? = null): Result<FilePath> {
        if (shareToken != null) {
            val entity = existingEntity ?: entityService.getByShareToken(shareToken = shareToken).onFailure { return it.cast() }.value
            val sharePathStr = entity.path ?: return Result.notFound()
            val shareRoot = resolvePath(FilePath.of(sharePathStr), state.app.followSymlinks).onFailure { return it.cast() }.value
            val resolved = resolveSharedFilePath(
                relativePath = path,
                shareRoot = shareRoot,
                followSymlinks = state.app.followSymlinks,
                followOutboundSymlinks = FileShare.followSymlinks,
            ).onFailure { return it }.value
            // A blocked path (hidden, sensitive, the data folder) answers like a missing one, so a link tells nothing about it
            if (fileSecurityService.isPathAllowed(resolved).isNotSuccessful) return Result.notFound()
            return Result.ok(resolved)
        }

        return resolvePathFor(user, path)
    }
}