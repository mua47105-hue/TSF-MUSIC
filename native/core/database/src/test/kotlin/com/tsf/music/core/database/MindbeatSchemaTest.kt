package com.tsf.music.core.database

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** E1 — two independent WAL databases + exactly-gated hot-path indexes. */
class MindbeatSchemaTest {
    init { TestSqlite.install() }
    @TempDir lateinit var dir: Path

    @Test
    @DisplayName("E1: mindbeat.db and appcontent.db are separate files, both WAL + synchronous NORMAL")
    fun e1TwoWALDatabases() {
        val mindPath = dir.resolve("mindbeat.db").toString()
        val appPath = dir.resolve("appcontent.db").toString()
        MindbeatDb(mindPath).use { mind ->
            AppContentDb(appPath).use { app ->
                assertEquals("wal", mind.connection.queryOne("PRAGMA journal_mode") { it.getString(1) }?.lowercase())
                assertEquals(1, mind.connection.queryOne("PRAGMA synchronous") { it.getInt(1) })
                assertEquals("wal", app.connection.queryOne("PRAGMA journal_mode") { it.getString(1) }?.lowercase())
                assertEquals(1, app.connection.queryOne("PRAGMA synchronous") { it.getInt(1) })
                // Distinct connections → no shared write path.
                mind.kvSet("probe", "ledger")
                assertEquals("ledger", mind.kvGet("probe"))
                val appTables = app.connection.queryAll("SELECT name FROM sqlite_master WHERE type = 'table'") { it.getString(1) }
                assertFalse(appTables.contains("kv")) // ledger table never leaks into appcontent
            }
        }
        assertTrue(Files.exists(dir.resolve("mindbeat.db")))
        assertTrue(Files.exists(dir.resolve("appcontent.db")))
    }

    @Test
    @DisplayName("E1: index migration creates exactly idx_events_track_ts/type_ts/session, once, flag-gated")
    fun e1IndexMigration() {
        val path = dir.resolve("mindbeat.db").toString()
        val indexNames = listOf("idx_events_track_ts", "idx_events_type_ts", "idx_events_session")
        assertEquals(IndexMigrationPlan(indexNames, true), planIndexMigration(false, emptyList()))
        assertEquals(IndexMigrationPlan(listOf("idx_events_type_ts", "idx_events_session"), true), planIndexMigration(false, listOf("idx_events_track_ts")))
        assertEquals(IndexMigrationPlan(emptyList(), true), planIndexMigration(false, indexNames))
        assertEquals(IndexMigrationPlan(emptyList(), false), planIndexMigration(true, emptyList()))

        MindbeatDb(path).use { db ->
            assertEquals(IndexMigrationPlan(indexNames, true), db.migrationPlan)
            val present = db.connection.queryAll(
                "SELECT name FROM sqlite_master WHERE type = 'index' AND name IN (?,?,?)",
                *indexNames.toTypedArray(),
            ) { it.getString(1) }
            assertTrue(present.containsAll(indexNames))
            assertEquals("1", db.kvGet(MindbeatSchema.FLAG_KEY))
            db.appendEvent("e1", 100L, "play", "s1", "t1", "{}")
        }
        // Reopen: flag present ⇒ zero migration work (one kv SELECT only).
        MindbeatDb(path).use { db ->
            assertEquals(IndexMigrationPlan(emptyList(), false), db.migrationPlan)
            assertEquals(1L, db.eventCount())
        }
    }

    @Test
    @DisplayName("E1: EXPLAIN proves each hot-path index is used (never SCAN)")
    fun e1IndexesAreUsed() {
        val path = dir.resolve("explain.db").toString()
        MindbeatDb(path).use { db ->
            for (i in 0 until 40) {
                db.appendEvent("e$i", 100L + i, if (i % 2 == 0) "play" else "skip", "s$i", "t$i", "{}")
            }
            fun plan(sql: String, vararg args: Any?) =
                db.connection.queryAll("EXPLAIN QUERY PLAN $sql", *args) { it.getString("detail") }

            val byTrack = plan("SELECT * FROM events WHERE trackId = ? AND ts > ?", "t1", 0L)
            assertTrue(byTrack.any { it.contains("USING INDEX idx_events_track_ts") }, byTrack.toString())
            assertFalse(byTrack.any { it.contains("SCAN events") }, byTrack.toString())
            val byType = plan("SELECT * FROM events WHERE type = ? AND ts > ?", "play", 0L)
            assertTrue(byType.any { it.contains("USING INDEX idx_events_type_ts") }, byType.toString())
            val bySession = plan("SELECT * FROM events WHERE sessionId = ?", "s1")
            assertTrue(bySession.any { it.contains("USING INDEX idx_events_session") }, bySession.toString())
        }
    }

    @Test
    @DisplayName("E1: kv flag is probed before sqlite_master and raised only after index creates")
    fun e1ProbeOrder() {
        val queries = ArrayList<String>()
        SqliteTrace.onQuery = { queries.add(it) }
        try {
            MindbeatDb(dir.resolve("order.db").toString()).use { /* open is the behaviour under test */ }
        } finally {
            SqliteTrace.reset()
        }
        val kvAt = queries.indexOfFirst { it.startsWith("SELECT value FROM kv") }
        val masterAt = queries.indexOfFirst { it.contains("sqlite_master") }
        assertTrue(kvAt >= 0 && masterAt > kvAt, "flag probe must precede sqlite_master: $queries")
        val firstCreate = queries.indexOfFirst { it.contains("CREATE INDEX IF NOT EXISTS idx_events_track_ts") }
        // The flag key is a bound argument, not part of the SQL text.
        val raiseFlag = queries.indexOfFirst { it.startsWith("INSERT OR REPLACE INTO kv") }
        assertTrue(firstCreate in 0 until raiseFlag, "flag raised before creates: $queries")
    }

    @Test
    @DisplayName("E1: a real failed index migration still opens the DB and reports the stage (G8)")
    fun e1RealMigrationFailureIsNonFatal() {
        val path = dir.resolve("failed-migration.db").toString()
        MindbeatDb(path).use { /* create schema + indexes + flag */ }
        // Force CREATE INDEX to fail on the next open: a VIEW may not share a
        // name with an index, and the kv flag is cleared so migration re-runs.
        val setup = MindbeatDb(path)
        setup.connection.exec("DELETE FROM kv WHERE key = ?", MindbeatSchema.FLAG_KEY)
        setup.connection.exec("DROP INDEX idx_events_track_ts")
        setup.connection.exec("CREATE VIEW idx_events_track_ts AS SELECT 1")
        setup.close()

        val stages = ArrayList<String>()
        DatabaseRuntime.onDegraded = { stage, _ -> stages.add(stage) }
        try {
            MindbeatDb(path).use { db ->
                assertEquals(0L, db.eventCount()) // failure never blocks open
            }
            assertTrue(stages.contains("mindbeat.indexMigration"), "migration failure must be observed: $stages")
        } finally {
            DatabaseRuntime.resetForTests()
        }
    }

    @Test
    @DisplayName("E1: degraded-but-open failures are reported, never silently swallowed (G8)")
    fun e1DegradedIsObservable() {
        val seen = ArrayList<String>()
        DatabaseRuntime.onDegraded = { stage, _ -> seen.add(stage) }
        DatabaseRuntime.degraded("test.migration", IllegalStateException("boom"))
        assertEquals(listOf("test.migration"), seen)
        DatabaseRuntime.resetForTests()
        DatabaseRuntime.degraded("after.reset", IllegalStateException("boom2"))
        assertEquals(listOf("test.migration"), seen) // observer truly detached after reset
    }
}
