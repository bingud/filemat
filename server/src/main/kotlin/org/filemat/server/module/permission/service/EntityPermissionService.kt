package org.filemat.server.module.permission.service

import com.github.f4b6a3.ulid.Ulid
import org.filemat.server.common.State
import com.github.f4b6a3.ulid.UlidCreator
import org.filemat.server.common.model.Result
import org.filemat.server.common.model.cast
import org.filemat.server.common.model.toResult
import org.filemat.server.common.util.classes.Token
import org.filemat.server.common.util.unixNow
import org.filemat.server.config.Props
import org.filemat.server.config.platform.FileIdentity
import org.filemat.server.module.auth.model.Principal
import org.filemat.server.module.auth.model.Principal.Companion.hasPermission
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.file.model.FilesystemEntity
import org.filemat.server.module.file.service.EntityService
import org.filemat.server.module.file.service.file.FileService
import org.filemat.server.module.log.model.LogType
import org.filemat.server.module.log.service.LogService
import org.filemat.server.module.log.service.meta
import org.filemat.server.module.permission.model.*
import org.filemat.server.module.permission.repository.PermissionRepository
import org.filemat.server.module.user.model.UserAction
import org.springframework.context.annotation.Lazy
import java.nio.file.Files
import java.nio.file.LinkOption
import org.springframework.stereotype.Service


/**
 * Service for file permissions
 */
@Service
class EntityPermissionService(
    private val permissionRepository: PermissionRepository,
    private val logService: LogService,
    private val entityService: EntityService,
    @Lazy private val fileService: FileService,
    private val state: State,
) {
    /**
     * Holds user and role permissions and owner ID for file paths in a tree.
     */
    private val pathTree = EntityPermissionTree()


    fun getPermittedEntities(user: Principal): List<Pair<Ulid, Set<FilePermission>>> {
        return pathTree.getAllAccessibleEntitiesForUser(user.userId, user.roles)
    }

    fun deletePermission(user: Principal, permissionId: Ulid): Result<Unit> {
        val action = UserAction.DELETE_ENTITY_PERMISSION

        // Get the entity permission
        val permission = pathTree.getPermissionById(permissionId)
            ?: return Result.reject("This permission ID does not exist.")

        // Get the underlying entity
        val entity = entityService.getById(permission.entityId, action).let {
            if (it.isNotSuccessful) return it.cast()
            it.value
        }
        entity.path ?: return Result.error("The path for the indexed file for this permission is null.")

        fileService.isAllowedToAccessFile(user = user, canonicalPath = FilePath.of(entity.path)).let {
            if (it.isNotSuccessful) return it.cast()
        }

        // Check if user has permission to edit file permissions
        val hasPermission = user.canEditEntityPermission(entityOwnerId = entity .ownerId)
        if (!hasPermission) return Result.reject("You do not have permission to modify the permissions of this file.")

        // Delete permission
        db_deletePermission(permissionId, action).let {
            if (it.isNotSuccessful) return it.cast()
        }

        pathTree.removePermissionByPermissionId(permissionId)

        return Result.ok()
    }

    /**
     * Update the list of permissions for a file permission
     */
    fun updatePermission(user: Principal, permissionId: Ulid, newPermissions: List<FilePermission>): Result<Unit> {
        val action = UserAction.UPDATE_ENTITY_PERMISSION

        // Get the entity permission
        val permission = pathTree.getPermissionById(permissionId)
            ?: return Result.reject("This permission ID does not exist.")

        // Get the underlying entity
        val entity = entityService.getById(permission.entityId, action).let {
            if (it.isNotSuccessful) return it.cast()
            it.value
        }
        entity.path ?: return Result.error("The path for the indexed file for this permission is null.")

        fileService.isAllowedToAccessFile(user = user, canonicalPath = FilePath.of(entity.path)).let {
            if (it.isNotSuccessful) return it.cast()
        }

        // Check if user has permission to edit file permissions
        val hasPermission = user.canEditEntityPermission(entityOwnerId = entity.ownerId)
        if (!hasPermission) return Result.reject("You do not have permission to modify the permissions of this file.")

        val newPermission = permission.copy(
            permissions = newPermissions
        )

        // Save new permission
        db_updatePermissions(permissionId = permissionId, newPermissions = newPermissions, action = action).let {
            if (it.isNotSuccessful) return it.cast()
        }

        pathTree.addPermission(entity.pathKey ?: return Result.error("The path for the indexed file for this permission is null."), newPermission)

        return Result.ok()
    }

    /**
     * Create an entity permission
     */
    fun createPermission(
        user: Principal?,
        rawPath: FilePath,
        targetId: Ulid,
        mode: PermissionType,
        permissions: List<FilePermission>,
        ignorePermissions: Boolean = false,
        userId: Ulid? = null,
        existingCanonicalPath: FilePath? = null
    ): Result<EntityPermission> {
        val action = UserAction.CREATE_ENTITY_PERMISSION
        if (ignorePermissions == false && user == null || ignorePermissions == true && userId == null) return Result.reject("Unauthenticated")

        val canonicalPath = existingCanonicalPath ?: fileService.resolvePathFor(user, rawPath).let { result ->
            if (result.isNotSuccessful) return result.cast()
            result.value
        }

        // Check if user has file permission
        fileService.isAllowedToAccessFile(user = user, canonicalPath = canonicalPath, ignorePermissions = ignorePermissions).let {
            if (it.isNotSuccessful) return it.cast()
        }

        if (!ignorePermissions) {
            // Verify / validate the file without creating yet (owner check first).
            fileService.verifyEntityIdentity(path = canonicalPath, userAction = action).let {
                if (it.isNotSuccessful) return it.cast()
            }
        }

        val existingEntity = entityService.getByPath(pathKey = canonicalPath.pathKey, userAction = action).let {
            if (it.hasError) return it.cast()
            it.valueOrNull
        }

        if (!ignorePermissions) {
            // Check if user has permission to edit file permissions
            val hasPermission = user!!.canEditEntityPermission(entityOwnerId = existingEntity?.ownerId)
            if (!hasPermission) return Result.reject("You do not have permission to modify the permissions of this file.")
        }

        // Check existing permission
        val existingPermission = if (mode == PermissionType.USER) {
            pathTree.getDirectPermissionForUser(canonicalPath.pathKey, targetId)
        } else {
            pathTree.getDirectPermissionForRole(canonicalPath.pathKey, targetId)
        }
        if (existingPermission != null) return Result.reject("This ${mode.name.lowercase()} already has a permission.")

        val entity = if (existingEntity != null) {
            existingEntity
        } else {
            fileService.ensureEntityIndexed(
                path = canonicalPath,
                ownerId = userId ?: user!!.userId,
                userAction = action,
                reusePathEntity = true,
            ).let {
                // A file that is there but can't be indexed: the system refused the account running Filemat
                if (it.notFound && Files.exists(canonicalPath.path, LinkOption.NOFOLLOW_LINKS)) {
                    return Result.reject("${Props.appName} can't read this file, so it can't get a permission. Missing permission to read file.")
                }
                if (it.isNotSuccessful) return it.cast()
            }
            entityService.getByPath(pathKey = canonicalPath.pathKey, userAction = action).let {
                if (it.isNotSuccessful) return it.cast()
                it.value
            }
        }

        val permission = EntityPermission(
            permissionId = UlidCreator.getUlid(),
            permissionType = mode,
            entityId = entity.entityId,
            userId = if (mode == PermissionType.USER) targetId else null,
            roleId = if (mode == PermissionType.ROLE) targetId else null,
            permissions = permissions,
            createdDate = unixNow()
        )

        // Create and add permission
        db_create(permission, action).let {
            if (it.isNotSuccessful) return it.cast()
        }

        pathTree.addPermission(canonicalPath.pathKey, permission)

        return permission.toResult()
    }

    /**
     * Returns if user has sufficient permissions to edit an entity permission
     */
    private fun Principal.canEditEntityPermission(entityOwnerId: Ulid?): Boolean {
        val hasManageAll = this.hasPermission(state, SystemPermission.MANAGE_ALL_FILE_PERMISSIONS)
        if (hasManageAll) return true

        return (this.userId == entityOwnerId) && this.hasPermission(state, SystemPermission.MANAGE_OWN_FILE_PERMISSIONS)
    }

    /**
     * Insert file permission to database
     */
    private fun db_create(permission: EntityPermission, action: UserAction): Result<Unit> {
        try {
            permissionRepository.insert(
                permissionId = permission.permissionId,
                permissionType = permission.permissionType,
                entityId = permission.entityId,
                userId = permission.userId,
                roleId = permission.roleId,
                permissions = permission.permissions.serialize(),
                createdDate = permission.createdDate,
            )
            return Result.ok()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = action,
                description = "Failed to create a file permission in database.",
                message = e.stackTraceToString(),
                targetId = permission.userId ?: permission.roleId,
                meta = meta("permissionType" to permission.permissionType.toString())
            )
            return Result.error("Failed to create file permission.")
        }
    }

    private fun db_updatePermissions(permissionId: Ulid, newPermissions: List<FilePermission>, action: UserAction): Result<Unit> {
        try {
            permissionRepository.updatePermissionList(permissionId, newPermissions.serialize())
            return Result.ok()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = action,
                description = "Failed to update permission list of file permission in database.",
                message = e.stackTraceToString(),
                targetId = permissionId
            )
            return Result.error("Failed to save permissions.")
        }
    }

    private fun db_deletePermission(permissionId: Ulid, action: UserAction): Result<Unit> {
        try {
            permissionRepository.deletePermission(permissionId)
            return Result.ok()
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = action,
                description = "Failed to delete file permission from database.",
                message = e.stackTraceToString(),
                targetId = permissionId
            )
            return Result.error("Failed to delete permissions.")
        }
    }

    /**
     * Returns list of permissions for an entity along with affected usernames
     */
    fun getEntityPermissions(user: Principal, rawPath: FilePath): Result<EntityPermissionMeta> {
        val resolveResult = fileService.resolvePathFor(user, rawPath)
        val canonicalPath = resolveResult.let {
            // A missing path the user couldn't read is refused like a file there would be
            if (it.rejected) return it.cast()
            if (it.isNotSuccessful) return Result.notFound()
            it.value
        }

        // Blocked paths too (hidden, sensitive, the data folder), like changing a permission
        fileService.isAllowedToAccessFile(user = user, canonicalPath = canonicalPath).let {
            if (it.isNotSuccessful) return it.cast()
        }

        val entity = entityService.getByPath(pathKey = canonicalPath.pathKey, userAction = UserAction.GET_ENTITY_PERMISSIONS).let {
            if (it.hasError) return it.cast()
            it.valueOrNull
        }
        val ownerId = entity?.ownerId

        val isAllowed = user.hasPermission(state, SystemPermission.MANAGE_ALL_FILE_PERMISSIONS) || user.userId == ownerId && user.hasPermission(state, SystemPermission.MANAGE_OWN_FILE_PERMISSIONS)
        if (!isAllowed) return Result.reject("You do not have permission to view the permissions of this file.")

        val permissions = getAllEntityPermissions(canonicalPath)

        val result = EntityPermissionMeta(
            ownerId = ownerId,
            permissions = permissions,
            isPathOnly = entity?.let { !it.isFilesystemSupported } ?: (FileIdentity.isSupported(canonicalPath.path) == false),
        )

        return result.toResult()
    }

    fun getAllEntityPermissions(canonicalPath: FilePath): List<EntityPermission> {
        return pathTree.getAllPermissionsForPath(canonicalPath.pathKey)
    }

    /**
     * Remove permission for an entity ID from a specific file path
     */
    fun memory_removeEntity(pathKey: String, entityId: Ulid) = pathTree.removePermissionByEntityId(pathKey, entityId, null)

    /**
     * Puts the permissions of an entity that had no path back into the tree at [pathKey], for example when a file is found again by its key.
     * Its grants left the tree when it lost its path, and the tree loads them only at startup otherwise.
     */
    fun memory_loadEntity(pathKey: String, entityId: Ulid) {
        val permissions = try {
            permissionRepository.getByEntityId(entityId).map { it.toEntityPermission() }
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = UserAction.NONE,
                description = "Failed to load the permissions of a file that was found again.",
                message = e.stackTraceToString(),
                targetId = entityId,
            )
            return
        }
        permissions.forEach { pathTree.addPermission(pathKey, it) }
    }

    /**
     * Update the file path of an entity
     */
    fun memory_movePath(oldPathKey: String, newPathKey: String, entityId: Ulid) = pathTree.movePath(oldPathKey, newPathKey)

    /**
     * Get the effective (inherited & merged) file permissions for a user.
     */
    fun getEffectivePermissions(canonicalPath: FilePath, userId: Ulid, roles: List<Ulid>): Set<FilePermission> {
        return pathTree.resolveEffectivePermissions(canonicalPath.pathKey, userId, roles)
    }

    fun removeAllPermissionsForUser(userId: Ulid) {
        pathTree.removeAllPermissionsForUser(userId)
    }

    /**
     * Initialize permission tree from database
     */
    fun loadPermissionsFromDatabase(): Boolean {
        println("Loading file permissions from database...")

        val permissions = try {
            permissionRepository.getAll().map { it.toEntityPermission() }
        } catch (e: Exception) {
            logService.error(
                type = LogType.SYSTEM,
                action = UserAction.NONE,
                description = "Failed to load file permissions from database during startup.",
                message = e.stackTraceToString()
            )
            return false
        }

        val entities = hashMapOf<Ulid, FilesystemEntity?>()

        // Load entities
        runCatching {
            val loggedNotFound = Token()
            permissions.forEach {
                entities.computeIfAbsent(it.entityId) { entityId ->
                    val result = entityService.getById(entityId, UserAction.NONE)
                    if (result.hasError) {
                        throw Exception()
                    } else if (result.notFound) {
                        loggedNotFound.consume {
                            println("${Props.appName} has permissions that arent associated with any files.")
                        }
                    }

                    val entity = result.valueOrNull

                    return@computeIfAbsent entity
                }
            }
        }.onFailure {
            println("Failed to load file entities for permissions..")
            it.printStackTrace()
            return false
        }

        // Add permissions to tree
        permissions.forEach { permission ->
            val entity = entities[permission.entityId]
            if (entity?.pathKey == null) return@forEach
            pathTree.addPermission(entity.pathKey, permission)
        }

        return true
    }

}