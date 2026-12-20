package com.tsf.music.core.database

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * G8 defensive-parse lock tests (#11): corrupt persisted payloads degrade to
 * honest defaults with an observable stage, and a backwards wall clock rests
 * at the cap without losing the just-saved bookmark.
 */
class PersistenceDefensiveParseG8Test {
    init { TestSqlite.install() }

    @TempDir
    lateinit var dir: Path

    @AfterEach
    fun tearDown() {
        DatabaseRuntime.resetForTests()
    }

    @Test
    @DisplayName("G8: corrupt store payload degrades to honest defaults, never throws")
    fun g8CorruptStorePayload() {
        val map = LinkedHashMap<String, String>()
        val kv = object : KeyValueStore {
            override fun get(key: String): String? = map[key]
            override fun set(key: String, value: String) { map[key] = value }
            override fun remove(key: String) { map.remove(key) }
        }
        val stages = ArrayList<String>()
        DatabaseRuntime.onDegraded = { stage, _ -> stages.add(stage) }
        kv.set(StoreKeys.FAVORITES, "{broken json")
        kv.set(StoreKeys.RECENT_SEARCHES, "\"not a list\"")
        kv.set(StoreKeys.PLAYLISTS, "}{")
        val store = TsfStore(kv)

        assertTrue(store.getFavorites().isEmpty())
        assertTrue(store.getRecentSearches().isEmpty())
        assertTrue(store.getPlaylists().isEmpty())
        assertTrue(stages.contains("store.read.${StoreKeys.FAVORITES}"))
        assertTrue(stages.contains("store.read.${StoreKeys.RECENT_SEARCHES}"))
        assertTrue(stages.contains("store.read.${StoreKeys.PLAYLISTS}"))
    }

    @Test
    @DisplayName("G8: backwards wall clock rests bookmark cap at cap and keeps the fresh row")
    fun g8BackwardsClockBookmarkCap() {
        AppContentDb(dir.resolve("g8.db").toString()).use { db ->
            val svc = BookmarksService(db)
            for (i in 1..50) svc.add("k", i * 1000L, "n$i", 1_000L + i)
            assertEquals(50, svc.list("k").size)
            svc.add("k", 51_000L, "fresh", 0L)
            assertEquals(50, svc.count()) // never cap+1
            assertTrue(svc.list("k").any { it.note == "fresh" })
        }
    }
}
