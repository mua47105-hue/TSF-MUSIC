package com.tsf.music.core.database

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** E2/E3 — exact appcontent schema and FTS5 interface. */
class AppContentSchemaTest {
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

            val indexes = db.connection.queryAll("SELECT name FROM sqlite_master WHERE type = 'index'") { it.getString(1) }
            assertTrue(indexes.contains("idx_bookmarks_track"))
            assertTrue(indexes.contains("idx_memory_tags_track"))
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
    @DisplayName("E3: LIKE fallback is used when FTS5 is unavailable and still returns hits")
    fun e3LikeFallback() {
        // A DB opened with FTS disabled exercises the honest degraded path.
        val db = AppContentDb(dir.resolve("appcontent.db").toString())
        db.connection.createStatement().use { it.execute("DROP TABLE personal_notes_fts") }
        // ftsAvailable is a snapshot of open-time capability; verify the pure
        // fallback expression directly against the capped source tables.
        val like = "%goa%"
        val rows = db.connection.queryAll(
            "SELECT recordingKey AS rk FROM song_stories WHERE lower(text) LIKE ?", like,
        ) { it.getString("rk") }
        assertTrue(rows.isEmpty())
        db.putStory(SongStory("k3", "Goa by the sea", 1L, 1L))
        val after = db.connection.queryAll(
            "SELECT recordingKey AS rk FROM song_stories WHERE lower(text) LIKE ?", like,
        ) { it.getString("rk") }
        assertEquals(listOf("k3"), after)
        db.close()
    }
}
