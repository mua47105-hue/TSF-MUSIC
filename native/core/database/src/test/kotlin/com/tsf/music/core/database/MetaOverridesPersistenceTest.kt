package com.tsf.music.core.database

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.recordingKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** #118 E4/E10 — real TsfStore meta-override persistence, whitelist, LRU, writeSeq. */
class MetaOverridesPersistenceTest {

    private class MemoryKv : KeyValueStore {
        private val map = LinkedHashMap<String, String>()
        @Synchronized override fun get(key: String): String? = map[key]
        @Synchronized override fun set(key: String, value: String) { map[key] = value }
        @Synchronized override fun remove(key: String) { map.remove(key) }
        @Synchronized fun raw(key: String): String? = map[key]
    }

    private fun track() = Track(
        id = "persist-track",
        title = "Provider Title",
        artist = "Provider Artist",
        artwork = "https://provider.example/art.jpg",
        duration = 200.0,
        source = TrackSource.SAAVN,
        album = "Provider Album",
    )

    @AfterEach
    fun tearDown() {
        MetaOverrides.resetForTests()
        DatabaseRuntime.resetForTests()
    }

    @Test
    fun whitelistedOverrideRoundTripsThroughTsfStoreAndAppliesAsDisplayLens() {
        val kv = MemoryKv()
        val store = TsfStore(kv)
        val track = track()
        val key = recordingKey(track)
        val clean = MetaOverrides.sanitizeFields(
            "  Corrected Title  ",
            " Corrected Artist ",
            "   ",
            " https://local.example/art.png ",
        )
        assertNotNull(clean)
        MetaOverrides.save(key, clean!!, 7_000L) { store.saveMetaOverrides(it) }

        val raw = kv.raw(StoreKeys.META_OVERRIDES)
        assertNotNull(raw)
        val parsed = Json.parseToJsonElement(raw!!).jsonObject
        val entry = parsed[key]!!.jsonObject
        assertEquals(setOf("title", "artist", "album", "artwork", "updatedAt"), entry.keys)
        assertFalse(raw.contains("streamUrl"))

        // Fresh store/facade instance (cold boot) hydrates the persisted override.
        MetaOverrides.resetForTests()
        val reloadedStore = TsfStore(kv)
        val loaded = reloadedStore.getMetaOverrides()
        MetaOverrides.init { loaded }
        val applied = MetaOverrides.apply(track, MetaOverrides.getSync())
        assertEquals("Corrected Title", applied.title)
        assertEquals("Corrected Artist", applied.artist)
        assertEquals("Provider Album", applied.album)
        assertEquals("https://local.example/art.png", applied.artwork)
        assertEquals(track.id, applied.id)
        assertEquals(track.streamUrl, applied.streamUrl)

        // No override key ⇒ exact object identity passthrough.
        val other = track().copy(id = "other", title = "Untouched")
        assertTrue(MetaOverrides.apply(other, MetaOverrides.getSync()) === other)
    }

    @Test
    fun lruCap500EvictsOldestUpdatedAtAndPersistsExactly500() {
        val kv = MemoryKv()
        val store = TsfStore(kv)
        MetaOverrides.resetForTests()
        for (i in 0 until 501) {
            val saved = MetaOverrides.save(
                key = "k$i",
                fields = MetaOverride(title = "Title $i"),
                now = (i + 1) * 1_000L,
            ) { store.saveMetaOverrides(it) }
            assertEquals(minOf(i + 1, 500), saved.size)
        }
        val cache = MetaOverrides.getSync()
        assertEquals(500, cache.size)
        assertFalse(cache.containsKey("k0"))
        assertNotNull(cache["k1"])
        assertNotNull(cache["k500"])
        assertEquals(501_000L, cache["k500"]?.updatedAt)

        val persisted = TsfStore(kv).getMetaOverrides()
        assertEquals(500, persisted.size)
        assertFalse(persisted.containsKey("k0"))
        assertEquals("Title 500", persisted["k500"]?.title)
    }

    @Test
    fun writeSeqAntiClobberSubscriptionsAndRemoveAreHonored() {
        val kv = MemoryKv()
        val store = TsfStore(kv)
        MetaOverrides.resetForTests()
        val seen = ArrayList<Map<String, MetaOverride>>()
        val unsubscribe = MetaOverrides.subscribe { seen.add(it) }

        MetaOverrides.save("a", MetaOverride(title = "A"), 10L) { store.saveMetaOverrides(it) }
        assertEquals(1, seen.size)
        assertEquals("A", seen.single()["a"]?.title)

        // A boot read in flight observes a save; its stale map must not clobber it.
        MetaOverrides.init {
            MetaOverrides.save("b", MetaOverride(title = "B"), 20L) { store.saveMetaOverrides(it) }
            mapOf(
                "a" to MetaOverride(title = "STALE", updatedAt = 1L),
                "old" to MetaOverride(title = "OLD", updatedAt = 1L),
            )
        }
        val afterRace = MetaOverrides.getSync()
        assertEquals("A", afterRace["a"]?.title)
        assertEquals("B", afterRace["b"]?.title)
        assertFalse(afterRace.containsKey("old"))

        val eventsBeforeRemove = seen.size
        val removed = MetaOverrides.remove("a") { store.saveMetaOverrides(it) }
        assertFalse(removed.containsKey("a"))
        assertEquals("B", removed["b"]?.title)
        assertTrue(seen.size > eventsBeforeRemove)
        val persisted = TsfStore(kv).getMetaOverrides()
        assertEquals(setOf("b"), persisted.keys)

        // Removing a missing key is an honest no-op (no persist, no notification).
        var persistedMissing = false
        val beforeNoop = seen.size
        MetaOverrides.remove("missing") { persistedMissing = true }
        assertFalse(persistedMissing)
        assertEquals(beforeNoop, seen.size)

        // Blank whitelist save is a no-op too.
        val unchanged = MetaOverrides.save("b", MetaOverride(title = "  "), 30L) {
            persistedMissing = true
        }
        assertEquals("B", unchanged["b"]?.title)
        assertFalse(persistedMissing)

        unsubscribe()
        MetaOverrides.save("c", MetaOverride(title = "C"), 40L) { store.saveMetaOverrides(it) }
        assertEquals(beforeNoop, seen.size)
    }
}
