package org.filemat.server.common

import org.filemat.server.config.properties.SensitiveFolderPaths
import org.filemat.server.config.platform.PathPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * The switches an admin sets with environment variables. A typo must never open more than the default does,
 * and a switch set in the environment can't be changed from the admin page.
 */
class StateConfigTest {

    @TempDir
    lateinit var dataFolder: Path

    private fun app(vararg env: Pair<String, String>) = State(env = env.toMap(), dataFolderPath = dataFolder).app

    /** Values that are not exactly `true` or `false` */
    private val badValues = listOf("yes", "no", "1", "0", "TRUE", "False", " true", "true ", "", "on")

    @Test
    fun `a bad value of a safety switch keeps the safe default`() {
        badValues.forEach { bad ->
            assertTrue(app("FM_HIDE_SENSITIVE_FOLDERS" to bad).hideSensitiveFolders, "FM_HIDE_SENSITIVE_FOLDERS=[$bad]")
            assertFalse(app("FM_ALLOW_READ_DATA_FOLDER" to bad).allowReadDataFolder, "FM_ALLOW_READ_DATA_FOLDER=[$bad]")
            assertFalse(app("FM_ALLOW_WRITE_DATA_FOLDER" to bad).allowWriteDataFolder, "FM_ALLOW_WRITE_DATA_FOLDER=[$bad]")
            assertFalse(app("FM_FOLLOW_SYMBOLIC_LINKS" to bad).followSymlinks, "FM_FOLLOW_SYMBOLIC_LINKS=[$bad]")
            assertFalse(app("FM_DEV_MODE" to bad).isDev, "FM_DEV_MODE=[$bad]")
        }
    }

    @Test
    fun `the defaults without any variable are the safe ones`() {
        val app = app()

        assertTrue(app.hideSensitiveFolders)
        assertFalse(app.allowReadDataFolder)
        assertFalse(app.allowWriteDataFolder)
        assertFalse(app.followSymlinks)
        assertFalse(app.isDev)
        assertEquals("", app.contentBaseUrl.url)
        assertFalse(app.contentBaseUrl.forUnauthenticated)
    }

    @Test
    fun `exactly true or false is read as written`() {
        assertFalse(app("FM_HIDE_SENSITIVE_FOLDERS" to "false").hideSensitiveFolders)
        assertTrue(app("FM_ALLOW_READ_DATA_FOLDER" to "true").allowReadDataFolder)
        assertTrue(app("FM_ALLOW_WRITE_DATA_FOLDER" to "true").allowWriteDataFolder)
        assertTrue(app("FM_FOLLOW_SYMBOLIC_LINKS" to "true").followSymlinks)
    }

    @Test
    fun `following links set in the environment can't be changed by the admin setting, and otherwise it can`() {
        val locked = app("FM_FOLLOW_SYMBOLIC_LINKS" to "false")
        locked.followSymlinks = true
        assertFalse(locked.followSymlinks)

        val lockedOn = app("FM_FOLLOW_SYMBOLIC_LINKS" to "true")
        lockedOn.followSymlinks = false
        assertTrue(lockedOn.followSymlinks)

        val free = app()
        free.followSymlinks = true
        assertTrue(free.followSymlinks)
    }

    @Test
    fun `the content base URL must be an absolute https URL without query or fragment, or the start stops`() {
        val refused = listOf("http://files.example.com", "files.example.com", "https://", "https://files.example.com/?a=1", "https://files.example.com/#x", "javascript:alert(1)", "ftp://files.example.com")

        refused.forEach { url ->
            val error = assertThrows(IllegalArgumentException::class.java, { app("FM_CONTENT_BASE_URL" to url) }, url)
            assertTrue(error.message!!.contains("FM_CONTENT_BASE_URL"), url)
        }
    }

    @Test
    fun `a content base URL from the environment wins over the admin setting`() {
        val app = app("FM_CONTENT_BASE_URL" to " https://files.example.com ", "FM_CONTENT_BASE_URL_FOR_UNAUTHENTICATED" to "false")

        app.contentBaseUrl.url = "https://evil.example"
        app.contentBaseUrl.forUnauthenticated = true

        assertEquals("https://files.example.com", app.contentBaseUrl.url)
        assertFalse(app.contentBaseUrl.forUnauthenticated)
        assertTrue(app.contentBaseUrl.lockedByEnv)
        assertTrue(app.contentBaseUrl.forUnauthenticatedLockedByEnv)
    }

    @Test
    fun `a blank content base URL is the same as none`() {
        val app = app("FM_CONTENT_BASE_URL" to "   ")

        assertFalse(app.contentBaseUrl.lockedByEnv)
        app.contentBaseUrl.url = "https://set.by.admin"
        assertEquals("https://set.by.admin", app.contentBaseUrl.url)
    }

    @Test
    fun `the data folder is a sensitive folder unless reading it is allowed`() {
        val inside = PathPolicy.toApiString(dataFolder.resolve("filemat-server.db"))

        val blocked = SensitiveFolderPaths(State(env = emptyMap(), dataFolderPath = dataFolder))
        val allowed = SensitiveFolderPaths(State(env = mapOf("FM_ALLOW_READ_DATA_FOLDER" to "true"), dataFolderPath = dataFolder))

        assertTrue(blocked.contains(inside, isPathNormalized = true))
        assertTrue(blocked.contains(PathPolicy.toApiString(dataFolder), isPathNormalized = true))
        assertFalse(allowed.contains(inside, isPathNormalized = true))
    }

    @Test
    fun `a folder unmarked as sensitive is only that pattern, not every sensitive folder`() {
        val state = State(env = emptyMap(), dataFolderPath = dataFolder)
        val all = SensitiveFolderPaths(state).serialize()
        val first = kotlinx.serialization.json.Json.decodeFromString<List<String>>(all).first { '*' !in it && it != PathPolicy.toApiString(dataFolder) }
        val second = kotlinx.serialization.json.Json.decodeFromString<List<String>>(all).last { '*' !in it && it != first && it != PathPolicy.toApiString(dataFolder) }

        val paths = SensitiveFolderPaths(State(env = mapOf("FM_NON_SENSITIVE_FOLDERS" to first), dataFolderPath = dataFolder))

        assertFalse(paths.contains("$first/inside", isPathNormalized = true))
        assertTrue(paths.contains("$second/inside", isPathNormalized = true))
    }
}
