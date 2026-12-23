package com.tsf.music

import com.tsf.music.core.audio.MindbeatPlaybackAdapter
import com.tsf.music.core.audio.NullPlaybackMindbeat
import com.tsf.music.core.audio.PlaybackMindbeatProvider
import com.tsf.music.core.audio.PlaybackService
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.mindbeat.AffinitySource
import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import java.net.URLDecoder
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #32 shipped-wiring lock: the real `TsfAudioGraph` receives the app-owned
 * MINDBEAT runtime (SQLite ledger + persistent trust/profile KV + network
 * catalog + TsfStore library), PlaybackService resolves the same provider,
 * and user actions persist events/profile and drive recommendation surfaces.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfMindbeatIntegrationTest {
    private val answerQueries = ArrayList<String>()

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        answerQueries.clear()
        TsfContainer.resetForTests()
    }

    @After
    fun tearDown() {
        NetworkRuntime.fetchImpl = null
        NetworkRuntime.resetForTests()
        TsfContainer.resetForTests()
    }

    private fun queryParam(url: String, key: String): String? {
        val idx = url.indexOf('?')
        if (idx < 0) return null
        for (pair in url.substring(idx + 1).split('&')) {
            val eq = pair.indexOf('=')
            val k = if (eq < 0) pair else pair.substring(0, eq)
            if (URLDecoder.decode(k, "UTF-8") == key) {
                return if (eq < 0) "" else URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }
        }
        return null
    }

    private fun saavnRow(id: String, title: String, artist: String): String =
        """
        {"id":"$id","title":"$title","image":"https://cdn/150x150.jpg",
         "encrypted_media_url":"enc-$id","explicit_content":"0","duration":"210",
         "play_count":900000,"more_info":{"artistMap":{"primary_artists":[{"name":"$artist"}]},
         "320kbps":"true","album":"Night Album","album_id":"alb-$id","year":"2022"}}
        """.trimIndent()

    @Test
    fun shippedGraphUsesRealProviderPersistsActionsAndDrivesRecommendations() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        // TsfApplication.onCreate installs the process provider before any UI
        // or service entry point; resolving it boots the real runtime.
        val bootProvider = PlaybackMindbeatProvider.create(app)
        assertTrue("TsfApplication must install the real adapter", bootProvider is MindbeatPlaybackAdapter)
        val runtime = TsfContainer.init(app)
        val graph = TsfContainer.audioGraph()
        val suffix = System.nanoTime().toString().takeLast(7)
        val artist = "Nightwatch$suffix"
        val seedId = "seed-$suffix"
        val seedTitle = "Midnight Seed $suffix"
        val candidateRows = (1..5).map { i ->
            saavnRow("cand-$suffix-$i", "Midnight Lamp $suffix $i", artist)
        }
        val searchBody = "{\"results\":[${candidateRows.joinToString(",")}]}"

        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    val q = queryParam(url, "q").orEmpty()
                    answerQueries += q
                    FetchResponse(
                        200,
                        if (q.contains(artist, ignoreCase = true)) searchBody else "{\"results\":[]}",
                    )
                }
                url.contains("content.getCharts") -> FetchResponse(200, "[]")
                url.contains("playlist.getDetails") -> FetchResponse(200, "{\"list\":[]}")
                url.contains("itunes.apple.com") -> FetchResponse(200, "{\"results\":[]}")
                url.contains("lrclib.net") -> FetchResponse(200, "[]")
                else -> FetchResponse(200, "{}")
            }
        }

        // The shipped controller, app container and PlaybackService seam all
        // resolve the one real adapter (never the null preview facade).
        val port = graph.audio.mindbeatPort
        assertTrue(port is MindbeatPlaybackAdapter)
        assertFalse(port is NullPlaybackMindbeat)
        assertSame(bootProvider, port)
        assertSame(graph.mindbeatRuntime.playback, port)
        assertSame(graph.mindbeatRuntime.playback, PlaybackMindbeatProvider.create(app))
        assertSame(graph.mindbeatRuntime.playback, PlaybackService().mindbeatProvider(app))
        assertSame(runtime.mindbeat, graph.mindbeatRuntime)

        // Boot initialization opens the real persistent ledger.
        graph.mindbeatRuntime.init()
        assertNotNull("MINDBEAT ledger must open at boot/playback", graph.mindbeatRuntime.mindbeat.ledger)

        // User action (like) writes a real SQLite event row.
        val before = graph.mindbeatRuntime.ledgerStore.getEvents().size
        val seed = Track(
            id = seedId,
            title = seedTitle,
            artist = artist,
            artwork = "",
            duration = 210.0,
            source = TrackSource.SAAVN,
            artistId = "artist-$suffix",
            saavnId = "saavn-$suffix",
            encryptedUrl = "enc-$seedId",
        )
        graph.audio.mindbeatPort.liked(seed, SourceSurface.LIKED.wire)
        val events = graph.mindbeatRuntime.ledgerStore.getEvents()
        assertTrue("ledger must record the like event", events.size > before)
        val likeEvent = events.lastOrNull { it.type == EventType.TRACK_LIKE && it.trackId == seedId }
        assertNotNull("TRACK_LIKE row must persist in mindbeat.db", likeEvent)
        assertEquals(artist, likeEvent!!.payload["artist"])
        assertEquals(SourceSurface.LIKED, likeEvent.surface)

        // Playback lifecycle events/listens also persist through the SQLite
        // store (TRACK_START -> heartbeat -> graded ListenRecord).
        val listensBefore = graph.mindbeatRuntime.ledgerStore.getListens().size
        graph.audio.mindbeatPort.trackStarted(seed, SourceSurface.USER_QUEUE.wire)
        graph.audio.mindbeatPort.heartbeat(150_000L)
        graph.audio.mindbeatPort.trackFinished(false, "end")
        assertTrue(graph.mindbeatRuntime.ledgerStore.getListens().size > listensBefore)
        assertEquals(
            seedId,
            graph.mindbeatRuntime.ledgerStore.getListens().last { it.trackId == seedId }.trackId,
        )
        // #55 finish orchestration: the finalized record feeds the session
        // brain, the bandit store and persists its arms under banditArms.
        val facade = graph.mindbeatRuntime.mindbeat
        assertTrue(
            "session brain must receive the finished listen",
            facade.brain.state.window.any { it.trackId == seedId },
        )
        // #107 — production session readout reaches the player controller.
        val readout = facade.sessionReadout()
        assertTrue("live readout must count the finished listen", readout.listens >= 1)
        assertTrue("readout energy must stay normalized", readout.energy in 0.0..1.0)
        assertEquals(facade.brain.state.vibe.wire, readout.vibe)
        val controllerReadout = graph.player.sessionReadout()
        assertEquals(readout.vibe, controllerReadout.vibe)
        assertEquals(readout.energy, controllerReadout.energy, 1e-9)
        assertEquals(readout.listens, controllerReadout.listens)
        assertTrue("bandit arms must observe the finished listen", facade.banditSnapshot().isNotEmpty())
        val storedArms = graph.mindbeatRuntime.trustKV.get("banditArms") as? Map<*, *>
        assertTrue("banditArms must persist in TrustKV", !storedArms.isNullOrEmpty())

        // C36: two consecutive early-skipped recommended tracks arm retreat.
        val recOne = seed.copy(id = "rec-$suffix-1", title = "Rec One $suffix", isRecommended = true)
        val recTwo = seed.copy(id = "rec-$suffix-2", title = "Rec Two $suffix", isRecommended = true)
        graph.audio.mindbeatPort.trackStarted(recOne, SourceSurface.SMART_SHUFFLE.wire)
        graph.audio.mindbeatPort.trackFinished(true, "skip")
        assertFalse(facade.shuffleRetreatActive())
        graph.audio.mindbeatPort.trackStarted(recTwo, SourceSurface.SMART_SHUFFLE.wire)
        graph.audio.mindbeatPort.trackFinished(true, "skip")
        assertTrue("two recommended skips must arm shuffle retreat", facade.shuffleRetreatActive())

        // Queue mutations also persist as ledger events.
        graph.audio.mindbeatPort.queueAdded(seed, SourceSurface.USER_QUEUE.wire)
        graph.audio.mindbeatPort.queueRemoved(seedId, wasRecommended = false)
        val queuedEvents = graph.mindbeatRuntime.ledgerStore.getEvents()
        assertTrue(queuedEvents.any { it.type == EventType.QUEUE_ADD_MANUAL && it.trackId == seedId })
        assertTrue(queuedEvents.any { it.type == EventType.QUEUE_REMOVE && it.trackId == seedId })

        // Session snapshots persist through the app-owned session store too.
        val sessionStart = System.currentTimeMillis() - 60_000L
        graph.audio.mindbeatPort.saveSession(
            vibe = "WARMUP",
            seedIds = listOf("snap-$suffix-1", "snap-$suffix-2", "snap-$suffix-3"),
            startedAt = sessionStart,
            endedAt = sessionStart + 50_000L,
        )
        assertTrue(graph.mindbeatRuntime.mindbeat.sessionSnapshots().isNotEmpty())

        // The same action updates the profile and persists the snapshot in
        // TsfStore KV (not only an in-memory TrustKV).
        val artistKey = artist.lowercase()
        val profile = graph.mindbeatRuntime.mindbeat.profile
        assertEquals(AffinitySource.HEART, profile.artists[artistKey]?.source)
        assertTrue((profile.artists[artistKey]?.w ?: 0.0) > 0.0)
        val snapshotRaw = runtime.store.getRaw("tsf.mindbeat.trust.v1.profileSnapshot")
        assertNotNull("profile snapshot must persist in TsfStore KV", snapshotRaw)
        assertTrue(snapshotRaw!!.contains("\"$artistKey\""))
        assertTrue(snapshotRaw.contains("\"source\":\"heart\""))

        // A fresh process-style runtime over the same database + prefs
        // restores both the raw event and the cold-start profile snapshot.
        val freshApp = runtime.appContext
        val freshStore = TsfStore(AndroidKeyValueStore(freshApp))
        val fresh = buildTsfMindbeatRuntime(freshApp, freshStore, dbPath = graph.mindbeatRuntime.dbPath)
        try {
            assertTrue(fresh.ledgerStore.getEvents().any { it.id == likeEvent.id })
            assertTrue(fresh.ledgerStore.getListens().any { it.trackId == seedId })
            // Cold start restores the serialized profile snapshot before any
            // deferred rebuild or adapter refresh runs.
            fresh.mindbeat.init()
            assertEquals(AffinitySource.HEART, fresh.mindbeat.profile.artists[artistKey]?.source)
            fresh.init()
            assertEquals(AffinitySource.HEART, fresh.mindbeat.profile.artists[artistKey]?.source)
            assertTrue(fresh.mindbeat.sessionSnapshots().any { it.seedTrackIds.size == 3 })
        } finally {
            fresh.close()
        }

        // User-driven network catalog: radio and smart shuffle must consume
        // the real catalog + rebuilt profile and return playable picks.
        val radio = graph.audio.mindbeatPort.radio(seed, 4)
        assertTrue("expected radio picks from network catalog; queries=$answerQueries", radio.isNotEmpty())
        assertTrue(radio.any { it.artist == artist && it.id != seedId })
        assertTrue(answerQueries.any { it.contains(artist, ignoreCase = true) })

        val queue = (1..8).map { i ->
            Track(
                id = "q-$suffix-$i",
                title = "Queue Track $i",
                artist = "Queue Artist $i",
                artwork = "",
                duration = 200.0,
                source = TrackSource.SAAVN,
            )
        }
        val shuffle = graph.audio.mindbeatPort.shuffleRecs(queue, null)
        assertTrue("expected smart shuffle picks from real profile/catalog", shuffle.isNotEmpty())
        assertTrue(shuffle.all { it.isRecommended })
        assertTrue(shuffle.all { it.id !in queue.map { q -> q.id } })

        // Kill switch persists through TrustKV and gates recommendations.
        graph.mindbeatRuntime.mindbeat.setDisabled(true)
        assertTrue(graph.mindbeatRuntime.mindbeat.isDisabled())
        assertEquals(
            "true",
            runtime.store.getRaw("tsf.mindbeat.trust.v1.intelligenceDisabled"),
        )
        assertTrue(graph.audio.mindbeatPort.radio(seed, 4).isEmpty())
        assertTrue(graph.audio.mindbeatPort.shuffleRecs(queue, null).isEmpty())

        val freshDisabled = buildTsfMindbeatRuntime(
            freshApp,
            TsfStore(AndroidKeyValueStore(freshApp)),
            dbPath = graph.mindbeatRuntime.dbPath,
        )
        try {
            freshDisabled.init()
            assertTrue("kill switch must survive restart", freshDisabled.mindbeat.isDisabled())
            assertNotNull(freshDisabled.mindbeat.ledger)
        } finally {
            freshDisabled.close()
        }

        // Restore kill switch for any later test sharing the app sandbox.
        graph.mindbeatRuntime.mindbeat.setDisabled(false)
    }
}
