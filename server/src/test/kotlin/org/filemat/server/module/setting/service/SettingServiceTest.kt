package org.filemat.server.module.setting.service

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.filemat.server.common.State
import org.filemat.server.common.model.Result
import org.filemat.server.config.Props
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.file.service.TusService
import org.filemat.server.module.log.service.LogService
import org.filemat.server.module.setting.repository.SettingRepository
import org.filemat.server.testutil.assertRejected
import org.filemat.server.testutil.assertSuccess
import org.filemat.server.testutil.testPrincipal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SettingServiceTest {

    private val settingRepository = mockk<SettingRepository>(relaxed = true)
    private val logService = mockk<LogService>(relaxed = true)
    private val tusService = mockk<TusService>(relaxed = true)
    private val state = State(env = emptyMap())
    private val service = newService(state)

    private fun newService(state: State) = SettingService(
        settingRepository,
        logService,
        tusService,
        state,
    )


    @Test
    fun `stores a content base URL verbatim`() {
        val url = "https://203.0.113.10:8080/filemat/"
        val result = service.set_contentBaseUrl(testPrincipal(), url)

        assertSuccess(result)
        assertEquals(url, result.value)
        assertEquals(url, state.app.contentBaseUrl.url)
        verify { settingRepository.setSetting(Props.Settings.contentBaseUrl, url, any()) }
    }

    @Test
    fun `allows clearing the content base URL`() {
        val result = service.set_contentBaseUrl(testPrincipal(), "")

        assertSuccess(result)
        assertEquals("", result.value)
        assertEquals("", state.app.contentBaseUrl.url)
    }

    @Test
    fun `trims a content base URL and treats whitespace as empty`() {
        val padded = service.set_contentBaseUrl(testPrincipal(), "  https://203.0.113.10:8080  ")
        assertSuccess(padded)
        assertEquals("https://203.0.113.10:8080", padded.value)

        val blank = service.set_contentBaseUrl(testPrincipal(), "   ")
        assertSuccess(blank)
        assertEquals("", blank.value)
        assertEquals("", state.app.contentBaseUrl.url)
    }

    @Test
    fun `rejects an http content base URL`() {
        val result = service.set_contentBaseUrl(testPrincipal(), "http://203.0.113.10:8080")

        assertRejected(result)
        verify(exactly = 0) { settingRepository.setSetting(any(), any(), any()) }
    }

    @Test
    fun `rejects a value that is not an https URL`() {
        val result = service.set_contentBaseUrl(testPrincipal(), "not-a-url")

        assertRejected(result)
        verify(exactly = 0) { settingRepository.setSetting(any(), any(), any()) }
    }

    @Test
    fun `rejects a relative path as a content base URL`() {
        val result = service.set_contentBaseUrl(testPrincipal(), "/api/v1/file/content")

        assertRejected(result)
        verify(exactly = 0) { settingRepository.setSetting(any(), any(), any()) }
    }

    @Test
    fun `rejects a content base URL with a query or fragment`() {
        val query = service.set_contentBaseUrl(testPrincipal(), "https://cdn.example?tenant=x")
        val fragment = service.set_contentBaseUrl(testPrincipal(), "https://cdn.example/#files")

        assertRejected(query)
        assertRejected(fragment)
        verify(exactly = 0) { settingRepository.setSetting(any(), any(), any()) }
    }

    @Test
    fun `rejects content base URL when locked by env`() {
        val lockedService = newService(State(env = mapOf("FM_CONTENT_BASE_URL" to "https://env.example")))

        val result = lockedService.set_contentBaseUrl(testPrincipal(), "https://example.com")

        assertRejected(result)
        verify(exactly = 0) { settingRepository.setSetting(any(), any(), any()) }
    }

    @Test
    fun `rejects unauthenticated toggle when locked by env`() {
        val lockedService = newService(State(env = mapOf("FM_CONTENT_BASE_URL_FOR_UNAUTHENTICATED" to "false")))

        val result = lockedService.set_contentBaseUrlForUnauthenticated(testPrincipal(), true)

        assertRejected(result)
        verify(exactly = 0) { settingRepository.setSetting(any(), any(), any()) }
    }

    @Test
    fun `the upload folder can't be a root, the data folder or a folder that contains it`(@TempDir tempDir: Path) {
        val dataFolder = Files.createDirectory(tempDir.resolve("data")).toRealPath()
        val state = State(env = emptyMap(), dataFolderPath = dataFolder).apply { app.uploadFolderPath = dataFolder.resolve("uploads").toString() }
        val service = newService(state)

        listOf(dataFolder, tempDir, dataFolder.root).forEach { folder ->
            assertRejected(service.set_uploadFolderPath(testPrincipal(), FilePath.ofAlreadyNormalized(folder)))
        }
        verify(exactly = 0) { settingRepository.setSetting(Props.Settings.uploadFolderPath, any(), any()) }
    }

    @Test
    fun `changing the upload folder moves the uploads in progress`(@TempDir tempDir: Path) {
        val dataFolder = Files.createDirectory(tempDir.resolve("data")).toRealPath()
        val oldFolder = dataFolder.resolve("uploads")
        val state = State(env = emptyMap(), dataFolderPath = dataFolder).apply { app.uploadFolderPath = oldFolder.toString() }
        every { tusService.moveUploadsInProgress(any(), any()) } returns Result.ok()
        every { tusService.initializeTusService() } returns true
        val newFolder = tempDir.resolve("uploads")

        val result = newService(state).set_uploadFolderPath(testPrincipal(), FilePath.ofAlreadyNormalized(newFolder))

        assertSuccess(result)
        assertEquals(FilePath.ofAlreadyNormalized(newFolder).pathString, state.app.uploadFolderPath)
        verify { tusService.moveUploadsInProgress(oldFolder, newFolder) }
    }

    @Test
    fun `uploads in progress that can't move are a warning, not a failure`(@TempDir tempDir: Path) {
        val dataFolder = Files.createDirectory(tempDir.resolve("data")).toRealPath()
        val state = State(env = emptyMap(), dataFolderPath = dataFolder).apply { app.uploadFolderPath = dataFolder.resolve("uploads").toString() }
        every { tusService.moveUploadsInProgress(any(), any()) } returns Result.error("The `.filemat-uploads` folder could not be moved there (x).")
        every { tusService.initializeTusService() } returns true
        val newFolder = tempDir.resolve("uploads")

        val result = newService(state).set_uploadFolderPath(testPrincipal(), FilePath.ofAlreadyNormalized(newFolder))

        assertSuccess(result)
        assertEquals(FilePath.ofAlreadyNormalized(newFolder).pathString, state.app.uploadFolderPath)
        assertEquals("Uploads in progress will start over. The `.filemat-uploads` folder could not be moved there (x).", result.value.warning)
    }

    @Test
    fun `changing the upload folder moves only tus's folder, not a user's uploads and locks folders`(@TempDir tempDir: Path) {
        val dataFolder = Files.createDirectory(tempDir.resolve("data")).toRealPath()
        val oldFolder = Files.createDirectory(tempDir.resolve("old")).toRealPath()
        val newFolder = tempDir.resolve("new").toAbsolutePath()
        val tusFolder = Files.createDirectories(oldFolder.resolve(Props.uploadSubfolderName).resolve("uploads").resolve("id"))
        Files.writeString(tusFolder.resolve("data"), "part")
        Files.createDirectories(oldFolder.resolve("uploads").resolve("mine"))
        Files.createDirectories(oldFolder.resolve("locks"))
        Files.writeString(oldFolder.resolve("locks").resolve("a.txt"), "user's")
        val state = State(env = emptyMap(), dataFolderPath = dataFolder).apply { app.uploadFolderPath = oldFolder.toString() }
        val realTusService = TusService(mockk(), mockk(), logService, mockk(), state)
        every { tusService.uploadLock } returns realTusService.uploadLock
        every { tusService.moveUploadsInProgress(any(), any()) } answers { realTusService.moveUploadsInProgress(firstArg(), secondArg()) }
        every { tusService.initializeTusService() } returns true

        assertSuccess(newService(state).set_uploadFolderPath(testPrincipal(), FilePath.ofAlreadyNormalized(newFolder)))

        assertEquals("part", Files.readString(newFolder.resolve(Props.uploadSubfolderName).resolve("uploads").resolve("id").resolve("data")))
        assertFalse(Files.exists(oldFolder.resolve(Props.uploadSubfolderName)))
        assertTrue(Files.isDirectory(oldFolder.resolve("uploads").resolve("mine")))
        assertEquals("user's", Files.readString(oldFolder.resolve("locks").resolve("a.txt")))
        assertEquals(listOf(Props.uploadSubfolderName), Files.list(newFolder).use { list -> list.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `removeSetting deletes the row`() {
        assertSuccess(service.removeSetting(Props.Settings.appSetupCode))

        verify(exactly = 1) { settingRepository.removeSetting(Props.Settings.appSetupCode) }
    }
}
