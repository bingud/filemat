package db.migration

import io.mockk.every
import io.mockk.mockk
import org.filemat.server.common.State
import org.filemat.server.config.database.DatabaseSetup
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.nio.file.Path

/**
 * The schema files and the migrations, started the way `Initialization` does (schema, then Flyway).
 *
 * `sqlite-schema.sql` must describe the same database that an older one reaches through its migrations. The older ones are
 * kept as schema snapshots: `schema/sqlite-schema-fa7bad1.sql` (when Flyway came in) and `sqlite-schema-legacy.sql` (what
 * every version up to V9 created, the 1.64.0-beta zips among them). A migration that isn't copied into `sqlite-schema.sql`
 * fails here.
 */
class MigrationChainTest {

    @TempDir
    lateinit var dir: Path

    private val dataSources = mutableListOf<SingleConnectionDataSource>()

    // The temp folder can only be deleted once SQLite has closed its files
    @AfterEach
    fun closeDatabases() = dataSources.forEach { it.destroy() }

    private class Database(val url: String, val jdbc: JdbcTemplate, val setup: DatabaseSetup) {
        fun start() {
            setup.initialize_setUpSchema()
            setup.runFlywayMigrations()
        }

        fun run(statements: List<String>) = statements.forEach { jdbc.execute(it) }
    }

    private fun database(name: String): Database {
        // The app turns foreign keys on for each connection (`connection-init-sql`)
        val url = "jdbc:sqlite:${dir.resolve(name)}?foreign_keys=true"
        val dataSource = SingleConnectionDataSource(url, true).also { dataSources += it }
        val jdbc = JdbcTemplate(dataSource)
        val environment = mockk<Environment>(relaxed = true)
        every { environment.getProperty("spring.datasource.url") } returns url
        val setup = DatabaseSetup(
            jdbcTemplate = jdbc,
            settingService = mockk(relaxed = true),
            roleService = mockk(relaxed = true),
            appService = mockk(relaxed = true),
            environment = environment,
            thumbCacheSettingService = mockk(relaxed = true),
            state = State(env = emptyMap()),
        ).apply { databaseFile = dir.resolve(name) }
        return Database(url, jdbc, setup)
    }

    private fun snapshot(name: String) = DatabaseSetup.schemaStatements(name)

    private fun columns(jdbc: JdbcTemplate, table: String) =
        jdbc.queryForList("SELECT name FROM pragma_table_info('$table')", String::class.java)

    private fun history(db: Database) =
        db.jdbc.queryForList("SELECT type, version FROM flyway_schema_history ORDER BY installed_rank").map { "${it["type"]} ${it["version"]}" }

    @Test
    fun `a new database from the schema file is the same as older databases after their migrations`() {
        val new = database("new.db").apply { start() }

        // A database made when Flyway came in, at V2, without the tables added since
        val fromFlywayStart = database("fa7bad1.db").apply {
            run(snapshot("schema/sqlite-schema-fa7bad1.sql"))
            Flyway.configure().dataSource(url, null, null).baselineOnMigrate(true).target("2").load().migrate()
            start()
        }

        // A database the last release made (1.63.0-beta, at V8)
        val fromBeta = database("beta.db").apply {
            run(snapshot(DatabaseSetup.legacySchemaFile))
            Flyway.configure().dataSource(url, null, null).baselineOnMigrate(true).target("8").load().migrate()
            start()
        }

        // From before Flyway: tables, but no history
        val fromBeforeFlyway = database("old.db").apply {
            run(snapshot("schema/sqlite-schema-fa7bad1.sql"))
            start()
        }

        val expected = describe(new.jdbc)
        assertEquals(expected, describe(fromFlywayStart.jdbc))
        assertEquals(expected, describe(fromBeta.jdbc))
        assertEquals(expected, describe(fromBeforeFlyway.jdbc))
        assertTrue("saved_files" in expected.keys, "the legacy file adds tables that came after Flyway")
    }

    @Test
    fun `deleting a user keeps the log rows they initiated`() {
        val beta = database("beta.db").apply {
            run(snapshot(DatabaseSetup.legacySchemaFile))
            Flyway.configure().dataSource(url, null, null).baselineOnMigrate(true).target("8").load().migrate()
        }
        val new = database("new.db").apply { start() }

        for (db in listOf(beta, new)) {
            db.jdbc.update("INSERT INTO users (user_id, email, username, password, mfa_totp_status, mfa_totp_required, created_date, is_banned) VALUES ('u1', 'a@b.c', 'alice', 'x', 0, 0, 0, 0)")
            db.jdbc.update("INSERT INTO log (level, type, action, created_date, description, message, initiator_user_id) VALUES (1, 1, 1, 0, 'upload', '', 'u1')")
        }
        // A database of the last release (V8) still loses them, which V9 changes
        beta.jdbc.update("INSERT INTO log (level, type, action, created_date, description, message, initiator_user_id) VALUES (1, 1, 1, 0, 'second', '', 'u1')")
        beta.start()

        for (db in listOf(beta, new)) {
            db.jdbc.update("DELETE FROM users WHERE user_id = 'u1'")
            val initiators = db.jdbc.queryForList("SELECT initiator_user_id FROM log", String::class.java)
            assertTrue(initiators.isNotEmpty() && initiators.all { it == "u1" }, initiators.toString())
        }
        assertEquals(2, beta.jdbc.queryForObject("SELECT count(*) FROM log", Int::class.java), "V9 copied every row")
    }

    @Test
    fun `V9 lowercases e-mail domains and leaves an address that would clash as it was`() {
        val beta = database("beta.db").apply {
            run(snapshot(DatabaseSetup.legacySchemaFile))
            Flyway.configure().dataSource(url, null, null).baselineOnMigrate(true).target("8").load().migrate()
        }
        fun user(id: String, email: String) = beta.jdbc.update(
            "INSERT INTO users (user_id, email, username, password, mfa_totp_status, mfa_totp_required, created_date, is_banned) VALUES (?, ?, ?, 'x', 0, 0, 0, 0)",
            id, email, "user-$id",
        )
        user("u1", "Bob.Smith@Example.COM")
        user("u2", "x@EX.com")
        user("u3", "x@ex.COM")
        user("u4", "plain@example.com")

        beta.start()

        val emails = beta.jdbc.queryForList("SELECT user_id, email FROM users ORDER BY user_id").associate { it["user_id"] to it["email"] }
        assertEquals("Bob.Smith@example.com", emails["u1"])
        // Only one of two addresses that differ in the domain's case can take the lowercased one
        assertEquals(setOf("x@ex.com", "x@ex.COM"), setOf(emails["u2"], emails["u3"]))
        assertEquals("plain@example.com", emails["u4"])
        assertEquals(4, emails.size)
    }

    @Test
    fun `a new database is baselined at the newest version and runs no migration`() {
        val db = database("new.db")
        db.start()

        assertEquals(listOf("BASELINE ${newestMigrationVersion()}"), history(db))

        // The next start leaves it alone
        db.start()
        assertEquals(listOf("BASELINE ${newestMigrationVersion()}"), history(db))
    }

    @Test
    fun `a start stopped after the baseline still creates the tables next time`() {
        val db = database("new.db")
        Flyway.configure().dataSource(db.url, null, null).baselineVersion(newestMigrationVersion()).load().baseline()
        assertTrue(db.setup.isNewDatabase())

        db.start()

        assertFalse(db.setup.isNewDatabase())
        assertTrue("file_key" in columns(db.jdbc, "files"))
        assertEquals(listOf("BASELINE ${newestMigrationVersion()}"), history(db))
    }

    @Test
    fun `the legacy schema plus every migration ends without the inode column`() {
        val db = database("test.db")
        db.run(snapshot(DatabaseSetup.legacySchemaFile))
        db.jdbc.update("INSERT INTO files (entity_id, path, inode, is_filesystem_supported) VALUES ('e1', '/missing/a.txt', 42, 1)")

        db.start()

        val files = columns(db.jdbc, "files")
        assertFalse("inode" in files, files.toString())
        assertTrue("file_key" in files && "path_key" in files, files.toString())
        assertEquals("/missing/a.txt", db.jdbc.queryForObject("SELECT path FROM files WHERE entity_id = 'e1'", String::class.java))

        // The next start doesn't run the legacy file again, which would bring nothing back anyway
        db.start()
        assertFalse("inode" in columns(db.jdbc, "files"))
    }

    companion object {
        /** The version of the newest migration in `db.migration` */
        fun newestMigrationVersion(): String =
            Flyway.configure().dataSource("jdbc:sqlite::memory:", null, null).load()
                .info().all().mapNotNull { it.version }.max().version

        /**
         * Each table of the app (not Flyway's) with its columns, `STRICT`, `CHECK`, foreign keys and indexes, as SQLite reports
         * them. Column order counts, index names only where the schema gives them (not SQLite's automatic ones).
         */
        fun describe(jdbc: JdbcTemplate): Map<String, List<String>> {
            val tables = jdbc.queryForList(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name <> 'flyway_schema_history' ORDER BY name",
                String::class.java
            )
            return tables.associateWith { table ->
                val columns = jdbc.queryForList("SELECT name, type, \"notnull\", dflt_value, pk FROM pragma_table_info('$table') ORDER BY cid")
                    .map { "column ${it["name"]} ${it["type"]} notnull=${it["notnull"]} default=${it["dflt_value"]} pk=${it["pk"]}" }
                val strict = jdbc.queryForObject("SELECT strict FROM pragma_table_list WHERE name = '$table'", Int::class.java)
                val sql = jdbc.queryForObject("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = '$table'", String::class.java)
                val foreignKeys = jdbc.queryForList("SELECT * FROM pragma_foreign_key_list('$table')")
                    .map { "foreign key ${it["from"]} -> ${it["table"]}(${it["to"]}) on delete ${it["on_delete"]} on update ${it["on_update"]}" }
                    .sorted()
                val indexes = jdbc.queryForList("SELECT name, \"unique\", origin, partial FROM pragma_index_list('$table')").map { index ->
                    val name = index["name"] as String
                    val indexColumns = jdbc.queryForList("SELECT name FROM pragma_index_info('$name') ORDER BY seqno", String::class.java)
                    val shownName = if (index["origin"] == "c") name else "(automatic)"
                    "index $shownName $indexColumns unique=${index["unique"]} origin=${index["origin"]} partial=${index["partial"]}"
                }.sorted()
                columns + "strict=$strict" + "check=${sql.orEmpty().contains("CHECK")}" + foreignKeys + indexes
            }
        }
    }
}
