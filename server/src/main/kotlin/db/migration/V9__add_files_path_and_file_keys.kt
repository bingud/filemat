package db.migration

import org.filemat.server.config.database.FileKeyBackfill
import org.filemat.server.config.database.Migration
import org.filemat.server.config.database.PathKeyRebuild
import org.filemat.server.common.util.StringUtils
import org.filemat.server.config.platform.Platform
import java.sql.Statement

/**
 * Adds `files.path_key`, the lookup key of an entity path. On Linux the key is the path.
 *
 * Adds `files.file_key`, the identity of an entity's file, and drops `inode`, which it replaces.
 * `sqlite-schema-legacy.sql` still creates `inode`, because V8 copies the column. A new database gets neither (`sqlite-schema.sql`).
 *
 * The `log` table, in the same migration because V9 is the first one since the last release (1.63.0-beta, at V8):
 * - Rebuilt without the foreign key on `initiator_user_id`, whose `ON DELETE CASCADE` deleted every log row a user initiated
 *   when the user was deleted. The rows now stay as they are, with the deleted user's ID.
 * - An index on `created_date`, which the admin log page sorts by.
 *
 * E-mail addresses get their domain lowercased, as new ones are stored. An address that would then equal another
 * account's stays as it was, and that account still logs in (`UserService.getUserByLoginEmail` tries it as typed).
 *
 * The class keeps its name: Flyway refuses to start when a migration already run on a database changes its description.
 */
class V9__add_files_path_and_file_keys : Migration() {
    // The `hasColumn` guards make V9 safe to run on a database that already has part of it (docs/database.md asks this of every migration).
    override fun run(st: Statement) {
        if (!hasColumn(st, "files", "path_key")) {
            st.execute("ALTER TABLE files ADD COLUMN path_key TEXT")
        }

        // Windows rebuilds the keys again on every start (DatabaseSetup.initialize_rebuildPathKeys), because folder flags can change while stopped
        if (Platform.isWindows) {
            PathKeyRebuild.run(st.connection)
        } else {
            st.execute("UPDATE files SET path_key = path")
        }

        st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_files_path_key ON files(path_key)")

        if (!hasColumn(st, "files", "file_key")) {
            st.execute("ALTER TABLE files ADD COLUMN file_key TEXT")
        }

        val changed = FileKeyBackfill.run(st.connection)
        if (changed > 0) println("Added file keys to $changed indexed files.")

        st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_files_file_key ON files(file_key)")

        // SQLite can't drop an indexed column
        st.execute("DROP INDEX IF EXISTS idx_files_inode")
        if (hasColumn(st, "files", "inode")) {
            st.execute("ALTER TABLE files DROP COLUMN inode")
        }

        // Nothing references `log`, so it can be dropped and renamed with foreign keys on, inside Flyway's transaction (unlike V8)
        if (hasLogForeignKey(st)) rebuildLog(st)
        st.execute("CREATE INDEX IF NOT EXISTS idx_log_initiator_user_id ON log(initiator_user_id)")
        st.execute("CREATE INDEX IF NOT EXISTS idx_log_created_date ON log(created_date)")

        normalizeEmails(st)
    }

    private fun normalizeEmails(st: Statement) {
        val emails = st.executeQuery("SELECT user_id, email FROM users").use { rows ->
            buildList { while (rows.next()) add(rows.getString(1) to rows.getString(2)) }
        }
        st.connection.prepareStatement("UPDATE OR IGNORE users SET email = ? WHERE user_id = ?").use { update ->
            for ((userId, email) in emails) {
                val normalized = StringUtils.normalizeEmail(email)
                if (normalized == email) continue
                update.setString(1, normalized)
                update.setString(2, userId)
                update.executeUpdate()
            }
        }
    }

    private fun hasLogForeignKey(st: Statement): Boolean =
        st.executeQuery("SELECT count(*) FROM pragma_foreign_key_list('log')").use { it.next() && it.getInt(1) > 0 }

    private fun rebuildLog(st: Statement) {
        st.execute(
            """
            CREATE TABLE log_new (
                log_id INTEGER PRIMARY KEY,
                level INTEGER NOT NULL,
                type INTEGER NOT NULL,
                action INTEGER NOT NULL,
                created_date INTEGER NOT NULL,
                description TEXT NOT NULL,
                message TEXT NOT NULL,
                initiator_user_id TEXT,
                initiator_ip TEXT,
                target_id TEXT,
                metadata TEXT
            ) STRICT
            """.trimIndent()
        )
        st.execute(
            """
            INSERT INTO log_new (log_id, level, type, action, created_date, description, message, initiator_user_id, initiator_ip, target_id, metadata)
            SELECT log_id, level, type, action, created_date, description, message, initiator_user_id, initiator_ip, target_id, metadata
            FROM log
            """.trimIndent()
        )
        st.execute("DROP TABLE log")
        st.execute("ALTER TABLE log_new RENAME TO log")
    }
}
