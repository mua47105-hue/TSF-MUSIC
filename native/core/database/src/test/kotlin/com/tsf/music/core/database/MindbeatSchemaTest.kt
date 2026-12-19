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
    @DisplayName("E1: degraded-but-open failures are reported, never silently swallowed (G8)")
    fun e1DegradedIsObservable() {
        val seen = ArrayList<String>()
        DatabaseRuntime.onDegraded = { stage, _ -> seen.add(stage) }
        try {
            DatabaseRuntime.degraded("test.migration", IllegalStateException("boom"))
            assertEquals(listOf("test.migration"), seen)
        } finally {
            DatabaseRuntime.resetForTests()
        }
        assertFalse(DatabaseRuntime.onDegraded != null)
    }
}
