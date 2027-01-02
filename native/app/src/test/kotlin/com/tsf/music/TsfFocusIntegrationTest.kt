package com.tsf.music

import com.tsf.music.core.audio.ControllerPlatform
import com.tsf.music.core.audio.CrossfadeEngine
import com.tsf.music.core.audio.EngineState
import com.tsf.music.core.audio.FadeOwner
import com.tsf.music.core.audio.ImagePrewarmManager
import com.tsf.music.core.audio.KvPlaybackLibraryStore
import com.tsf.music.core.audio.MemoryDownloadIndex
import com.tsf.music.core.audio.MemoryRawKeyValueStore
import com.tsf.music.core.audio.NetworkPlaybackResolver
import com.tsf.music.core.audio.NullPlaybackMindbeat
import com.tsf.music.core.audio.PlayableBuilder
import com.tsf.music.core.audio.PlaybackController
import com.tsf.music.core.audio.PlaybackEngine
import com.tsf.music.core.audio.PlaybackRateController
import com.tsf.music.core.audio.PrewarmManager
import com.tsf.music.core.audio.QueuePersistenceDeps
import com.tsf.music.core.audio.QueueSaver
import com.tsf.music.core.audio.RepeatMode
import com.tsf.music.core.audio.SleepTimer
import com.tsf.music.core.audio.SmartVolumeController
import com.tsf.music.core.audio.VolumeBus
import com.tsf.music.core.mindbeat.CatalogApi
import com.tsf.music.core.mindbeat.MemoryLedgerStore
import com.tsf.music.core.mindbeat.Mindbeat
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.feature.core.PlayerFocusPhase
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #41 / D36 shipped Focus Mode wiring: the production audio graph instantiates
 * the `:core:audio` FocusMode and ticks it, and `TsfPlayerController` projects
 * its state while driving fade/pause/break/cancel through the real audio
 * controller + VolumeBus.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfFocusIntegrationTest {

    @Test
    fun shippedAudioGraphInstantiatesFocusModeAndProjectsFadeAndBreak() {
        val app = RuntimeEnvironment.getApplication()
        TsfContainer.init(app)
        val graph = TsfContainer.audioGraph()
        val controller = graph.player

        // #179: TsfPlayerController.armFocus now resolves Mindbeat focusPicks
        // before arming (TS ordering). Drive the shipped FocusMode directly
        // here so this fade/break/projection lock stays network-independent;
        // the controller's async ordering is locked below with fake catalogs.
        graph.focus.armFocus(15)
        val armed = controller.state.value
        assertEquals(PlayerFocusPhase.FOCUS, armed.focusPhase)
        assertEquals(15, armed.focusMinutes)
        assertNotNull(armed.focusEndAtMs)
        val endAt = armed.focusEndAtMs!!

        runBlocking { graph.focus.focusTick(endAt - 4_000L) }
        assertTrue(controller.state.value.focusFading)
        assertEquals(FadeOwner.FOCUS, graph.bus.activeFadeOwner())
        assertEquals(0.5, graph.bus.activeFadeFactor(), 1e-9)

        // Sleep outranks Focus, and Focus resumes ownership once sleep clears.
        graph.bus.setFadeFactor(FadeOwner.SLEEP, 0.2)
        assertEquals(FadeOwner.SLEEP, graph.bus.activeFadeOwner())
        graph.bus.clearFadeFactor(FadeOwner.SLEEP)
        assertEquals(FadeOwner.FOCUS, graph.bus.activeFadeOwner())

        runBlocking { graph.focus.focusTick(endAt) }
        assertEquals(PlayerFocusPhase.BREAK, controller.state.value.focusPhase)
        assertEquals(5, controller.state.value.focusMinutes)
        assertNull(graph.bus.activeFadeOwner())

        runBlocking { graph.focus.cancelFocus(false) }
        assertNull(controller.state.value.focusPhase)
        assertNull(controller.state.value.focusEndAtMs)
        assertNull(graph.bus.activeFadeOwner())
    }

    @Test
    fun shippedControllerDrivesFocusFadePauseBreakAndHonestCancel() = runBlocking {
        val engine = FocusFakeEngine()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val kv = MemoryRawKeyValueStore()
        val library = KvPlaybackLibraryStore(kv)
        val resolver = NetworkPlaybackResolver(
            fetchSongById = { null },
            resolveSyncUrl = { null },
        )
        val prewarm = PrewarmManager()
        val imagePrewarm = ImagePrewarmManager()
        val builder = PlayableBuilder(resolver, prewarm, MemoryDownloadIndex())
        var fakeNow = 1_000_000L
        val deps = object : QueuePersistenceDeps {
            override suspend fun getRaw(key: String): String? = kv.getRaw(key)
            override suspend fun setRaw(key: String, value: String) = kv.setRaw(key, value)
            override fun now(): Long = fakeNow
        }
        val queueSaver = QueueSaver(deps, scope)
        val bus = VolumeBus()
        val smartVolume = SmartVolumeController(bus = bus)
        val crossfade = CrossfadeEngine(bus = bus)
        val rate = PlaybackRateController(store = kv)
        val audio = PlaybackController(
            engine = engine,
            builder = builder,
            prewarm = prewarm,
            imagePrewarm = imagePrewarm,
            library = library,
            mindbeat = NullPlaybackMindbeat,
            queueSaver = queueSaver,
            queueDeps = deps,
            bus = bus,
            smartVolume = smartVolume,
            crossfade = crossfade,
            rate = rate,
            platform = ControllerPlatform(apiLevel = 34),
            scope = scope,
        )
        var hapticPulses = 0
        val focus = createShippedFocusMode(
            bus = bus,
            pause = { if (audio.state.value.isPlaying) audio.togglePlay() },
            play = { if (!audio.state.value.isPlaying) audio.togglePlay() },
            hapticPulse = { hapticPulses += 1 },
            scope = scope,
            now = { fakeNow },
        )
        val sleep = SleepTimer(bus = bus, pause = {}, scope = scope)
        val controller = TsfPlayerController(
            audio = audio,
            sleep = sleep,
            focus = focus,
            smartVolume = smartVolume,
            crossfade = crossfade,
            rate = rate,
            library = library,
            scope = scope,
        )

        val track = Track(
            id = "focus-local",
            title = "Focus Local",
            artist = "Test Artist",
            artwork = "https://art/focus.jpg",
            duration = 180.0,
            source = TrackSource.SAAVN,
            localUri = "file:///focus.mp3",
        )
        controller.playQueue(listOf(track), 0)
        assertTrue("engine must start playing", controller.state.value.isPlaying)
        assertEquals(1, engine.playCalls)

        controller.armFocus(25)
        val armed = controller.state.value
        assertEquals(PlayerFocusPhase.FOCUS, armed.focusPhase)
        assertEquals(25, armed.focusMinutes)
        assertEquals(fakeNow + 25L * 60_000L, armed.focusEndAtMs)

        // Final 8s: linear fade through the bus, owner FOCUS.
        fakeNow = armed.focusEndAtMs!! - 4_000L
        focus.focusTick(fakeNow)
        assertTrue(controller.state.value.focusFading)
        assertEquals(FadeOwner.FOCUS, bus.activeFadeOwner())
        assertEquals(0.5, bus.activeFadeFactor(), 1e-9)

        // Phase end: haptic + pause + fade released + 5-minute break.
        fakeNow = armed.focusEndAtMs!!
        focus.focusTick(fakeNow)
        assertEquals(1, hapticPulses)
        assertEquals(1, engine.pauseCalls)
        assertFalse(controller.state.value.isPlaying)
        assertEquals(PlayerFocusPhase.BREAK, controller.state.value.focusPhase)
        assertEquals(5, controller.state.value.focusMinutes)
        assertEquals(fakeNow + 5L * 60_000L, controller.state.value.focusEndAtMs)
        assertNull(bus.activeFadeOwner())

        // Skip break ends focus without spawning another pause.
        controller.skipFocusPhase()
        assertNull(controller.state.value.focusPhase)
        assertEquals(1, engine.pauseCalls)
        assertEquals(2, hapticPulses)
        assertNull(bus.activeFadeOwner())

        // Cancel while paused (and not playing at arm time) never resumes.
        val pausedCancelPlays = engine.playCalls
        controller.armFocus(15)
        fakeNow = controller.state.value.focusEndAtMs!! - 1_000L
        focus.focusTick(fakeNow)
        assertEquals(FadeOwner.FOCUS, bus.activeFadeOwner())
        controller.cancelFocus()
        assertFalse(controller.state.value.isPlaying)
        assertNull(controller.state.value.focusPhase)
        assertNull(bus.activeFadeOwner())
        assertEquals(pausedCancelPlays, engine.playCalls)

        // Arm while playing, let focus end (pause -> break), then cancel:
        // cancel resumes only when CURRENTLY playing (TS cancelFocus(isPlaying)),
        // so the break-time pause must stay paused and never re-arm playback.
        controller.togglePlay()
        assertTrue(controller.state.value.isPlaying)
        val playCallsBeforeArm = engine.playCalls
        controller.armFocus(15)
        fakeNow = controller.state.value.focusEndAtMs!! - 1_000L
        focus.focusTick(fakeNow)
        assertEquals(FadeOwner.FOCUS, bus.activeFadeOwner())
        fakeNow = controller.state.value.focusEndAtMs!!
        focus.focusTick(fakeNow)
        assertEquals(3, hapticPulses)
        assertEquals(2, engine.pauseCalls)
        assertFalse(controller.state.value.isPlaying)
        assertEquals(PlayerFocusPhase.BREAK, controller.state.value.focusPhase)
        assertNull(bus.activeFadeOwner())
        controller.cancelFocus()
        assertFalse("break-time cancel must not resume a paused player", controller.state.value.isPlaying)
        assertNull(controller.state.value.focusPhase)
        assertNull(bus.activeFadeOwner())
        assertEquals(playCallsBeforeArm, engine.playCalls)

        // Cancel mid-fade while currently playing keeps audio going (no extra play).
        controller.togglePlay()
        assertTrue(controller.state.value.isPlaying)
        val midFadePlayCalls = engine.playCalls
        controller.armFocus(15)
        fakeNow = controller.state.value.focusEndAtMs!! - 1_000L
        focus.focusTick(fakeNow)
        assertEquals(FadeOwner.FOCUS, bus.activeFadeOwner())
        controller.cancelFocus()
        assertTrue(controller.state.value.isPlaying)
        assertNull(controller.state.value.focusPhase)
        assertNull(bus.activeFadeOwner())
        assertEquals(midFadePlayCalls, engine.playCalls)
    }

    @Test
    fun armFocusQueuesMindbeatFocusPicksFromEmptyQueueAndHonorsKillSwitch() = runBlocking {
        val calmRows = listOf(
            Track(
                id = "calm-1",
                title = "Calm Morning",
                artist = "Calm Artist",
                artwork = "",
                duration = 180.0,
                source = TrackSource.SAAVN,
                localUri = "file:///calm-1.mp3",
            ),
            Track(
                id = "calm-2",
                title = "Calm Evening",
                artist = "Calm Artist",
                artwork = "",
                duration = 180.0,
                source = TrackSource.SAAVN,
                localUri = "file:///calm-2.mp3",
            ),
        )
        val catalog = object : CatalogApi {
            override suspend fun search(query: String, limit: Int): List<Track> =
                if (query.contains("lofi", ignoreCase = true)) calmRows.take(limit) else emptyList()

            override suspend fun artistTracks(artist: String, limit: Int): List<Track> = emptyList()

            override suspend fun trending(limit: Int): List<Track> = emptyList()
        }
        val mindbeat = Mindbeat(catalog = catalog, ledgerStore = MemoryLedgerStore())
        mindbeat.init()
        mindbeat.setOnboardingSeeds(listOf("Calm Artist"), listOf("lofi"))

        val engine = FocusFakeEngine()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val kv = MemoryRawKeyValueStore()
        val library = KvPlaybackLibraryStore(kv)
        val resolver = NetworkPlaybackResolver(
            fetchSongById = { null },
            resolveSyncUrl = { null },
        )
        val prewarm = PrewarmManager()
        val imagePrewarm = ImagePrewarmManager()
        val builder = PlayableBuilder(resolver, prewarm, MemoryDownloadIndex())
        val deps = object : QueuePersistenceDeps {
            override suspend fun getRaw(key: String): String? = kv.getRaw(key)
            override suspend fun setRaw(key: String, value: String) = kv.setRaw(key, value)
            override fun now(): Long = 1_000_000L
        }
        val queueSaver = QueueSaver(deps, scope)
        val bus = VolumeBus()
        val smartVolume = SmartVolumeController(bus = bus)
        val crossfade = CrossfadeEngine(bus = bus)
        val rate = PlaybackRateController(store = kv)
        val audio = PlaybackController(
            engine = engine,
            builder = builder,
            prewarm = prewarm,
            imagePrewarm = imagePrewarm,
            library = library,
            mindbeat = NullPlaybackMindbeat,
            queueSaver = queueSaver,
            queueDeps = deps,
            bus = bus,
            smartVolume = smartVolume,
            crossfade = crossfade,
            rate = rate,
            platform = ControllerPlatform(apiLevel = 34),
            scope = scope,
        )
        val focus = createShippedFocusMode(
            bus = bus,
            pause = { if (audio.state.value.isPlaying) audio.togglePlay() },
            play = { if (!audio.state.value.isPlaying) audio.togglePlay() },
            hapticPulse = {},
            scope = scope,
        )
        val sleep = SleepTimer(bus = bus, pause = {}, scope = scope)
        val controller = TsfPlayerController(
            audio = audio,
            sleep = sleep,
            focus = focus,
            smartVolume = smartVolume,
            crossfade = crossfade,
            rate = rate,
            library = library,
            scope = scope,
            mindbeat = mindbeat,
        )

        assertTrue("queue starts empty", controller.state.value.queue.isEmpty())
        controller.armFocus(15)
        assertEquals(PlayerFocusPhase.FOCUS, controller.state.value.focusPhase)
        assertEquals(listOf("calm-1", "calm-2"), controller.state.value.queue.map { it.id })
        assertTrue("focus picks must play on ai_playlist", controller.state.value.isPlaying)

        // Kill switch: focusPicks yields none, yet the timer still arms.
        controller.cancelFocus()
        mindbeat.setDisabled(true)
        val disabledHarness = run {
            val disabledEngine = FocusFakeEngine()
            val disabledScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val disabledKv = MemoryRawKeyValueStore()
            val disabledLibrary = KvPlaybackLibraryStore(disabledKv)
            val disabledBuilder = PlayableBuilder(resolver, prewarm, MemoryDownloadIndex())
            val disabledDeps = object : QueuePersistenceDeps {
                override suspend fun getRaw(key: String): String? = disabledKv.getRaw(key)
                override suspend fun setRaw(key: String, value: String) = disabledKv.setRaw(key, value)
                override fun now(): Long = 1_000_000L
            }
            val disabledBus = VolumeBus()
            val disabledSmart = SmartVolumeController(bus = disabledBus)
            val disabledCrossfade = CrossfadeEngine(bus = disabledBus)
            val disabledAudio = PlaybackController(
                engine = disabledEngine,
                builder = disabledBuilder,
                prewarm = prewarm,
                imagePrewarm = imagePrewarm,
                library = disabledLibrary,
                mindbeat = NullPlaybackMindbeat,
                queueSaver = QueueSaver(disabledDeps, disabledScope),
                queueDeps = disabledDeps,
                bus = disabledBus,
                smartVolume = disabledSmart,
                crossfade = disabledCrossfade,
                rate = PlaybackRateController(store = disabledKv),
                platform = ControllerPlatform(apiLevel = 34),
                scope = disabledScope,
            )
            val disabledFocus = createShippedFocusMode(
                bus = disabledBus,
                pause = { if (disabledAudio.state.value.isPlaying) disabledAudio.togglePlay() },
                play = { if (!disabledAudio.state.value.isPlaying) disabledAudio.togglePlay() },
                hapticPulse = {},
                scope = disabledScope,
            )
            disabledEngine to TsfPlayerController(
                audio = disabledAudio,
                sleep = SleepTimer(bus = disabledBus, pause = {}, scope = disabledScope),
                focus = disabledFocus,
                smartVolume = disabledSmart,
                crossfade = disabledCrossfade,
                rate = PlaybackRateController(store = disabledKv),
                library = disabledLibrary,
                scope = disabledScope,
                mindbeat = mindbeat,
            )
        }
        disabledHarness.second.armFocus(10)
        assertEquals(PlayerFocusPhase.FOCUS, disabledHarness.second.state.value.focusPhase)
        assertTrue("disabled facade must not queue focus picks", disabledHarness.second.state.value.queue.isEmpty())
        assertFalse(disabledHarness.second.state.value.isPlaying)
    }

    @Test
    fun armFocusResolvesAndQueuesPicksBeforeArmingWithReentryLatch() = runBlocking {
        val rows = calmTracks()
        val catalog = GatedCatalog(rows)
        val mindbeat = Mindbeat(catalog = catalog, ledgerStore = MemoryLedgerStore())
        mindbeat.init()
        var fakeNow = 1_000_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val harness = createFocusHarness(scope = scope, mindbeat = mindbeat, now = { fakeNow })
        val controller = harness.controller

        controller.armFocus(15)
        assertNull("timer must not arm before focus picks resolve", controller.state.value.focusPhase)
        assertNull(controller.state.value.focusEndAtMs)
        assertTrue("no queue before picks resolve", controller.state.value.queue.isEmpty())
        assertEquals(1, catalog.searchCalls.get())

        // A second tap while resolving is ignored (TS armingFocus latch).
        controller.armFocus(25)
        assertEquals("re-entry must not double-query", 1, catalog.searchCalls.get())

        // Elapsed pick-resolution time must not shorten the countdown.
        fakeNow = 1_006_000L
        catalog.gate.complete(Unit)
        val armed = controller.state.value
        assertEquals(PlayerFocusPhase.FOCUS, armed.focusPhase)
        assertEquals(15, armed.focusMinutes)
        assertEquals(fakeNow + 15L * 60_000L, armed.focusEndAtMs)
        assertEquals(rows.map { it.id }, armed.queue.map { it.id })
        assertTrue("focus picks must play on ai_playlist", armed.isPlaying)
        assertEquals(1, catalog.searchCalls.get())
    }

    @Test
    fun cancelFocusDuringPickResolutionSuppressesPendingQueueAndArm() = runBlocking {
        val catalog = GatedCatalog(calmTracks())
        val mindbeat = Mindbeat(catalog = catalog, ledgerStore = MemoryLedgerStore())
        mindbeat.init()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val harness = createFocusHarness(scope = scope, mindbeat = mindbeat)
        val controller = harness.controller
        val original = Track(
            id = "orig-1",
            title = "Original Song",
            artist = "Original Artist",
            artwork = "",
            duration = 180.0,
            source = TrackSource.SAAVN,
            localUri = "file:///orig-1.mp3",
        )
        controller.playQueue(listOf(original), 0)
        assertTrue(controller.state.value.isPlaying)
        val playCallsBeforeArm = harness.engine.playCalls

        controller.armFocus(15)
        assertNull(controller.state.value.focusPhase)
        controller.cancelFocus()
        catalog.gate.complete(Unit)

        assertNull("cancel mid-fetch must not arm the timer", controller.state.value.focusPhase)
        assertNull(controller.state.value.focusEndAtMs)
        assertEquals("original playback queue must stay untouched", listOf("orig-1"), controller.state.value.queue.map { it.id })
        assertEquals("orig-1", controller.state.value.active?.id)
        assertTrue("original playback keeps playing", controller.state.value.isPlaying)
        assertEquals("cancel mid-fetch must not toggle playback", playCallsBeforeArm, harness.engine.playCalls)
    }

    @Test
    fun skipFocusPhaseDuringPickResolutionSuppressesPendingQueueAndArm() = runBlocking {
        val catalog = GatedCatalog(calmTracks())
        val mindbeat = Mindbeat(catalog = catalog, ledgerStore = MemoryLedgerStore())
        mindbeat.init()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val harness = createFocusHarness(scope = scope, mindbeat = mindbeat)
        val controller = harness.controller
        val original = Track(
            id = "orig-1",
            title = "Original Song",
            artist = "Original Artist",
            artwork = "",
            duration = 180.0,
            source = TrackSource.SAAVN,
            localUri = "file:///orig-1.mp3",
        )
        controller.playQueue(listOf(original), 0)
        assertTrue(controller.state.value.isPlaying)
        val playCallsBeforeArm = harness.engine.playCalls

        controller.armFocus(15)
        assertNull(controller.state.value.focusPhase)
        controller.skipFocusPhase()
        catalog.gate.complete(Unit)

        assertNull("skip mid-fetch must not arm the timer", controller.state.value.focusPhase)
        assertNull(controller.state.value.focusEndAtMs)
        assertEquals("original playback queue must stay untouched", listOf("orig-1"), controller.state.value.queue.map { it.id })
        assertEquals("orig-1", controller.state.value.active?.id)
        assertTrue("original playback keeps playing", controller.state.value.isPlaying)
        assertEquals("skip mid-fetch must not toggle playback", playCallsBeforeArm, harness.engine.playCalls)
    }

    private fun calmTracks(): List<Track> = listOf(
        Track(
            id = "calm-1",
            title = "Calm Morning",
            artist = "Calm Artist",
            artwork = "",
            duration = 180.0,
            source = TrackSource.SAAVN,
            localUri = "file:///calm-1.mp3",
        ),
        Track(
            id = "calm-2",
            title = "Calm Evening",
            artist = "Calm Artist",
            artwork = "",
            duration = 180.0,
            source = TrackSource.SAAVN,
            localUri = "file:///calm-2.mp3",
        ),
    )

    private class GatedCatalog(private val rows: List<Track>) : CatalogApi {
        val gate = CompletableDeferred<Unit>()
        val searchCalls = AtomicInteger(0)

        override suspend fun search(query: String, limit: Int): List<Track> {
            searchCalls.incrementAndGet()
            gate.await()
            return rows.take(limit)
        }

        override suspend fun artistTracks(artist: String, limit: Int): List<Track> = emptyList()

        override suspend fun trending(limit: Int): List<Track> = emptyList()
    }

    private class FocusHarness(
        val controller: TsfPlayerController,
        val engine: FocusFakeEngine,
    )

    private fun createFocusHarness(
        scope: CoroutineScope,
        mindbeat: Mindbeat? = null,
        now: () -> Long = { 1_000_000L },
    ): FocusHarness {
        val engine = FocusFakeEngine()
        val kv = MemoryRawKeyValueStore()
        val library = KvPlaybackLibraryStore(kv)
        val resolver = NetworkPlaybackResolver(
            fetchSongById = { null },
            resolveSyncUrl = { null },
        )
        val prewarm = PrewarmManager()
        val imagePrewarm = ImagePrewarmManager()
        val builder = PlayableBuilder(resolver, prewarm, MemoryDownloadIndex())
        val deps = object : QueuePersistenceDeps {
            override suspend fun getRaw(key: String): String? = kv.getRaw(key)
            override suspend fun setRaw(key: String, value: String) = kv.setRaw(key, value)
            override fun now(): Long = now()
        }
        val bus = VolumeBus()
        val smartVolume = SmartVolumeController(bus = bus)
        val crossfade = CrossfadeEngine(bus = bus)
        val rate = PlaybackRateController(store = kv)
        val audio = PlaybackController(
            engine = engine,
            builder = builder,
            prewarm = prewarm,
            imagePrewarm = imagePrewarm,
            library = library,
            mindbeat = NullPlaybackMindbeat,
            queueSaver = QueueSaver(deps, scope),
            queueDeps = deps,
            bus = bus,
            smartVolume = smartVolume,
            crossfade = crossfade,
            rate = rate,
            platform = ControllerPlatform(apiLevel = 34),
            scope = scope,
        )
        val focus = createShippedFocusMode(
            bus = bus,
            pause = { if (audio.state.value.isPlaying) audio.togglePlay() },
            play = { if (!audio.state.value.isPlaying) audio.togglePlay() },
            hapticPulse = {},
            scope = scope,
            now = now,
        )
        val controller = TsfPlayerController(
            audio = audio,
            sleep = SleepTimer(bus = bus, pause = {}, scope = scope),
            focus = focus,
            smartVolume = smartVolume,
            crossfade = crossfade,
            rate = rate,
            library = library,
            scope = scope,
            mindbeat = mindbeat,
        )
        return FocusHarness(controller, engine)
    }

    private class FocusFakeEngine : PlaybackEngine {
        private val _state = MutableStateFlow(EngineState())
        override val state: StateFlow<EngineState> = _state
        private val queue = mutableListOf<Track>()
        private var activeIndex = -1
        private var isPlaying = false
        var playCalls = 0
        var pauseCalls = 0

        private fun sync() {
            _state.value = EngineState(
                queue = queue.toList(),
                activeIndex = activeIndex,
                activeId = queue.getOrNull(activeIndex)?.id,
                isPlaying = isPlaying,
                durationMs = queue.getOrNull(activeIndex)?.duration?.times(1000.0)?.toLong() ?: 0L,
            )
        }

        override suspend fun setup(): Result<Unit> = Result.success(Unit)

        override suspend fun setQueue(queue: List<Track>, startIndex: Int, startPositionMs: Long): Int {
            this.queue.clear()
            this.queue.addAll(queue)
            activeIndex = if (queue.isEmpty()) -1 else startIndex.coerceIn(0, queue.lastIndex)
            isPlaying = false
            sync()
            return queue.size
        }

        override suspend fun addToQueue(track: Track, index: Int): Boolean {
            queue.add(if (index < 0 || index >= queue.size) queue.size else index, track)
            if (activeIndex < 0) activeIndex = 0
            sync()
            return true
        }

        override suspend fun removeAt(index: Int): Boolean {
            if (index !in queue.indices) return false
            queue.removeAt(index)
            if (queue.isEmpty()) activeIndex = -1 else if (index < activeIndex) activeIndex -= 1
            sync()
            return true
        }

        override suspend fun getQueue(): List<Track> = queue.toList()

        override suspend fun getActiveIndex(): Int? = activeIndex.takeIf { it in queue.indices }

        override suspend fun getActiveTrack(): Track? = queue.getOrNull(activeIndex)

        override suspend fun getPositionMs(): Long = 0L

        override suspend fun getDurationMs(): Long =
            queue.getOrNull(activeIndex)?.duration?.times(1000.0)?.toLong() ?: 0L

        override suspend fun play() {
            playCalls += 1
            isPlaying = true
            sync()
        }

        override suspend fun pause() {
            pauseCalls += 1
            isPlaying = false
            sync()
        }

        override suspend fun skipToNext() {
            if (activeIndex + 1 < queue.size) activeIndex += 1
            sync()
        }

        override suspend fun skipToPrevious() {
            if (activeIndex > 0) activeIndex -= 1
            sync()
        }

        override suspend fun seekTo(positionMs: Long) = sync()

        override suspend fun setRate(rate: Double) = sync()

        override suspend fun setVolume(volume: Double) = sync()

        override suspend fun setRepeatMode(mode: RepeatMode) = sync()

        override suspend fun replaceCurrentAndPlay(track: Track, url: String): Boolean {
            if (activeIndex in queue.indices) {
                queue[activeIndex] = track.copy(streamUrl = url)
            } else {
                queue.add(track.copy(streamUrl = url))
                activeIndex = queue.lastIndex
            }
            isPlaying = true
            sync()
            return true
        }
    }
}
