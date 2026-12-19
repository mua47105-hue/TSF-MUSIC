package com.tsf.music.core.database

import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/** JVM-test-only SQLite backend. Never shipped — the app installs the real
 *  Android SQLite driver in SqliteDrivers at startup. */
class JdbcSqliteConnection(private val conn: Connection) : SqliteConnection {
    override fun execRaw(sql: String) {
        conn.createStatement().use { it.execute(sql) }
    }

    override fun execBound(sql: String, args: Array<out Any?>) {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
            ps.executeUpdate()
        }
    }

    override fun <T> queryFirst(sql: String, args: Array<out Any?>, map: (SqliteRow) -> T): T? {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
            ps.executeQuery().use { rs -> return if (rs.next()) map(JdbcRow(rs)) else null }
        }
    }

    override fun <T> queryAllRows(sql: String, args: Array<out Any?>, map: (SqliteRow) -> T): List<T> {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
            ps.executeQuery().use { rs ->
                val out = ArrayList<T>()
                while (rs.next()) out.add(map(JdbcRow(rs)))
                return out
            }
        }
    }

    override fun close() = conn.close()
}

private class JdbcRow(private val rs: ResultSet) : SqliteRow {
    override fun column(name: String): Any? = rs.getObject(name)
    override fun column(index: Int): Any? = rs.getObject(index) // JDBC indices are 1-based
}

/** Installs the JDBC driver for JVM lock tests only. */
object TestSqlite {
    fun install() {
        SqliteDrivers.factory = { path ->
            val conn = DriverManager.getConnection("jdbc:sqlite:$path")
            conn.createStatement().use { st ->
                st.execute("PRAGMA journal_mode = WAL")
                st.execute("PRAGMA synchronous = NORMAL")
            }
            JdbcSqliteConnection(conn)
        }
    }
}
