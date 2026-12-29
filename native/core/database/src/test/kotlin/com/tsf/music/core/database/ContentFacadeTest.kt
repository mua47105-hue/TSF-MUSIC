package com.tsf.music.core.database

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.Modifier
import java.nio.file.Path

/** E12 — app-facing facade is the only content surface; raw tables stay internal. */
class ContentFacadeTest {
    init { TestSqlite.install() }
    @TempDir lateinit var dir: Path

    @Test
    @DisplayName("E12: AppContentDb exposes no public connection/raw SQL/table methods to the app")
    fun e12NoDirectTableAccess() {
        val rawNames = setOf(
            "getStory", "putStory", "deleteStory", "allStories",
            "getTag", "putTag", "deleteTag", "allTags",
            "putBookmark", "deleteBookmark", "bookmarksFor", "allBookmarks",
            "putSnapshot", "allSnapshots", "deleteSnapshot",
            "noteUpsert", "noteRemove", "noteCount", "noteSearch",
        )
        // Kotlin `internal` members compile to public JVM accessors with a
        // `$<module>` mangled name; the Kotlin compiler forbids cross-module
        // use of those. Only unmangled public members are a real app leak.
        val leaked = AppContentDb::class.java.declaredMethods.filter { m ->
            Modifier.isPublic(m.modifiers) && !m.name.contains('$') &&
                (m.name in rawNames || SqliteConnection::class.java.isAssignableFrom(m.returnType))
        }
        assertTrue(leaked.isEmpty(), "raw table access leaked to app: ${leaked.map { it.name }}")

        val facade = ContentStoreImpl::class.java.interfaces.first { it == ContentStore::class.java }
        assertFalse(facade.methods.any { it.name == "connection" || it.name.contains("query") })
        assertTrue(facade.methods.any { it.name == "setStory" })
        assertTrue(facade.methods.any { it.name == "noteSearch" })
    }

    @Test
    @DisplayName("E12: facade performs real story/tag/bookmark/snapshot/note work end-to-end")
    fun e12FacadeRoundTrip() {
        val db = AppContentDb(dir.resolve("facade.db").toString())
        try {
            val store = ContentStoreImpl(db)
            store.setStory("k1", "Goa sunset memory", 1L)
            assertEquals("Goa sunset memory", store.getStory("k1")?.text)
            assertEquals(1, store.noteSearch("Goa").size)

            assertEquals("k1:5", store.attachTag("k1", 5_000L, "heartbreak in Goa")?.id)
            assertEquals(1, store.listTags("k1").size)

            assertEquals("k1:1", store.addBookmark("k1", 1_200L, "at the beach", 2L)?.id)
            assertEquals(1, store.listBookmarks("k1").size)

            assertEquals("k2:6", store.attachTag("k2", 6_000L, "second memory")?.id)
            assertEquals("k2:2", store.addBookmark("k2", 2_000L, "", 3L)?.id)
            assertEquals(setOf("k1", "k2"), store.listTags(null).map { it.recordingKey }.toSet())
            assertEquals(listOf(1_000L, 2_000L), store.listBookmarks(null).map { it.positionMs })

            val row = store.saveSnapshot("vibe", (0 until 30).map { "t$it" }, 3L, 4L)
            assertEquals(25, row.seedTrackIds.size)
            assertEquals(listOf("4"), store.allSnapshots().map { it.id })
            assertEquals(2, store.noteSearch("Goa").size) // story + tag indexed

            assertTrue(store.removeStory("k1"))
            assertTrue(store.removeTag("k1:5"))
            assertTrue(store.removeBookmark("k1:1"))
            store.deleteSnapshot("4")
            assertTrue(store.allSnapshots().isEmpty())
            assertTrue(store.listStories().isEmpty())
            assertTrue(store.noteSearch("Goa").isEmpty())
        } finally {
            db.close()
        }
    }
}
