package org.filemat.server.config.auth

import org.filemat.server.module.permission.model.FilePermission
import org.filemat.server.module.permission.model.Permission
import org.filemat.server.module.permission.model.SystemPermission
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.core.annotation.AnnotationUtils
import org.springframework.stereotype.Component
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import org.springframework.web.util.ServletRequestPathUtils
import java.lang.reflect.Method

/** `@Cors` servlet paths. Filled when mappings are collected, before the port opens. */
val corsOpenPaths: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()


@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class Authenticated(
    val systemPermissions: Array<SystemPermission> = [],
)

@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class Unauthenticated

/** Public file read. No cookie: any origin. A cookie still has to match that token's origin. */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class Cors

/**
 * Allows an endpoint to be reached before the app is set up.
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class BeforeSetup


data class EndpointAuth(
    val authenticated: Boolean = true,
    val requiredPermissions: List<Permission> = emptyList(),
    val isBeforeSetup: Boolean = false,
) {
    companion object {
        /** For a request no handler method answers: logged in, after setup (fail closed) */
        val default = EndpointAuth()
    }
}


/**
 * Collects the auth annotations of every handler method, and finds the one a request goes to.
 *
 * Built before the port opens: `afterSingletonsInstantiated` runs before Tomcat's connector starts.
 * A request is matched the way the dispatcher matches it (pattern, HTTP method), so a route with a path variable
 * gets its own rules, and a request that no handler method answers gets [EndpointAuth.default].
 */
@Component
class AuthenticatedMappingConfig(
    private val requestMappingHandlerMapping: RequestMappingHandlerMapping
) : SmartInitializingSingleton {

    @Volatile
    private var byMethod: Map<Method, EndpointAuth> = emptyMap()

    override fun afterSingletonsInstantiated() = collectMappings()

    /**
     * The rules for [request], whose servlet path has no `/api` prefix. [EndpointAuth.default] when no handler method answers it.
     */
    fun endpointFor(request: HttpServletRequest): EndpointAuth {
        val method = handlerMethodOf(request) ?: return EndpointAuth.default
        return byMethod[method] ?: EndpointAuth.default
    }

    private fun handlerMethodOf(request: HttpServletRequest): Method? {
        // The handler mapping reads the parsed path, which the dispatcher only sets later
        val previous = request.getAttribute(ServletRequestPathUtils.PATH_ATTRIBUTE)
        return try {
            ServletRequestPathUtils.parseAndCache(request)
            (requestMappingHandlerMapping.getHandler(request)?.handler as? HandlerMethod)?.method
        } catch (e: Exception) {
            // No match for the method or parameters, which the dispatcher answers on its own
            null
        } finally {
            if (previous == null) ServletRequestPathUtils.clearParsedRequestPath(request)
            else request.setAttribute(ServletRequestPathUtils.PATH_ATTRIBUTE, previous)
        }
    }

    fun collectMappings() {
        val collected = HashMap<Method, EndpointAuth>()
        val cors = HashSet<String>()

        // Iterate over all Spring request mappings.
        val handlerMethods = requestMappingHandlerMapping.handlerMethods
        handlerMethods.forEach { (mappingInfo, handlerMethod) ->
            val authAnnotation = findAnnotation(handlerMethod, Authenticated::class.java)
            val unauthAnnotation = findAnnotation(handlerMethod, Unauthenticated::class.java)
            val openCors = findAnnotation(handlerMethod, Cors::class.java) != null
            val isBeforeSetup = findAnnotation(handlerMethod, BeforeSetup::class.java) != null

            // Authenticate endpoint by default, unless @Unauthenticated
            val (isAuthenticated, permissions) = when {
                unauthAnnotation != null -> false to emptyList<Permission>()
                authAnnotation != null -> true to authAnnotation.systemPermissions.toList()
                else -> true to emptyList<Permission>()
            }

            collected[handlerMethod.method] = EndpointAuth(
                authenticated = isAuthenticated,
                requiredPermissions = permissions,
                isBeforeSetup = isBeforeSetup,
            )

            if (openCors) {
                val patterns = mappingInfo.patternsCondition?.patterns?.takeIf { it.isNotEmpty() }
                    ?: mappingInfo.pathPatternsCondition?.patternValues.orEmpty()
                cors += patterns
            }
        }

        byMethod = collected.toMap()
        corsOpenPaths.retainAll(cors)
        corsOpenPaths.addAll(cors)
    }

    /** The annotation on the method, or else on its controller class */
    private fun <A : Annotation> findAnnotation(handlerMethod: HandlerMethod, type: Class<A>): A? =
        AnnotationUtils.findAnnotation(handlerMethod.method, type) ?: AnnotationUtils.findAnnotation(handlerMethod.beanType, type)
}
