package com.tsf.music.core.search

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.clearLrclibCachesForTests
import com.tsf.music.core.network.clearYtCaches
import com.tsf.music.core.network.resetYtKillSwitch
import com.tsf.music.core.network.setYtFetch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.Collections

/**
 * Wave 4 L6 lock test — C50 search prefetch learning-off (single-writer:
 * only the user-visible search writes ledger/lexicon).
 *
 * The TS contract (`src/search/prefetch.ts`, `tests/wave1_prefetch_locks.test.ts`)
 * says prefetch ALWAYS reaches the engine with learning disabled. Here we run
 * the REAL `searchMusicV2` through the prefetch path with real tracking deps:
 * zero `kvSet`, zero event-ledger reads, zero writes. The visible search with
 * learning enabled asynchronously persists the lexicon snapshot; disabled
 * `rememberResolve` writes nothing.
 */
class SearchPrefetchLearningTest {
    private class TrackingDeps(
        private val off: Boolean,
    ) : EngineDeps {
        val kvSets: MutableList<Pair<Any?, Any?>> = Collections.synchronizedList(ArrayList())
        val kvGets: MutableList<String> = Collections.synchronizedList(ArrayList())
        val eventsCalls: MutableList<Long> = Collections.synchronizedList(ArrayList())

        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> kvGet(key: String): T? {
            kvGets.add(key)
            val hit = synchronized(kvSets) { kvSets.lastOrNull { it.first == key }?.second }
            return hit as? T
        }

        override suspend fun kvSet(key: String, value: Any?) {
            kvSets.add(key to value)
        }

        override suspend fun eventsSince(ts: Long): List<LearnEvent> {
            eventsCalls.add(ts)
            return emptyList()
        }

        override fun disabled(): Boolean = off
    }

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
        installFetch()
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

    private fun installFetch() {
        val body = saavnResultsBody(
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
            if (url.contains("search.getResults")) {
                FetchResponse(200, body)
            } else if (url.contains("itunes.apple.com")) {
                FetchResponse(200, """{"results":[]}""")
            } else {
                FetchResponse(200, "{}")
            }
        }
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
    @DisplayName("C50: prefetch through real searchMusicV2 with live deps writes zero kv/lexicon/events")
    fun c50PrefetchWritesNothing() {
        val real = TrackingDeps(off = false)
        installFetch()
        clearSearchCaches()

        prefetchSearch("tere bin", real)
        waitUntil(4000) { !prefetchInFlight() && cacheSize() > 0 }
        // Give any stray async learner a chance to (wrongly) write.
        Thread.sleep(80)

        assertTrue(real.kvSets.isEmpty(), "prefetch wrote kv entries: ${real.kvSets.map { it.first }}")
        assertTrue(real.eventsCalls.isEmpty(), "prefetch read learning events (disabled gate failed): ${real.eventsCalls}")
        assertFalse(real.disabled(), "real deps must remain enabled — only prefetchDeps disables learning")

        // Prefetch did warm the cache; the visible query answers from it without writes.
        val visible = runBlocking { searchMusicV2("tere bin", SearchV2Options(deps = real)) }
        assertTrue(visible.tracks.isNotEmpty())
        Thread.sleep(80)
        assertTrue(real.kvSets.isEmpty(), "cache-hit visible search should not rewrite lexicon: ${real.kvSets.map { it.first }}")
    }

    @Test
    @DisplayName("C50: visible search with learning enabled writes SNAPSHOT_KEY asynchronously; disabled deps writes nothing")
    fun c50VisibleSearchIsTheSingleWriter() {
        val deps = TrackingDeps(off = false)
        installFetch()
        clearSearchCaches()

        val res = runBlocking { searchMusicV2("tere bin", SearchV2Options(deps = deps)) }
        assertTrue(res.tracks.isNotEmpty())
        // Learning reads fire concurrently with S1 on the visible query.
        waitUntil { deps.eventsCalls.isNotEmpty() }
        // Lexicon persistence is fire-and-forget after paint — wait for the writer.
        waitUntil { deps.kvSets.any { it.first == SNAPSHOT_KEY } }
        val snapshot = deps.kvSets.first { it.first == SNAPSHOT_KEY }.second as String
        assertTrue(snapshot.contains("\"v\":1"), "lexicon snapshot missing version: ${snapshot.take(60)}")
        assertEquals("searchLexicon", SNAPSHOT_KEY)
        // Only the snapshot key is written by visible search (no fragment resolves until a click).
        assertTrue(deps.kvSets.none { it.first == FRAGMENT_KEY }, "search must not write fragment resolves")

        // Kill-switch (disabled deps) visible search writes nothing.
        val disabledDeps = TrackingDeps(off = true)
        clearSearchCaches()
        val off = runBlocking { searchMusicV2("tere bin", SearchV2Options(deps = disabledDeps)) }
        assertTrue(off.tracks.isNotEmpty())
        Thread.sleep(80)
        assertTrue(disabledDeps.kvSets.isEmpty(), "disabled search wrote kv: ${disabledDeps.kvSets.map { it.first }}")
        assertTrue(disabledDeps.eventsCalls.isEmpty(), "disabled search read learning events")
    }

    @Test
    @DisplayName("C50: disabled rememberResolve writes nothing; enabled user click writes FRAGMENT_KEY once")
    fun c50RememberResolveRespectsKillSwitch() = runBlocking {
        val track = Track(
            id = "tb-0",
            title = "Tere Bin",
            artist = "Atif Aslam",
            artwork = "",
            duration = 200.0,
            source = TrackSource.SAAVN,
            saavnId = "tb-0",
        )
        val off = TrackingDeps(off = true)
        rememberResolve(off, "tere bin", track)
        assertTrue(off.kvSets.isEmpty(), "disabled rememberResolve wrote: ${off.kvSets.map { it.first }}")

        val on = TrackingDeps(off = false)
        rememberResolve(on, "tere bin", track)
        assertEquals(listOf(FRAGMENT_KEY), on.kvSets.map { it.first })
        val recalled = recallResolve(on, "tere bin")
        assertEquals("tb-0", recalled?.trackId)
        assertEquals("Atif Aslam", recalled?.artist)
    }
}
