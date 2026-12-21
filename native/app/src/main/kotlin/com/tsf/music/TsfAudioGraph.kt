package com.tsf.music

import android.content.Context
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
import com.tsf.music.core.audio.NetworkKind
import com.tsf.music.core.audio.NetworkKindState
import com.tsf.music.core.audio.NetworkPlaybackResolver
import com.tsf.music.core.audio.PlayableBuilder
import com.tsf.music.core.audio.PlaybackController
import com.tsf.music.core.audio.PlaybackRateController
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
import com.tsf.music.core.audio.networkPrewarmResolver
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.currentNetworkKind
import com.tsf.music.feature.core.PlayerController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
 * Wave 7 (#17) real audio graph constructed from `:core:audio` production
 * components (mirrors `PlaybackService.onCreate`): Media3 dual-ExoPlayer
 * engine, network stream resolver, SharedPreferences-backed library/queue
 * persistence, prewarmers, volume bus, smart volume, crossfade, rate and the
 * sleep timer. Nothing here is an in-memory test double.
 *
 * The Media3 engine is bridged to [PlaybackController] the same way the
 * background service bridges [com.tsf.music.core.audio.PlaybackServiceLogic]:
 * engine callbacks sync the queue/track and a 1 s ticker projects progress
 * and transport state into the controller.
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
) {
    fun onAppState(newState: String) {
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
        fun build(app: Context, store: TsfStore): TsfAudioGraph {
            val prefs = app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
            val rawKv: RawKeyValueStore = PrefsRawKeyValueStore(prefs)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val engine = Media3PlaybackEngine(app)
            val resolver = NetworkPlaybackResolver()
            val library = KvPlaybackLibraryStore(rawKv)
            val downloadIndex = PrefsDownloadIndex(prefs)

            val dataSaver = { store.getDataSaver() }
            val networkKind = { NetworkKind.fromWire(currentNetworkKind()) }
            val prewarm = PrewarmManager(
                defaultResolver = shippedPrewarmResolver(resolver),
                dataSaverActive = dataSaver,
                networkKind = networkKind,
                rangeFetcher = HttpRangeFetcher,
            )
            val networkState = NetworkKindState(fetch = { networkKind() })
            val imagePrewarm = ImagePrewarmManager(
                dataSaverActive = dataSaver,
                networkState = networkState,
                prefetcher = HttpImagePrefetcher,
            )
            val bus = VolumeBus { volume -> engine.applyBusVolume(volume) }
            val smartVolume = SmartVolumeController(
                bus = bus,
                getPersisted = { store.getSmartVolume() },
                persist = { on -> store.setSmartVolume(on) },
            )
            val crossfade = CrossfadeEngine(
                bus = bus,
                persist = { seconds -> store.setCrossfadeSeconds(seconds) },
            )
            crossfade.loadPersisted(store.getCrossfadeSeconds())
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
                toast = { message -> Toast.makeText(app, message, Toast.LENGTH_SHORT).show() },
            )

            val mindbeatRuntime = TsfMindbeat.get(app, store)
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
            )

            fun launchLogged(stage: String, block: suspend () -> Unit) {
                scope.launch {
                    try {
                        block()
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        NetworkRuntime.bestEffortFailure(stage, t)
                    }
                }
            }

            engine.events = object : Media3EngineEvents {
                override fun onPlaybackError(error: PlaybackException) {
                    NetworkRuntime.bestEffortFailure("app.playback.error", error)
                    launchLogged("app.playback.error.sync") { audio.refreshQueue() }
                }

                override fun onQueueEnded() {
                    launchLogged("app.playback.queueEnded") { audio.refreshQueue() }
                }

                override fun onActiveTrackChanged(track: Track?) {
                    launchLogged("app.playback.activeTrack") { audio.refreshQueue(instrument = true) }
                }

                override fun onProgress(positionMs: Long, durationMs: Long) {
                    audio.updateProgress(positionMs, durationMs)
                }
            }

            launchLogged("app.mindbeat.boot") { mindbeatRuntime.init() }
            launchLogged("app.player.settings.smartVolume") { smartVolume.init() }
            launchLogged("app.player.settings.rate") { rate.initPlaybackRate() }
            launchLogged("app.player.boot") { audio.boot() }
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
            return TsfAudioGraph(engine, audio, sleep, focus, bus, scope, player, mindbeatRuntime)
        }
    }
}
