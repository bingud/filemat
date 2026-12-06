package org.filemat.server.module.file.service.file.component

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.filemat.server.common.State
import org.filemat.server.common.model.Result
import org.filemat.server.module.auth.model.Principal
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.file.service.file.FileService
import org.filemat.server.module.file.service.filesystem.FilesystemService
import org.filemat.server.testutil.assertRejected
import org.filemat.server.testutil.directoryLinkOrSkip
import org.filemat.server.testutil.resolvingPaths
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class FileCopyServiceTest {

    @TempDir
    lateinit var tempDir: Path

    private var followLinks = false
    private val fileService = mockk<FileService>().resolvingPaths { followLinks }
    private val filesystemService = mockk<FilesystemService>()
    private val service = FileCopyService(fileService, filesystemService, State(env = emptyMap()))

    @Test
    fun `a copy to a root folder is refused instead of failing`() {
        val file = Files.writeString(tempDir.toRealPath().resolve("a.txt"), "x")
        val root = FilePath.ofAlreadyNormalized(file.root)

        assertRejected(service.copyFile(mockk<Principal>(relaxed = true), FilePath.ofAlreadyNormalized(file), root))

        verify(exactly = 0) { filesystemService.copyFile(any(), any(), any(), any(), any()) }
    }

    // With links on, the copied file is checked where it really is, like move and delete do

    /** `exposed/keys` is a link to `secret`, a folder only reachable through the link. Returns the key through the link and where it really is. */
    private fun keyInLinkedFolder(): Pair<Path, Path> {
        val base = tempDir.toRealPath()
        val secret = Files.createDirectories(base.resolve("secret"))
        val key = Files.writeString(secret.resolve("id_rsa"), "key")
        val exposed = Files.createDirectories(base.resolve("exposed"))
        directoryLinkOrSkip(exposed.resolve("keys"), secret)
        return exposed.resolve("keys").resolve("id_rsa") to key
    }

    private fun followingLinks(): FileCopyService {
        followLinks = true
        return FileCopyService(fileService, filesystemService, State(env = mapOf("FM_FOLLOW_SYMBOLIC_LINKS" to "true")))
    }

    @Test
    fun `with links on, a file in a linked folder is checked where it really is`() {
        val (throughLink, _) = keyInLinkedFolder()
        // Allowed under the link's path only, as when an exposed folder holds a link to a hidden or sensitive one
        every { fileService.isAllowedToAccessFile(any(), any(), any()) } answers {
            if (secondArg<FilePath>().path == throughLink) Result.ok() else Result.reject("This file is blocked.")
        }
        every { fileService.isAllowedToEditFile(any(), any(), any()) } returns Result.ok()
        // An error, not a rejection, so a copy that gets this far fails the test
        every { filesystemService.copyFile(any(), any(), any(), any(), any()) } returns Result.error("Copied.")

        val result = followingLinks().copyFile(mockk(relaxed = true), FilePath.ofAlreadyNormalized(throughLink), FilePath.ofAlreadyNormalized(tempDir.toRealPath().resolve("copy")))

        assertRejected(result)
        verify(exactly = 0) { filesystemService.copyFile(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `with links on, a file in a linked folder is copied from where it really is`() {
        val (throughLink, key) = keyInLinkedFolder()
        every { fileService.isAllowedToAccessFile(any(), any(), any()) } returns Result.ok()
        every { fileService.isAllowedToEditFile(any(), any(), any()) } returns Result.ok()
        every { filesystemService.copyFile(any(), any(), any(), any(), any()) } returns Result.reject("Stop here.")

        followingLinks().copyFile(mockk(relaxed = true), FilePath.ofAlreadyNormalized(throughLink), FilePath.ofAlreadyNormalized(tempDir.toRealPath().resolve("copy")))

        verify { filesystemService.copyFile(canonicalSource = FilePath.ofAlreadyNormalized(key), canonicalDestination = any(), user = any(), ignorePermissions = any(), copyResolvedSymlinks = any()) }
    }
}
