package org.filemat.server.config.auth

import org.filemat.server.module.permission.model.SystemPermission
import org.filemat.server.testutil.IntegrationTest
import org.filemat.server.testutil.TestClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.annotation.AnnotationUtils
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.mvc.method.RequestMappingInfo
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping

/**
 * Every endpoint of the running app, found from its handler mappings, is called the way an attacker would: without a login,
 * and logged in without permissions. Whatever endpoint is added later is covered without changing this test.
 */
class EndpointAccessIntegrationTest : IntegrationTest() {

    @Autowired
    lateinit var handlerMapping: RequestMappingHandlerMapping

    private data class Endpoint(val method: RequestMethod, val path: String, val handler: HandlerMethod) {
        override fun toString() = "$method $path"
    }

    private fun <A : Annotation> HandlerMethod.find(type: Class<A>): A? =
        AnnotationUtils.findAnnotation(method, type) ?: AnnotationUtils.findAnnotation(beanType, type)

    /** One request per mapped method and pattern, with path variables filled in */
    private fun endpoints(): List<Endpoint> = handlerMapping.handlerMethods.flatMap { (info: RequestMappingInfo, handler) ->
        val methods = info.methodsCondition.methods.ifEmpty { setOf(RequestMethod.POST) }
        info.patternValues.filter { it.startsWith("/v1/") }.flatMap { pattern ->
            val path = "/api" + pattern.replace(Regex("\\{[^}]+}"), "x")
            methods.filter { it != RequestMethod.OPTIONS }.map { Endpoint(it, path, handler) }
        }
    }

    private fun TestClient.call(endpoint: Endpoint) =
        send(MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.valueOf(endpoint.method.name), endpoint.path))

    @Test
    fun `the app has the endpoints this test is about`() {
        val paths = endpoints().map { it.path }.toSet()
        assertTrue(paths.size > 60, "Found only: $paths")
        assertTrue("/api/v1/admin/user/delete" in paths)
        assertTrue("/api/v1/file/content" in paths)
    }

    @Test
    fun `without a login, every endpoint not marked unauthenticated answers 401 and nothing else`() {
        val anonymous = client()
        val protected = endpoints().filter { it.handler.find(Unauthenticated::class.java) == null }

        val wrong = protected.map { it to anonymous.call(it).status }.filter { (_, status) -> status != 401 }

        assertEquals(emptyList<Pair<Endpoint, Int>>(), wrong)
    }

    @Test
    fun `a logged-in user with only the default role gets 403 from every endpoint that needs a system permission`() {
        val user = newUser()
        val needsPermission = endpoints().filter { endpoint ->
            endpoint.handler.find(Authenticated::class.java)?.systemPermissions?.isNotEmpty() == true
        }
        assertTrue(needsPermission.any { it.path.startsWith("/api/v1/admin/") })

        val wrong = needsPermission.map { it to user.client.call(it).status }.filter { (_, status) -> status != 403 }

        assertEquals(emptyList<Pair<Endpoint, Int>>(), wrong)
    }

    @Test
    fun `every admin endpoint asks for a system permission`() {
        val unguarded = endpoints()
            .filter { it.path.startsWith("/api/v1/admin/") }
            .filter { it.handler.find(Authenticated::class.java)?.systemPermissions.isNullOrEmpty() }

        assertEquals(emptyList<Endpoint>(), unguarded)
    }

    @Test
    fun `a permission of another area doesn't open an admin area`() {
        val systemManager = newUser(newRole(SystemPermission.MANAGE_SYSTEM))
        val userManager = newUser(newRole(SystemPermission.MANAGE_USERS))

        assertEquals(403, systemManager.client.post("/api/v1/admin/user/list").status)
        assertEquals(403, systemManager.client.post("/api/v1/admin/role/create", "name" to "r", "permissions" to "[]").status)
        assertEquals(403, userManager.client.get("/api/v1/admin/system/state/get").status)
        assertEquals(403, userManager.client.post("/api/v1/admin/log/get").status)
        assertEquals(200, systemManager.client.get("/api/v1/admin/system/state/get").status)
        assertEquals(200, userManager.client.post("/api/v1/admin/user/list").status)
    }

    @Test
    fun `an unknown path answers 401 without a login and 404 with one, so nothing is served by accident`() {
        assertEquals(401, client().post("/api/v1/no-such-endpoint").status)
        assertEquals(404, newUser().client.post("/api/v1/no-such-endpoint").status)
    }

    @Test
    fun `setup endpoints can't run again once the app is set up`() {
        val stranger = client()

        val verify = stranger.post("/api/v1/setup/verify", "setup-code" to "ANYTHING")
        val submit = stranger.post(
            "/api/v1/setup/submit",
            "email" to "x@example.com", "username" to "takeover", "password" to "password-12345",
            "folder-visibility-list" to "[]", "follow-symlinks" to "true", "setup-code" to "ANYTHING",
            "upload-folder-path" to "/", "thumbnail-cache-enabled" to "false",
        )

        assertEquals(400, verify.status)
        assertEquals(400, submit.status)
        assertTrue(submit.contentAsString.contains("already-setup"), submit.contentAsString)
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE username = 'takeover'", Int::class.java))
        assertEquals("true", stranger.get("/api/v1/setup/status").contentAsString)
    }

    @Test
    fun `every API response carries the anti-framing and no-sniff headers, file content may be framed only by its own origin`() {
        val user = newUser()
        val api = user.client.post("/api/v1/file/all-permitted")
        val content = user.client.post("/api/v1/file/content", "path" to "/missing")

        assertEquals("DENY", api.getHeader("X-Frame-Options"))
        assertEquals("frame-ancestors 'none'", api.getHeader("Content-Security-Policy"))
        assertEquals("nosniff", api.getHeader("X-Content-Type-Options"))
        assertEquals("no-referrer", api.getHeader("Referrer-Policy"))
        assertEquals("frame-ancestors 'self'", content.getHeader("Content-Security-Policy"))
        assertEquals(null, content.getHeader("X-Frame-Options"))
    }
}
