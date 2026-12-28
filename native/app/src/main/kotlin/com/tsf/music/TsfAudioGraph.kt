package com.tsf.music

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import androidx.media3.common.PlaybackException
import com.tsf.music.core.audio.ControllerPlatform
import com.tsf.music.core.audio.CrossfadeEngine
import com.tsf.music.core.audio.FocusMode
import com.tsf.music.core.audio.HttpImagePrefetcher
import com.tsf.music.core.audio.HttpRangeFetcher
import com.tsf.music.core.audio.ImagePrewarmManager
import com.tsf.music.core.audio.KvPlaybackLibraryStore
import com.tsf.music.core.audio.Media3EngineEvents
import com.tsf.music.core.audio.Media3PlaybackEngine
import com.tsf.music.core.audio.NetworkKindState
import com.tsf.music.core.audio.NetworkPlaybackResolver
import com.tsf.music.core.audio.PlayableBuilder
import com.tsf.music.core.audio.PlaybackController
import com.tsf.music.core.audio.PlaybackEngineGraph
import com.tsf.music.core.audio.PlaybackRateController
import com.tsf.music.core.audio.PlaybackService
import com.tsf.music.core.audio.PlaybackStreamResolver
import com.tsf.music.core.audio.PrefsDownloadIndex
import com.tsf.music.core.audio.PrefsRawKeyValueStore
import com.tsf.music.core.audio.PrewarmManager
import com.tsf.music.core.audio.PrewarmResolver
import com.tsf.music.core.audio.QueuePersistenceDeps
import com.tsf.music.core.audio.QueueSaver
import com.tsf.music.core.audio.RawKeyValueStore
import com.tsf.music.core.audio.SleepTimer
import com.tsf.music.core.audio.SmartVolumeController
import com.tsf.music.core.audio.VolumeBus
import com.tsf.music.core.audio.freshNetworkKind
import com.tsf.music.core.audio.networkPrewarmResolver
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.refreshNetworkKind
import com.tsf.music.feature.core.PlayerController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shipped prewarm ladder (#35/D43): SAAVN prewarm must route through
 * `rescueSaavn`/`SaavnRescue` so it shares the resolver's session negative
 * cache and parks the fresh provider row for `PlayableBuilder` metadata merge.
 */
internal fun shippedPrewarmResolver(resolver: PlaybackStreamResolver): PrewarmResolver =
    networkPrewarmResolver(resolver)

/**
 * Shipped Focus Mode (D36/#41): the timer is ticked by the app graph ticker
 * rather than its own auto-ticker so one audio-graph clock owns transport,
 * focus fade and phase transitions.
 */
internal fun createShippedFocusMode(
    bus: VolumeBus,
    pause: suspend () -> Unit,
    play: suspend () -> Unit,
    hapticPulse: suspend () -> Unit,
    scope: CoroutineScope,
    now: () -> Long = { System.currentTimeMillis() },
): FocusMode = FocusMode(
    bus = bus,
    pause = pause,
    play = play,
    hapticPulse = hapticPulse,
    now = now,
    scope = scope,
    autoTick = false,
)

/** Real Android haptic pulse for Focus phase ends (#41/D36). */
internal fun pulseFocusHaptic(app: Context) {
    val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        app.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
    if (vibrator?.hasVibrator() != true) return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        vibrator.vibrate(VibrationEffect.createOneShot(30L, VibrationEffect.DEFAULT_AMPLITUDE))
    } else {
        @Suppress("DEPRECATION")
        vibrator.vibrate(30L)
    }
}

/**
 * #37/#81 — ensures the real `MediaSessionService` (foreground media
 * playback) is running so the session, media notification and lock-screen
 * transport exist before first play.
 *
 * A plain [Context.startService] is used deliberately: the app is in
 * the foreground when this runs (activity/graph build), so a regular
 * service start is permitted, and Media3 promotes the service to the
 * FOREGROUND itself — through the media notification — exactly when
 * playback begins. `startForegroundService` on an idle launch instead arms
 * the foreground-service start timeout that Media3 only discharges once a
 * notification must show; an idle player (empty timeline, never prepared)
 * shows no notification under Media3 1.11.1's
 * `showNotificationForIdlePlayerMode = AFTER_STOP_OR_ERROR`, so Android
 * raises `ForegroundServiceDidNotStartInTimeException` (ANR/crash) roughly
 * ten seconds into every fresh launch. Plain-start keeps the session and
 * lock-screen transport live while idle without arming that timeout.
 * Safe to call repeatedly; the service is per-process and idempotent.
 */
internal fun startPlaybackService(app: Context) {
    try {
        val intent = Intent(app, PlaybackService::class.java)
        // Plain Service.startService (the app is in the foreground here);
        // ContextCompat has no non-foreground start helper, and
        // startForegroundService must not be used (see KDoc above).
        app.startService(intent)
    } catch (t: Throwable) {
        // Background-execution restrictions (e.g. backgrounded app relaunch
        // edge) must never break playback itself.
        NetworkRuntime.bestEffortFailure("app.playback.service.start", t)
    }
}

/**
 * #126: notifies the app cache after a SharedPreferences-backed library write
 * (favorites / recents / play counts) so the warmed repository snapshot stays
 * coherent without any main-thread store read.
 */
private class NotifyingRawKeyValueStore(
    private val delegate: RawKeyValueStore,
    private val onWrite: suspend (String) -> Unit,
) : RawKeyValueStore {
    override suspend fun getRaw(key: String): String? = delegate.getRaw(key)

    override suspend fun setRaw(key: String, value: String) {
        delegate.setRaw(key, value)
        onWrite(key)
    }
}

/**
 * Wave 7 (#17) real audio graph constructed from `:core:audio` production
 * components (mirrors `PlaybackService.onCreate`): Media3 dual-ExoPlayer
 * engine, network stream resolver, SharedPreferences-backed library/queue
 * persistence, prewarmers, volume bus, smart volume, crossfade, rate and the
 * sleep timer. Nothing here is an in-memory test double.
 *
 * #37 — the engine is the process-shared [PlaybackEngineGraph] instance, so
 * the MediaSession built by the background `PlaybackService` wraps the same
 * transport this graph drives: foreground media notification, lock-screen
 * controls and the service-side radio/heartbeat logic observe real
 * playback. The engine's event hub fans callbacks out to both the
 * in-process controller mirror and the service logic. The graph also starts
 * the real `PlaybackService` (foreground media playback) so its session is
 * live before the first note, and surfaces the POST_NOTIFICATIONS request
 * through [TsfContainer.postNotificationsRequester].
 */
class TsfAudioGraph(
    val engine: Media3PlaybackEngine,
    val audio: PlaybackController,
    val sleep: SleepTimer,
    val focus: FocusMode,
    val bus: VolumeBus,
    val scope: CoroutineScope,
    val player: PlayerController,
    val mindbeatRuntime: TsfMindbeatRuntime,
    /** Shipped off-Main boot chain; exposed for deterministic integration awaits. */
    internal val bootJob: Job,
) {
    fun onAppState(newState: String) {
        // #82 — foreground/background is written to the ONE process-wide
        // app-state holder that BOTH the in-process controller ownership
        // gate and the service-side logic ownership gate read, so exactly
        // one side instruments each track transition (G5 single-owner).
        PlaybackEngineGraph.currentAppState = newState
        scope.launch {
            try {
                audio.onAppStateChanged(newState)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.player.appState", t)
            }
        }
    }

    companion object {
        fun build(
            app: Context,
            store: TsfStore,
            vibeActions: TsfVibeActions? = null,
            onLibraryWrite: suspend (String) -> Unit = {},
        ): TsfAudioGraph {
            val prefs = app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
            val rawKv: RawKeyValueStore = PrefsRawKeyValueStore(prefs)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            // #132: prewarm/range resolution runs off Main so artwork/range
            // network reads never hit NetworkOnMainThreadException or block UI.
            val prewarmScope = CoroutineScope(scope.coroutineContext + Dispatchers.IO)
            // #37 — one engine per process, shared with the MediaSessionService.
            val engine = PlaybackEngineGraph.acquireEngine(app)
            val resolver = NetworkPlaybackResolver()
            val library = KvPlaybackLibraryStore(NotifyingRawKeyValueStore(rawKv, onLibraryWrite))
            val downloadIndex = PrefsDownloadIndex(prefs)

            // #126: PrewarmManager/ImagePrewarmManager invoke this gate
            // synchronously on the caller (Main) thread. Read the process-wide
            // cache hydrated off-Main at boot and kept in sync on toggle
            // instead of touching the SharedPreferences-backed store here.
            val dataSaver = { NetworkRuntime.dataSaverActive }
            // A47/F3: every gate reads a fresh, throttled probe of the
            // installed network-state provider (never a boot-time snapshot).
            val networkKind = { freshNetworkKind() }
            val prewarm = PrewarmManager(
                defaultResolver = shippedPrewarmResolver(resolver),
                dataSaverActive = dataSaver,
                networkKind = networkKind,
                rangeFetcher = HttpRangeFetcher,
                scope = prewarmScope,
            )
            val networkState = NetworkKindState(
                fetch = {
                    refreshNetworkKind(force = false)
                    freshNetworkKind()
                },
                fresh = { freshNetworkKind() },
            )
            val imagePrewarm = ImagePrewarmManager(
                dataSaverActive = dataSaver,
                networkState = networkState,
                prefetcher = HttpImagePrefetcher,
                scope = prewarmScope,
            )
            val bus = VolumeBus { volume -> engine.applyBusVolume(volume) }
            val smartVolume = SmartVolumeController(
                bus = bus,
                getPersisted = { withContext(Dispatchers.IO) { store.getSmartVolume() } },
                persist = { on -> withContext(Dispatchers.IO) { store.setSmartVolume(on) } },
            )
            val crossfade = CrossfadeEngine(
                bus = bus,
                persist = { seconds ->
                    withContext(Dispatchers.IO) { store.setCrossfadeSeconds(seconds) }
                },
            )
            val rate = PlaybackRateController(
                store = rawKv,
                applyRate = { r -> engine.setRate(r) },
            )
            val queueDeps = object : QueuePersistenceDeps {
                override suspend fun getRaw(key: String): String? = rawKv.getRaw(key)

                override suspend fun setRaw(key: String, value: String) = rawKv.setRaw(key, value)

                override fun now(): Long = System.currentTimeMillis()
            }
            val queueSaver = QueueSaver(deps = queueDeps, scope = scope)
            val builder = PlayableBuilder(resolver, prewarm, downloadIndex)
            val platform = ControllerPlatform(
                apiLevel = Build.VERSION.SDK_INT,
                requestNotificationPermission = {
                    // #37 — real POST_NOTIFICATIONS runtime request installed
                    // by MainActivity on API 33+; the controller asks once.
                    TsfContainer.postNotificationsRequester?.invoke()
                },
                toast = { message -> Toast.makeText(app, message, Toast.LENGTH_SHORT).show() },
            )

            val mindbeatRuntime = TsfMindbeat.get(app, store)
            // #82 — the app is launching; the controller owns transitions
            // until the activity reports otherwise.
            PlaybackEngineGraph.currentAppState = "active"
            val audio = PlaybackController(
                engine = engine,
                builder = builder,
                prewarm = prewarm,
                imagePrewarm = imagePrewarm,
                library = library,
                mindbeat = mindbeatRuntime.playback,
                queueSaver = queueSaver,
                queueDeps = queueDeps,
                bus = bus,
                smartVolume = smartVolume,
                crossfade = crossfade,
                rate = rate,
                replayGainDsp = engine,
                appState = { PlaybackEngineGraph.currentAppState },
                platform = platform,
                scope = scope,
            )
            val sleep = SleepTimer(
                bus = bus,
                pause = { if (audio.state.value.isPlaying) audio.togglePlay() },
                scope = scope,
            )
            val focus = createShippedFocusMode(
                bus = bus,
                pause = { if (audio.state.value.isPlaying) audio.togglePlay() },
                play = { if (!audio.state.value.isPlaying) audio.togglePlay() },
                hapticPulse = { pulseFocusHaptic(app) },
                scope = scope,
            )
            val player = TsfPlayerController(
                audio = audio,
                sleep = sleep,
                focus = focus,
                smartVolume = smartVolume,
                crossfade = crossfade,
                rate = rate,
                library = library,
                scope = scope,
                mindbeat = mindbeatRuntime.mindbeat,
                vibeActions = vibeActions ?: mindbeatRuntime.mindbeat?.let { TsfMindbeatVibeActions(it) },
            )

            fun launchLogged(stage: String, block: suspend () -> Unit): Job =
                scope.launch {
                    try {
                        block()
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        NetworkRuntime.bestEffortFailure(stage, t)
                    }
                }

            // #37 — the app graph joins the shared event hub (the service's
            // logic handlers join the same hub from the service side) and
            // starts the real MediaSessionService so the media notification,
            // lock-screen controls and service-side radio/heartbeat are live.
            val appEvents = object : Media3EngineEvents {
                override fun onPlaybackError(error: PlaybackException) {
                    NetworkRuntime.bestEffortFailure("app.playback.error", error)
                    launchLogged("app.playback.error.sync") { audio.refreshQueue() }
                }

                override fun onQueueEnded() {
                    // Service-side PlaybackServiceLogic.onQueueEnded refills
                    // endless radio rows into the same shared engine; the
                    // in-process mirror re-syncs after it.
                    launchLogged("app.playback.queueEnded") { audio.refreshQueue() }
                }

                override fun onActiveTrackChanged(track: Track?) {
                    launchLogged("app.playback.activeTrack") { audio.refreshQueue(instrument = true) }
                }

                override fun onProgress(positionMs: Long, durationMs: Long) {
                    audio.updateProgress(positionMs, durationMs)
                }
            }
            PlaybackEngineGraph.addHandler(appEvents)
            startPlaybackService(app)

            launchLogged("app.player.settings.smartVolume") { smartVolume.init() }
            launchLogged("app.player.settings.rate") { rate.initPlaybackRate() }
            val bootJob = launchLogged("app.player.boot") {
                // #126: complete the off-Main ledger init and persisted
                // settings reads before the controller boot calls
                // PlaybackMindbeat.init from the Main scope; ordering prevents
                // a Main-dispatched waiter pinning the core init mutex.
                withContext(Dispatchers.IO) { mindbeatRuntime.init() }
                val persistedCrossfade = withContext(Dispatchers.IO) { store.getCrossfadeSeconds() }
                crossfade.loadPersisted(persistedCrossfade)
                audio.boot()
            }
            launchLogged("app.player.active") { audio.onAppStateChanged("active") }
            scope.launch {
                while (isActive) {
                    delay(1_000L)
                    try {
                        // D36 Focus fade/phase transitions share the graph tick.
                        focus.focusTick(System.currentTimeMillis())
                        if (engine.state.value.queue.isNotEmpty()) {
                            engine.pollProgress()
                            audio.updateEngineState(engine.state.value)
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        NetworkRuntime.bestEffortFailure("app.player.tick", t)
                    }
                }
            }
            return TsfAudioGraph(engine, audio, sleep, focus, bus, scope, player, mindbeatRuntime, bootJob)
        }
    }
}
