package org.filemat.server.testutil

import com.github.f4b6a3.ulid.Ulid
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.filemat.server.common.State
import org.filemat.server.config.Props
import org.filemat.server.config.TransactionTemplateConfig
import org.filemat.server.module.auth.service.SensitiveAuthService
import org.filemat.server.module.log.service.LogService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.filemat.server.module.file.service.file.ThumbnailService
import org.filemat.server.module.file.service.file.component.FileContentMetadataService
import org.filemat.server.module.permission.model.FilePermission
import org.filemat.server.module.permission.model.SystemPermission
import org.filemat.server.module.user.model.UserAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.core.annotation.AnnotationAwareOrderComparator
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import org.springframework.web.filter.CharacterEncodingFilter
import jakarta.servlet.Filter
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the whole application against its own temporary database, set up once through `/api/v1/setup/submit` like a first start.
 * Requests go through every filter (authentication, authorization, CORS, security headers) with [TestClient],
 * which keeps cookies like a browser.
 *
 * Every subclass shares one application, so a test makes its own users ([newUser]) and folders ([newFolder]) and never
 * relies on what another test left. [exposedRoot] is the only exposed folder: a temp folder, never a real data folder.
 */
@SpringBootTest(properties = ["spring.main.allow-bean-definition-overriding=true"])
@AutoConfigureMockMvc
@Import(IntegrationTest.WithoutNativeMedia::class)
abstract class IntegrationTest {

    /** Media decoding is not under test here, and FFmpeg isn't bundled for every OS */
    @TestConfiguration
    class WithoutNativeMedia {
        @Bean
        fun thumbnailService(): ThumbnailService = mockk(relaxed = true)

        @Bean
        fun fileContentMetadataService(): FileContentMetadataService = mockk(relaxed = true)
    }

    @Autowired
    lateinit var mvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var state: State

    @Autowired
    lateinit var transactionTemplate: TransactionTemplate

    @Autowired
    lateinit var sensitiveAuthService: SensitiveAuthService

    @Autowired
    lateinit var logService: LogService

    @Autowired
    lateinit var context: WebApplicationContext

    /**
     * The app's filters without the character encoding filter, for requests whose Content-Type must arrive as sent (tus).
     * Tomcat leaves the header alone when the encoding is set, but the test request adds `;charset=UTF-8` to it.
     */
    private val exactContentTypeMvc: MockMvc by lazy {
        val filters = context.getBeansOfType(Filter::class.java).values
            .filterNot { it is CharacterEncodingFilter }
            .sortedWith(AnnotationAwareOrderComparator.INSTANCE)
        MockMvcBuilders.webAppContextSetup(context).addFilters<DefaultMockMvcBuilder>(*filters.toTypedArray()).build()
    }

    /** The super admin made by the setup, logged in */
    val admin: TestClient get() = adminClient ?: error("The app is not set up")

    @BeforeEach
    fun prepareApplication() {
        // `runTransaction` uses this static template; another test's application context may have replaced it
        TransactionTemplateConfig.instance = transactionTemplate
        if (adminClient == null) setUpApplication()
    }

    private fun setUpApplication() {
        val code = jdbc.queryForObject("SELECT value FROM settings WHERE name = ?", String::class.java, Props.Settings.appSetupCode)
        val client = client()
        val response = client.post(
            "/api/v1/setup/submit",
            "email" to "admin@example.com",
            "username" to adminUsername,
            "password" to adminPassword,
            "folder-visibility-list" to """[{"path":${Json.encodeToString(PathText.api(exposedRoot))},"isExposed":true}]""",
            "follow-symlinks" to "false",
            "setup-code" to code,
            "upload-folder-path" to PathText.api(uploadFolder),
            "thumbnail-cache-enabled" to "false",
        )
        assertEquals(200, response.status, response.contentAsString)
        adminClient = client
    }

    /** A browser of its own: own cookies and own client address, so rate limits of other tests don't apply */
    fun client(): TestClient = TestClient(mvc, { exactContentTypeMvc }, "10.${clientCounter.incrementAndGet() / 65536 % 256}.${clientCounter.get() / 256 % 256}.${clientCounter.get() % 256}")

    /** A new folder inside [exposedRoot] */
    fun newFolder(name: String = "folder"): Path = Files.createDirectories(exposedRoot.resolve("$name-${folderCounter.incrementAndGet()}"))

    /**
     * Creates a user through the admin API, with [roles] besides the default user role, and logs them in.
     */
    fun newUser(vararg roles: Ulid, password: String = defaultPassword, login: Boolean = true): TestUser {
        val n = userCounter.incrementAndGet()
        val username = "user$n"
        val created = admin.post("/api/v1/admin/user/create", "email" to "$username@example.com", "username" to username, "password" to password)
        assertEquals(200, created.status, created.contentAsString)
        val userId = Ulid.from(created.json().jsonObject["userId"]!!.jsonPrimitive.content)
        roles.forEach { role ->
            val assigned = admin.post("/api/v1/admin/user-role/assign", "userId" to userId.toString(), "roleId" to role.toString())
            assertEquals(200, assigned.status, assigned.contentAsString)
        }
        val client = client()
        if (login) {
            val response = client.login(username, password)
            assertEquals(200, response.status, response.contentAsString)
        }
        return TestUser(userId, username, password, client)
    }

    /** Creates a role through the admin API */
    fun newRole(vararg permissions: SystemPermission): Ulid {
        val response = admin.post(
            "/api/v1/admin/role/create",
            "name" to "role${roleCounter.incrementAndGet()}",
            "permissions" to Json.encodeToString(permissions.map { it.name }),
        )
        assertEquals(200, response.status, response.contentAsString)
        return Ulid.from(response.json().jsonObject["roleId"]!!.jsonPrimitive.content)
    }

    /** Gives a user file permissions on [path] as the admin. Returns the permission ID. */
    fun grant(path: Path, userId: Ulid, vararg permissions: FilePermission, by: TestClient = admin): Ulid {
        val response = by.post(
            "/api/v1/permission/create-entity",
            "path" to PathText.api(path),
            "mode" to "USER",
            "id" to userId.toString(),
            "permissionList" to Json.encodeToString(permissions.map { it.name }),
        )
        assertEquals(200, response.status, response.contentAsString)
        return Ulid.from(response.json().jsonObject["permissionId"]!!.jsonPrimitive.content)
    }

    /** Gives every holder of [roleId] file permissions on [path] as the admin */
    fun grantRole(path: Path, roleId: Ulid, vararg permissions: FilePermission): Ulid {
        val response = admin.post(
            "/api/v1/permission/create-entity",
            "path" to PathText.api(path),
            "mode" to "ROLE",
            "id" to roleId.toString(),
            "permissionList" to Json.encodeToString(permissions.map { it.name }),
        )
        assertEquals(200, response.status, response.contentAsString)
        return Ulid.from(response.json().jsonObject["permissionId"]!!.jsonPrimitive.content)
    }

    /** The code that admin settings ask for, as if read from the server's auth code file */
    fun sensitiveCode(): String {
        assertEquals(200, admin.post("/api/v1/admin/system/generate-sensitive-code").status)
        return sensitiveAuthService.tokens.asMap().keys.last()
    }

    /** Hides or exposes [path] as the admin */
    fun setVisibility(path: Path, isExposed: Boolean) {
        val response = admin.post(
            "/api/v1/admin/system/add-file-visibility",
            "auth_code" to sensitiveCode(),
            "path" to PathText.api(path),
            "isExposed" to isExposed.toString(),
        )
        assertEquals(200, response.status, response.contentAsString)
    }

    /** Rows of the audit and system log with this [action], newest first */
    fun logRows(action: UserAction): List<Map<String, Any?>> {
        awaitLogWrites()
        return jdbc.queryForList("SELECT * FROM log WHERE action = ? ORDER BY log_id DESC", action.index)
    }

    /** Every text column of every log row, once the pending rows are written */
    fun allLogText(): String {
        awaitLogWrites()
        return jdbc.queryForList("SELECT description, message, metadata, initiator_ip FROM log").joinToString("\n") { it.values.joinToString(" ") }
    }

    /** Log rows are written on a background coroutine. Waits for the ones already started, like the service does at shutdown. */
    private fun awaitLogWrites() {
        val field = LogService::class.java.getDeclaredField("scope").apply { isAccessible = true }
        val scope = field.get(logService) as CoroutineScope
        runBlocking { scope.coroutineContext[Job]?.children?.toList()?.forEach { it.join() } }
    }

    data class TestUser(val userId: Ulid, val username: String, val password: String, val client: TestClient)

    companion object {
        const val adminUsername = "admin"
        const val adminPassword = "admin-password-1"
        const val defaultPassword = "user-password-1"

        private val database: Path = Files.createTempFile("filemat-it", ".db").also { it.toFile().deleteOnExit() }

        /** The exposed folder of the application. A temp folder; real names, so the visibility rule matches. */
        val exposedRoot: Path = Files.createTempDirectory("filemat-it-files").toRealPath()
        val uploadFolder: Path = Files.createTempDirectory("filemat-it-uploads").toRealPath()

        private var adminClient: TestClient? = null
        private val clientCounter = AtomicInteger(1)
        private val folderCounter = AtomicInteger()
        private val userCounter = AtomicInteger()
        private val roleCounter = AtomicInteger()

        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { Props.databaseUrl(database) }
        }
    }
}

/**
 * A browser: keeps the cookies the server sets and sends them back, and comes from its own client address.
 * Requests go to `/api/...` like the web app's, so they pass the same filters.
 */
class TestClient(private val mvc: MockMvc, private val exactContentTypeMvc: () -> MockMvc, val ip: String) {
    val cookies = linkedMapOf<String, String>()
    var userAgent = "integration-test"

    fun post(path: String, vararg params: Pair<String, String?>, headers: Map<String, String> = emptyMap()): MockHttpServletResponse =
        send(MockMvcRequestBuilders.post(path), params.toList(), headers)

    fun get(path: String, vararg params: Pair<String, String?>, headers: Map<String, String> = emptyMap()): MockHttpServletResponse =
        send(MockMvcRequestBuilders.get(path), params.toList(), headers)

    /**
     * Sends a request. [exactContentType] keeps the Content-Type header as given (see `IntegrationTest`), for tus uploads.
     */
    fun send(
        builder: MockHttpServletRequestBuilder,
        params: List<Pair<String, String?>> = emptyList(),
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        exactContentType: Boolean = false,
    ): MockHttpServletResponse {
        val mvc = if (exactContentType) exactContentTypeMvc() else mvc
        builder.with { request ->
            request.remoteAddr = ip
            // Like Tomcat with the default servlet mapping: the servlet path is the whole path
            request.servletPath = request.requestURI ?: ""
            request
        }
        builder.header("User-Agent", userAgent)
        headers.forEach { (name, value) -> builder.header(name, value) }
        params.forEach { (name, value) -> if (value != null) builder.param(name, value) }
        if (cookies.isNotEmpty()) builder.cookie(*cookies.map { (name, value) -> jakarta.servlet.http.Cookie(name, value) }.toTypedArray())
        if (body != null) builder.content(body)

        val result = mvc.perform(builder).andReturn()
        val response = if (result.request.isAsyncStarted) {
            result.asyncResult
            mvc.perform(MockMvcRequestBuilders.asyncDispatch(result)).andReturn().response
        } else result.response

        response.cookies.forEach { cookie ->
            if (cookie.maxAge == 0 || cookie.value.isEmpty()) cookies.remove(cookie.name) else cookies[cookie.name] = cookie.value
        }
        return response
    }

    fun login(username: String, password: String, vararg extra: Pair<String, String?>): MockHttpServletResponse =
        post("/api/v1/auth/login/initiate", "username" to username, "password" to password, *extra)

    fun logout(): MockHttpServletResponse = post("/api/v1/auth/logout")

    /** Lists a folder through the endpoint the file browser uses */
    fun list(path: Path): MockHttpServletResponse = post("/api/v1/folder/list", "path" to PathText.api(path))

    /** File content, as the browser downloads or shows it */
    fun content(path: String, shareToken: String? = null, headers: Map<String, String> = emptyMap()): MockHttpServletResponse =
        post("/api/v1/file/content", "path" to path, "shareToken" to shareToken, headers = headers)

    fun content(path: Path): MockHttpServletResponse = content(PathText.api(path))
}

/** Path strings as the web app sends them */
object PathText {
    /** `C:/a/b` on Windows, `/a/b` elsewhere, where a backslash is part of a name */
    fun api(path: Path): String = if (File.separatorChar == '\\') path.toString().replace('\\', '/') else path.toString()
}

fun MockHttpServletResponse.json(): JsonElement = Json.parseToJsonElement(contentAsString)

/** The `path` of each entry of a folder listing */
fun MockHttpServletResponse.listedPaths(): List<String> = (json() as JsonArray).map { (it as JsonObject)["path"]!!.jsonPrimitive.content }
