package org.filemat.server.config.database

import org.filemat.server.common.State
import org.filemat.server.config.Props
import org.filemat.server.config.platform.AclPolicy
import org.filemat.server.config.platform.Platform
import org.filemat.server.module.file.model.FilePath
import org.filemat.server.module.role.service.RoleService
import org.filemat.server.module.service.AppService
import org.filemat.server.module.setting.service.SettingService
import org.filemat.server.module.setting.service.component.ThumbCacheSettingService
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.springframework.core.env.Environment
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.system.exitProcess

/**
 * Initializes state from the database.
 *
 * Sets up DB schema, creates default roles and loads state into memory.
 */
@Component
class DatabaseSetup(
    private val jdbcTemplate: JdbcTemplate,
    private val settingService: SettingService,
    private val roleService: RoleService,
    private val appService: AppService,
    private val environment: Environment,
    private val thumbCacheSettingService: ThumbCacheSettingService,
    private val state: State,
) {
    private val keptBackups = 3

    /** The database file that backups copy. Tests point it at their own database. */
    internal var databaseFile: Path = Props.databaseFile

    /**
     * Flyway for the app database. A database with tables but no Flyway history (from before Flyway) is baselined at
     * [baselineVersion], by default 1, so every migration runs on it.
     */
    private fun flyway(baselineVersion: MigrationVersion? = null): Flyway? {
        val jdbcUrl = environment.getProperty("spring.datasource.url") ?: return null
        return Flyway.configure()
            .dataSource(jdbcUrl, /* user */ null,  /* Password */ null)
            .baselineOnMigrate(true)
            .apply { if (baselineVersion != null) baselineVersion(baselineVersion) }
            .load()
    }

    fun runFlywayMigrations() {
        println("Running flyway migrations...")

        val flyway = flyway() ?: return println("JDBC URL is null.")

        backUpBeforeMigrations(flyway)
        val result = flyway.migrate()
        println("Flyway migrations applied: ${result.migrationsExecuted}")
    }

    /**
     * Copies the database next to itself before pending migrations change it. A new database has nothing to back up.
     */
    private fun backUpBeforeMigrations(flyway: Flyway) {
        val info = flyway.info()
        if (info.pending().isEmpty()) return
        val version = info.current()?.version ?: return
        writeBackup(databaseFile, version.toString())
    }

    /**
     * Writes a copy of [databaseFile], as private as the database itself (it holds password hashes and sessions),
     * and keeps only the newest [keptBackups] copies.
     */
    internal fun writeBackup(databaseFile: Path, version: String): Path {
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val backup = databaseFile.resolveSibling("${databaseFile.fileName}.v$version-$timestamp.bak")
        println("Backing up the database to $backup before migrating...")
        // Created empty and private first, so the copy is never readable by others. VACUUM INTO fills an empty file.
        AclPolicy.createPrivateFile(backup, "rw-------")
        // VACUUM INTO writes a consistent copy while the database is open
        jdbcTemplate.update("VACUUM INTO ?", backup.toString())

        val backups = Files.newDirectoryStream(databaseFile.parent, "${databaseFile.fileName}.v*.bak").use { it.toList() }
        backups.sortedByDescending { Files.getLastModifiedTime(it) }.drop(keptBackups).forEach { runCatching { Files.delete(it) } }
        return backup
    }

    /**
     * Windows: recomputes entity path keys, because folders can be made case-sensitive while the server is stopped.
     * V9 also builds them once when it adds the column, so on the first start after that migration this finds nothing to change.
     */
    fun initialize_rebuildPathKeys() {
        if (!Platform.isWindows) return
        val changed = jdbcTemplate.execute(ConnectionCallback { PathKeyRebuild.run(it) }) ?: 0
        if (changed > 0) println("Updated the path keys of $changed indexed files.")
    }

    /**
     * Gives entities that have no file key yet the key of their file, when the file exists.
     * They are normally repaired when opened; this also covers files that are never opened, such as files that came back
     * while the server was stopped. Entities whose file is still missing wait for the next start.
     */
    fun initialize_repairFileKeys() {
        val changed = jdbcTemplate.execute(ConnectionCallback { FileKeyBackfill.run(it, onlySupported = true) }) ?: 0
        if (changed > 0) println("Added file keys to $changed indexed files.")
    }

    fun initialize_loadRolesToMemory() {
        if (!roleService.loadRolesToMemory()) {
            println("Failed to load roles to memory.")
            exitProcess(1)
        }
    }

    fun initialize_systemRoles() {
        val sysRoles = roleService.createSystemRoles()
        if (!sysRoles) {
            println("Failed to create default system user roles.")
            exitProcess(1)
        }
    }

    /**
     * Creates the tables of a new database from `sqlite-schema.sql`, the newest schema, and marks it as migrated to the
     * newest version, so no migration runs on it.
     *
     * An existing database is left to the migrations. One below [legacySchemaVersion] first gets `sqlite-schema-legacy.sql`,
     * which older versions ran on every start: they relied on it to create tables that were added later.
     */
    fun initialize_setUpSchema() {
        val foreignKeys = jdbcTemplate.queryForObject("PRAGMA foreign_keys;", Int::class.java)
        if (foreignKeys != 1) {
            println("SQL INITIALIZATION FAILED\nPragma foreign_keys is not 1.\nForeign keys were not enabled for this SQLite connection.")
            exitProcess(1)
        }

        val flyway = flyway() ?: run {
            println("JDBC URL is null.")
            exitProcess(1)
        }

        if (isNewDatabase()) {
            println("Creating the database from `resources/$schemaFile`")
            // Baselined first: if the start stops before the tables are committed, the next start still sees a new database.
            // A baseline left behind by such a start is kept, and migrations newer than it run.
            if (flyway.info().current() == null) {
                val newest = flyway.info().all().mapNotNull { it.version }.maxOrNull()
                if (newest != null) flyway(baselineVersion = newest)?.baseline()
            }
            runSchemaFile(schemaFile)
        } else {
            val current = flyway.info().current()?.version
            if (current == null || current < legacySchemaVersion) {
                println("Checking the tables with `resources/$legacySchemaFile`")
                runSchemaFile(legacySchemaFile)
            }
        }
        println("SQLite schema initialized.")
    }

    /** True when the database has no tables of its own yet (a Flyway history table may exist) */
    internal fun isNewDatabase(): Boolean {
        val tables = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name <> 'flyway_schema_history'",
            Int::class.java
        )
        return tables == 0
    }

    /** Runs a schema file from the resources in one transaction, so a stopped start leaves no half-made tables */
    private fun runSchemaFile(name: String) {
        val statements = schemaStatements(name)
        jdbcTemplate.execute(ConnectionCallback { connection ->
            val autoCommit = connection.autoCommit
            connection.autoCommit = false
            try {
                connection.createStatement().use { st -> statements.forEach { st.execute(it) } }
                connection.commit()
            } catch (e: Exception) {
                connection.rollback()
                throw e
            } finally {
                connection.autoCommit = autoCommit
            }
        })
    }


    // Settings
    fun initialize_loadSettings() {
        // Follow symlinks setting
        settingService.getSetting(Props.Settings.followSymlinks).let { result ->
            result.valueOrNull?.value?.toBooleanStrictOrNull().let { bool ->
                state.app.followSymlinks = bool ?: false
            }
        }

        // Upload folder path setting. Parsed like any path, so `D:/` keeps its slash: `D:` alone means D's current folder.
        settingService.getSetting(Props.Settings.uploadFolderPath).let { result ->
            state.app.uploadFolderPath = result.valueOrNull?.value?.let { runCatching { FilePath.of(it).pathString }.getOrNull() }
                ?: Props.defaultUploadFolderPath
        }

        settingService.getSetting(Props.Settings.contentBaseUrl).let { result ->
            result.valueOrNull?.value?.let { value ->
                state.app.contentBaseUrl.url = value
            }
        }

        settingService.getSetting(Props.Settings.contentBaseUrlForUnauthenticated).let { result ->
            result.valueOrNull?.value?.toBooleanStrictOrNull()?.let { enabled ->
                state.app.contentBaseUrl.forUnauthenticated = enabled
            }
        }

        // Is app setup setting
        settingService.getSetting(Props.Settings.isAppSetup).let { result ->
            result.valueOrNull?.value?.toBooleanStrictOrNull().let { bool ->
                state.app.isSetup = bool ?: false
                if (bool != true) {
                    appService.generateSetupCode()
                }
            }
        }

        // Thumbnail cache settings
        thumbCacheSettingService.initializeSettings()
    }

    companion object {
        const val schemaFile = "sqlite-schema.sql"
        const val legacySchemaFile = "sqlite-schema-legacy.sql"

        /**
         * The first migration after the last release (1.63.0-beta, at V8). Every Filemat that made a database at it or newer
         * created all tables already, so only an older database needs `sqlite-schema-legacy.sql`.
         */
        val legacySchemaVersion: MigrationVersion = MigrationVersion.fromVersion("9")

        /** The statements of a schema file in the resources. Comment lines are left out, and no statement may contain `;` in a string. */
        fun schemaStatements(name: String): List<String> =
            ClassPathResource(name).inputStream.bufferedReader().use { it.readText() }
                .lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
                .split(";").map { it.trim() }.filter { it.isNotEmpty() }
    }
}
