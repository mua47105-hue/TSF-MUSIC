package com.tsf.music.core.database

import java.util.logging.Level
import java.util.logging.Logger

/**
 * Portable SQLite seam. This file contains NO `java.sql` and NO Android types:
 * it compiles unchanged in both the JVM test module and the shipped Android
 * library. The desktop JDBC backend lives in `src/test`; the real Android
 * `SQLiteDatabase` backend is installed by the app at startup (P0 #3).
 */
interface SqliteConnection : AutoCloseable {
    /** DDL / pragma statement with no bound arguments. */
    fun execRaw(sql: String)

    /** Bound INSERT/UPDATE/DELETE. Values are String/Long/Int/Double/null. */
    fun execBound(sql: String, args: Array<out Any?>)

    /** First row mapped, or null. */
    fun <T> queryFirst(sql: String, args: Array<out Any?>, map: (SqliteRow) -> T): T?

    /** All rows mapped in cursor order. */
    fun <T> queryAllRows(sql: String, args: Array<out Any?>, map: (SqliteRow) -> T): List<T>
}

/** 1-based indices (JDBC-compatible) and named columns, both supported. */
interface SqliteRow {
    fun column(name: String): Any?
    fun column(index: Int): Any?
}

/** JDBC-compatible non-null projection: SQL NULL becomes "". */
fun SqliteRow.getString(name: String): String = (column(name) as? String) ?: ""
fun SqliteRow.getString(index: Int): String = (column(index) as? String) ?: ""
fun SqliteRow.getStringOrNull(name: String): String? = column(name) as? String
fun SqliteRow.getLong(index: Int): Long = (column(index) as? Number)?.toLong() ?: 0L
fun SqliteRow.getLong(name: String): Long = (column(name) as? Number)?.toLong() ?: 0L
fun SqliteRow.getInt(index: Int): Int = (column(index) as? Number)?.toInt() ?: 0
fun SqliteRow.getInt(name: String): Int = (column(name) as? Number)?.toInt() ?: 0
fun SqliteRow.getDouble(name: String): Double? = (column(name) as? Number)?.toDouble()
fun SqliteRow.getObject(name: String): Any? = column(name)

/**
 * Driver factory. Production app installs the Android SQLite driver; JVM lock
 * tests install the JDBC driver. There is deliberately no default: a missing
 * driver is a loud error, never a silent in-memory fake in a shipped path.
 */
object SqliteDrivers {
    @Volatile var factory: ((path: String) -> SqliteConnection)? = null
    fun open(path: String): SqliteConnection =
        factory?.invoke(path)
            ?: throw IllegalStateException("No SQLite driver installed for $path")
}

fun openSqlite(path: String): SqliteConnection = SqliteDrivers.open(path)

/**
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

fun SqliteConnection.execAll(statements: List<String>) {
    for (statement in statements) {
        execRaw(statement)
        trace(statement)
    }
}

fun SqliteConnection.exec(sql: String, vararg args: Any?) {
    trace(sql)
    execBound(sql, args)
}

fun <T> SqliteConnection.queryOne(sql: String, vararg args: Any?, map: (SqliteRow) -> T): T? {
    trace(sql)
    return queryFirst(sql, args, map)
}

fun <T> SqliteConnection.queryAll(sql: String, vararg args: Any?, map: (SqliteRow) -> T): List<T> {
    trace(sql)
    return queryAllRows(sql, args, map)
}
