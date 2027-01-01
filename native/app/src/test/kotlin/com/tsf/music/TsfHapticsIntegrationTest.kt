package com.tsf.music

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.tsf.music.core.audio.FocusPhase
import com.tsf.music.core.audio.HapticAction
import com.tsf.music.core.audio.HapticGenreMode
import com.tsf.music.core.audio.HapticSink
import com.tsf.music.core.audio.HapticSpec
import com.tsf.music.core.audio.HapticsRuntime
import com.tsf.music.core.audio.TempoClass
import com.tsf.music.core.database.KeyValueStore
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.mindbeat.ListenRecord
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.resetSaavnMemosForTests
import com.tsf.music.feature.core.InMemoryPlayerController
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.WhatsNewSpec
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * #106 / D42: the real [TsfHapticsRuntime] persists settings through
 * [TsfStore], blocks events behind the hydration gate until both settings
 * settle, dispatches beats/hearts/bookmarks/crates to [HapticSink], and the
 * shipped home refresh path reaches the sink through [TsfApp].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h2400dp-mdpi")
class TsfHapticsIntegrationTest {

    @get:Rule
    val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        resetSaavnMemosForTests()
        TsfContainer.resetForTests()
        HapticsRuntime.resetHapticsHydrationForTests()
        clearAppState()
    }

    @After
    fun tearDown() {
        NetworkRuntime.resetForTests()
        resetSaavnMemosForTests()
        TsfContainer.resetForTests()
        HapticsRuntime.resetHapticsHydrationForTests()
        clearAppState()
    }

    private fun clearAppState() {
        app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "mindbeat.db").delete()
        File(app.filesDir, "mindbeat.db-wal").delete()
        File(app.filesDir, "mindbeat.db-shm").delete()
    }

    private fun track(id: String = "haptic-track", genre: String? = "pop") = Track(
        id = id,
        title = "Haptic Song",
        artist = "Noor Ali",
        artwork = "https://cdn.test/$id-500x500.jpg",
        duration = 210.0,
        source = TrackSource.SAAVN,
        album = "Monsoon Tapes",
        genre = genre,
    )

    private class RecordingSink : HapticSink {
        val specs: MutableList<HapticSpec> = Collections.synchronizedList(ArrayList())
        override suspend fun fire(spec: HapticSpec) {
            specs += spec
        }
    }

    private fun memoryStore(): TsfStore = TsfStore(
        object : KeyValueStore {
            private val map = java.util.concurrent.ConcurrentHashMap<String, String>()
            override fun get(key: String): String? = map[key]
            override fun set(key: String, value: String) {
                map[key] = value
            }
            override fun remove(key: String) {
                map.remove(key)
            }
        },
    )

    /** #126: haptics writes are persisted on a single-flight IO scope. */
    private fun awaitValue(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    private fun awaitSpecs(sink: RecordingSink, count: Int) {
        val deadline = System.currentTimeMillis() + 3_000L
        while (sink.specs.size < count && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5L)
        }
        assertEquals(count, sink.specs.size)
    }

    private fun awaitCompose(timeoutMs: Long = 12_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun containerHydratesPersistedHapticsAndDispatchesToSink() {
        val sink = RecordingSink()
        val first = TsfContainer.init(app, hapticSink = sink)
        assertFalse(first.haptics.reducedHaptics.value)
        assertEquals(HapticGenreMode.AUTO, first.haptics.genreMode.value)
        assertTrue(HapticsRuntime.isHapticsHydrated())

        first.haptics.setReducedHaptics(true)
        assertEquals(HapticGenreMode.UNIFORM, first.haptics.cycleGenreMode())
        awaitValue {
            first.store.getReducedHaptics() && first.store.getHapticGenreMode() == "uniform"
        }

        // Simulated process death: a fresh container must hydrate the persisted
        // settings before opening the gate.
        TsfContainer.resetForTests()
        assertFalse(HapticsRuntime.isHapticsHydrated())
        val second = TsfContainer.init(app, hapticSink = sink)
        assertTrue(HapticsRuntime.isHapticsHydrated())
        assertTrue(second.haptics.reducedHaptics.value)
        assertEquals(HapticGenreMode.UNIFORM, second.haptics.genreMode.value)

        val track = track()
        second.haptics.fire(HapticAction.HEART_TAP, track)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("reduced haptics must silence every event", sink.specs.isEmpty())

        second.haptics.setReducedHaptics(false)
        awaitValue { !second.store.getReducedHaptics() }
        second.haptics.fire(HapticAction.HEART_TAP, track)
        awaitSpecs(sink, 1)
        assertEquals(HapticSpec("impact", "medium"), sink.specs.single())

        assertEquals(HapticGenreMode.OFF, second.haptics.cycleGenreMode())
        awaitValue { second.store.getHapticGenreMode() == "off" }
        assertEquals(HapticGenreMode.AUTO, second.haptics.cycleGenreMode())
        awaitValue { second.store.getHapticGenreMode() == "auto" }
    }

    @Test
    fun hydrationGateBlocksEventsUntilSettingsReadSettles() {
        val store = memoryStore()
        store.setReducedHaptics(true)
        store.setHapticGenreMode("uniform")
        val sink = RecordingSink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val host = TsfHapticsRuntime(store, sink, scope, tempoOf = { TempoClass.MID })
        val track = track()

        host.fire(HapticAction.HEART_TAP, track)
        assertTrue("events before hydrate must be silent", sink.specs.isEmpty())
        assertFalse(HapticsRuntime.isHapticsHydrated())

        host.hydrate()
        assertTrue(HapticsRuntime.isHapticsHydrated())
        assertTrue(host.reducedHaptics.value)
        assertEquals(HapticGenreMode.UNIFORM, host.genreMode.value)
        host.fire(HapticAction.HEART_TAP, track)
        assertTrue("hydrated reduced setting silences events", sink.specs.isEmpty())

        host.setReducedHaptics(false)
        host.fire(HapticAction.HEART_TAP, track)
        assertEquals(listOf(HapticSpec("impact", "medium")), sink.specs)

        store.setHapticGenreMode("corrupted")
        val recovered = TsfHapticsRuntime(store, sink, scope)
        recovered.hydrate()
        assertEquals(HapticGenreMode.AUTO, recovered.genreMode.value)

        scope.cancel()
    }

    @Test
    fun focusPhaseEndHapticRoutesThroughSharedRuntimeAndHonorsReducedToggle() {
        val sink = RecordingSink()
        val runtime = TsfContainer.init(app, hapticSink = sink)
        val graph = TsfContainer.audioGraph()
        val success = HapticSpec("notification", "success")
        assertTrue(HapticsRuntime.isHapticsHydrated())
        assertFalse(runtime.haptics.reducedHaptics.value)

        // Focus phase end fires the same notification/success spec as TS
        // Haptics.notificationAsync(Success) through the shared sink.
        graph.focus.armFocus(15)
        runBlocking { graph.focus.skipFocusPhase() }
        awaitSpecs(sink, 1)
        assertEquals(listOf(success), sink.specs.toList())
        assertEquals(FocusPhase.BREAK, graph.focus.getFocusState().phase)

        // Toggling reducedHaptics at runtime silences the next phase end
        // (break -> done) without removing the Focus transition itself.
        runtime.haptics.setReducedHaptics(true)
        assertTrue(runtime.haptics.reducedHaptics.value)
        awaitValue { runtime.store.getReducedHaptics() }
        runBlocking { graph.focus.skipFocusPhase() }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("reduced haptics must silence focus phase end", 1, sink.specs.size)
        assertEquals(null, graph.focus.getFocusState().phase)

        // Re-enabling haptics restores the phase-end pulse through the sink.
        runtime.haptics.setReducedHaptics(false)
        awaitValue { !runtime.store.getReducedHaptics() }
        graph.focus.armFocus(15)
        runBlocking { graph.focus.skipFocusPhase() }
        awaitSpecs(sink, 2)
        assertEquals(2, sink.specs.count { it == success })
    }

    @Test
    fun focusPhaseEndHapticStaysSilentBeforeHydrationAndHonorsPersistedReduced() {
        val sink = RecordingSink()
        val store = memoryStore()
        val hapticsScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val host = TsfHapticsRuntime(store, sink, hapticsScope, tempoOf = { TempoClass.MID })
        val graph = TsfAudioGraph.build(app, store, haptics = host)
        try {
            // Unhydrated runtime: Focus still transitions focus -> break, but
            // the D42 gate keeps the wrist still.
            graph.focus.armFocus(1)
            runBlocking { graph.focus.skipFocusPhase() }
            assertEquals(FocusPhase.BREAK, graph.focus.getFocusState().phase)
            assertTrue("phase end before hydration must be silent", sink.specs.isEmpty())

            // Boot hydrates persisted reducedHaptics=true: the break end stays
            // silent and the Focus timer still disarms honestly.
            store.setReducedHaptics(true)
            host.hydrate()
            assertTrue(HapticsRuntime.isHapticsHydrated())
            assertTrue(host.reducedHaptics.value)
            runBlocking { graph.focus.skipFocusPhase() }
            assertEquals(null, graph.focus.getFocusState().phase)
            assertTrue("persisted reducedHaptics must silence phase end", sink.specs.isEmpty())

            // Persisted law is hydrated, not frozen: toggling back to full
            // haptics fires the next phase end through the shared sink.
            host.setReducedHaptics(false)
            graph.focus.armFocus(1)
            runBlocking { graph.focus.skipFocusPhase() }
            assertEquals(
                listOf(HapticSpec("notification", "success")),
                sink.specs.toList(),
            )
        } finally {
            graph.scope.cancel()
            hapticsScope.cancel()
        }
    }

    @Test
    fun beatTicksFireOncePerBeatIndexResetPerTrackAndHonorModes() {
        val store = memoryStore()
        val sink = RecordingSink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val host = TsfHapticsRuntime(store, sink, scope, tempoOf = { TempoClass.MID })
        host.hydrate()

        val pop = track("pop-1", "pop")
        host.resetBeatMemory(pop.id)
        host.fire(HapticAction.BEAT_TICK, pop, 600.0)
        assertTrue("first fire is AT the 667ms interval, not before", sink.specs.isEmpty())
        host.fire(HapticAction.BEAT_TICK, pop, 700.0)
        assertEquals(listOf(HapticSpec("impact", "medium")), sink.specs)
        host.fire(HapticAction.BEAT_TICK, pop, 700.0)
        assertEquals("same beat index fires once", 1, sink.specs.size)
        host.fire(HapticAction.BEAT_TICK, pop, 1400.0)
        assertEquals(2, sink.specs.size)
        host.fire(HapticAction.BEAT_TICK, pop, 2000.0)
        assertEquals("beat index 2 already fired", 2, sink.specs.size)
        host.fire(HapticAction.BEAT_TICK, pop, 2100.0)
        assertEquals(3, sink.specs.size)

        // AUTO genre pattern for edm fires only every 4th beat with heavy style.
        val edm = track("edm-1", "edm")
        host.resetBeatMemory(edm.id)
        host.fire(HapticAction.BEAT_TICK, edm, 700.0)
        assertEquals("beat index 1 is outside edm fireOn", 3, sink.specs.size)
        host.fire(HapticAction.BEAT_TICK, edm, 2700.0)
        assertEquals(4, sink.specs.size)
        assertEquals(HapticSpec("impact", "heavy"), sink.specs.last())
        host.fire(HapticAction.BEAT_TICK, edm, 2700.0)
        assertEquals(4, sink.specs.size)
        host.fire(HapticAction.BEAT_TICK, edm, 5400.0)
        assertEquals(5, sink.specs.size)

        // Resetting beat memory for the active track allows that beat again.
        host.resetBeatMemory(edm.id)
        host.fire(HapticAction.BEAT_TICK, edm, 5400.0)
        assertEquals(6, sink.specs.size)

        // UNIFORM ignores genre pattern; OFF and reduced silence everything.
        assertEquals(HapticGenreMode.UNIFORM, host.cycleGenreMode())
        host.resetBeatMemory(pop.id)
        host.fire(HapticAction.BEAT_TICK, pop, 700.0)
        assertEquals(7, sink.specs.size)
        assertEquals(HapticSpec("impact", "light"), sink.specs.last())
        assertEquals(HapticGenreMode.OFF, host.cycleGenreMode())
        awaitValue { store.getHapticGenreMode() == "off" }
        host.resetBeatMemory(pop.id)
        host.fire(HapticAction.BEAT_TICK, pop, 700.0)
        assertEquals(7, sink.specs.size)
        assertEquals(HapticGenreMode.AUTO, host.cycleGenreMode())
        host.setReducedHaptics(true)
        host.resetBeatMemory(pop.id)
        host.fire(HapticAction.BEAT_TICK, pop, 700.0)
        assertEquals(7, sink.specs.size)

        scope.cancel()
    }

    @Test
    fun shippedHomeForceRefreshFiresCrateHapticOnlyOnForce() {
        val sink = RecordingSink()
        val runtime = TsfContainer.init(app, hapticSink = sink)
        runtime.store.putRaw(OnboardingSpec.DONE_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.SEEN_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.DISMISSED_KEY, "1")
        runtime.store.putRaw("${StoreTrustKV.PREFIX}onboardingDone", "true")

        val searchBatch = AtomicInteger(0)
        fun searchBody(): String {
            val batch = searchBatch.incrementAndGet()
            val rows = (1..10).map { i ->
                """
                {"id":"crate-$batch-$i","title":"Crate Cut $batch $i","image":"https://cdn.test/150x150.jpg",
                 "encrypted_media_url":"enc-crate-$batch-$i","explicit_content":"0","duration":"210",
                 "play_count":900000,"more_info":{"artistMap":{"primary_artists":[{"name":"Crate Artist $batch $i"}]},
                 "320kbps":"true","album":"Crate Album $batch","album_id":"alb-$batch-$i","year":"2022"}}
                """.trimIndent()
            }
            return """{"results":[${rows.joinToString(",")}]}"""
        }
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> FetchResponse(200, searchBody())
                url.contains("content.getCharts") -> FetchResponse(200, "[]")
                url.contains("content.getHomepageData") ->
                    FetchResponse(200, """{"new_albums":[],"featured_playlists":[]}""")
                url.contains("playlist.getDetails") -> FetchResponse(200, """{"list":[]}""")
                else -> FetchResponse(200, "{}")
            }
        }

        val now = System.currentTimeMillis()
        val seedArtists = listOf("Noor Ali", "Pritam", "Arijit Singh", "Shreya Ghoshal")
        runBlocking {
            runtime.mindbeat.init()
            repeat(16) { i ->
                val artist = seedArtists[i % seedArtists.size]
                runtime.mindbeat.ledgerStore.appendListen(
                    ListenRecord(
                        trackId = "seed-$i",
                        artist = artist,
                        title = "Seed Song $i",
                        language = "hindi",
                        genre = if (i % 2 == 0) "bollywood" else "pop",
                        energy = if (i % 2 == 0) 0.5 else 0.7,
                        valence = if (i % 2 == 0) 0.5 else 0.7,
                        sessionId = "seed-session",
                        surface = SourceSurface.USER_QUEUE,
                        startedTs = now - 60_000L - (15 - i) * 1_000L,
                        listenedMs = 180_000.0,
                        durationMs = 210_000.0,
                        completionRatio = 0.9,
                        grade = ListenGrade.COMPLETED,
                        wasRecommended = false,
                        explorationSlot = false,
                    ),
                )
            }
            runtime.mindbeat.mindbeat.runDeferredRebuild()
        }

        compose.setContent { TsfApp(controllerOverride = InMemoryPlayerController()) }
        awaitCompose { runtime.store.getWeeklyCrateCache()?.crate != null }
        val success = HapticSpec("notification", "success")
        assertTrue("silent initial hydrate must not fire crate haptic", sink.specs.none { it == success })

        compose.onNodeWithTag("home-refresh").performClick()
        awaitCompose { sink.specs.any { it == success } }
        assertEquals(1, sink.specs.count { it == success })

        // #169: the crate haptic fires inside hydrateHome, before the refresh
        // coroutine finishes and clears homeRefreshing. Await the REFRESH label
        // (rendered only after the finally block) so the second click is not
        // dropped by the in-flight guard under load.
        awaitCompose {
            compose.onAllNodesWithText("REFRESH").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("home-refresh").performClick()
        awaitCompose { sink.specs.count { it == success } >= 2 }
        assertEquals(2, sink.specs.count { it == success })
    }
}
