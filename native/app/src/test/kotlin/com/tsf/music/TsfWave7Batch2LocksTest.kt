package com.tsf.music

import com.tsf.music.core.mindbeat.Mindbeat
import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.core.SearchSource
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Wave 7 audit locks (batch 2): #78 track-aware memory/bookmark key
 * resolution over the real `:core:database` ContentStore; #54 the search
 * engine deps read the real MINDBEAT kill switch / profile / ledger events.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfWave7Batch2LocksTest {
    private lateinit var runtime: TsfContainer.Runtime

    @Before
    fun setUp() {
        TsfContainer.resetForTests()
        val app = RuntimeEnvironment.getApplication()
        runtime = TsfContainer.init(app)
    }

    @After
    fun tearDown() {
        TsfContainer.resetForTests()
    }

    private fun demoTrack(id: String = "t1"): Track = Track(
        id = id,
        title = "Midnight Local",
        artist = "Aarav & The Loops",
        artwork = "",
        duration = 200.0,
        source = TrackSource.SAAVN,
        album = "Album",
        language = "hindi",
    )

    @Test
    fun trackAwareMemoriesResolveForUnpersistedTracks() = runBlocking {
        // #78: a demo/search track whose id is NOT in the persisted store
        // index still resolves a recording key and persists memories.
        val repo = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = runtime.downloads,
        )
        val t = demoTrack("t1")
        val saved = repo.addMemory(t, "first play in the demo feed")
        assertNotNull("track-aware addMemory must persist via the recording key", saved)
        assertEquals(1, repo.memories(t).size)
        // Bookmarks round-trip the same way.
        val marks = repo.saveBookmark(t, 42.0)
        assertNotNull(marks)
        assertTrue(42.0 in repo.bookmarks(t))
        // A FRESH repository (fresh index) resolves through the track
        // identity too — no playback side-effect required.
        val fresh = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = runtime.downloads,
        )
        assertEquals(1, fresh.memories(t).size)
        assertTrue(42.0 in fresh.bookmarks(t))
    }

    @Test
    fun searchEngineDepsReadRealMindbeatState() = runBlocking {
        // #54: the search backend's EngineDeps route through the real
        // MINDBEAT facade: kill switch, muted artists, ledger events.
        val facade = runtime.mindbeat.mindbeat
        facade.init()
        val backend = TsfSearchBackend(runtime)
        // Report a click through the backend; the ledger (SQLite) records
        // the SEARCH_CLICK row when the kill switch is OFF.
        facade.setDisabled(false)
        backend.noteResultClick(demoTrack("s1"), 1)
        awaitEvent(facade) { events ->
            events.any { it.type == EventType.SEARCH_CLICK && it.trackId == "s1" }
        }
        // Kill switch ON: the facade drops the write (B23 zero S5 writes).
        facade.setDisabled(true)
        val before = facade.eventsSince(0L)?.size ?: 0
        backend.noteResultClick(demoTrack("s2"), 2)
        Thread.sleep(300)
        facade.setDisabled(false)
        val after = facade.eventsSince(0L)?.size ?: 0
        assertEquals(before, after)
    }

    @Test
    fun searchBackendCloseCancelsOwnedEventScope() = runBlocking {
        // #144: close() tears down the backend-owned event scope, so clicks
        // after teardown cannot spawn detached ledger writes.
        val facade = runtime.mindbeat.mindbeat
        facade.init()
        facade.setDisabled(false)
        val backend = TsfSearchBackend(runtime)
        backend.close()
        backend.noteResultClick(demoTrack("closed-s1"), 0)
        Thread.sleep(300)
        assertEquals(0, facade.eventsSince(0L).orEmpty().count { it.trackId == "closed-s1" })
    }

    @Test
    fun searchV2QueryEventUsesPlanNormalizedAndPlanCorrections() = runBlocking {
        // B23/#111: SEARCH_QUERY carries the engine's own normalized join key
        // and plan.corrections (never a trim+lowercase approximation).
        val facade = runtime.mindbeat.mindbeat
        facade.init()
        facade.setDisabled(false)
        NetworkRuntime.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, """{"results":[]}""") }
        try {
            val backend = TsfSearchBackend(runtime)
            val raw = "Arjít  Singh!!"
            backend.search(raw, SearchSource.CATALOG, 1)
            fun isV2QueryEvent(event: com.tsf.music.core.mindbeat.LedgerEvent): Boolean =
                event.type == EventType.SEARCH_QUERY &&
                    (event.payload["v"] as? Number)?.toInt() == 2 &&
                    event.payload["query"] == raw

            awaitEvent(facade) { events -> events.any(::isV2QueryEvent) }
            val events = facade.eventsSince(0L).orEmpty()
            val queryEvent = events.first(::isV2QueryEvent)
            assertEquals("arjit singh", queryEvent.payload["normalized"])
            @Suppress("UNCHECKED_CAST")
            val corrections = queryEvent.payload["corrections"] as List<Map<String, String>>
            assertEquals(listOf(mapOf("from" to "arjit", "to" to "arijit")), corrections)
        } finally {
            NetworkRuntime.fetchImpl = null
            NetworkRuntime.resetForTests()
        }
    }

    @Test
    fun lyricFragmentClickJoinsPlanNormalizedAndPersistsFragmentResolution() = runBlocking {
        // B23/#110/#112: a lyric-fragment result tap joins against plan
        // normalized, remembers the fragment→track resolution (FRAGMENT_KEY),
        // and a later click after cancelActive cannot reuse the stale context.
        val facade = runtime.mindbeat.mindbeat
        facade.init()
        facade.setDisabled(false)
        NetworkRuntime.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, """{"results":[]}""") }
        try {
            val backend = TsfSearchBackend(runtime)
            val raw = "\"tum hi ho\""
            backend.search(raw, SearchSource.CATALOG, 1)
            val clicked = demoTrack("s1")
            backend.noteResultClick(clicked, 0)
            var stored: String? = null
            val kvDeadline = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < kvDeadline) {
                stored = runtime.kv.get("searchResolves")
                if (stored != null) break
                Thread.sleep(20)
            }
            assertNotNull("lyric click must persist searchResolves", stored)
            val obj = JSONObject(stored!!)
            assertTrue("resolution keyed by plan.normalized", obj.has("tum hi ho"))
            assertEquals("s1", obj.getJSONObject("tum hi ho").getString("trackId"))

            awaitEvent(facade) { events ->
                events.any { it.type == EventType.SEARCH_CLICK && it.trackId == "s1" }
            }
            val v2 = facade.eventsSince(0L).orEmpty().first {
                it.type == EventType.SEARCH_CLICK && it.trackId == "s1"
            }
            assertEquals(2, (v2.payload["v"] as Number).toInt())
            assertEquals(0, (v2.payload["rankInResults"] as Number).toInt())
            assertEquals("tum hi ho", v2.payload["normalizedQuery"])

            backend.cancelActive()
            backend.noteResultClick(demoTrack("s2"), 0)
            awaitEvent(facade) { events ->
                events.any { it.type == EventType.SEARCH_CLICK && it.trackId == "s2" }
            }
            val stale = facade.eventsSince(0L).orEmpty().first {
                it.type == EventType.SEARCH_CLICK && it.trackId == "s2"
            }
            assertNull("cancelled search must not reuse correlation", stale.payload["v"])
            assertNull(stale.payload["normalizedQuery"])
        } finally {
            NetworkRuntime.fetchImpl = null
            NetworkRuntime.resetForTests()
        }
    }

    private fun awaitEvent(facade: Mindbeat, cond: (List<com.tsf.music.core.mindbeat.LedgerEvent>) -> Boolean) {
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            val events = runBlocking { facade.eventsSince(0L) } ?: emptyList()
            if (cond(events)) return
            Thread.sleep(50)
        }
        throw AssertionError("expected ledger event never landed")
    }

    @Test
    fun homeShelfRankingAndFeedQueriesRouteThroughFacade() = runBlocking {
        // #77: the facade exposes the F17 shelf bandit + feed queries.
        val facade = runtime.mindbeat.mindbeat
        facade.init()
        val present = listOf("crate", "mixes", "onTheRise", "because")
        // Cold arms: input order byte-identically (legacy layout).
        assertEquals(present, facade.rankHomeShelves(present))
        // Engagement on a shelf not in the pass is an honest no-op.
        assertFalse(facade.noteShelfEngagement("unknown-shelf"))
        // The feed queries are honestly EMPTY when cold (the pager falls
        // back to the legacy hardcoded ladder — byte-identical behavior).
        assertTrue(facade.feedSongQueries().isEmpty())
    }
}
