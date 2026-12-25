package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * C33 regression — concurrent `noteLyricsFetched` calls must not persist a
 * stale full-map snapshot. A gated KV pauses the first write after its
 * snapshot while a second fetch runs; both keys must survive reload.
 */
class LyricMoodConcurrencyTest {

    private class GatedLyricKV : LyricMoodKV {
        private val store = LinkedHashMap<String, Map<String, Double>>()
        val firstSetEntered = CompletableDeferred<Unit>()
        val releaseFirstSet = CompletableDeferred<Unit>()

        override suspend fun get(key: String): Map<String, Double>? = synchronized(this) {
            store[key]?.toMap()
        }

        override suspend fun set(key: String, value: Map<String, Double>) {
            if (firstSetEntered.complete(Unit)) {
                releaseFirstSet.await()
            }
            synchronized(this) { store[key] = value.toMap() }
        }

        fun persisted(key: String): Map<String, Double>? = synchronized(this) {
            store[key]?.toMap()
        }
    }

    @Test
    @DisplayName("C33: concurrent noteLyricsFetched keeps both tracks in the persisted snapshot and after hydrate")
    fun concurrentFetchesDoNotLosePersistedEntries() = runBlocking {
        assertTrue(loadHindiLexicon())
        val kv = GatedLyricKV()
        val cache = LyricMoodCache(kv)

        val a = launch {
            cache.noteLyricsFetched(
                "Song A",
                "Artist A",
                "love joy light beautiful wonderful happy sunshine smile",
            )
        }
        kv.firstSetEntered.await()
        val b = launch {
            cache.noteLyricsFetched("Song B", "Artist B", "love disaster aadarsh")
        }
        // Let B put its entry and contend on persistence while A's gated
        // write is still paused inside the KV.
        yield()
        assertEquals(2, cache.size)
        kv.releaseFirstSet.complete(Unit)
        a.join()
        b.join()

        val keyA = recordingKeyOf("Song A", "Artist A")
        val keyB = recordingKeyOf("Song B", "Artist B")
        val persisted = kv.persisted("lyricMoodCache")
        assertNotNull(persisted)
        assertTrue(persisted!!.containsKey(keyA), "persisted snapshot lost key A: ${persisted.keys}")
        assertTrue(persisted.containsKey(keyB), "persisted snapshot lost key B: ${persisted.keys}")
        assertEquals(cache.snapshot()[keyA]!!, persisted[keyA]!!, 0.0005)
        assertEquals(cache.snapshot()[keyB]!!, persisted[keyB]!!, 0.0005)

        val reloaded = LyricMoodCache(kv)
        reloaded.hydrate()
        assertEquals(persisted[keyA]!!, reloaded.get(keyA)!!, 0.0)
        assertEquals(persisted[keyB]!!, reloaded.get(keyB)!!, 0.0)
    }
}
