package org.filemat.server.module.permission

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.filemat.server.module.permission.model.FilePermission
import org.filemat.server.module.permission.model.FilePermission.DELETE
import org.filemat.server.module.permission.model.FilePermission.MOVE
import org.filemat.server.module.permission.model.FilePermission.READ
import org.filemat.server.module.permission.model.FilePermission.RENAME
import org.filemat.server.module.permission.model.FilePermission.SHARE
import org.filemat.server.module.permission.model.FilePermission.WRITE
import org.filemat.server.module.permission.model.SystemPermission
import org.filemat.server.testutil.IntegrationTest
import org.filemat.server.testutil.PathText
import org.filemat.server.testutil.TestClient
import org.filemat.server.testutil.json
import org.filemat.server.testutil.listedPaths
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * File permissions through real requests on real files: who can list, read, write, rename, move and delete what,
 * how grants are inherited, and that a change applies to a user who is already logged in.
 */
class FilePermissionIntegrationTest : IntegrationTest() {

    /** team/doc.txt, team/private/secret.txt, other/x.txt in a new folder */
    private inner class Tree {
        val root: Path = newFolder("perm")
        val team: Path = Files.createDirectories(root.resolve("team"))
        val doc: Path = Files.writeString(team.resolve("doc.txt"), "team document")
        val private: Path = Files.createDirectories(team.resolve("private"))
        val secret: Path = Files.writeString(private.resolve("secret.txt"), "TOP-SECRET-CONTENT")
        val other: Path = Files.createDirectories(root.resolve("other"))
        val otherFile: Path = Files.writeString(other.resolve("x.txt"), "OTHER-CONTENT")
    }

    private fun canRead(client: TestClient, file: Path): Boolean {
        val response = client.content(file)
        if (response.status == 200) {
            assertEquals(Files.readString(file), response.contentAsString)
            return true
        }
        assertFalse(response.contentAsString.contains(Files.readString(file)), "Refused, but the content was sent")
        return false
    }

    private fun api(path: Path) = PathText.api(path)

    @Test
    fun `without a grant a user can neither list nor read anything in the exposed folder`() {
        val tree = Tree()
        val user = newUser()

        assertNotEquals(200, user.client.list(tree.team).status)
        assertFalse(canRead(user.client, tree.doc))
        assertNotEquals(200, user.client.post("/api/v1/folder/file-and-folder-entries", "path" to api(tree.team), "foldersOnly" to "false").status)
        assertEquals("[]", user.client.post("/api/v1/file/all-permitted").contentAsString)
    }

    @Test
    fun `a read grant on a folder is inherited by everything inside it, and nothing outside it`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.team, user.userId, READ)

        val listing = user.client.list(tree.team)

        assertEquals(200, listing.status, listing.contentAsString)
        assertEquals(setOf(api(tree.doc), api(tree.private)), listing.listedPaths().toSet())
        assertTrue(canRead(user.client, tree.doc))
        assertTrue(canRead(user.client, tree.secret))
        assertFalse(canRead(user.client, tree.otherFile))
        assertNotEquals(200, user.client.list(tree.root).status)
        // The listing shows what the user may do
        val docEntry = listing.json().jsonArray.first { it.jsonObject["path"]!!.jsonPrimitive.content == api(tree.doc) }.jsonObject
        assertEquals(listOf("READ"), docEntry["permissions"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `an empty grant on a subfolder takes back what the parent gave, in listings and on every path into it`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.team, user.userId, READ)
        grant(tree.private, user.userId)

        assertEquals(listOf(api(tree.doc)), user.client.list(tree.team).listedPaths())
        assertFalse(canRead(user.client, tree.secret))
        assertFalse(canRead(user.client, tree.private.resolve("..").resolve("private").resolve("secret.txt")))
        assertNotEquals(200, user.client.list(tree.private).status)
    }

    @Test
    fun `a user's own grant beats their role's grant on the same folder`() {
        val tree = Tree()
        val role = newRole()
        val user = newUser(role)
        grantRole(tree.team, role, READ, DELETE)
        grant(tree.team, user.userId, READ)

        val response = user.client.post("/api/v1/file/delete-list", "pathList" to Json.encodeToString(listOf(api(tree.doc))))

        assertEquals(1, response.json().jsonObject["failed"]!!.jsonArray.size, response.contentAsString)
        assertTrue(Files.exists(tree.doc))
    }

    @Test
    fun `the grants of all of a user's roles on a folder are added up`() {
        val tree = Tree()
        val reader = newRole()
        val deleter = newRole()
        val user = newUser(reader, deleter)
        grantRole(tree.team, reader, READ)
        grantRole(tree.team, deleter, DELETE)

        val response = user.client.post("/api/v1/file/delete-list", "pathList" to Json.encodeToString(listOf(api(tree.doc))))

        assertEquals(listOf(api(tree.doc)), response.json().jsonObject["deleted"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse(Files.exists(tree.doc))
    }

    @Test
    fun `a grant taken away or a role removed applies to the open session at once`() {
        val tree = Tree()
        val role = newRole()
        val user = newUser(role)
        val userGrant = grant(tree.doc, user.userId, READ)
        grantRole(tree.otherFile, role, READ)
        assertTrue(canRead(user.client, tree.doc))
        assertTrue(canRead(user.client, tree.otherFile))

        assertEquals(200, admin.post("/api/v1/permission/delete-entity", "permissionId" to userGrant.toString()).status)
        assertEquals(200, admin.post("/api/v1/admin/user-role/remove", "userId" to user.userId.toString(), "roleIdList" to Json.encodeToString(listOf(role.toString()))).status)

        assertFalse(canRead(user.client, tree.doc))
        assertFalse(canRead(user.client, tree.otherFile))
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM permissions WHERE permission_id = ?", Int::class.java, userGrant.toString()))
    }

    @Test
    fun `an updated grant applies at once and is stored`() {
        val tree = Tree()
        val user = newUser()
        val permission = grant(tree.team, user.userId, READ)

        val update = admin.post("/api/v1/permission/update-entity", "permissionId" to permission.toString(), "newPermissionList" to Json.encodeToString(listOf("READ", "DELETE")))
        assertEquals(200, update.status, update.contentAsString)

        val response = user.client.post("/api/v1/file/delete-list", "pathList" to Json.encodeToString(listOf(api(tree.doc))))
        assertEquals(1, response.json().jsonObject["deleted"]!!.jsonArray.size, response.contentAsString)
        assertFalse(Files.exists(tree.doc))
        assertEquals("[${READ.index},${DELETE.index}]", jdbc.queryForObject("SELECT permissions FROM permissions WHERE permission_id = ?", String::class.java, permission.toString()))
    }

    @Test
    fun `creating files and folders needs write on the folder, and the creator becomes the owner`() {
        val tree = Tree()
        val reader = newUser()
        val writer = newUser()
        grant(tree.team, reader.userId, READ)
        grant(tree.team, writer.userId, READ, WRITE)

        val refusedFolder = reader.client.post("/api/v1/folder/create", "path" to api(tree.team.resolve("by-reader")))
        val refusedFile = reader.client.post("/api/v1/file/create-blank", "path" to api(tree.team.resolve("by-reader.txt")))
        val folder = writer.client.post("/api/v1/folder/create", "path" to api(tree.team.resolve("by-writer")))
        val file = writer.client.post("/api/v1/file/create-blank", "path" to api(tree.team.resolve("by-writer.txt")))

        assertEquals(400, refusedFolder.status)
        assertEquals(400, refusedFile.status)
        assertFalse(Files.exists(tree.team.resolve("by-reader")))
        assertFalse(Files.exists(tree.team.resolve("by-reader.txt")))
        assertEquals(200, folder.status, folder.contentAsString)
        assertEquals(200, file.status, file.contentAsString)
        assertTrue(Files.isDirectory(tree.team.resolve("by-writer")))
        assertTrue(Files.isRegularFile(tree.team.resolve("by-writer.txt")))
        val owner = jdbc.queryForObject("SELECT owner_user_id FROM files WHERE path = ?", String::class.java, api(tree.team.resolve("by-writer.txt")))
        assertEquals(writer.userId.toString(), owner)
    }

    @Test
    fun `editing a file needs write, and a refused edit leaves the file as it was`() {
        val tree = Tree()
        val reader = newUser()
        val writer = newUser()
        grant(tree.team, reader.userId, READ)
        grant(tree.team, writer.userId, READ, WRITE)

        assertEquals(400, reader.client.post("/api/v1/file/edit", "path" to api(tree.doc), "content" to "defaced").status)
        assertEquals("team document", Files.readString(tree.doc))

        val edit = writer.client.post("/api/v1/file/edit", "path" to api(tree.doc), "content" to "new text")
        assertEquals(200, edit.status, edit.contentAsString)
        assertEquals("new text", Files.readString(tree.doc))
    }

    @Test
    fun `rename needs the rename right on the file, move needs move on it and write on the destination`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.team, user.userId, READ, WRITE)
        grant(tree.other, user.userId, READ, WRITE, MOVE, RENAME)

        val renameWithoutRight = user.client.post("/api/v1/file/move", "path" to api(tree.doc), "newPath" to api(tree.team.resolve("renamed.txt")))
        val moveWithoutRight = user.client.post("/api/v1/file/move", "path" to api(tree.doc), "newPath" to api(tree.other.resolve("doc.txt")))
        // The status is checked in the next test
        assertNotEquals(200, renameWithoutRight.status)
        assertNotEquals(200, moveWithoutRight.status)
        assertEquals("team document", Files.readString(tree.doc))
        assertFalse(Files.exists(tree.team.resolve("renamed.txt")))
        assertFalse(Files.exists(tree.other.resolve("doc.txt")))

        // Moving out of other/ is allowed, but team/private gives no write
        grant(tree.private, user.userId, READ)
        val moveToReadOnly = user.client.post("/api/v1/file/move", "path" to api(tree.otherFile), "newPath" to api(tree.private.resolve("x.txt")))
        assertEquals(400, moveToReadOnly.status)
        assertTrue(Files.exists(tree.otherFile))

        val rename = user.client.post("/api/v1/file/move", "path" to api(tree.otherFile), "newPath" to api(tree.other.resolve("y.txt")))
        assertEquals(200, rename.status, rename.contentAsString)
        val move = user.client.post("/api/v1/file/move", "path" to api(tree.other.resolve("y.txt")), "newPath" to api(tree.team.resolve("y.txt")))
        assertEquals(200, move.status, move.contentAsString)
        assertEquals("OTHER-CONTENT", Files.readString(tree.team.resolve("y.txt")))
        assertFalse(Files.exists(tree.other.resolve("y.txt")))
    }

    /**
     * A refusal is the user's request failing, not the server: it was once reported as "Failed to rename file." with 500.
     */
    @Test
    fun `a move or rename refused for a missing right answers 400 with the reason, not a server error`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.root, user.userId, READ, WRITE)

        val rename = user.client.post("/api/v1/file/move", "path" to api(tree.doc), "newPath" to api(tree.team.resolve("renamed.txt")))
        val move = user.client.post("/api/v1/file/move", "path" to api(tree.doc), "newPath" to api(tree.other.resolve("doc.txt")))

        assertEquals(400, rename.status, rename.contentAsString)
        assertEquals(400, move.status, move.contentAsString)
        assertTrue(rename.contentAsString.contains("permission"), rename.contentAsString)
    }

    @Test
    fun `a delete list deletes what the user may delete, reports the rest, and leaves those files on disk`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.team, user.userId, READ, DELETE)
        grant(tree.private, user.userId, READ)

        val response = user.client.post("/api/v1/file/delete-list", "pathList" to Json.encodeToString(listOf(api(tree.doc), api(tree.secret), api(tree.otherFile))))

        assertEquals(200, response.status)
        val body = response.json().jsonObject
        assertEquals(listOf(api(tree.doc)), body["deleted"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(setOf(api(tree.secret), api(tree.otherFile)), body["failed"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }.toSet())
        assertFalse(Files.exists(tree.doc))
        assertTrue(Files.exists(tree.secret))
        assertTrue(Files.exists(tree.otherFile))
    }

    @Test
    fun `deleting a folder that holds a file the user may not delete keeps that file`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.team, user.userId, READ, DELETE)
        grant(tree.private, user.userId, READ)

        user.client.post("/api/v1/file/delete-list", "pathList" to Json.encodeToString(listOf(api(tree.team))))

        assertTrue(Files.exists(tree.secret), "A file below a folder the user may delete, but which they may not delete themselves")
    }

    @Test
    fun `an owner with the own-permissions right can share access to their file, nobody else's`() {
        val tree = Tree()
        val manageOwn = newRole(SystemPermission.MANAGE_OWN_FILE_PERMISSIONS)
        val owner = newUser(manageOwn)
        val friend = newUser()
        grant(tree.team, owner.userId, READ, WRITE)
        assertEquals(200, owner.client.post("/api/v1/file/create-blank", "path" to api(tree.team.resolve("mine.txt"))).status)

        val onOwnFile = owner.client.post("/api/v1/permission/create-entity", "path" to api(tree.team.resolve("mine.txt")), "mode" to "USER", "id" to friend.userId.toString(), "permissionList" to "[\"READ\"]")
        val onOthersFile = owner.client.post("/api/v1/permission/create-entity", "path" to api(tree.doc), "mode" to "USER", "id" to friend.userId.toString(), "permissionList" to "[\"READ\"]")

        assertEquals(200, onOwnFile.status, onOwnFile.contentAsString)
        assertEquals(400, onOthersFile.status)
        assertTrue(canRead(friend.client, tree.team.resolve("mine.txt")))
        assertFalse(canRead(friend.client, tree.doc))
    }

    @Test
    fun `without a manage right a user can't read, change or delete the grants of a file they can read`() {
        val tree = Tree()
        val user = newUser()
        val other = newUser()
        grant(tree.team, user.userId, READ)
        val othersGrant = grant(tree.doc, other.userId, READ, WRITE)

        val view = user.client.post("/api/v1/permission/entity", "path" to api(tree.doc), "include-mini-user-list" to "true")
        val update = user.client.post("/api/v1/permission/update-entity", "permissionId" to othersGrant.toString(), "newPermissionList" to "[]")
        val delete = user.client.post("/api/v1/permission/delete-entity", "permissionId" to othersGrant.toString())
        val selfGrant = user.client.post("/api/v1/permission/create-entity", "path" to api(tree.doc), "mode" to "USER", "id" to user.userId.toString(), "permissionList" to "[\"READ\",\"DELETE\"]")

        listOf(view, update, delete, selfGrant).forEach { assertEquals(400, it.status, it.contentAsString) }
        assertFalse(view.contentAsString.contains(other.userId.toString()), "The refusal names who has access")
        assertEquals("[${READ.index},${WRITE.index}]", jdbc.queryForObject("SELECT permissions FROM permissions WHERE permission_id = ?", String::class.java, othersGrant.toString()))
    }

    @Test
    fun `the manage-all right can't reach files its holder can't read`() {
        val tree = Tree()
        val manager = newUser(newRole(SystemPermission.MANAGE_ALL_FILE_PERMISSIONS))

        val selfGrant = manager.client.post("/api/v1/permission/create-entity", "path" to api(tree.team), "mode" to "USER", "id" to manager.userId.toString(), "permissionList" to "[\"READ\"]")

        assertEquals(400, selfGrant.status)
        assertFalse(canRead(manager.client, tree.doc))
    }

    @Test
    fun `access-all-files reads every exposed file without a grant, but not a folder that isn't exposed`() {
        val tree = Tree()
        val reader = newUser(newRole(SystemPermission.ACCESS_ALL_FILES))
        val outside = Files.createTempDirectory("filemat-it-outside").toRealPath()
        val outsideFile = Files.writeString(outside.resolve("outside.txt"), "OUTSIDE-CONTENT")
        try {
            assertTrue(canRead(reader.client, tree.secret))
            assertFalse(canRead(reader.client, outsideFile))
            assertFalse(canRead(admin, outsideFile))
            assertNotEquals(200, admin.list(outside).status)
        } finally {
            outside.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a hidden folder inside the exposed one is closed even to the admin, and an exposed folder inside it is open again`() {
        val tree = Tree()
        val reopened = Files.createDirectories(tree.private.resolve("reopened"))
        val reopenedFile = Files.writeString(reopened.resolve("open.txt"), "OPEN-AGAIN")
        setVisibility(tree.private, isExposed = false)
        setVisibility(reopened, isExposed = true)

        assertFalse(canRead(admin, tree.secret))
        assertEquals(listOf(api(tree.doc)), admin.list(tree.team).listedPaths())
        assertTrue(canRead(admin, reopenedFile))
    }

    @Test
    fun `the data folder is closed to everyone`() {
        val dataFolder = state.app.dataFolderPath

        assertNotEquals(200, admin.list(dataFolder).status)
        assertNotEquals(200, admin.post("/api/v1/folder/create", "path" to api(dataFolder.resolve("planted"))).status)
        assertFalse(Files.exists(dataFolder.resolve("planted")))
    }

    @Test
    fun `the permitted file list shows a user's own grants and nobody else's`() {
        val tree = Tree()
        val user = newUser()
        val other = newUser()
        grant(tree.doc, user.userId, READ, SHARE)
        grant(tree.otherFile, other.userId, READ)

        val paths = user.client.post("/api/v1/file/all-permitted").json().jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }

        assertEquals(listOf(api(tree.doc)), paths)
    }

    @Test
    fun `permissions of an entity list the grants to the admin with their users`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.doc, user.userId, *FilePermission.entries.toTypedArray())

        val response = admin.post("/api/v1/permission/entity", "path" to api(tree.doc), "include-mini-user-list" to "true")

        assertEquals(200, response.status, response.contentAsString)
        assertTrue(response.contentAsString.contains(user.userId.toString()))
        assertTrue(response.contentAsString.contains(user.username))
    }

    @Test
    fun `the same user or role can't get a second grant on one file`() {
        val tree = Tree()
        val user = newUser()
        grant(tree.doc, user.userId, READ)

        val second = admin.post("/api/v1/permission/create-entity", "path" to api(tree.doc), "mode" to "USER", "id" to user.userId.toString(), "permissionList" to "[\"READ\",\"DELETE\"]")

        assertEquals(400, second.status)
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM permissions WHERE user_id = ?", Int::class.java, user.userId.toString()))
    }
}
