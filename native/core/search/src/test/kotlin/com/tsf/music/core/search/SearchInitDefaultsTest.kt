package com.tsf.music.core.search

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * #27 — cold-start initialization parity with `src/api/music.ts`:
 * default classifier vocab (priors + provider artist seeds), SymSpell
 * defaults, and concurrent callers sharing the same in-flight init.
 */
class SearchInitDefaultsTest {
    @BeforeEach
    fun setUp() {
        resetSearchEngineForTests()
    }

    @AfterEach
    fun tearDown() {
        resetSearchEngineForTests()
    }

    @Test
    @DisplayName("B4/B7/B8 #27: cold init loads default artists, vibe vocab and SymSpell lexicon")
    fun coldInitLoadsDefaults() = runBlocking {
        assertFalse(lexiconReady())
        assertTrue(knownArtistLexicon().isEmpty())
        assertTrue(knownVibeVocab().isEmpty())

        initSearchEngine()

        assertTrue(lexiconReady())
        assertTrue(lexiconSize() > 0)
        assertEquals("entity_artist", planSearch("arijit singh").kind)
        assertEquals("vibe", planSearch("sad songs").kind)
        assertEquals("vibe", planSearch("chill lofi").kind)
        assertTrue(
            planSearch("arjit singh").corrections.any { it.from == "arjit" && it.to == "arijit" },
            "default SymSpell lexicon must correct arjit -> arijit",
        )
    }

    @Test
    @DisplayName("B27 #27: concurrent init callers wait for the owner before planning")
    fun concurrentInitWaitsForOwner() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val deps = object : LearnDeps {
            override suspend fun <T> kvGet(key: String): T? {
                entered.complete(Unit)
                gate.await()
                return null
            }

            override suspend fun kvSet(key: String, value: Any?) = Unit

            override suspend fun eventsSince(ts: Long): List<LearnEvent> = emptyList()

            override fun disabled(): Boolean = true
        }

        val first = async { initSearchEngine(deps) }
        withTimeout(2000) { entered.await() }

        val second = async { initSearchEngine() }
        delay(200)
        assertFalse(second.isCompleted, "concurrent init must wait for the owner")
        assertFalse(lexiconReady(), "lexicon must not be ready while owner is restoring")

        gate.complete(Unit)
        withTimeout(2000) { first.await() }
        withTimeout(2000) { second.await() }

        assertTrue(lexiconReady())
        assertTrue(lexiconSize() > 0)
        assertEquals("entity_artist", planSearch("arijit singh").kind)
        assertEquals("vibe", planSearch("sad songs").kind)
    }
}
