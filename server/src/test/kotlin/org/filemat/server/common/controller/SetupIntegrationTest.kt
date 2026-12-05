package org.filemat.server.common.controller

import kotlinx.serialization.json.Json
import org.filemat.server.common.State
import org.filemat.server.config.Props
import org.filemat.server.config.TransactionTemplateConfig
import org.filemat.server.module.user.model.UserAction
import org.filemat.server.testutil.IntegrationTest
import org.filemat.server.testutil.PathText
import org.filemat.server.testutil.TestClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists

/**
 * The first start of a new install, on its own application and database: before setup nothing but the setup answers,
 * a refused setup leaves nothing behind, and a finished one can't be run again.
 * The tests build on each other in order, like the setup page does.
 */
@SpringBootTest(properties = ["spring.main.allow-bean-definition-overriding=true"])
@AutoConfigureMockMvc
@Import(IntegrationTest.WithoutNativeMedia::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class SetupIntegrationTest {

    @Autowired
    lateinit var mvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var state: State

    @Autowired
    lateinit var transactionTemplate: TransactionTemplate

    /** No character encoding quirk matters here, so the plain app is used for both */
    private fun client() = TestClient(mvc, { mvc }, "172.16.0.${++clients}")

    private val code get() = jdbc.queryForList("SELECT value FROM settings WHERE name = ?", String::class.java, Props.Settings.appSetupCode).singleOrNull()

    private fun count(sql: String) = jdbc.queryForObject(sql, Int::class.java)

    private fun submit(client: TestClient, vararg overrides: Pair<String, String>): org.springframework.mock.web.MockHttpServletResponse {
        val fields = linkedMapOf(
            "email" to "owner@example.com",
            "username" to "owner",
            "password" to "owner-password-1",
            "folder-visibility-list" to """[{"path":${Json.encodeToString(PathText.api(exposed))},"isExposed":true}]""",
            "follow-symlinks" to "false",
            "setup-code" to (code ?: "none"),
            "upload-folder-path" to PathText.api(uploads),
            "thumbnail-cache-enabled" to "false",
        )
        fields.putAll(overrides)
        return client.post("/api/v1/setup/submit", *fields.map { it.key to it.value }.toTypedArray())
    }

    private fun assertNothingWasSetUp() {
        assertFalse(state.app.isSetup)
        assertEquals(0, count("SELECT COUNT(*) FROM users"))
        assertEquals(0, count("SELECT COUNT(*) FROM folder_visibility"))
        assertEquals(0, count("SELECT COUNT(*) FROM settings WHERE name = '${Props.Settings.isAppSetup}' AND value = 'true'"))
    }

    @BeforeEach
    fun useThisApplicationsTransactions() {
        TransactionTemplateConfig.instance = transactionTemplate
    }

    @Test
    @Order(1)
    fun `before setup only the setup answers, and logins and file requests are turned away`() {
        val stranger = client()

        assertEquals("false", stranger.get("/api/v1/setup/status").contentAsString)
        assertEquals(200, stranger.get("/api/v1/setup/sensitive-folders").status)
        assertEquals(400, stranger.login("owner", "owner-password-1").status)
        assertEquals(400, stranger.post("/api/v1/file/share/get-password-status", "shareId" to "x").status)
        assertEquals(401, stranger.post("/api/v1/folder/list", "path" to "/").status)
        assertTrue(code!!.length == 12, "A setup code is waiting")
        assertEquals(code, Files.readString(Path.of(Props.setupCodeFile)))
    }

    @Test
    @Order(2)
    fun `the setup code check tells a right code from a wrong one without using it up`() {
        val stranger = client()

        assertEquals(400, stranger.post("/api/v1/setup/verify", "setup-code" to "WRONGCODE123").status)
        assertEquals(200, stranger.post("/api/v1/setup/verify", "setup-code" to code!!).status)
        assertEquals(200, stranger.post("/api/v1/setup/verify", "setup-code" to code!!).status)
    }

    @Test
    @Order(3)
    fun `a setup refused for any reason creates nothing, and exposes nothing even for a moment`() {
        val refusals = listOf(
            "setup-code" to "WRONGCODE123",
            "email" to "not-an-email",
            "password" to "abc",
            "username" to "аdmin",
            "username" to "x".repeat(49),
            "email" to "owner@",
            "follow-symlinks" to "maybe",
            "thumbnail-cache-enabled" to "sometimes",
            "upload-folder-path" to PathText.api(state.app.dataFolderPath),
            "upload-folder-path" to PathText.api(exposed.root),
            "folder-visibility-list" to "not json",
            "folder-visibility-list" to """[{"path":${Json.encodeToString(PathText.api(exposed))},"isExposed":true},{"path":${Json.encodeToString(PathText.api(exposed))},"isExposed":false}]""",
        )

        refusals.forEach { field ->
            val response = submit(client(), field)
            assertEquals(400, response.status, "$field: ${response.contentAsString}")
            assertNothingWasSetUp()
        }
    }

    @Test
    @Order(4)
    fun `setup code guesses from one address are limited, even with the right code at the end`() {
        val guesser = client()
        val statuses = (1..8).map { submit(guesser, "setup-code" to "GUESS0000$it").status }

        val withRightCode = submit(guesser)

        assertEquals(List(8) { 400 }, statuses)
        assertEquals(429, withRightCode.status)
        assertNothingWasSetUp()
    }

    @Test
    @Order(5)
    fun `a correct setup makes the admin, logs them in, exposes the folder and burns the code`() {
        val owner = client()
        Files.writeString(exposed.resolve("hello.txt"), "after setup")

        val response = submit(owner)

        assertEquals(200, response.status, response.contentAsString)
        assertTrue(state.app.isSetup)
        val userId = jdbc.queryForObject("SELECT user_id FROM users WHERE username = 'owner'", String::class.java)
        val roles = jdbc.queryForList("SELECT role_id FROM user_roles WHERE user_id = ?", String::class.java, userId).toSet()
        assertEquals(setOf(Props.Roles.adminRoleIdString, Props.Roles.userRoleIdString), roles)
        assertTrue(jdbc.queryForObject("SELECT password FROM users WHERE user_id = ?", String::class.java, userId)!!.startsWith("\$argon2"))
        // Logged in by the setup itself
        assertEquals(200, owner.get("/api/v1/admin/system/state/get").status)
        assertEquals("after setup", owner.content(exposed.resolve("hello.txt")).contentAsString)
        // The code can't be used again, and its file is gone
        assertEquals(null, code)
        assertFalse(Path.of(Props.setupCodeFile).exists())
        assertEquals(PathText.api(uploads), jdbc.queryForObject("SELECT value FROM settings WHERE name = ?", String::class.java, Props.Settings.uploadFolderPath))
        assertEquals(1, count("SELECT COUNT(*) FROM log WHERE action = ${UserAction.APP_SETUP.index} AND description = 'Admin account created during application setup.' AND message LIKE '%owner@example.com%'"))
    }

    @Test
    @Order(6)
    fun `once set up, the setup can't run again or be probed`() {
        val stranger = client()

        val again = submit(stranger, "setup-code" to "ANYTHING", "username" to "intruder", "email" to "intruder@example.com")
        val verify = stranger.post("/api/v1/setup/verify", "setup-code" to "ANYTHING")

        assertEquals(400, again.status)
        assertEquals(400, verify.status)
        assertEquals(1, count("SELECT COUNT(*) FROM users"))
        assertEquals("true", stranger.get("/api/v1/setup/status").contentAsString)
        assertEquals(200, stranger.login("owner", "owner-password-1").status)
    }

    companion object {
        private val database: Path = Files.createTempFile("filemat-setup", ".db").also { it.toFile().deleteOnExit() }
        private val exposed: Path = Files.createTempDirectory("filemat-setup-files").toRealPath()
        private val uploads: Path = Files.createTempDirectory("filemat-setup-uploads").toRealPath()

        /** Each test gets new clients, so one test's rate limits never apply to another */
        private var clients = 0

        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { Props.databaseUrl(database) }
        }
    }
}
