package com.tsf.music.core.database

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase

/**
 * P0 #3 — the SHIPPED SQLite backend: real Android framework SQLite, not a
 * desktop JDBC driver and not a mock. WAL + synchronous NORMAL are applied on
 * every open, matching the JVM lock-test backend byte-for-byte at the SQL
 * level. FTS5 availability depends on the device build; an unavailable FTS5
 * degrades to the honest LIKE path (E3).
 */
class AndroidSqliteConnection(private val db: SQLiteDatabase) : SqliteConnection {
    override fun execRaw(sql: String) = db.execSQL(sql)

    override fun execBound(sql: String, args: Array<out Any?>) =
        db.execSQL(sql, args.map { it?.toString() }.toTypedArray())

    override fun <T> queryFirst(sql: String, args: Array<out Any?>, map: (SqliteRow) -> T): T? =
        db.rawQuery(sql, args.map { it?.toString() }.toTypedArray()).use { cursor ->
            if (cursor.moveToFirst()) map(AndroidRow(cursor)) else null
        }

    override fun <T> queryAllRows(sql: String, args: Array<out Any?>, map: (SqliteRow) -> T): List<T> =
        db.rawQuery(sql, args.map { it?.toString() }.toTypedArray()).use { cursor ->
            val out = ArrayList<T>()
            while (cursor.moveToNext()) out.add(map(AndroidRow(cursor)))
            out
        }

    override fun close() = db.close()

    private class AndroidRow(private val cursor: Cursor) : SqliteRow {
        override fun column(name: String): Any? = at(cursor.getColumnIndex(name))
        override fun column(index: Int): Any? = at(index - 1) // 1-based contract

        private fun at(i: Int): Any? {
            if (i < 0 || cursor.isNull(i)) return null
            return when (cursor.getType(i)) {
                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                Cursor.FIELD_TYPE_STRING -> cursor.getString(i)
                Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i)
                else -> null
            }
        }
    }
}

object AndroidSqliteDriver {
    /** Install exactly once, before any AppContentDb/MindbeatDb is opened. */
    fun install() {
        SqliteDrivers.factory = { path ->
            val db = SQLiteDatabase.openOrCreateDatabase(path, null)
            // PRAGMAs must be issued through rawQuery: execSQL() on Android
            // rejects statements that return rows (and Robolectric enforces it).
            listOf("PRAGMA journal_mode = WAL", "PRAGMA synchronous = NORMAL").forEach { pragma ->
                db.rawQuery(pragma, null).use { it.moveToFirst() }
            }
            AndroidSqliteConnection(db)
        }
    }
}
