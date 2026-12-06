package org.filemat.server.module.file.service.filesystem.fileOperation

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import org.filemat.server.common.model.Result
import org.filemat.server.common.State
import org.filemat.server.config.platform.WindowsNative
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.testutil.FileOperationMocks
import org.filemat.server.testutil.assertNotSuccessful
import org.filemat.server.testutil.assertSuccess
import org.filemat.server.testutil.createCaseSensitiveFolder
import org.filemat.server.testutil.directoryLinkOrSkip
import org.filemat.server.testutil.isReadOnly
import org.filemat.server.testutil.junctionOrSkip
import org.filemat.server.testutil.setReadOnly
import org.filemat.server.testutil.symlinkOrSkip
import org.filemat.server.testutil.withFileLocked
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Test

class FilesystemCopyServiceTest {

    @TempDir
    lateinit var tempDir: Path

    // The data folder is not used: the copy tests never touch it
    private val mocks = FileOperationMocks { tempDir }
    private val fileService = mocks.fileService
    private val user = mocks.user

    private val readable = mutableSetOf<Path>()

    private val service = FilesystemCopyService(
        logService = mocks.logService,
        fileService = fileService,
        fileLockService = mocks.fileLockService,
        entityService = mocks.entityService,
        state = State(env = emptyMap()),
    )

    @BeforeEach
    fun setup() {
        readable.clear()
        every { fileService.isAllowedToAccessFile(any(), any(), any()) } answers {
            val path = (invocation.args[1] as FilePath).path
            if (path in readable) Result.ok() else Result.reject("You do not have permission to access this file.")
        }
    }

    @Test
    fun `unread files do not create dest folder`() {
        val source = tempDir.resolve("folder")
        val destParent = tempDir.resolve("dest")
        val dest = destParent.resolve("folder")
        Files.createDirectories(source)
        Files.createDirectories(destParent)
        Files.writeString(source.resolve("file.txt"), "content")

        val result = copy(source, dest)

        assertNotSuccessful(result)
        assertFalse(Files.exists(dest))
        assertTrue(Files.exists(source.resolve("file.txt")))
    }

    @Test
    fun `empty folder is created at dest`() {
        val source = tempDir.resolve("empty")
        val destParent = tempDir.resolve("dest")
        val dest = destParent.resolve("empty")
        Files.createDirectories(source)
        Files.createDirectories(destParent)
        readable.add(source)

        val result = copy(source, dest)

        assertSuccess(result)
        assertTrue(Files.isDirectory(dest))
        assertTrue(Files.exists(source))
    }

    @Test
    fun `nested READ still creates dest path for allowed file`() {
        val source = tempDir.resolve("folder")
        val nested = source.resolve("nested")
        val destParent = tempDir.resolve("dest")
        val dest = destParent.resolve("folder")
        Files.createDirectories(nested)
        Files.createDirectories(destParent)
        Files.writeString(nested.resolve("allowed.txt"), "ok")
        Files.writeString(source.resolve("denied.txt"), "no")
        readable.add(nested.resolve("allowed.txt"))

        val result = copy(source, dest)

        assertNotSuccessful(result)
        assertTrue(Files.exists(dest.resolve("nested").resolve("allowed.txt")))
        assertFalse(Files.exists(dest.resolve("denied.txt")))
        assertTrue(Files.exists(nested.resolve("allowed.txt")))
        assertTrue(Files.exists(source.resolve("denied.txt")))
    }

    @Test
    fun `denied nested folder does not create dest a b`() {
        val source = tempDir.resolve("folder")
        val nested = source.resolve("a").resolve("b")
        val destParent = tempDir.resolve("dest")
        val dest = destParent.resolve("folder")
        Files.createDirectories(nested)
        Files.createDirectories(destParent)
        Files.writeString(nested.resolve("secret.txt"), "no")

        val result = copy(source, dest)

        assertNotSuccessful(result)
        assertFalse(Files.exists(dest))
        assertFalse(Files.exists(dest.resolve("a")))
        assertFalse(Files.exists(dest.resolve("a").resolve("b")))
        assertTrue(Files.exists(nested.resolve("secret.txt")))
    }

    @Test
    fun `denied sibling folder is not created when another file copies`() {
        val source = tempDir.resolve("folder")
        val deniedNested = source.resolve("a").resolve("b")
        val destParent = tempDir.resolve("dest")
        val dest = destParent.resolve("folder")
        Files.createDirectories(deniedNested)
        Files.createDirectories(destParent)
        Files.writeString(deniedNested.resolve("secret.txt"), "no")
        Files.writeString(source.resolve("ok.txt"), "ok")
        readable.add(source.resolve("ok.txt"))

        val result = copy(source, dest)

        assertNotSuccessful(result)
        assertTrue(Files.exists(dest.resolve("ok.txt")))
        assertFalse(Files.exists(dest.resolve("a")))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a folder the system refuses to open says it is a permission problem`() {
        val source = tempDir.resolve("folder")
        val locked = source.resolve("locked")
        Files.createDirectories(locked)
        Files.writeString(source.resolve("ok.txt"), "ok")
        readable.add(source.resolve("ok.txt"))
        Files.setPosixFilePermissions(locked, emptySet())
        try {
            // root opens it anyway
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(locked))

            val result = copy(source, tempDir.resolve("dest"))

            assertEquals("1 item could not be copied. Missing permission to copy file.", result.error)
            assertTrue(Files.exists(tempDir.resolve("dest").resolve("ok.txt")))
        } finally {
            Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `junction in a folder does not copy its target contents`() {
        val outside = tempDir.resolve("outside")
        Files.createDirectories(outside)
        val outsideFile = Files.writeString(outside.resolve("secret.txt"), "secret")
        val source = tempDir.resolve("folder")
        val dest = tempDir.resolve("dest")
        Files.createDirectories(source)
        Files.writeString(source.resolve("ok.txt"), "ok")
        junctionOrSkip(source.resolve("junction"), outside)
        readable.add(source.resolve("ok.txt"))
        readable.add(source.resolve("junction"))

        val result = copy(source, dest)

        // The rest is copied, and nothing is made where the junction was
        assertTrue(result.isNotSuccessful)
        assertEquals("1 item could not be copied. Links to folders were not copied.", result.error)
        assertTrue(Files.exists(dest.resolve("ok.txt")))
        assertFalse(Files.exists(dest.resolve("junction"), LinkOption.NOFOLLOW_LINKS))
        assertEquals("secret", Files.readString(outsideFile))
    }

    @Test
    fun `a junction alone is not copied`() {
        val outside = Files.createDirectories(tempDir.resolve("outside"))
        Files.writeString(outside.resolve("secret.txt"), "secret")
        val junction = tempDir.resolve("junction")
        junctionOrSkip(junction, outside)
        readable.add(junction)
        val dest = tempDir.resolve("copy")

        val result = copy(junction, dest)

        assertEquals("Links to folders cannot be copied.", result.error)
        assertFalse(Files.exists(dest, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `a folder with only a junction makes no folder at the destination`() {
        val outside = Files.createDirectories(tempDir.resolve("outside"))
        val source = Files.createDirectories(tempDir.resolve("folder"))
        junctionOrSkip(source.resolve("junction"), outside)
        readable.add(source.resolve("junction"))
        val dest = tempDir.resolve("dest")

        val result = copy(source, dest)

        assertEquals("1 item could not be copied. Links to folders were not copied.", result.error)
        assertFalse(Files.exists(dest, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `a symbolic link to a folder is copied as a link`() {
        val outside = Files.createDirectories(tempDir.resolve("outside"))
        Files.writeString(outside.resolve("secret.txt"), "secret")
        val source = Files.createDirectories(tempDir.resolve("folder"))
        symlinkOrSkip(source.resolve("link"), outside)
        readable.add(source.resolve("link"))
        val dest = tempDir.resolve("dest")

        assertSuccess(copy(source, dest))

        assertTrue(Files.isSymbolicLink(dest.resolve("link")))
        assertEquals(outside, Files.readSymbolicLink(dest.resolve("link")))
    }

    @Test
    fun `with links followed, a file in a linked folder is checked where it really is`() {
        val base = tempDir.toRealPath()
        val secret = Files.createDirectories(base.resolve("secret"))
        Files.writeString(secret.resolve("id_rsa"), "key")
        val source = Files.createDirectories(base.resolve("usb"))
        symlinkOrSkip(source.resolve("keys"), secret)
        val following = FilesystemCopyService(
            logService = mocks.logService,
            fileService = fileService,
            fileLockService = mocks.fileLockService,
            entityService = mocks.entityService,
            state = State(env = mapOf("FM_FOLLOW_SYMBOLIC_LINKS" to "true")),
        )
        fun copyFollowing(dest: Path) = following.copyFile(
            canonicalSource = FilePath.ofAlreadyNormalized(source),
            canonicalDestination = FilePath.ofAlreadyNormalized(dest),
            user = user,
            ignorePermissions = false,
            copyResolvedSymlinks = true,
        )

        // Allowed under the link's path only: not copied
        readable.add(source.resolve("keys").resolve("id_rsa"))
        assertNotSuccessful(copyFollowing(base.resolve("copy1")))
        assertFalse(Files.exists(base.resolve("copy1").resolve("keys").resolve("id_rsa")))

        // Allowed where it really is: copied
        readable.add(secret.resolve("id_rsa"))
        assertSuccess(copyFollowing(base.resolve("copy2")))
        assertEquals("key", Files.readString(base.resolve("copy2").resolve("keys").resolve("id_rsa")))
    }

    private fun copy(source: Path, dest: Path) = service.copyFile(
        canonicalSource = FilePath.ofAlreadyNormalized(source),
        canonicalDestination = FilePath.ofAlreadyNormalized(dest),
        user = user,
        ignorePermissions = false,
        copyResolvedSymlinks = false,
    )

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a copy of a read-only file is read-only`() {
        val source = Files.writeString(tempDir.resolve("a.txt"), "x")
        setReadOnly(source)
        readable.add(source)
        val dest = tempDir.resolve("b.txt")

        assertSuccess(copy(source, dest))

        assertTrue(isReadOnly(dest))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a copy to a name that differs only in case already exists`() {
        val source = Files.writeString(tempDir.resolve("a.txt"), "x")
        readable.add(source)

        val result = copy(source, tempDir.resolve("A.txt"))

        assertNotSuccessful(result)
        assertEquals("A file or folder already exists at the destination.", result.error)
    }

    @Test
    fun `a copy onto the file itself already exists`() {
        val source = Files.writeString(tempDir.resolve("a.txt"), "x")
        readable.add(source)

        val result = copy(source, source)

        assertNotSuccessful(result)
        assertEquals("A file or folder already exists at the destination.", result.error)
        assertEquals("x", Files.readString(source))
    }

    @Test
    fun `a copy of a folder onto itself already exists`() {
        val source = Files.createDirectories(tempDir.resolve("folder"))
        readable.add(source)

        val result = copy(source, source)

        assertNotSuccessful(result)
        assertEquals("A file or folder already exists at the destination.", result.error)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a file locked by another program is not copied`() {
        val source = Files.writeString(tempDir.resolve("a.txt"), "x")
        readable.add(source)
        val dest = tempDir.resolve("b.txt")

        val result = withFileLocked(source) { copy(source, dest) }

        assertTrue(result.isConflict, "Got $result")
        assertEquals("File is in use.", result.error)
        assertFalse(Files.exists(dest))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a case-sensitive folder stays case-sensitive, with names that differ only in case`() {
        val source = Files.createDirectory(tempDir.resolve("src"))
        val caseSensitive = createCaseSensitiveFolder(source, "cs")
        val lower = Files.writeString(caseSensitive.resolve("a.txt"), "lower")
        val upper = Files.writeString(caseSensitive.resolve("A.txt"), "upper")
        val empty = createCaseSensitiveFolder(source, "empty")
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("src")
        readable.addAll(listOf(lower, upper, empty))

        assertSuccess(copy(source, dest))

        val copiedFolder = dest.resolve("cs")
        assertEquals(true, WindowsNative.isCaseSensitiveDirectory(copiedFolder))
        assertEquals(true, WindowsNative.isCaseSensitiveDirectory(dest.resolve("empty")))
        assertEquals(false, WindowsNative.isCaseSensitiveDirectory(dest))
        assertEquals("lower", Files.readString(copiedFolder.resolve("a.txt")))
        assertEquals("upper", Files.readString(copiedFolder.resolve("A.txt")))
        assertTrue(Files.isDirectory(empty))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `copying a case-sensitive folder without Full control of the destination says why it failed`() {
        val source = Files.createDirectory(tempDir.resolve("src"))
        val caseSensitive = Files.createDirectory(source.resolve("cs"))
        val lower = Files.writeString(caseSensitive.resolve("a.txt"), "lower")
        val dest = Files.createDirectory(tempDir.resolve("dest")).resolve("src")
        readable.add(lower)

        mockkObject(WindowsNative)
        val result = try {
            // As a normal user without Full control of the destination: the folder has the flag, and no new folder can get it
            every { WindowsNative.isCaseSensitiveDirectory(any()) } answers { firstArg<Path>().fileName == caseSensitive.fileName }
            every { WindowsNative.setCaseSensitiveDirectory(any()) } returns null
            every { WindowsNative.isElevatedOrSystem() } returns false
            copy(source, dest)
        } finally {
            unmockkObject(WindowsNative)
        }

        assertTrue(result.rejected)
        assertEquals("1 item could not be copied. Copying a case-sensitive folder needs the account running Filemat to have Full control of the destination folder.", result.error)
        assertFalse(Files.exists(dest))
        assertEquals("lower", Files.readString(lower))
    }

    // With links on, a file reached through a linked folder is checked where it really is

    private fun copyFollowingLinks(source: Path, dest: Path, state: State = State(env = mapOf("FM_FOLLOW_SYMBOLIC_LINKS" to "true"))) =
        FilesystemCopyService(
            logService = mocks.logService,
            fileService = fileService,
            fileLockService = mocks.fileLockService,
            entityService = mocks.entityService,
            state = state,
        ).copyFile(
            canonicalSource = FilePath.ofAlreadyNormalized(source),
            canonicalDestination = FilePath.ofAlreadyNormalized(dest),
            user = user,
            ignorePermissions = false,
            // Same drive: the copied file is not a link itself
            copyResolvedSymlinks = false,
        )

    @Test
    fun `with links on, a file in a linked folder is checked where it really is, not only through the link`() {
        val base = tempDir.toRealPath()
        val secret = Files.createDirectories(base.resolve("secret"))
        Files.writeString(secret.resolve("id_rsa"), "key")
        val exposed = Files.createDirectories(base.resolve("exposed"))
        directoryLinkOrSkip(exposed.resolve("keys"), secret)
        val throughLink = exposed.resolve("keys").resolve("id_rsa")
        // Allowed under the link's path only
        readable.add(throughLink)

        val result = copyFollowingLinks(throughLink, base.resolve("copy"))

        assertNotSuccessful(result)
        assertFalse(Files.exists(base.resolve("copy")))
    }

    @Test
    fun `with links on, the data folder can't be copied through a linked folder`() {
        val base = tempDir.toRealPath()
        val dataFolder = Files.createDirectories(base.resolve("data"))
        Files.writeString(dataFolder.resolve("filemat-server.db"), "tokens")
        val exposed = Files.createDirectories(base.resolve("exposed"))
        directoryLinkOrSkip(exposed.resolve("lnk"), dataFolder)
        val throughLink = exposed.resolve("lnk").resolve("filemat-server.db")
        // The file checks pass: only the data folder rule stands in the way
        every { fileService.isAllowedToAccessFile(any(), any(), any()) } returns Result.ok()
        val state = State(env = mapOf("FM_FOLLOW_SYMBOLIC_LINKS" to "true"), dataFolderPath = dataFolder)

        val result = try {
            copyFollowingLinks(throughLink, base.resolve("copy.db"), state)
        } finally {
            // JUnit deletes `data` first, and can't delete a junction whose target is gone
            Files.delete(exposed.resolve("lnk"))
        }

        assertNotSuccessful(result)
        assertFalse(Files.exists(base.resolve("copy.db")))
    }

    // Copy makes no empty folder the user can't read

    @Test
    fun `an empty subfolder the user can't read is not copied`() {
        val source = Files.createDirectories(tempDir.resolve("folder"))
        Files.createDirectories(source.resolve("private"))
        Files.createDirectories(source.resolve("public"))
        val ok = Files.writeString(source.resolve("ok.txt"), "ok")
        readable.addAll(listOf(ok, source.resolve("public")))
        val dest = tempDir.resolve("dest")

        copy(source, dest)

        assertTrue(Files.exists(dest.resolve("ok.txt")))
        assertTrue(Files.isDirectory(dest.resolve("public")))
        assertFalse(Files.exists(dest.resolve("private")))
    }

    // Old entities at the destination belong to files that are gone, so the copies don't take them over

    @Test
    fun `old entities at the destination are set aside before the copies arrive`() {
        val source = Files.createDirectories(tempDir.resolve("x"))
        Files.writeString(source.resolve("report.pdf"), "new")
        readable += listOf(source, source.resolve("report.pdf"))
        val dest = Files.createDirectories(tempDir.resolve("b")).resolve("x")
        var destExisted: Boolean? = null
        every { mocks.entityService.orphanMissingBelow(FilePath.ofAlreadyNormalized(dest), any()) } answers {
            destExisted = Files.exists(dest)
            Result.ok()
        }

        assertSuccess(copy(source, dest))

        assertEquals(false, destExisted)
        assertTrue(Files.exists(dest.resolve("report.pdf")))
    }

    @Test
    fun `when the old entities can't be set aside, nothing is copied`() {
        val source = Files.writeString(tempDir.resolve("a.txt"), "new")
        readable.add(source)
        val dest = tempDir.resolve("b.txt")
        every { mocks.entityService.orphanMissingBelow(any(), any()) } returns Result.error("Database is down.")

        assertNotSuccessful(copy(source, dest))

        assertFalse(Files.exists(dest))
    }
}
