package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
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

    private class HydrateGatedKV(initial: Map<String, Double>) : LyricMoodKV {
        private val store = LinkedHashMap<String, Map<String, Double>>().apply {
            put("lyricMoodCache", initial.toMap())
        }
        val getEntered = CompletableDeferred<Unit>()
        val releaseGet = CompletableDeferred<Unit>()

        override suspend fun get(key: String): Map<String, Double>? {
            val snapshot = synchronized(this) { store[key]?.toMap() }
            if (getEntered.complete(Unit)) releaseGet.await()
            return snapshot
        }

        override suspend fun set(key: String, value: Map<String, Double>) {
            synchronized(this) { store[key] = value.toMap() }
        }

        fun persisted(key: String): Map<String, Double>? = synchronized(this) {
            store[key]?.toMap()
        }
    }

    @Test
    @DisplayName("C33: a note written before hydrate never clobbers stored entries")
    fun noteBeforeHydratePreservesStoredEntries() = runBlocking {
        assertTrue(loadHindiLexicon())
        val oldKey = "old song|old artist"
        val kv = MemoryLyricMoodKV()
        kv.set("lyricMoodCache", mapOf(oldKey to 0.2))
        val cache = LyricMoodCache(kv)
        val returned = cache.noteLyricsFetched(
            "New Song",
            "New Artist",
            "love joy light beautiful wonderful happy sunshine smile",
        )
        assertNotNull(returned)
        val newKey = recordingKeyOf("New Song", "New Artist")

        val persisted = kv.get("lyricMoodCache")
        assertNotNull(persisted)
        assertEquals(0.2, persisted!![oldKey]!!, 0.0005)
        assertTrue(persisted.containsKey(newKey), "persisted snapshot lost new key: ${persisted.keys}")
        assertEquals(cache.snapshot()[newKey]!!, persisted[newKey]!!, 0.0005)

        val reloaded = LyricMoodCache(kv)
        reloaded.hydrate()
        assertEquals(0.2, reloaded.get(oldKey)!!, 0.0005)
        assertEquals(persisted[newKey]!!, reloaded.get(newKey)!!, 0.0)
    }

    @Test
    @DisplayName("C33: a note written during hydrate survives in the persisted union and after fresh hydrate")
    fun noteDuringHydrateIsNotDroppedFromPersistedSnapshot() = runBlocking {
        assertTrue(loadHindiLexicon())
        val oldKey = "old song|old artist"
        val kv = HydrateGatedKV(mapOf(oldKey to 0.2))
        val cache = LyricMoodCache(kv)
        val hydration = launch { cache.hydrate() }
        kv.getEntered.await()
        val note = async(start = CoroutineStart.UNDISPATCHED) {
            cache.noteLyricsFetched(
                "New Song",
                "New Artist",
                "love joy light beautiful wonderful happy sunshine smile",
            )
        }
        val newKey = recordingKeyOf("New Song", "New Artist")
        assertNotNull(cache.get(newKey), "note must be written before the persist lock is released")
        kv.releaseGet.complete(Unit)
        hydration.join()
        assertNotNull(note.await())

        val persisted = kv.persisted("lyricMoodCache")
        assertNotNull(persisted)
        assertEquals(0.2, persisted!![oldKey]!!, 0.0005)
        assertTrue(persisted.containsKey(newKey), "persisted snapshot lost new key: ${persisted.keys}")
        assertEquals(persisted[newKey]!!, cache.snapshot()[newKey]!!, 0.0005)

        val reloaded = LyricMoodCache(kv)
        reloaded.hydrate()
        assertEquals(0.2, reloaded.get(oldKey)!!, 0.0005)
        assertEquals(persisted[newKey]!!, reloaded.get(newKey)!!, 0.0)
    }

    @Test
    @DisplayName("C33: hydrate merge never overwrites a newer delta written while its load was in flight")
    fun hydrateDoesNotOverwriteNewerDeltaWithStaleStoredValue() = runBlocking {
        assertTrue(loadHindiLexicon())
        val key = recordingKeyOf("Tum Hi Ho", "Arijit Singh")
        val kv = HydrateGatedKV(mapOf(key to 0.2))
        val cache = LyricMoodCache(kv)
        val hydration = launch { cache.hydrate() }
        kv.getEntered.await()
        val note = async(start = CoroutineStart.UNDISPATCHED) {
            cache.noteLyricsFetched("Tum Hi Ho", "Arijit Singh", "love disaster aadarsh")
        }
        val freshDelta = cache.get(key)
        assertNotNull(freshDelta)
        assertNotEquals(0.2, freshDelta!!)
        kv.releaseGet.complete(Unit)
        hydration.join()
        val returned = note.await()
        assertNotNull(returned)
        assertEquals(returned!!, freshDelta, 0.0)
        assertEquals(freshDelta, cache.get(key)!!, 0.0)

        val persisted = kv.persisted("lyricMoodCache")!!
        assertEquals(returned, persisted[key]!!, 0.0005)
        val reloaded = LyricMoodCache(kv)
        reloaded.hydrate()
        assertEquals(persisted[key]!!, reloaded.get(key)!!, 0.0)
    }
}
