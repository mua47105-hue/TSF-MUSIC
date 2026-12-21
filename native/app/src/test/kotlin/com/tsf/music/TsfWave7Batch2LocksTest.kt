package com.tsf.music

import com.tsf.music.core.mindbeat.Mindbeat
import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
