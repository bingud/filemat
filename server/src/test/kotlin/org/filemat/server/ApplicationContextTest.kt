package org.filemat.server

import io.mockk.mockk
import org.filemat.server.common.State
import org.filemat.server.module.file.service.file.ThumbnailService
import org.filemat.server.module.file.service.file.component.FileContentMetadataService
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.filemat.server.config.Props
import org.filemat.server.config.auth.AuthenticatedMappingConfig
import org.filemat.server.config.auth.EndpointAuth
import org.filemat.server.config.auth.corsOpenPaths
import org.filemat.server.module.auth.filter.AuthorizationFilter
import org.filemat.server.module.permission.model.SystemPermission
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.filemat.server.config.properties.SensitiveFolderPaths
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.nio.file.Files

/**
 * Starts the whole application against an empty temporary SQLite database.
 *
 * Catches what unit tests with mocks cannot: a bean that cannot be wired, a broken SQL schema or
 * Flyway migration, and startup initialization that fails on a fresh install.
 */
@SpringBootTest(properties = ["spring.main.allow-bean-definition-overriding=true"])
@Import(ApplicationContextTest.WithoutNativeMedia::class)
class ApplicationContextTest {

    /**
     * Startup is what is under test here, not media decoding, so the thumbnail and media metadata services are mocks.
     * `MediaPreviewService` stays real, so its wiring and startup log are covered.
     */
    @TestConfiguration
    class WithoutNativeMedia {
        @Bean
        fun thumbnailService(): ThumbnailService = mockk(relaxed = true)

        @Bean
        fun fileContentMetadataService(): FileContentMetadataService = mockk(relaxed = true)
    }

    @Autowired
    lateinit var state: State

    @Autowired
    lateinit var sensitiveFolderPaths: SensitiveFolderPaths

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Test
    fun `application starts and finishes initialization on a fresh database`() {
        assertTrue(state.app.isInitialized)
        assertFalse(state.app.isSetup, "A fresh install must wait for the setup flow")
    }

    @Test
    fun `system roles are created and loaded into memory`() {
        val roles = state.auth.roleMap

        assertNotNull(roles[Props.Roles.adminRoleId])
        assertNotNull(roles[Props.Roles.userRoleId])
    }

    @Test
    fun `schema contains the tables the services rely on`() {
        val tables = jdbc.queryForList("SELECT name FROM sqlite_master WHERE type = 'table'", String::class.java).toSet()

        assertTrue(tables.containsAll(setOf("users", "role", "user_roles", "permissions", "files", "auth_token", "shared_files", "settings")), "Tables found: $tables")
    }

    @Test
    fun `a fresh database is made from the newest schema and runs no migrations`() {
        // Only the baseline row: Flyway marked the new database as being at the newest version
        val history = jdbc.queryForList("SELECT type, version FROM flyway_schema_history ORDER BY installed_rank")
        assertEquals(1, history.size, history.toString())
        assertEquals("BASELINE", history[0]["type"])
        val newest = db.migration.MigrationChainTest.newestMigrationVersion()
        assertEquals(newest, history[0]["version"])

        // V9's log index comes from the schema file
        val indexes = jdbc.queryForList("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'log'", String::class.java)
        assertTrue("idx_log_created_date" in indexes, "Indexes found: $indexes")
    }

    @Test
    fun `the database runs in WAL mode and waits 5 s for a lock`() {
        assertEquals("wal", jdbc.queryForObject("PRAGMA journal_mode;", String::class.java))
        assertEquals(5000, jdbc.queryForObject("PRAGMA busy_timeout;", Int::class.java))
    }

    @Test
    fun `foreign keys are enforced on database connections`() {
        assertEquals(1, jdbc.queryForObject("PRAGMA foreign_keys;", Int::class.java))
    }

    @Test
    fun `sensitive folder paths bean is wired to the same state`() {
        assertNotNull(sensitiveFolderPaths)
    }

    @Autowired
    lateinit var mappings: AuthenticatedMappingConfig

    @Autowired
    lateinit var authorizationFilter: AuthorizationFilter

    /** A request as the auth filters see it: UtilityFilter has already taken `/api` off */
    private fun apiRequest(method: String, path: String) = MockHttpServletRequest(method, path).apply { servletPath = path }

    @Test
    fun `endpoint rules are matched by pattern and HTTP method`() {
        // A path variable, which an exact lookup never matched
        assertEquals(EndpointAuth(authenticated = true), mappings.endpointFor(apiRequest("PATCH", "/v1/file/upload/abc")))
        assertEquals(EndpointAuth(authenticated = true), mappings.endpointFor(apiRequest("HEAD", "/v1/file/upload/abc")))
        assertFalse(mappings.endpointFor(apiRequest("POST", "/v1/auth/login/initiate")).authenticated)
        assertEquals(listOf(SystemPermission.MANAGE_SYSTEM), mappings.endpointFor(apiRequest("GET", "/v1/admin/system/state/get")).requiredPermissions)
        // No handler, or the wrong method: the default, logged in after setup
        assertEquals(EndpointAuth.default, mappings.endpointFor(apiRequest("GET", "/v1/no-such-endpoint")))
        assertEquals(EndpointAuth.default, mappings.endpointFor(apiRequest("GET", "/v1/auth/login/initiate")))
        assertTrue("/v1/file/content" in corsOpenPaths)
    }

    @Test
    fun `requests without a login are refused where no rule lets them in`() {
        fun statusOf(method: String, path: String): Int {
            val response = MockHttpServletResponse()
            val chain = MockFilterChain()
            authorizationFilter.doFilter(apiRequest(method, path), response, chain)
            return if (chain.request == null) response.status else 0
        }

        assertEquals(401, statusOf("PATCH", "/v1/file/upload/abc"))
        assertEquals(401, statusOf("DELETE", "/v1/file/upload/abc"))
        assertEquals(401, statusOf("GET", "/v1/no-such-endpoint"))
        // Passed on: allowed before setup without a login
        assertEquals(0, statusOf("GET", "/v1/setup/status"))
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            val db = Files.createTempFile("filemat-test", ".db")
            db.toFile().deleteOnExit()
            registry.add("spring.datasource.url") { Props.databaseUrl(db) }
        }
    }
}
