package com.tsf.music.core.search

import com.tsf.music.core.network.AbortSignal
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.clearLrclibCachesForTests
import com.tsf.music.core.network.clearYtCaches
import com.tsf.music.core.network.resetYtKillSwitch
import com.tsf.music.core.network.setYtFetch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.Collections

/** B25 prefetch gate / deps / generation discipline / <50ms cache-hit bar. */
class SearchPrefetchTest {
    private data class Recorded(
        val query: String,
        val signal: AbortSignal,
        val deps: EngineDeps,
    )

    @BeforeEach
    fun setUp() {
        NetworkRuntime.resetForTests()
        setSearchEngineForTests(null)
        cancelPrefetch()
        clearSearchCaches()
        clearLrclibCachesForTests()
        setYtFetch(null)
        resetYtKillSwitch()
        clearYtCaches()
        registerArtistLexicon(listOf("atif aslam", "arijit singh", "pritam"))
        registerVibeVocab(listOf("sad", "chill", "happy"))
        registerLyricMarkers(listOf("lyrics", "bol", "lyric", "lines", "line", "song with"))
        buildLexicon(emptyList())
    }

    @AfterEach
    fun tearDown() {
        setSearchEngineForTests(null)
        cancelPrefetch()
        clearSearchCaches()
        clearLrclibCachesForTests()
        setYtFetch(null)
        clearYtCaches()
        NetworkRuntime.resetForTests()
    }

    private fun waitUntil(timeoutMs: Long = 3000, cond: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (cond()) return
            Thread.sleep(5)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms")
    }

    @Test
    @DisplayName("B25: shouldPrefetch fires at 3 trimmed chars; prefetchDeps disables learning and passes kv through")
    fun b25GateAndDeps() = runBlocking {
        assertFalse(shouldPrefetch("ab"))
        assertTrue(shouldPrefetch("abc"))
        assertTrue(shouldPrefetch("  abc  "))
        assertFalse(shouldPrefetch(""))
        assertFalse(shouldPrefetch("   "))
        assertEquals(3, SEARCH_PREFETCH.minLength)
        assertEquals(50, SEARCH_PREFETCH.hitBudgetMs)

        assertTrue(prefetchDeps().disabled())
        assertTrue(prefetchDeps(object : EngineDeps {
            override suspend fun <T> kvGet(key: String): T? = null
            override suspend fun kvSet(key: String, value: Any?) {}
            override suspend fun eventsSince(ts: Long): List<LearnEvent> = emptyList()
            override fun disabled(): Boolean = false
        }).disabled())

        // kv plumbing passes through when real deps exist
        val writes = ArrayList<Pair<String, Any?>>()
        val real = object : EngineDeps {
            override suspend fun <T> kvGet(key: String): T? {
                @Suppress("UNCHECKED_CAST")
                return "snapshot" as T
            }

            override suspend fun kvSet(key: String, value: Any?) {
                writes.add(key to value)
            }

            override suspend fun eventsSince(ts: Long): List<LearnEvent> = emptyList()
            override fun disabled(): Boolean = false
        }
        val withReal = prefetchDeps(real)
        assertEquals("snapshot", withReal.kvGet<String>("x"))
        withReal.kvSet("k", 1)
        assertEquals(listOf("k" to 1), writes)

        // crash-proof fallback when no real deps exist
        val bare = prefetchDeps(null)
        assertNull(bare.kvGet<String>("x"))
        bare.kvSet("x", 1) // must not throw
        assertTrue(bare.eventsSince(0L).isEmpty())
    }

    @Test
    @DisplayName("B25: generation discipline — one fire per in-flight query, newer aborts older, cancel on clear, below gate silent")
    fun b25GenerationDiscipline() {
        val calls = Collections.synchronizedList(ArrayList<Recorded>())
        val gate = CompletableDeferred<Unit>()
        setSearchEngineForTests { q, opts ->
            calls.add(
                Recorded(
                    query = q,
                    signal = opts.signal ?: AbortSignal(),
                    deps = opts.deps ?: error("prefetch always supplies deps"),
                ),
            )
            gate.await()
            SearchV2Result(tracks = emptyList())
        }

        // fires once per query with disabled learning
        prefetchSearch("tere bin")
        waitUntil { calls.size == 1 }
        assertTrue(calls[0].deps.disabled())
        assertFalse(calls[0].signal.aborted)
        assertTrue(prefetchInFlight())

        // no double-fire while the same query is already flying
        prefetchSearch("tere bin")
        prefetchSearch("tere bin")
        Thread.sleep(60)
        assertEquals(1, calls.size)

        // a newer prefetch aborts the older generation
        prefetchSearch("tere bintu")
        waitUntil { calls.size == 2 }
        assertTrue(calls[0].signal.aborted)
        assertFalse(calls[1].signal.aborted)

        // cancel on clear, and an edited-away-and-back query re-fires honestly
        cancelPrefetch()
        assertFalse(prefetchInFlight())
        assertTrue(calls[1].signal.aborted)
        prefetchSearch("tere bintu")
        waitUntil { calls.size == 3 }
        assertEquals("tere bintu", calls[2].query)

        // below the gate nothing fires
        cancelPrefetch()
        val before = calls.size
        prefetchSearch("ab")
        assertFalse(prefetchInFlight())
        Thread.sleep(30)
        assertEquals(before, calls.size)

        gate.complete(Unit)
        cancelPrefetch()
    }

    @Test
    @DisplayName("B25: prefetch warms LRU-200; real search answers from cache inside 50ms budget")
    fun b25PrefetchCacheHitBudget() {
        val searchBody = saavnResultsBody(
            *Array(8) { i ->
                saavnSongJson(
                    "tb-$i",
                    "Tere Bin",
                    "Atif Aslam",
                    playCount = 1000L,
                    has320 = true,
                    year = "2020",
                )
            },
        )
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            delay(30)
            if (url.contains("search.getResults")) {
                FetchResponse(200, searchBody)
            } else if (url.contains("itunes.apple.com")) {
                FetchResponse(200, """{"results":[]}""")
            } else {
                FetchResponse(200, "{}")
            }
        }
        clearSearchCaches()

        prefetchSearch("tere bin")
        waitUntil(3000) { !prefetchInFlight() && cacheSize() > 0 }

        val t0 = System.nanoTime()
        val res = runBlocking { searchMusicV2("tere bin") }
        val hitMs = (System.nanoTime() - t0) / 1_000_000.0
        assertTrue(res.tracks.isNotEmpty())
        assertTrue(hitMs < SEARCH_PREFETCH.hitBudgetMs, "cache hit took $hitMs ms")

        // Without the prefetch the same query pays provider latency.
        clearSearchCaches()
        val t1 = System.nanoTime()
        val cold = runBlocking { searchMusicV2("tere bin") }
        val coldMs = (System.nanoTime() - t1) / 1_000_000.0
        assertTrue(cold.tracks.isNotEmpty())
        assertTrue(coldMs >= 28.0, "cold path took $coldMs ms")
    }
}
