package com.tsf.music.core.search

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * P1 #22 — suspend paths in `:core:search` must rethrow coroutine
 * cancellation instead of returning partial/empty fallbacks.
 */
class SearchCancellationTest {
    private class ThrowingDeps(
        private val failure: () -> Throwable,
    ) : EngineDeps {
        override suspend fun <T> kvGet(key: String): T? = throw failure()
        override suspend fun kvSet(key: String, value: Any?) = throw failure()
        override suspend fun eventsSince(ts: Long): List<LearnEvent> = throw failure()
        override fun disabled(): Boolean = false
    }

    private fun track(id: String) = Track(
        id = id,
        title = "Tum Hi Ho",
        artist = "Arijit Singh",
        artwork = "",
        duration = 200.0,
        source = TrackSource.SAAVN,
    )

    @BeforeEach
    fun setUp() {
        NetworkRuntime.resetForTests()
        clearSearchCaches()
        registerArtistLexicon(listOf("arijit singh"))
        registerVibeVocab(listOf("sad"))
        registerLyricMarkers(listOf("lyrics"))
        buildLexicon(emptyList())
    }

    @AfterEach
    fun tearDown() {
        NetworkRuntime.resetForTests()
        clearSearchCaches()
    }

    @Test
    @DisplayName("#22: learn seams rethrow CancellationException and keep non-cancel fallbacks")
    fun learnSeamsRethrowCancellation() {
        val cancelling = ThrowingDeps { CancellationException("cancelled") }
        assertThrows(CancellationException::class.java) {
            runBlocking { rememberResolve(cancelling, "q", track("t1")) }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { recallResolve(cancelling, "q") }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { engagementForQuery(cancelling, "q") }
        }

        val failing = ThrowingDeps { IllegalStateException("kv down") }
        runBlocking {
            rememberResolve(failing, "q", track("t1"))
            assertNull(recallResolve(failing, "q"))
            assertTrue(engagementForQuery(failing, "q").isEmpty())
        }
    }

    @Test
    @DisplayName("#22: searchMusicV2 rethrows CancellationException from learn deps")
    fun searchMusicV2RethrowsCancellation() {
        runBlocking { initSearchEngine() } // mark lexicon init done; search path calls learn deps
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, """{"results":[]}""") }
        val cancelling = ThrowingDeps { CancellationException("cancelled") }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                searchMusicV2("arijit", SearchV2Options(deps = cancelling))
            }
        }
    }

    @Test
    @DisplayName("#22: runRescueLadder propagates caller cancellation instead of degrading")
    fun rescueLadderPropagatesCancellation() = runBlocking {
        val started = CompletableDeferred<Unit>()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        var observed: Throwable? = null
        var completed = false
        val job = launch {
            try {
                runRescueLadder(planSearch("tu chaiye of atif aslam"))
                completed = true
            } catch (t: Throwable) {
                observed = t
            }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(observed is CancellationException, "expected CancellationException, got $observed")
        assertEquals(false, completed)
    }
}
