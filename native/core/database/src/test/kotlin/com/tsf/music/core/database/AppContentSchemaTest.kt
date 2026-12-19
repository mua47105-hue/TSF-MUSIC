package com.tsf.music.core.database

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** E2/E3 — exact appcontent schema and FTS5 interface. */
class AppContentSchemaTest {
    init { TestSqlite.install() }
    @TempDir lateinit var dir: Path

    @Test
    @DisplayName("E2: appcontent tables + indexes are byte-exact (stories/bookmarks/tags/snapshots/fts)")
    fun e2ExactSchema() {
        AppContentDb(dir.resolve("appcontent.db").toString()).use { db ->
            val tables = db.connection.queryAll("SELECT name FROM sqlite_master WHERE type = 'table'") { it.getString(1) }.toSet()
            assertTrue(tables.containsAll(listOf("song_stories", "bookmarks", "memory_tags", "session_snapshots")))
            assertTrue(db.ftsAvailable)
            assertTrue(tables.contains("personal_notes_fts"))

            val bookmarkCols = db.connection.queryAll("PRAGMA table_info(bookmarks)") { it.getString("name") }
            assertEquals(listOf("id", "recordingKey", "positionMs", "note", "createdAt"), bookmarkCols)
            val tagCols = db.connection.queryAll("PRAGMA table_info(memory_tags)") { it.getString("name") }
            assertEquals(listOf("id", "recordingKey", "lat", "lng", "at", "photoUri", "note"), tagCols)
            val storyCols = db.connection.queryAll("PRAGMA table_info(song_stories)") { it.getString("name") }
            assertEquals(listOf("recordingKey", "text", "createdAt", "updatedAt"), storyCols)

            // E2: session snapshot row shape is exact (E12 depends on it).
            val snapshotCols = db.connection.queryAll("PRAGMA table_info(session_snapshots)") { it.getString("name") }
            assertEquals(listOf("id", "vibeLabel", "seedTrackIds", "startedAt", "endedAt"), snapshotCols)

            // E2: FTS5 column list is exact and entry_key is stored UNINDEXED.
            val ftsCols = db.connection.queryAll("PRAGMA table_info(personal_notes_fts)") { it.getString("name") }
            assertEquals(listOf("recording_key", "note_text", "source", "entry_key"), ftsCols)
            val ftsSql = db.connection.queryOne(
                "SELECT sql FROM sqlite_master WHERE name = 'personal_notes_fts'",
            ) { it.getString(1) }
            assertTrue(ftsSql!!.contains("USING fts5"), ftsSql)
            assertTrue(ftsSql.contains("entry_key UNINDEXED"), ftsSql)

            // E2: index COLUMN definitions, not just names (audit hardening).
            fun indexColumns(name: String) = db.connection.queryAll("PRAGMA index_info($name)") { it.getString("name") }
            assertEquals(listOf("recordingKey"), indexColumns("idx_bookmarks_track"))
            assertEquals(listOf("recordingKey"), indexColumns("idx_memory_tags_track"))

            val indexes = db.connection.queryAll("SELECT name FROM sqlite_master WHERE type = 'index'") { it.getString(1) }
            assertTrue(indexes.contains("idx_bookmarks_track"))
            assertTrue(indexes.contains("idx_memory_tags_track"))

            // The declared indexes are actually chosen by the planner.
            val plan = db.connection.queryAll(
                "EXPLAIN QUERY PLAN SELECT * FROM bookmarks WHERE recordingKey = ?", "k",
            ) { it.getString("detail") }
            assertTrue(plan.any { it.contains("USING INDEX idx_bookmarks_track") }, plan.toString())
        }
    }

    @Test
    @DisplayName("E3: 3-char gate, entry keys, quoted prefix FTS query and operators neutralized")
    fun e3PureFtsHelpers() {
        assertEquals(3, MIN_NOTE_QUERY_CHARS)
        assertEquals("story:zalima|pritam", noteEntryKey(NoteSource.STORY, "zalima|pritam"))
        assertEquals("tag:key:5", noteEntryKey(NoteSource.MEMORY_TAG, "key:5"))
        assertEquals("\"goa\"* \"heartbreak\"*", ftsQueryFor("Goa heartbreak"))
        // Operators are neutralized by quoting, not dropped: 'or' is a literal prefix term.
        assertEquals("\"goa\"* \"or\"* \"93\"*", ftsQueryFor("goa OR 93"))
        assertEquals(null, ftsQueryFor("!!!"))
        assertEquals("quote safe text", snippetFor("quote safe text", "safe"))
    }

    @Test
    @DisplayName("E3: upsert is delete-then-insert; delete removes index rows; blank notes never indexed")
    fun e3IndexDiscipline() {
        AppContentDb(dir.resolve("appcontent.db").toString()).use { db ->
            val svc = StoriesService(db)
            svc.setStory("k1", "Tagged this moment in Goa", 1_000L)
            assertEquals(1L, db.noteCount())
            assertEquals(1, db.noteSearch("Goa").size)

            // Same entry key ⇒ one row, and the OLD text is gone.
            svc.setStory("k1", "Completely different words now", 2_000L)
            assertEquals(1L, db.noteCount())
            assertTrue(db.noteSearch("Goa").isEmpty())
            assertEquals(1, db.noteSearch("different").size)

            svc.removeStory("k1")
            assertEquals(0L, db.noteCount())
            assertTrue(db.noteSearch("different").isEmpty())

            val tags = MemoryTagsService(db)
            assertEquals(null, tags.attach("k2", 5_000L, "   ")) // blank ⇒ honest no-op
            assertEquals(0L, db.noteCount())
            tags.attach("k2", 5_000L, "Goa sunrise")
            assertEquals(1L, db.noteCount())
        }
    }

    @Test
    @DisplayName("E3: one-time backfill indexes populated sources when the FTS table is empty")
    fun e3Backfill() {
        val path = dir.resolve("appcontent.db").toString()
        AppContentDb(path).use { db -> db.putStory(SongStory("k9", "backfill me", 1L, 1L)) }
        // Reopen: the new FTS table is empty while song_stories is populated.
        AppContentDb(path).use { db ->
            assertEquals(1L, db.noteCount())
            assertEquals(1, db.noteSearch("backfill").size)
        }
    }

    @Test
    @DisplayName("E3: LIKE fallback is used when FTS5 is unavailable through real AppContentDb.noteSearch")
    fun e3LikeFallback() {
        val path = dir.resolve("appcontent-degraded.db").toString()
        // Seed source rows with FTS available, then reopen through the real
        // AppContentDb test seam that simulates a build without FTS5. The
        // LIKE fallback itself is exercised by noteSearch — not by hand-run SQL.
        AppContentDb(path).use { db ->
            db.putStory(SongStory("k3", "Goa by the sea", 1L, 1L))
            db.putStory(SongStory("k4", "Mountain rain", 2L, 2L))
        }
        val stages = ArrayList<String>()
        DatabaseRuntime.onDegraded = { stage, _ -> stages.add(stage) }
        val degraded = AppContentDb(path, ftsDisabledForTests = true)
        try {
            assertFalse(degraded.ftsAvailable)
            assertTrue("appcontent.fts5" in stages, "FTS unavailability must be reported (G8)")
            assertEquals("Goa by the sea", degraded.noteSearch("Goa").single().text)
            assertEquals("Mountain rain", degraded.noteSearch("rain").single().text)
            assertEquals(0, degraded.noteSearch("go").size) // <3-char gate remains exact
            assertEquals(2L, degraded.noteCount()) // falls back to source-table counts
        } finally {
            degraded.close()
            DatabaseRuntime.resetForTests()
        }
    }

    @Test
    @DisplayName("E3: 1000-note FTS search stays under the 10ms budget (best of 5)")
    fun e3SearchBudget() {
        AppContentDb(dir.resolve("perf.db").toString()).use { db ->
            for (i in 0 until 1000) {
                val text = "Goa sunset moment number $i"
                db.putStory(SongStory("perf$i", text, i.toLong(), i.toLong()))
                db.noteUpsert(NoteEntry("story:perf$i", "perf$i", text, NoteSource.STORY))
            }
            assertEquals(1000L, db.noteCount())
            db.noteSearch("Goa", 8) // warm up the statement cache
            var bestMs = Long.MAX_VALUE
            repeat(5) {
                val t0 = System.nanoTime()
                val hits = db.noteSearch("Goa", 8)
                bestMs = minOf(bestMs, (System.nanoTime() - t0) / 1_000_000L)
                assertEquals(8, hits.size)
            }
            assertTrue(bestMs < 10, "best FTS search was ${bestMs}ms; budget is 10ms")
        }
    }
}
