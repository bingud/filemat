package org.filemat.server.module.file.service.filesystem.fileOperation

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import org.filemat.server.common.model.Result
import org.filemat.server.common.InternalFolder
import org.filemat.server.common.State
import org.filemat.server.config.Props
import org.filemat.server.config.platform.FileIdentity
import org.filemat.server.config.platform.Platform
import org.filemat.server.config.platform.WindowsNative
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.log.model.LogType
import org.filemat.server.module.user.model.UserAction
import org.filemat.server.testutil.FileOperationMocks
import org.filemat.server.testutil.assertNotSuccessful
import org.filemat.server.testutil.assertRejected
import org.filemat.server.testutil.assertSuccess
import org.filemat.server.testutil.createCaseSensitiveFolder
import org.filemat.server.testutil.isReadOnly
import org.filemat.server.testutil.junctionOrSkip
import org.filemat.server.testutil.setReadOnly
import org.filemat.server.testutil.withFileOpen
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Test
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.EnumSet

class FilesystemMoveServiceTest {

    @TempDir
    lateinit var tempDir: Path

    @TempDir
    lateinit var dataFolder: Path

    private val mocks = FileOperationMocks { dataFolder }
    private val fileService = mocks.fileService
    private val entityService = mocks.entityService
    private val user = mocks.user

    private val movable = mutableSetOf<Path>()

    /** Paths that have an entity row, like a folder with a permission, share or saved entry. Most folders have none. */
    private val entities = mutableSetOf<Path>()

    private val service by lazy {
        FilesystemMoveService(
            logService = mocks.logService,
            fileService = fileService,
            fileLockService = mocks.fileLockService,
            entityService = entityService,
            thumbnailService = mocks.thumbnailService,
            state = mocks.state,
        )
    }

    @BeforeEach
    fun setup() {
        movable.clear()
        entities.clear()
        every { fileService.isAllowedToMoveFile(any(), any(), any()) } answers {
            val path = (invocation.args[1] as FilePath).path
            if (path in movable) Result.ok() else Result.reject("You do not have permission to move this file.")
        }
        every { fileService.isPathMovable(any(), any()) } returns Result.ok()
        every { entityService.move(any(), any(), any()) } returns Result.ok()
        // Like the real ones: a path without an entity is not found
        every { entityService.getByPath(any(), any()) } answers {
            val pathKey = firstArg<String>()
            if (entities.any { FilePath.ofAlreadyNormalized(it).pathKey == pathKey }) Result.ok(mockk()) else Result.notFound()
        }
        every { entityService.duplicateEntity(any(), any(), any()) } answers {
            if (firstArg<FilePath>().path in entities) Result.ok(mockk()) else Result.notFound()
        }
    }

    @Test
    fun `read-only folder does not create dest folder`() {
        val source = tempDir.resolve("folder")
        val destParent = tempDir.resolve("dest")
        val dest = destParent.resolve("folder")
        Files.createDirectories(source)
        Files.createDirectories(destParent)
        Files.writeString(source.resolve("file.txt"), "content")

        val result = move(source, dest)

        assertNotSuccessful(result)
        assertFalse(Files.exists(dest))
        assertTrue(Files.exists(source.resolve("file.txt")))
    }

    @Test
    fun `system folder is refused before any of its contents move`() {
        val source = tempDir.resolve("system")
        val dest = tempDir.resolve("dest").resolve("system")
        Files.createDirectories(source.resolve("sub"))
        Files.createDirectories(dest.parent)
        Files.writeString(source.resolve("sub").resolve("file.txt"), "content")
        movable.addAll(listOf(source, source.resolve("sub"), source.resolve("sub").resolve("file.txt")))
        every { fileService.isPathMovable(FilePath.ofAlreadyNormalized(source), any()) } returns Result.reject("This system folder cannot be moved.")

        val result = move(source, dest)

        assertRejected(result)
        assertEquals("This system folder cannot be moved.", result.error)
        assertFalse(Files.exists(dest))
        assertTrue(Files.exists(source.resolve("sub").resolve("file.txt")))
    }

    @Test
    fun `empty folder with MOVE is created at dest`() {
        val source = tempDir.resolve("empty")
        val destParent = tempDir.resolve("dest")
        val dest = destParent.resolve("empty")
        Files.createDirectories(source)
        Files.createDirectories(destParent)
        movable.add(source)

        val result = move(source, dest)

        assertSuccess(result)
        assertTrue(Files.isDirectory(dest))
        assertFalse(Files.exists(source))
    }

    @Test
    fun `nested MOVE still creates dest path for allowed file`() {
        val source = tempDir.resolve("folder")
        val nested = source.resolve("nested")
        val destParent = tempDir.resolve("dest")
        val dest = destParent.resolve("folder")
        Files.createDirectories(nested)
        Files.createDirectories(destParent)
        Files.writeString(nested.resolve("allowed.txt"), "ok")
        Files.writeString(source.resolve("denied.txt"), "no")
        movable.add(nested.resolve("allowed.txt"))

        val result = move(source, dest)

        assertNotSuccessful(result)
        assertTrue(Files.exists(dest.resolve("nested").resolve("allowed.txt")))
        assertFalse(Files.exists(dest.resolve("denied.txt")))
        assertTrue(Files.exists(source.resolve("denied.txt")))
        assertFalse(Files.exists(nested.resolve("allowed.txt")))
    }

    @Test
    fun `folder with MOVE but no movable children does not create dest`() {
        val source = tempDir.resolve("folder")
        val destParent = tempDir.resolve("dest")
        val dest = destParent.resolve("folder")
        Files.createDirectories(source)
        Files.createDirectories(destParent)
        Files.writeString(source.resolve("file.txt"), "content")
        movable.add(source)

        val result = move(source, dest)

        assertNotSuccessful(result)
        assertFalse(Files.exists(dest))
        assertTrue(Files.exists(source.resolve("file.txt")))
    }

    @Test
    fun `junction is moved as a link without moving its target contents`() {
        val outside = tempDir.resolve("outside")
        Files.createDirectories(outside)
        val outsideFile = Files.writeString(outside.resolve("keep.txt"), "keep")
        val source = tempDir.resolve("junction")
        val dest = tempDir.resolve("moved")
        junctionOrSkip(source, outside)
        movable.add(source)

        val result = move(source, dest)

        assertSuccess(result)
        assertFalse(Files.exists(source, LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.exists(dest, LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", Files.readString(outsideFile))
    }

    @Test
    fun `junction inside a moved folder is not recursed into`() {
        val outside = tempDir.resolve("outside")
        Files.createDirectories(outside)
        val outsideFile = Files.writeString(outside.resolve("keep.txt"), "keep")
        val source = tempDir.resolve("folder")
        val dest = tempDir.resolve("dest")
        Files.createDirectories(source)
        junctionOrSkip(source.resolve("junction"), outside)
        movable.add(source)
        movable.add(source.resolve("junction"))

        val result = move(source, dest)

        assertSuccess(result)
        assertFalse(Files.exists(source))
        assertEquals("keep", Files.readString(outsideFile))
    }

    @Test
    fun `a junction whose target is gone can be moved`() {
        val outside = Files.createDirectories(tempDir.resolve("outside"))
        val source = tempDir.resolve("junction")
        val dest = tempDir.resolve("moved")
        junctionOrSkip(source, outside)
        Files.delete(outside)
        movable.add(source)

        assertSuccess(move(source, dest))

        assertFalse(Files.exists(source, LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.exists(dest, LinkOption.NOFOLLOW_LINKS))
        // JUnit's cleanup can't remove a junction whose target is gone
        Files.delete(dest)
    }

    private fun move(source: Path, dest: Path) = service.moveFile(
        source = FilePath.ofAlreadyNormalized(source),
        destination = FilePath.ofAlreadyNormalized(dest),
        user = user,
        ignorePermissions = false,
        isRename = false,
    )

    private fun allowRename() {
        every { fileService.isAllowedToRenameFile(any(), any(), any()) } answers {
            val path = (invocation.args[1] as FilePath).path
            if (path in movable) Result.ok() else Result.reject("You do not have permission to rename this file.")
        }
    }

    private fun names(folder: Path) = folder.listDirectoryEntries().map { it.fileName.toString() }.sorted()

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a change of case renames the file`() {
        allowRename()
        val source = Files.writeString(tempDir.resolve("photo.jpg"), "x")
        val dest = tempDir.resolve("Photo.jpg")
        movable.add(source)

        assertSuccess(move(source, dest))

        assertEquals(listOf("Photo.jpg"), names(tempDir))
        verify { entityService.move(FilePath.ofAlreadyNormalized(source), FilePath.ofAlreadyNormalized(dest), any()) }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a change of case renames a folder and keeps its contents`() {
        allowRename()
        val folder = Files.createDirectory(tempDir.resolve("folder"))
        val child = Files.writeString(folder.resolve("a.txt"), "x")
        movable.addAll(listOf(folder, child))

        assertSuccess(move(folder, tempDir.resolve("Folder")))

        assertEquals(listOf("Folder"), names(tempDir))
        assertEquals("x", Files.readString(tempDir.resolve("Folder").resolve("a.txt")))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a change of case needs rename permission on the folder contents`() {
        allowRename()
        val folder = Files.createDirectory(tempDir.resolve("folder"))
        Files.writeString(folder.resolve("a.txt"), "x")
        movable.add(folder)

        assertNotSuccessful(move(folder, tempDir.resolve("Folder")))

        assertEquals(listOf("folder"), names(tempDir))
    }

    @Test
    fun `names that differ in case are different files in a case-sensitive folder`() {
        val folder = if (Platform.isWindows) createCaseSensitiveFolder(tempDir, "cs") else Files.createDirectory(tempDir.resolve("cs"))
        val source = Files.writeString(folder.resolve("a.txt"), "a")
        Files.writeString(folder.resolve("A.txt"), "b")
        movable.add(source)

        val result = move(source, folder.resolve("A.txt"))

        assertNotSuccessful(result)
        assertEquals("A file or folder already exists at the destination.", result.error)
        assertEquals("a", Files.readString(folder.resolve("a.txt")))
        assertEquals("b", Files.readString(folder.resolve("A.txt")))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a file in use is not moved`() {
        val source = Files.writeString(tempDir.resolve("a.txt"), "x")
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("a.txt")
        movable.add(source)

        val result = withFileOpen(source) { move(source, dest) }

        assertTrue(result.isConflict)
        assertEquals("File is in use.", result.error)
        assertTrue(Files.exists(source))
        assertFalse(Files.exists(dest))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a folder is moved except the file in use`() {
        val folder = Files.createDirectory(tempDir.resolve("folder"))
        val open = Files.writeString(folder.resolve("open.txt"), "x")
        val other = Files.writeString(folder.resolve("other.txt"), "y")
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("folder")
        movable.addAll(listOf(folder, open, other))

        val result = withFileOpen(open) { move(folder, dest) }

        assertTrue(result.isConflict)
        assertEquals("Failed to move 1 file. Some files are in use by another program.", result.error)
        assertTrue(Files.exists(open))
        assertTrue(Files.exists(dest.resolve("other.txt")))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a read-only file is moved on the same drive and stays read-only`() {
        val source = Files.writeString(tempDir.resolve("a.txt"), "x")
        setReadOnly(source)
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("a.txt")
        movable.add(source)

        assertSuccess(move(source, dest))

        assertFalse(Files.exists(source))
        assertTrue(isReadOnly(dest))
    }

    private fun uploadedFile(): Path {
        val uploads = Files.createDirectories(dataFolder.resolve("uploads"))
        mocks.state.app.uploadFolderPath = uploads.toString()
        val folder = Files.createDirectories(uploads.resolve(Props.uploadSubfolderName).resolve("uploads").resolve("id"))
        return Files.writeString(folder.resolve("data"), "upload")
    }

    @Test
    fun `an internal move never takes a user's own uploads folder in the upload folder`() {
        uploadedFile()
        val userFile = Files.writeString(Files.createDirectories(dataFolder.resolve("uploads").resolve("uploads").resolve("id")).resolve("a.txt"), "x")

        assertRejected(moveUpload(userFile, tempDir.resolve("a.txt")))

        assertTrue(Files.exists(userFile))
    }

    private fun moveUpload(source: Path, dest: Path) = service.moveFile(
        source = FilePath.ofAlreadyNormalized(source),
        destination = FilePath.ofAlreadyNormalized(dest),
        user = user,
        internalFolder = InternalFolder.UPLOADS,
    )

    @Test
    fun `a finished upload is moved out of the upload folder in the data folder without user checks`() {
        // The user may move nothing, and neither the data folder nor the upload folder is exposed
        val dest = tempDir.resolve("a.txt")

        assertSuccess(moveUpload(uploadedFile(), dest))

        assertEquals("upload", Files.readString(dest))
    }

    @Test
    fun `an upload is never moved into the data folder`() {
        val result = moveUpload(uploadedFile(), dataFolder.resolve("a.txt"))

        assertRejected(result)
        assertEquals("Cannot move files into Filemat data folder.", result.error)
    }

    @Test
    fun `an upload is never moved through a link into the data folder`() {
        val link = tempDir.resolve("link")
        junctionOrSkip(link, dataFolder)
        try {
            assertRejected(moveUpload(uploadedFile(), link.resolve("a.txt")))

            assertFalse(Files.exists(dataFolder.resolve("a.txt")))
        } finally {
            // Removes the link only. The temp folder cleanup can't delete a link whose target is already gone.
            Files.delete(link)
        }
    }

    @Test
    fun `an internal move only takes files from the upload folder`() {
        uploadedFile()
        val database = Files.writeString(dataFolder.resolve("filemat-server.db"), "db")
        val outside = Files.writeString(tempDir.resolve("b.txt"), "b")

        assertRejected(moveUpload(database, tempDir.resolve("db")))
        assertRejected(moveUpload(outside, tempDir.resolve("c.txt")))

        assertTrue(Files.exists(database))
        assertTrue(Files.exists(outside))
    }

    @Test
    fun `a user move of a data folder file is refused`() {
        val database = Files.writeString(dataFolder.resolve("filemat-server.db"), "db")
        movable.add(database)

        val result = move(database, tempDir.resolve("db"))

        assertRejected(result)
        assertEquals("Cannot move Filemat data folder contents.", result.error)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a case-sensitive folder stays case-sensitive, with names that differ only in case`() {
        val source = Files.createDirectory(tempDir.resolve("src"))
        val caseSensitive = createCaseSensitiveFolder(source, "cs")
        val lower = Files.writeString(caseSensitive.resolve("a.txt"), "lower")
        val upper = Files.writeString(caseSensitive.resolve("A.txt"), "upper")
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("src")
        movable.addAll(listOf(source, caseSensitive, lower, upper))

        assertSuccess(move(source, dest))

        val movedFolder = dest.resolve("cs")
        assertEquals(true, WindowsNative.isCaseSensitiveDirectory(movedFolder))
        assertEquals(false, WindowsNative.isCaseSensitiveDirectory(dest))
        assertEquals("lower", Files.readString(movedFolder.resolve("a.txt")))
        assertEquals("upper", Files.readString(movedFolder.resolve("A.txt")))
        assertFalse(Files.exists(source))
    }

    /**
     * Runs [block] as a normal user without Full control of the destination sees it: [caseSensitive] has the flag, and no new folder can get it
     */
    private fun withoutCaseSensitiveRights(caseSensitive: Path, block: () -> Unit) {
        mockkObject(WindowsNative)
        try {
            every { WindowsNative.isCaseSensitiveDirectory(any()) } answers { firstArg<Path>().fileName == caseSensitive.fileName }
            every { WindowsNative.setCaseSensitiveDirectory(any()) } returns null
            every { WindowsNative.isElevatedOrSystem() } returns false
            block()
        } finally {
            unmockkObject(WindowsNative)
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a case-sensitive folder is moved on the same drive with one rename, without Full control of the destination`() {
        val source = Files.createDirectory(tempDir.resolve("src"))
        val caseSensitive = Files.createDirectory(source.resolve("cs"))
        val file = Files.writeString(caseSensitive.resolve("a.txt"), "lower")
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("src")
        movable.addAll(listOf(source, caseSensitive, file))

        withoutCaseSensitiveRights(caseSensitive) {
            assertSuccess(move(source, dest))
        }

        assertEquals("lower", Files.readString(dest.resolve("cs").resolve("a.txt")))
        assertFalse(Files.exists(source))
        // One move of the folder covers everything stored below it
        verify(exactly = 1) { entityService.move(any(), any(), any()) }
        verify { entityService.move(FilePath.ofAlreadyNormalized(source), FilePath.ofAlreadyNormalized(dest), any()) }
        verify { mocks.thumbnailService.moveCacheForPath(FilePath.ofAlreadyNormalized(file), FilePath.ofAlreadyNormalized(dest.resolve("cs").resolve("a.txt"))) }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a case-sensitive folder that can't be renamed as a whole says that it needs Full control of the destination`() {
        val source = Files.createDirectory(tempDir.resolve("src"))
        val caseSensitive = Files.createDirectory(source.resolve("cs"))
        val file = Files.writeString(caseSensitive.resolve("a.txt"), "lower")
        val denied = Files.writeString(source.resolve("denied.txt"), "no")
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("src")
        // One file may not be moved, so the folder is moved file by file
        movable.addAll(listOf(source, caseSensitive, file))

        var result: Result<Unit>? = null
        withoutCaseSensitiveRights(caseSensitive) {
            result = move(source, dest)
        }

        assertRejected(result!!)
        assertTrue(result!!.error!!.endsWith("Moving a case-sensitive folder to another drive, or only part of it, needs the account running Filemat to have Full control of the destination folder."), result!!.error)
        assertTrue(Files.exists(file))
        assertTrue(Files.exists(denied))
        assertFalse(Files.exists(dest.resolve("cs")))
    }

    @Test
    fun `a folder is moved on the same drive with one rename and keeps its file ID`() {
        val source = Files.createDirectory(tempDir.resolve("src"))
        val nested = Files.createDirectory(source.resolve("nested"))
        val file = Files.writeString(nested.resolve("a.txt"), "a")
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("renamed")
        movable.addAll(listOf(source, nested, file))
        val folderKey = FileIdentity.fileKey(source)

        assertSuccess(move(source, dest))

        assertEquals(folderKey, FileIdentity.fileKey(dest))
        assertEquals("a", Files.readString(dest.resolve("nested").resolve("a.txt")))
        assertFalse(Files.exists(source))
        verify(exactly = 1) { entityService.move(FilePath.ofAlreadyNormalized(source), FilePath.ofAlreadyNormalized(dest), any()) }
        verify { mocks.thumbnailService.moveCacheForPath(FilePath.ofAlreadyNormalized(file), FilePath.ofAlreadyNormalized(dest.resolve("nested").resolve("a.txt"))) }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun `a renamed private folder stays private`() {
        val source = Files.createDirectory(tempDir.resolve("private"))
        Files.setPosixFilePermissions(source, PosixFilePermissions.fromString("rwx------"))
        val file = Files.writeString(source.resolve("a.txt"), "a")
        val dest = tempDir.resolve("renamed")
        movable.addAll(listOf(source, file))

        assertSuccess(move(source, dest))

        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dest)))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a moved folder keeps an explicit permission set in Explorer`() {
        val source = Files.createDirectory(tempDir.resolve("src"))
        val file = Files.writeString(source.resolve("a.txt"), "a")
        val usersName = WindowsNative.accountNameOfSid("S-1-5-32-545") ?: error("BUILTIN\\Users not found")
        val view = Files.getFileAttributeView(source, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        val explicit = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(tempDir.fileSystem.userPrincipalLookupService.lookupPrincipalByName(usersName))
            .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA, AclEntryPermission.READ_ATTRIBUTES))
            .build()
        view.acl = listOf(explicit) + view.acl
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("src")
        movable.addAll(listOf(source, file))

        assertSuccess(move(source, dest))

        val acl = Files.getFileAttributeView(dest, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS).acl
        assertTrue(explicit in acl, acl.toString())
    }

    // A folder that is moved only in part stays in both places, and every file is in exactly one of them

    /**
     * The files below [root] with their contents, by path relative to it with `/`. Empty when [root] doesn't exist.
     */
    private fun filesIn(root: Path): Map<String, String> {
        if (!Files.exists(root)) return emptyMap()
        return Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) }.toList().associate { root.relativize(it).joinToString("/") to Files.readString(it) }
        }
    }

    private fun write(path: Path, content: String = path.fileName.toString()): Path {
        Files.createDirectories(path.parent)
        return Files.writeString(path, content)
    }

    @Test
    fun `a partly moved subfolder without an entity keeps the files that were moved`() {
        // The user may move the folders and b.txt, but not a.txt and c.txt
        val source = Files.createDirectory(tempDir.resolve("perm-back"))
        val a = write(source.resolve("a.txt"))
        val sub = Files.createDirectory(source.resolve("sub"))
        val b = write(sub.resolve("b.txt"))
        val c = write(sub.resolve("c.txt"))
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("perm-back")
        movable.addAll(listOf(source, sub, b))

        val result = move(source, dest)

        assertNotSuccessful(result)
        // Refused by the rights check, so the request is refused with its reason
        assertTrue(result.rejected, result.toString())
        assertEquals("Failed to move 2 files. You do not have permission to move this file.", result.errorOrNull)
        assertEquals(mapOf("sub/b.txt" to "b.txt"), filesIn(dest))
        assertEquals(mapOf("a.txt" to "a.txt", "sub/c.txt" to "c.txt"), filesIn(source))
        assertTrue(Files.exists(a) && Files.exists(c))
        verify(exactly = 1) { entityService.move(FilePath.ofAlreadyNormalized(b), FilePath.ofAlreadyNormalized(dest.resolve("sub").resolve("b.txt")), any()) }
        // Neither folder has an entity, so there is nothing to copy
        verify(exactly = 0) { entityService.duplicateEntity(any(), any(), any()) }
        verify(exactly = 0) { mocks.logService.error(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `files moved at every level of a partly moved folder are kept`() {
        val source = Files.createDirectory(tempDir.resolve("a"))
        val files = listOf("1.txt", "b/2.txt", "b/c/3.txt", "b/c/d/4.txt").map { write(source.resolve(it)) }
        val denied = write(source.resolve("b/c/d/denied.txt"))
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("a")
        movable.addAll(listOf(source, source.resolve("b"), source.resolve("b/c"), source.resolve("b/c/d")) + files)

        assertNotSuccessful(move(source, dest))

        assertEquals(mapOf("1.txt" to "1.txt", "b/2.txt" to "2.txt", "b/c/3.txt" to "3.txt", "b/c/d/4.txt" to "4.txt"), filesIn(dest))
        // Only the file that may not be moved stays, with the folders it is in
        assertEquals(mapOf("b/c/d/denied.txt" to "denied.txt"), filesIn(source))
        assertTrue(Files.exists(denied))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a file in use in a subfolder doesn't take the moved files with it`() {
        // On one drive: the folder can't be renamed as a whole, so it's moved file by file
        val source = Files.createDirectory(tempDir.resolve("lockdir"))
        val y = write(source.resolve("y.txt"))
        val x = write(source.resolve("sub/x.txt"))
        val locked = write(source.resolve("sub/locked.txt"))
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("lockdir")
        movable.addAll(listOf(source, source.resolve("sub"), y, x, locked))

        val result = withFileOpen(locked) { move(source, dest) }

        assertTrue(result.isConflict)
        assertEquals("Failed to move 1 file. Some files are in use by another program.", result.errorOrNull)
        assertEquals(mapOf("y.txt" to "y.txt", "sub/x.txt" to "x.txt"), filesIn(dest))
        assertEquals(mapOf("sub/locked.txt" to "locked.txt"), filesIn(source))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a folder made only for a file that then failed isn't left at the destination`() {
        val source = Files.createDirectory(tempDir.resolve("folder"))
        val y = write(source.resolve("y.txt"))
        val locked = write(source.resolve("sub/locked.txt"))
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("folder")
        movable.addAll(listOf(source, source.resolve("sub"), y, locked))

        withFileOpen(locked) { move(source, dest) }

        assertEquals(mapOf("y.txt" to "y.txt"), filesIn(dest))
        assertFalse(Files.exists(dest.resolve("sub")))
        assertTrue(Files.exists(locked))
    }

    @Test
    fun `the entity of a partly moved folder is copied to the destination with its permissions`() {
        val source = Files.createDirectory(tempDir.resolve("folder"))
        val sub = Files.createDirectory(source.resolve("sub"))
        val moved = write(sub.resolve("moved.txt"))
        write(sub.resolve("denied.txt"))
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("folder")
        movable.addAll(listOf(source, sub, moved))
        // Only the subfolder has a permission of its own
        entities.add(sub)

        assertNotSuccessful(move(source, dest))

        assertEquals(mapOf("sub/moved.txt" to "moved.txt"), filesIn(dest))
        verify(exactly = 1) { entityService.duplicateEntity(any(), any(), any()) }
        verify { entityService.duplicateEntity(FilePath.ofAlreadyNormalized(sub), FilePath.ofAlreadyNormalized(dest.resolve("sub")), any()) }
    }

    @Test
    fun `a folder the user may not move keeps the files moved by their own grants and gets its permissions copied`() {
        val source = Files.createDirectory(tempDir.resolve("folder"))
        val allowed = write(source.resolve("allowed.txt"))
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("folder")
        movable.add(allowed)
        entities.add(source)

        assertNotSuccessful(move(source, dest))

        assertEquals(mapOf("allowed.txt" to "allowed.txt"), filesIn(dest))
        assertTrue(Files.isDirectory(source))
        verify(exactly = 1) { entityService.duplicateEntity(FilePath.ofAlreadyNormalized(source), FilePath.ofAlreadyNormalized(dest), any()) }
    }

    @Test
    fun `a partly moved folder keeps the moved files when its permissions can't be copied`() {
        val source = Files.createDirectory(tempDir.resolve("folder"))
        val moved = write(source.resolve("moved.txt"))
        val denied = write(source.resolve("denied.txt"))
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("folder")
        movable.addAll(listOf(source, moved))
        entities.add(source)
        every { entityService.duplicateEntity(any(), any(), any()) } returns Result.error("Database is down.")

        assertNotSuccessful(move(source, dest))

        assertEquals(mapOf("moved.txt" to "moved.txt"), filesIn(dest))
        assertTrue(Files.exists(denied))
        verify(exactly = 1) {
            mocks.logService.error(LogType.SYSTEM, UserAction.MOVE_FILE, any(), match { "Database is down." in it }, any(), any(), any(), any())
        }
    }

    @Test
    fun `a partly moved folder keeps the moved files when its entity can't be read`() {
        val source = Files.createDirectory(tempDir.resolve("folder"))
        val moved = write(source.resolve("moved.txt"))
        write(source.resolve("denied.txt"))
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("folder")
        movable.addAll(listOf(source, moved))
        every { entityService.getByPath(any(), any()) } returns Result.error("Database is down.")

        assertNotSuccessful(move(source, dest))

        assertEquals(mapOf("moved.txt" to "moved.txt"), filesIn(dest))
        verify(exactly = 0) { entityService.duplicateEntity(any(), any(), any()) }
        verify(exactly = 1) { mocks.logService.error(LogType.SYSTEM, UserAction.MOVE_FILE, any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a folder that holds the data folder is not moved in part`() {
        // Like renaming AppData/Local, which holds the Filemat folder. Delete refuses such a folder.
        val holder = Files.createDirectory(tempDir.resolve("Local"))
        val data = Files.createDirectory(holder.resolve("Filemat"))
        val other = Files.writeString(Files.createDirectory(holder.resolve("OtherApp")).resolve("settings.json"), "{}")
        movable.addAll(listOf(holder, holder.resolve("OtherApp"), other))
        allowRename()
        val service = FilesystemMoveService(
            logService = mocks.logService,
            fileService = fileService,
            fileLockService = mocks.fileLockService,
            entityService = entityService,
            thumbnailService = mocks.thumbnailService,
            state = State(env = emptyMap(), dataFolderPath = data.toRealPath()),
        )

        val result = service.moveFile(
            source = FilePath.ofAlreadyNormalized(holder),
            destination = FilePath.ofAlreadyNormalized(tempDir.resolve("Local2")),
            user = user,
            ignorePermissions = false,
            isRename = true,
        )

        // Nothing moved, not everything but the data folder
        assertTrue(Files.exists(other), "The other program's files were moved away")
        assertFalse(Files.exists(tempDir.resolve("Local2")))
        assertRejected(result)
    }

    // Old entities at the destination belong to files that are gone, so the moved files don't take them over

    @Test
    fun `old entities at the destination are set aside before the files arrive`() {
        val source = Files.createDirectories(tempDir.resolve("x"))
        Files.writeString(source.resolve("report.pdf"), "new")
        movable += listOf(source, source.resolve("report.pdf"))
        val dest = Files.createDirectories(tempDir.resolve("b")).resolve("x")
        var destExisted: Boolean? = null
        every { entityService.orphanMissingBelow(FilePath.ofAlreadyNormalized(dest), any()) } answers {
            destExisted = Files.exists(dest)
            Result.ok()
        }

        assertSuccess(move(source, dest))

        assertEquals(false, destExisted)
        assertTrue(Files.exists(dest.resolve("report.pdf")))
    }

    @Test
    fun `a file moved onto a path with an old entity sets it aside too`() {
        val source = Files.writeString(tempDir.resolve("a.txt"), "new")
        movable.add(source)
        val dest = tempDir.resolve("b.txt")

        assertSuccess(move(source, dest))

        verify(exactly = 1) { entityService.orphanMissingBelow(FilePath.ofAlreadyNormalized(dest), any()) }
    }

    @Test
    fun `when the old entities can't be set aside, nothing is moved`() {
        val source = Files.writeString(tempDir.resolve("a.txt"), "new")
        movable.add(source)
        val dest = tempDir.resolve("b.txt")
        every { entityService.orphanMissingBelow(any(), any()) } returns Result.error("Database is down.")

        assertNotSuccessful(move(source, dest))

        assertTrue(Files.exists(source))
        assertFalse(Files.exists(dest))
    }

    @Test
    fun `a folder that can't move in one rename checks each file once`() {
        val source = Files.createDirectory(tempDir.resolve("photos"))
        val files = listOf("a.jpg", "b.jpg", "z.jpg").map { Files.writeString(source.resolve(it), it) }
        // z.jpg may not be moved, so the one rename gives up and the folder is moved file by file
        movable.addAll(listOf(source) + files.dropLast(1))
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("photos")

        move(source, dest)

        (listOf(source) + files).forEach { path ->
            verify(atMost = 1) { fileService.isAllowedToMoveFile(any(), FilePath.ofAlreadyNormalized(path), any()) }
        }
        assertTrue(Files.exists(dest.resolve("a.jpg")))
        assertTrue(Files.exists(source.resolve("z.jpg")))
    }
}
