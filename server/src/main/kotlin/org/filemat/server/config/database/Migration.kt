package org.filemat.server.config.database

import org.flywaydb.core.api.migration.BaseJavaMigration
import org.flywaydb.core.api.migration.Context
import java.sql.Statement


/**
 * Base class of the migrations in `db.migration`. It lives outside that package: Flyway takes every class there for a
 * migration and warned at each start that this one has no `V<number>__` name.
 */
abstract class Migration : BaseJavaMigration() {
    override fun migrate(context: Context) {
        val connection = context.connection
        connection.createStatement().use { statement ->
            run(statement)

            val sql = execute()
            if (sql != null) statement.execute(sql)
        }
    }

    open fun run(st: Statement) {}
    open fun execute(): String? = null

    protected fun hasColumn(st: Statement, table: String, column: String): Boolean {
        st.executeQuery("PRAGMA table_info($table)").use { rs ->
            while (rs.next()) {
                if (rs.getString("name") == column) return true
            }
        }
        return false
    }
}