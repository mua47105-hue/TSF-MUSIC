package com.tsf.music.core.database

import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Real SQLite support (sqlite-jdbc) — no in-memory mock in shipped paths.
 * Degraded-but-open is the honest posture for optional upgrades (E1 index
 * migration, E3 FTS5 availability): failures are reported, never swallowed
 * silently, and never prevent the database from opening.
 */
object DatabaseRuntime {
    @Volatile var onDegraded: ((stage: String, Throwable) -> Unit)? = null
    private val logger: Logger = Logger.getLogger("com.tsf.music.core.database")

    fun degraded(stage: String, cause: Throwable) {
        val observer = onDegraded
        if (observer != null) observer(stage, cause)
        else logger.log(Level.FINE, "database degraded: $stage", cause)
    }

    fun resetForTests() { onDegraded = null }
}

/** Open a file-backed SQLite connection with the exact shipped pragmas (E1). */
fun openSqlite(path: String): Connection {
    val conn = DriverManager.getConnection("jdbc:sqlite:$path")
    conn.createStatement().use { st ->
        st.execute("PRAGMA journal_mode = WAL")
        st.execute("PRAGMA synchronous = NORMAL")
    }
    return conn
}

/**
 * Optional query tracer. Production leaves this null (a single volatile null
 * check); lock tests install it to prove ordered probe behaviour such as E1's
 * "kv flag before sqlite_master" requirement.
 */
object SqliteTrace {
    @Volatile var onQuery: ((String) -> Unit)? = null
    fun reset() { onQuery = null }
}

private fun trace(sql: String) { SqliteTrace.onQuery?.invoke(sql) }

fun Connection.execAll(statements: List<String>) {
    createStatement().use { st -> statements.forEach { st.execute(it); trace(it) } }
}

fun <T> Connection.queryOne(sql: String, vararg args: Any?, map: (ResultSet) -> T): T? {
    trace(sql)
    prepareStatement(sql).use { ps ->
        args.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
        ps.executeQuery().use { rs -> return if (rs.next()) map(rs) else null }
    }
}

fun <T> Connection.queryAll(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> {
    trace(sql)
    prepareStatement(sql).use { ps ->
        args.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
        ps.executeQuery().use { rs ->
            val out = ArrayList<T>()
            while (rs.next()) out.add(map(rs))
            return out
        }
    }
}

fun Connection.exec(sql: String, vararg args: Any?) {
    trace(sql)
    prepareStatement(sql).use { ps ->
        args.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
        ps.executeUpdate()
    }
}
