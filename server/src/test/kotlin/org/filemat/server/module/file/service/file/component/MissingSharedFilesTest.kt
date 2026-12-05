package org.filemat.server.module.file.service.file.component

import com.github.f4b6a3.ulid.Ulid
import com.github.f4b6a3.ulid.UlidCreator
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.filemat.server.common.State
import org.filemat.server.common.model.Result
import org.filemat.server.common.util.unixNow
import org.filemat.server.module.file.model.FilesystemEntity
import org.filemat.server.module.file.service.EntityService
import org.filemat.server.module.file.service.FileLockService
import org.filemat.server.module.permission.model.SystemPermission
import org.filemat.server.module.role.model.Role
import org.filemat.server.module.sharedFile.model.FileShare
import org.filemat.server.module.sharedFile.service.FileShareService
import org.filemat.server.module.user.model.UserAction
import org.filemat.server.testutil.assertRejected
import org.filemat.server.testutil.assertSuccess
import org.filemat.server.testutil.testPrincipal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * The Shared page lists the shares whose file is gone, so their owner can delete them
 */
class MissingSharedFilesTest {

    @TempDir
    lateinit var tempDir: Path

    private val state = State(env = emptyMap())
    private val fileShareService = mockk<FileShareService>()
    private val entityService = mockk<EntityService>()
    private val user = testPrincipal(username = "owner")

    private val service = FileEntryListsService(
        fileLockService = FileLockService(),
        fileService = mockk(relaxed = true),
        fileShareService = fileShareService,
        entityService = entityService,
        filesystemService = mockk(relaxed = true),
        savedFileService = mockk(relaxed = true),
        entityPermissionService = mockk(relaxed = true),
        state = state,
    )

    private val entities = mutableMapOf<Ulid, Result<FilesystemEntity>>()

    @BeforeEach
    fun setup() {
        every { entityService.getById(any(), any()) } answers { entities[firstArg()] ?: Result.notFound() }
    }

    /** A share of a file at [path] (null: the entity has no path), made [age] seconds ago */
    private fun share(path: Path?, owner: Ulid = user.userId, age: Long = 0, entity: Result<FilesystemEntity>? = null): FileShare {
        val fileId = UlidCreator.getUlid()
        entities[fileId] = entity ?: Result.ok(FilesystemEntity(fileId, path?.toString(), null, false, owner, path?.toString()))
        return FileShare("share-$fileId", fileId, owner, unixNow() - age, 0, false)
    }

    private fun ownShares(vararg shares: FileShare) {
        every { fileShareService.getSharesByUserId(user.userId, any()) } returns Result.ok(shares.toList())
    }

    private fun missing(getAll: Boolean = false) = service.getMissingSharedFiles(user, getAll, UserAction.GET_FILE_SHARES)

    @Test
    fun `a share whose file was deleted is listed with where the file was`() {
        val gone = tempDir.resolve("gone.txt")
        val kept = Files.writeString(tempDir.resolve("kept.txt"), "x")
        val goneShare = share(gone)
        ownShares(goneShare, share(kept))

        val result = missing()

        assertSuccess(result)
        val listed = result.value.single()
        assertEquals(goneShare.shareId, listed.shareId)
        assertEquals(goneShare.fileId, listed.fileId)
        assertEquals(gone.toString(), listed.path)
    }

    @Test
    fun `a share whose entity lost its path is listed without one`() {
        ownShares(share(null))

        assertNull(missing().value.single().path)
    }

    @Test
    fun `a share of a folder or of a link whose target is gone is not missing`() {
        val folder = Files.createDirectory(tempDir.resolve("folder"))
        val target = Files.writeString(tempDir.resolve("target.txt"), "x")
        val link = tempDir.resolve("link.txt")
        val hasLink = runCatching { Files.createSymbolicLink(link, target) }.isSuccess
        Files.delete(target)
        ownShares(*listOfNotNull(share(folder), if (hasLink) share(link) else null).toTypedArray())

        assertEquals(emptyList<Any>(), missing().value)
    }

    @Test
    fun `a share whose entity can't be read is left out, since it can't be deleted either`() {
        ownShares(share(null, entity = Result.notFound()), share(null, entity = Result.error("Database is down.")))

        assertEquals(emptyList<Any>(), missing().value)
    }

    @Test
    fun `the newest missing share comes first`() {
        val old = share(tempDir.resolve("old.txt"), age = 3_600)
        val new = share(tempDir.resolve("new.txt"), age = 10)
        ownShares(old, new)

        assertEquals(listOf(new.shareId, old.shareId), missing().value.map { it.shareId })
    }

    @Test
    fun `all missing shares need MANAGE_ALL_FILE_SHARES`() {
        assertRejected(missing(getAll = true))

        verify(exactly = 0) { fileShareService.getAllShares(any()) }
    }

    @Test
    fun `an admin sees the missing shares of everyone`() {
        val roleId = UlidCreator.getUlid()
        state.auth.roleMap[roleId] = Role(roleId, "share admins", unixNow(), listOf(SystemPermission.MANAGE_ALL_FILE_SHARES))
        val admin = testPrincipal(username = "admin", roles = listOf(roleId))
        val someoneElse = share(tempDir.resolve("theirs.txt"), owner = UlidCreator.getUlid())
        every { fileShareService.getAllShares(any()) } returns Result.ok(listOf(someoneElse))

        val result = service.getMissingSharedFiles(admin, getAll = true, UserAction.GET_FILE_SHARES)

        assertEquals(listOf(someoneElse.shareId), result.value.map { it.shareId })
        assertEquals(someoneElse.userId, result.value.single().userId)
    }

    @Test
    fun `a failed share lookup is an error`() {
        every { fileShareService.getSharesByUserId(any(), any()) } returns Result.error("Database is down.")

        assertEquals(true, missing().hasError)
    }
}
