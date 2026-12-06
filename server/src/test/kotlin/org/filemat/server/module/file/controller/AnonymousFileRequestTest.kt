package org.filemat.server.module.file.controller

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.filemat.server.common.util.RateLimiter
import org.filemat.server.module.file.service.FileLockService
import org.filemat.server.module.file.service.file.FileService
import org.filemat.server.module.file.service.filesystem.FilesystemService
import org.filemat.server.testutil.testPrincipal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest

/**
 * Without a login and without a share link, the file endpoints answer 401 before they look at the path,
 * so the answer never tells whether a path exists.
 */
class AnonymousFileRequestTest {

    private val fileService = mockk<FileService>()
    private val filesystemService = mockk<FilesystemService>()
    private val fileController = FileController(
        fileService = fileService,
        tusService = mockk(),
        filesystemService = filesystemService,
        fileLockService = FileLockService(),
        rateLimiter = RateLimiter(),
    )
    private val utilController = FileUtilController(
        fileService = fileService,
        thumbnailService = mockk(),
        logService = mockk(relaxed = true),
        rateLimiter = RateLimiter(),
    )

    private val path = "/missing/or/not"

    private fun anonymous() = MockHttpServletRequest()

    @Test
    fun `every file endpoint answers 401 without touching the path`() {
        val codes = listOf(
            fileController.streamFileContentMapping(anonymous(), path, null, null).statusCode.value(),
            fileController.getFileLastModifiedDateMapping(anonymous(), path, null).statusCode.value(),
            utilController.imageThumbnailMapping(anonymous(), path, null, null).statusCode.value(),
            utilController.videoPreviewMapping(anonymous(), path, null, null).statusCode.value(),
            utilController.contentMetadataMapping(anonymous(), path, null).statusCode.value(),
        )

        assertEquals(listOf(401, 401, 401, 401, 401), codes)
        verify(exactly = 0) { fileService.resolvePathWithOptionalShare(any(), any(), any(), any()) }
        verify(exactly = 0) { fileService.getContentMetadata(any(), any(), any()) }
        verify(exactly = 0) { filesystemService.getSize(any()) }
    }

    @Test
    fun `content metadata of many paths answers 401 without touching the paths`() {
        every { fileService.getContentMetadataBatch(any(), any(), any()) } returns emptyMap()
        val code = utilController.contentMetadataBatchMapping(anonymous(), "[\"$path\"]", null).statusCode.value()

        assertEquals(401, code)
        verify(exactly = 0) { fileService.getContentMetadataBatch(any(), any(), any()) }
    }

    private fun manyPaths(count: Int) = (1..count).joinToString(",", "[", "]") { "\"/f$it.jpg\"" }

    @Test
    fun `a share link's visitor gets at most 150 paths per batch`() {
        every { fileService.getContentMetadataBatch(any(), any(), any()) } returns emptyMap()

        val code = utilController.contentMetadataBatchMapping(anonymous(), manyPaths(400), "share-token").statusCode.value()

        assertEquals(200, code)
        verify { fileService.getContentMetadataBatch(null, match { it.size == FileUtilController.MAX_ANONYMOUS_BATCH_PATHS }, "share-token") }
    }

    @Test
    fun `a logged-in user still gets more paths per batch`() {
        every { fileService.getContentMetadataBatch(any(), any(), any()) } returns emptyMap()
        val request = MockHttpServletRequest().apply { setAttribute("auth", testPrincipal()) }

        utilController.contentMetadataBatchMapping(request, manyPaths(400), null)

        verify { fileService.getContentMetadataBatch(any(), match { it.size == 400 }, null) }
    }
}
