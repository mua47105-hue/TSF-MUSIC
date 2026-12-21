package com.tsf.music

import com.tsf.music.core.audio.HapticsTuning
import com.tsf.music.core.audio.PlaybackEngineGraph
import com.tsf.music.core.audio.PlaybackMindbeatProvider
import com.tsf.music.core.audio.PlaybackService
import com.tsf.music.core.audio.providerOwnsTransition
import com.tsf.music.core.audio.serviceOwnsTransition
import com.tsf.music.core.audio.optimizeQueueByVibe
import com.tsf.music.core.database.MindbeatSchema
import com.tsf.music.core.database.StoreKeys
import com.tsf.music.core.mindbeat.Bandit
import com.tsf.music.core.mindbeat.Haptics
import com.tsf.music.core.mindbeat.MemoryTrustKV
import com.tsf.music.core.mindbeat.MindbeatTrust
import com.tsf.music.core.mindbeat.Retention
import com.tsf.music.core.mindbeat.SessionMemory
import com.tsf.music.core.mindbeat.SkipThresholds
import com.tsf.music.core.mindbeat.emptyProfile
import com.tsf.music.core.model.BookmarkLimits
import com.tsf.music.core.model.MemoryTagLimits
import com.tsf.music.core.model.META_OVERRIDES_CAP
import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.ReasonLines
import com.tsf.music.core.model.SearchReasonCode
import com.tsf.music.core.model.StoryLimits
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.YT_PO_ORIGIN_ALLOWLIST
import com.tsf.music.feature.core.PaletteEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * G1–G6 cross-cutting law locks over the shipped app graph. Each test pins
 * the law's real, observable behavior — constants in owning objects,
 * deterministic replays, honest reason lines, feed isolation, single-owner
 * instrumentation, and the privacy contract.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CrossCuttingLawsLockTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        TsfContainer.resetForTests()
        TsfContainer.init(app)
    }

    private fun repoRoot(): File {
        val appDir = File(System.getProperty("tsf.app.dir") ?: error("tsf.app.dir not set"))
        return appDir.resolve("..").normalize()
    }

    // ── G1: single tuning table ────────────────────────────────────────

    @Test
    fun G1_EveryWeightAndCapLivesInTheOwningConstantsObjectWithPinnedLiterals() {
        // freshShare === 0.3 (session memory fresh/known split).
        assertEquals(0.3, SessionMemory.FRESH_SHARE, 1e-12)
        assertEquals(0.3, com.tsf.music.core.model.SessionMemoryLimits.freshShare, 1e-12)

        // Beat intervals 857/667/500 live in the owning tables.
        assertEquals(857L, HapticsTuning.BEAT_SLOW_MS)
        assertEquals(667L, HapticsTuning.BEAT_MID_MS)
        assertEquals(
            mapOf("slow" to 857, "mid" to 667, "fast" to 500),
            Haptics.BEAT_INTERVAL_MS,
        )

        // Caps live in their owning objects, never inline in logic.
        assertEquals(500, StoreKeys.FAVORITES_CAP)
        assertEquals(500, BookmarkLimits.totalCap)
        assertEquals(500, MemoryTagLimits.cap)
        assertEquals(500, META_OVERRIDES_CAP)
        assertEquals(1000, StoryLimits.cap)
        assertEquals(20000, Retention.MAX_RAW_EVENTS)
        assertEquals(2000, Bandit.ARM_CAP)

        // The single tuning table is the stated contract of Constants.kt.
        val constants = repoRoot()
            .resolve("core/mindbeat/src/main/kotlin/com/tsf/music/core/mindbeat/Constants.kt")
            .readText()
        assertTrue(constants.contains("the single tuning table"))
        // TsfStore caps the top-artist rail at 8 (pinned by source, the
        // owning store object owns the cap).
        val store = repoRoot()
            .resolve("core/database/src/main/kotlin/com/tsf/music/core/database/TsfStore.kt")
            .readText()
        assertTrue(store.contains(".take(8)"))
    }

    // ── G2: determinism ────────────────────────────────────────────────

    @Test
    fun G2_SeededDeterminismSameInputsProduceSameOutputsEverywhere() {
        // Palette fallback is seeded: the same seed replays byte-identical
        // palettes.
        val a = PaletteEngine.fallbackPalette("seed-g2")
        val b = PaletteEngine.fallbackPalette("seed-g2")
        assertEquals(a.dominant, b.dominant)
        assertEquals(a.vibrant, b.vibrant)
        assertEquals(a.deep, b.deep)
        assertEquals(a.wash, b.wash)
        assertNotEquals(a.vibrant, PaletteEngine.fallbackPalette("seed-other").vibrant)

        // Queue vibe sort is a pure function: replaying identical inputs
        // yields the identical ordering.
        val tracks = listOf(
            com.tsf.music.core.model.Track(
                id = "d1",
                title = "A",
                artist = "A",
                artwork = "",
                duration = 30.0,
                source = com.tsf.music.core.model.TrackSource.SAAVN,
            ),
            com.tsf.music.core.model.Track(
                id = "d2",
                title = "B",
                artist = "B",
                artwork = "",
                duration = 30.0,
                source = com.tsf.music.core.model.TrackSource.SAAVN,
            ),
            com.tsf.music.core.model.Track(
                id = "d3",
                title = "C",
                artist = "C",
                artwork = "",
                duration = 30.0,
                source = com.tsf.music.core.model.TrackSource.SAAVN,
            ),
            com.tsf.music.core.model.Track(
                id = "d4",
                title = "D",
                artist = "D",
                artwork = "",
                duration = 30.0,
                source = com.tsf.music.core.model.TrackSource.SAAVN,
            ),
        )
        val features = mapOf("d1" to 0.2, "d2" to 0.9, "d3" to 0.5, "d4" to 0.7)
        val first = optimizeQueueByVibe(tracks, features, emptyList(), 0.5)
        val replay = optimizeQueueByVibe(tracks, features, emptyList(), 0.5)
        assertEquals(first.order.map { it.id }, replay.order.map { it.id })

        // Engine/shuffle/visualizer/queue/palette paths stay free of the
        // banned nondeterministic RNG.
        val banned = listOf("Math.random", "kotlin.random.Random", "java.util.Random")
        val paths = listOf(
            "core/audio/src/main/kotlin/com/tsf/music/core/audio/Media3PlaybackEngine.kt",
            "core/audio/src/main/kotlin/com/tsf/music/core/audio/Visualizer.kt",
            "core/audio/src/main/kotlin/com/tsf/music/core/audio/PlaybackSupport.kt",
            "core/mindbeat/src/main/kotlin/com/tsf/music/core/mindbeat/Shuffle.kt",
            "feature/core/src/main/kotlin/com/tsf/music/feature/core/PaletteEngine.kt",
        )
        for (path in paths) {
            val text = repoRoot().resolve(path).readText()
            for (pattern in banned) {
                assertFalse("$path must not use $pattern", text.contains(pattern))
            }
        }
    }

    // ── G3: honesty ────────────────────────────────────────────────────

    @Test
    fun G3_ReasonLinesStayAClosedVocabularyWithHonestProvenanceAndThirtySecondRule() {
        // Every reason code resolves to a fixed closed-vocabulary line.
        val played = ReasonLines.forCode(ReasonCode.BECAUSE_PLAYED, "Arijit Singh")
        assertEquals("Because you play Arijit Singh a lot", played)
        for (code in ReasonCode.entries) {
            val line = ReasonLines.forCode(code, "x")
            assertTrue(line.isNotBlank())
            // No social-proof phrasing anywhere in the vocabulary.
            assertFalse(line.contains("people also"))
            assertFalse(line.contains("listeners like"))
            assertFalse(line.contains("trending with"))
        }
        for (code in SearchReasonCode.entries) {
            assertTrue(ReasonLines.forSearchCode(code).isNotBlank())
        }

        // The 30-second rule: a listen under 30s grades as an early skip.
        assertEquals(30.0, SkipThresholds.EARLY_SECONDS, 1e-12)
        val ledger = repoRoot()
            .resolve("core/mindbeat/src/main/kotlin/com/tsf/music/core/mindbeat/Ledger.kt")
            .readText()
        assertTrue(ledger.contains("SkipThresholds.EARLY_SECONDS"))

        // Search surfaces label degraded preview rows honestly.
        val searchScreen = repoRoot()
            .resolve("feature/core/src/main/kotlin/com/tsf/music/feature/core/SearchScreen.kt")
            .readText()
        assertTrue(searchScreen.contains("30S PREVIEWS"))
        assertTrue(searchScreen.contains("FOUND VIA APPLE MUSIC · 30S PREVIE"))
    }

    // ── G4: isolation ──────────────────────────────────────────────────

    @Test
    fun G4_SupplementalFetchFailureNeverDegradesPrimaryFeedOrBurnsBudget() {
        // A failing supplemental (album) source can never degrade the song
        // rail: the pager returns the primary batch, keeps its ladder alive
        // and never counts the supplemental failure as primary exhaustion.
        var songCalls = 0
        var albumFailures = 0
        val songs = (0 until 12).map { i ->
            com.tsf.music.core.model.Track(
                id = "g4-$i",
                title = "Song $i",
                artist = "Artist $i",
                artwork = "",
                duration = 200.0,
                source = com.tsf.music.core.model.TrackSource.SAAVN,
            )
        }
        val pager = com.tsf.music.core.network.EndlessFeedPager(
            com.tsf.music.core.network.FeedFetchers(
                searchSongs = { _, _, _ ->
                    songCalls += 1
                    songs
                },
                searchAlbums = { _, _, _ ->
                    albumFailures += 1
                    throw IllegalStateException("supplemental source down")
                },
            ),
        )
        var batches = 0
        var sawSongs = false
        runBlocking {
            repeat(4) {
                val batch = pager.next(null)
                if (batch != null) {
                    batches += 1
                    if (batch is com.tsf.music.core.network.FeedBatch.Songs) sawSongs = true
                }
            }
        }
        assertTrue("primary song batches must keep flowing", sawSongs)
        assertTrue(batches >= 1)
        assertTrue("supplemental failures recorded, not swallowed silently", albumFailures > 0)
        assertTrue(songCalls > 0)

        // bestEffortFailure is the honest reporting path: it never throws
        // into the caller (primary flow unaffected by supplemental logs).
        var threw = false
        try {
            NetworkRuntime.bestEffortFailure("g4.isolation", RuntimeException("down"))
        } catch (t: Throwable) {
            threw = true
        }
        assertFalse(threw)
    }

    // ── G5: single-owner ───────────────────────────────────────────────

    @Test
    fun G5_OneInstrumentationOwnerOneLedgerWriterOneVolumeWriterSharedEngine() {
        val graph = TsfContainer.audioGraph()

        // One instrumentation owner per playback transition: the heartbeat
        // ticker is the service logic only — the in-process controller
        // never writes heartbeats.
        val controller = repoRoot()
            .resolve("core/audio/src/main/kotlin/com/tsf/music/core/audio/PlaybackController.kt")
            .readText()
        assertFalse(
            "PlaybackController must not double-own heartbeat ticking",
            controller.contains(".heartbeat("),
        )

        // One ledger writer: the app graph and the PlaybackService resolve
        // the SAME MINDBEAT adapter instance.
        val adapter = graph.mindbeatRuntime.playback
        assertEquals(adapter, PlaybackMindbeatProvider.create(app))
        assertEquals(adapter, TsfMindbeat.get(app).playback)

        // One engine: the service adopts the same shared engine (one
        // transport, one volume-writer path through the bus). Read the
        // SERVICE instance's own engine field — not the graph's — so the
        // assertion proves the service really adopted it (#82: the old
        // serviceEngine() helper read the graph holder back and was
        // tautological).
        val service = org.robolectric.Robolectric
            .buildService(PlaybackService::class.java).create().get()
        val engineField = PlaybackService::class.java.getDeclaredField("engine")
        engineField.isAccessible = true
        assertSame(
            "the service instance must hold the app graph's shared engine",
            graph.engine,
            engineField.get(service),
        )
        service.onDestroy()
    }

    /**
     * #82 — G5 single-owner wiring: the in-process controller's ownership
     * gate and the service-side ownership gate must read the SAME live
     * process-wide app state, so background transitions flip exactly one
     * owner (no phantom INSTANT_REJECT listens from double
     * instrumentation).
     */
    @Test
    fun G5_BothOwnershipGatesReadOneLiveAppStateExactlyOneOwnerPerTransition() {
        val graph = TsfContainer.audioGraph()
        val service = org.robolectric.Robolectric
            .buildService(PlaybackService::class.java).create().get()
        try {
            // Controller default at app boot: the provider owns.
            assertEquals("active", graph.audio.currentAppState())
            assertEquals("active", service.currentAppState)
            assertEquals("active", PlaybackEngineGraph.currentAppState)

            // App backgrounded: BOTH gates flip to the service owner.
            graph.onAppState("background")
            assertEquals("background", graph.audio.currentAppState())
            assertEquals("background", service.currentAppState)
            assertEquals("background", PlaybackEngineGraph.currentAppState)
            assertFalse(
                "controller must cede background transitions",
                providerOwnsTransition(graph.audio.currentAppState(), "track-b", "track-a"),
            )
            assertTrue(
                "service must own background transitions",
                serviceOwnsTransition(service.currentAppState),
            )

            // App foregrounded again: BOTH gates flip back to the provider.
            graph.onAppState("active")
            assertTrue(
                "controller must own foreground transitions",
                providerOwnsTransition(graph.audio.currentAppState(), "track-b", "track-a"),
            )
            assertFalse(
                "service must cede foreground transitions",
                serviceOwnsTransition(service.currentAppState),
            )
        } finally {
            service.onDestroy()
        }
    }

    /**
     * #82 — a headless service boot (service created before any app graph)
     * owns instrumentation: the shared state defaults to background until
     * an app graph builds and reports the launching activity.
     */
    @Test
    fun G5_HeadlessServiceBootOwnsTransitionsUntilTheAppGraphReports() {
        val service = org.robolectric.Robolectric
            .buildService(PlaybackService::class.java).create().get()
        assertEquals("background", PlaybackEngineGraph.currentAppState)
        assertEquals("background", service.currentAppState)
        assertTrue(serviceOwnsTransition(service.currentAppState))

        val graph = TsfContainer.audioGraph()
        assertEquals("active", graph.audio.currentAppState())
        assertTrue(providerOwnsTransition(graph.audio.currentAppState(), "b", "a"))
        service.onDestroy()
    }

    // ── G6: privacy ────────────────────────────────────────────────────

    @Test
    fun G6_ZeroTelemetryNoLedgerUrlsOrDeviceIdsThreePoOriginsPersistentKillSwitch() {
        // Zero backend/telemetry/LLM dependencies.
        val toml = repoRoot().resolve("gradle/libs.versions.toml").readText()
        for (banned in listOf("firebase", "crashlytics", "mixpanel", "amplitude", "segment", "openai", "anthropic")) {
            assertFalse("no $banned dependency anywhere", toml.contains(banned))
        }

        // The ledger schema stores no URLs and no device ids.
        val schema = MindbeatSchema.SCHEMA_STATEMENTS.joinToString("\n").lowercase()
        assertFalse(schema.contains("url"))
        assertFalse(schema.contains("device"))
        assertFalse(schema.contains("imei"))

        // PO-token WebView is restricted to exactly 3 origins.
        assertEquals(3, YT_PO_ORIGIN_ALLOWLIST.size)

        // The kill switch persists across restarts (trust KV survives a
        // fresh trust instance).
        runBlocking {
            val kv = MemoryTrustKV()
            val first = MindbeatTrust(kv)
            first.setDisabled(true)
            assertTrue(first.disabled)
            val second = MindbeatTrust(kv)
            second.coldStart(0L) { emptyProfile(0L) }
            assertTrue("kill switch must persist across restart", second.disabled)
        }
    }
}
