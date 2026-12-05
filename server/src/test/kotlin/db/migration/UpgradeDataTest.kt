package db.migration

import io.mockk.every
import io.mockk.mockk
import org.filemat.server.common.State
import org.filemat.server.config.database.DatabaseSetup
import org.filemat.server.config.platform.FileIdentity
import org.filemat.server.config.platform.PathPolicy
import org.filemat.server.module.permission.model.SystemPermission
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.core.env.Environment
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.nio.file.Files
import java.nio.file.Path

/**
 * The data of an existing install through the upgrade a start runs: a database as the last release (1.63.0-beta, at V8)
 * left it, and one from before Flyway. [MigrationChainTest] proves the tables end up alike; this proves the rows do:
 * accounts with their passwords and 2FA, sessions, roles, grants and share links all survive and keep pointing at each other.
 */
class UpgradeDataTest {

    @TempDir
    lateinit var dir: Path

    private val dataSources = mutableListOf<SingleConnectionDataSource>()

    @AfterEach
    fun closeDatabases() = dataSources.forEach { it.destroy() }

    private inner class Database(name: String) {
        val url = "jdbc:sqlite:${dir.resolve(name)}?foreign_keys=true"
        val jdbc = JdbcTemplate(SingleConnectionDataSource(url, true).also { dataSources += it })
        private val setup = DatabaseSetup(
            jdbcTemplate = jdbc,
            settingService = mockk(relaxed = true),
            roleService = mockk(relaxed = true),
            appService = mockk(relaxed = true),
            environment = mockk<Environment>(relaxed = true).also { every { it.getProperty("spring.datasource.url") } returns url },
            thumbCacheSettingService = mockk(relaxed = true),
            state = State(env = emptyMap()),
        ).apply { databaseFile = dir.resolve(name) }

        /** Schema, then migrations, like `Initialization` */
        fun start() {
            setup.initialize_setUpSchema()
            setup.runFlywayMigrations()
        }

        fun row(sql: String, vararg args: Any?): Map<String, Any?> = jdbc.queryForMap(sql, *args)
        fun count(sql: String, vararg args: Any?): Int = jdbc.queryForObject(sql, Int::class.java, *args)!!
    }

    /** A database the last release made: the legacy schema and every migration up to V8 */
    private fun betaDatabase() = Database("beta.db").apply {
        DatabaseSetup.schemaStatements(DatabaseSetup.legacySchemaFile).forEach { jdbc.execute(it) }
        Flyway.configure().dataSource(url, null, null).baselineOnMigrate(true).target("8").load().migrate()
    }

    private val existingFile: Path by lazy { Files.writeString(Files.createDirectories(dir.resolve("files")).resolve("kept.txt"), "kept") }
    private val missingPath: String by lazy { PathPolicy.toApiString(dir.resolve("files").resolve("gone.txt")) }
    private val existingPath: String by lazy { PathPolicy.toApiString(existingFile) }

    private val adminRole = "005QMX54X0AMAS9Z66WXDGY8EX"
    private val userRole = "008BG034N8XRRQ1MKHXNF9Y7RR"

    /** Accounts, roles, files with grants and shares, a session, a saved file, settings and a log row */
    private fun Database.fillLikeAnInstall() {
        jdbc.update(
            "INSERT INTO users (user_id, email, username, password, mfa_totp_secret, mfa_totp_status, mfa_totp_codes, mfa_totp_required, created_date, last_login_date, is_banned, home_folder_path) " +
                "VALUES ('alice', 'Alice@Example.COM', 'alice', '\$argon2id\$hash-a', 'SECRETBASE32', 1, '[\"CODE1\"]', 1, 100, 200, 0, '/home/alice')"
        )
        jdbc.update("INSERT INTO users (user_id, email, username, password, mfa_totp_status, mfa_totp_required, created_date, is_banned) VALUES ('bob', 'bob@example.com', 'bob', '\$argon2id\$hash-b', 0, 0, 100, 1)")
        jdbc.update("INSERT INTO role (role_id, name, created_date, permissions) VALUES (?, 'admin', 1, ?)", adminRole, "[100,101,102,103,104,105,106,107,108,109]")
        jdbc.update("INSERT INTO role (role_id, name, created_date, permissions) VALUES (?, 'user', 1, '[109]')", userRole)
        jdbc.update("INSERT INTO role (role_id, name, created_date, permissions) VALUES ('editors', 'editors', 1, '[105]')")
        jdbc.update("INSERT INTO user_roles (role_id, user_id, created_date) VALUES (?, 'alice', 1)", adminRole)
        jdbc.update("INSERT INTO user_roles (role_id, user_id, created_date) VALUES ('editors', 'bob', 1)")
        jdbc.update("INSERT INTO files (entity_id, path, is_filesystem_supported, owner_user_id) VALUES ('kept', ?, 1, 'bob')", existingPath)
        jdbc.update("INSERT INTO files (entity_id, path, is_filesystem_supported, owner_user_id) VALUES ('gone', ?, 1, 'alice')", missingPath)
        jdbc.update("INSERT INTO permissions (permission_id, permission_type, entity_id, user_id, role_id, permissions, created_date) VALUES ('p-bob', 0, 'kept', 'bob', NULL, '[0,2]', 1)")
        jdbc.update("INSERT INTO permissions (permission_id, permission_type, entity_id, user_id, role_id, permissions, created_date) VALUES ('p-editors', 1, 'kept', NULL, 'editors', '[0]', 1)")
        jdbc.update("INSERT INTO shared_files (share_id, file_id, user_id, created_date, max_age, is_password, password, pathname) VALUES ('link-1', 'kept', 'bob', 50, 0, 1, '\$argon2id\$share', NULL)")
        jdbc.update("INSERT INTO shared_files (share_id, file_id, user_id, created_date, max_age, is_password, password, pathname) VALUES ('link-2', 'gone', 'alice', 50, 3600, 0, NULL, NULL)")
        jdbc.update("INSERT INTO auth_token (auth_token, user_id, created_date, user_agent, max_age) VALUES ('session-alice', 'alice', 10, 'browser', 31557600)")
        jdbc.update("INSERT INTO saved_files (user_id, path, created_date) VALUES ('alice', ?, 1)", existingPath)
        jdbc.update("INSERT INTO folder_visibility (path, is_exposed, created_date) VALUES (?, 1, 1)", PathPolicy.toApiString(dir))
        jdbc.update("INSERT INTO settings (name, value, created_date) VALUES ('is_application_setup', 'true', 1)")
        jdbc.update("INSERT INTO log (level, type, action, created_date, description, message, initiator_user_id) VALUES (1, 1, 2, 5, 'login', '', 'alice')")
    }

    @Test
    fun `every row of a 1-63-0-beta install is still there after the upgrade, with the same values`() {
        val db = betaDatabase()
        db.fillLikeAnInstall()

        db.start()

        val alice = db.row("SELECT * FROM users WHERE user_id = 'alice'")
        assertEquals("\$argon2id\$hash-a", alice["password"])
        assertEquals("SECRETBASE32", alice["mfa_totp_secret"])
        assertEquals(1, alice["mfa_totp_status"])
        assertEquals("[\"CODE1\"]", alice["mfa_totp_codes"])
        assertEquals(1, alice["mfa_totp_required"])
        assertEquals("/home/alice", alice["home_folder_path"])
        // V9 lowercases the domain only
        assertEquals("Alice@example.com", alice["email"])
        assertEquals(1, db.row("SELECT is_banned FROM users WHERE user_id = 'bob'")["is_banned"])

        assertEquals("[105]", db.row("SELECT permissions FROM role WHERE role_id = 'editors'")["permissions"])
        assertEquals(2, db.count("SELECT COUNT(*) FROM user_roles"))
        assertEquals("[0,2]", db.row("SELECT permissions FROM permissions WHERE permission_id = 'p-bob'")["permissions"])
        assertEquals("kept", db.row("SELECT entity_id FROM permissions WHERE permission_id = 'p-editors'")["entity_id"])
        val share = db.row("SELECT * FROM shared_files WHERE share_id = 'link-1'")
        assertEquals("kept", share["file_id"])
        assertEquals("\$argon2id\$share", share["password"])
        assertEquals(1, share["is_password"])
        assertEquals(3600, db.row("SELECT max_age FROM shared_files WHERE share_id = 'link-2'")["max_age"])
        // Signed-in users stay signed in
        assertEquals("alice", db.row("SELECT user_id FROM auth_token WHERE auth_token = 'session-alice'")["user_id"])
        assertEquals(1, db.count("SELECT COUNT(*) FROM saved_files"))
        assertEquals(1, db.count("SELECT COUNT(*) FROM folder_visibility"))
        assertEquals("true", db.row("SELECT value FROM settings WHERE name = 'is_application_setup'")["value"])
        assertEquals(1, db.count("SELECT COUNT(*) FROM log WHERE initiator_user_id = 'alice'"))
    }

    @Test
    fun `after the upgrade every file has its lookup key, an existing file its identity, and the old inode column is gone`() {
        val db = betaDatabase()
        db.fillLikeAnInstall()

        db.start()

        val kept = db.row("SELECT * FROM files WHERE entity_id = 'kept'")
        assertEquals(existingPath, kept["path"])
        assertEquals(PathPolicy.pathKey(existingFile), kept["path_key"])
        assertEquals(FileIdentity.fileKey(existingFile), kept["file_key"])
        assertTrue((kept["file_key"] as String).isNotEmpty())
        assertFalse("inode" in kept.keys)
        val gone = db.row("SELECT * FROM files WHERE entity_id = 'gone'")
        assertEquals(PathPolicy.pathKey(PathPolicy.parse(missingPath)), gone["path_key"])
        assertNull(gone["file_key"])
        // Two entities can't share a key (SQLite reports a constraint the translator doesn't name)
        assertThrows(DataAccessException::class.java) {
            db.jdbc.update("INSERT INTO files (entity_id, path, is_filesystem_supported, path_key) VALUES ('dup', 'other', 1, ?)", kept["path_key"])
        }
    }

    @Test
    fun `after the upgrade deleting a user removes their grants, links and sessions, and keeps their files and others' grants`() {
        val db = betaDatabase()
        db.fillLikeAnInstall()
        db.start()

        db.jdbc.update("DELETE FROM users WHERE user_id = 'bob'")

        assertEquals(0, db.count("SELECT COUNT(*) FROM permissions WHERE user_id = 'bob'"))
        assertEquals(0, db.count("SELECT COUNT(*) FROM shared_files WHERE user_id = 'bob'"))
        assertEquals(0, db.count("SELECT COUNT(*) FROM user_roles WHERE user_id = 'bob'"))
        // The file stays indexed without an owner, and the role's grant on it stays
        assertNull(db.row("SELECT owner_user_id FROM files WHERE entity_id = 'kept'")["owner_user_id"])
        assertEquals(1, db.count("SELECT COUNT(*) FROM permissions WHERE permission_id = 'p-editors'"))

        db.jdbc.update("DELETE FROM files WHERE entity_id = 'gone'")
        assertEquals(0, db.count("SELECT COUNT(*) FROM shared_files WHERE file_id = 'gone'"))
        db.jdbc.update("DELETE FROM role WHERE role_id = 'editors'")
        assertEquals(0, db.count("SELECT COUNT(*) FROM permissions WHERE role_id = 'editors'"))
    }

    @Test
    fun `a second start after the upgrade changes no row and runs no migration`() {
        val db = betaDatabase()
        db.fillLikeAnInstall()
        db.start()
        val tables = listOf("users", "role", "user_roles", "files", "permissions", "shared_files", "auth_token", "saved_files", "settings", "log")
        val before = tables.associateWith { db.jdbc.queryForList("SELECT * FROM $it ORDER BY 1") }
        val history = db.count("SELECT COUNT(*) FROM flyway_schema_history")

        db.start()

        tables.forEach { assertEquals(before[it], db.jdbc.queryForList("SELECT * FROM $it ORDER BY 1"), it) }
        assertEquals(history, db.count("SELECT COUNT(*) FROM flyway_schema_history"))
    }

    @Test
    fun `a database from before Flyway keeps a deleted user's files for others, gets the new rights, and loses the old columns`() {
        val db = Database("old.db")
        DatabaseSetup.schemaStatements("schema/sqlite-schema-fa7bad1.sql").forEach { db.jdbc.execute(it) }
        db.jdbc.update("INSERT INTO users (user_id, email, username, password, mfa_totp_status, mfa_totp_required, created_date, is_banned) VALUES ('owner', 'o@example.com', 'owner', 'h', 0, 0, 1, 0)")
        db.jdbc.update("INSERT INTO users (user_id, email, username, password, mfa_totp_status, mfa_totp_required, created_date, is_banned) VALUES ('reader', 'r@example.com', 'reader', 'h', 0, 0, 1, 0)")
        // A role made by an admin with every right there was then, and one with a single right
        val oldFullSet = "[100,101,102,103,104,105,106,107]"
        db.jdbc.update("INSERT INTO role (role_id, name, created_date, permissions) VALUES ('full', 'full', 1, ?)", oldFullSet)
        db.jdbc.update("INSERT INTO role (role_id, name, created_date, permissions) VALUES ('narrow', 'narrow', 1, '[103]')")
        db.jdbc.update("INSERT INTO role (role_id, name, created_date, permissions) VALUES (?, 'user', 1, '[]')", userRole)
        db.jdbc.update("INSERT INTO files (entity_id, path, inode, is_filesystem_supported, owner_user_id, follow_symlinks) VALUES ('f1', ?, 7, 1, 'owner', 0)", existingPath)
        db.jdbc.update("INSERT INTO permissions (permission_id, permission_type, entity_id, user_id, role_id, permissions, created_date) VALUES ('p1', 0, 'f1', 'reader', NULL, '[0]', 1)")

        db.start()

        val full = SystemPermission.fromString(db.row("SELECT permissions FROM role WHERE role_id = 'full'")["permissions"] as String)
        assertTrue(SystemPermission.MANAGE_ALL_FILE_SHARES in full, "V4 gives a role with every old right the share right")
        assertEquals(listOf(SystemPermission.MANAGE_USERS), SystemPermission.fromString(db.row("SELECT permissions FROM role WHERE role_id = 'narrow'")["permissions"] as String))
        assertTrue(SystemPermission.CHANGE_OWN_HOME_FOLDER in SystemPermission.fromString(db.row("SELECT permissions FROM role WHERE role_id = ?", userRole)["permissions"] as String))
        val columns = db.jdbc.queryForList("SELECT name FROM pragma_table_info('files')", String::class.java)
        assertFalse("follow_symlinks" in columns || "inode" in columns, columns.toString())

        // Before V8, deleting the owner deleted the file's entity and the reader's grant with it
        db.jdbc.update("DELETE FROM users WHERE user_id = 'owner'")
        assertEquals(1, db.count("SELECT COUNT(*) FROM files WHERE entity_id = 'f1'"))
        assertEquals(1, db.count("SELECT COUNT(*) FROM permissions WHERE permission_id = 'p1'"))
    }
}
