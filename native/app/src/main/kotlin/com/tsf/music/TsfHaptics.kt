package com.tsf.music

import android.content.Context
import android.os.Build
import android.os.Vibrator
import android.os.VibratorManager
import com.tsf.music.core.audio.HapticAction
import com.tsf.music.core.audio.HapticGenreMode
import com.tsf.music.core.audio.HapticSink
import com.tsf.music.core.audio.HapticSpec
import com.tsf.music.core.audio.HapticTrackInput
import com.tsf.music.core.audio.HapticsRuntime
import com.tsf.music.core.audio.HapticsSettings
import com.tsf.music.core.audio.TempoClass
import com.tsf.music.core.audio.hapticEvent
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.core.PulseHapticsHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * D42 Android sink: VibratorManager (API 31+) / Vibrator with one-shot
 * VibrationEffect mapped from the engine's semantic [HapticSpec]. A device
 * without haptics hardware is an honest no-op.
 */
class AndroidHapticSink(context: Context) : HapticSink {
    private val appContext = context.applicationContext
    private val vibrator: Vibrator? by lazy(LazyThreadSafetyMode.NONE) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    override suspend fun fire(spec: HapticSpec) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        val durationMs = when (spec.kind) {
            "notification" -> 28L
            else -> when (spec.style) {
                "heavy" -> 32L
                "medium" -> 24L
                "light" -> 16L
                "soft" -> 12L
                else -> 18L
            }
        }
        val amplitude = when (spec.kind) {
            "notification" -> if (spec.style == "success") 160 else 120
            else -> when (spec.style) {
                "heavy" -> 255
                "medium" -> 200
                "light" -> 140
                "soft" -> 90
                else -> 160
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            v.vibrate(VibrationEffectFactory.oneShot(durationMs, amplitude))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(durationMs)
        }
    }
}

private object VibrationEffectFactory {
    fun oneShot(durationMs: Long, amplitude: Int): android.os.VibrationEffect =
        android.os.VibrationEffect.createOneShot(durationMs, amplitude)
}

/**
 * Shipped D42 haptics runtime: persists the settings to [TsfStore], opens the
 * hydration gate only after both settings land, and dispatches UI-thread
 * events through [HapticSink]. The playback service never touches this class
 * (battery law).
 */
class TsfHapticsRuntime(
    private val store: TsfStore,
    private val sink: HapticSink,
    private val scope: CoroutineScope,
    private val tempoOf: (Track) -> TempoClass = { TempoClass.MID },
) : PulseHapticsHost {
    private val _reducedHaptics = MutableStateFlow(false)
    private val _genreMode = MutableStateFlow(HapticGenreMode.AUTO)
    override val reducedHaptics: StateFlow<Boolean> = _reducedHaptics
    override val genreMode: StateFlow<HapticGenreMode> = _genreMode
    // #126: settings writes are SharedPreferences-backed. A single-flight IO
    // child scope keeps them ordered and off the Main thread while the UI
    // state updates synchronously for immediate pill feedback.
    private val persistScope = CoroutineScope(scope.coroutineContext + Dispatchers.IO.limitedParallelism(1))

    @Volatile private var hydrated = false
    private var beatTrackId: String? = null
    private var lastBeatIndex: Int = -1

    private fun persist(stage: String, block: () -> Unit) {
        persistScope.launch {
            try {
                block()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure(stage, t)
            }
        }
    }

    /** Reads both persisted settings, then opens the hydration gate. */
    @Synchronized
    fun hydrate() {
        _reducedHaptics.value = store.getReducedHaptics()
        _genreMode.value = HapticGenreMode.fromWire(store.getHapticGenreMode())
        hydrated = true
        HapticsRuntime.markHapticsHydrated()
    }

    @Synchronized
    override fun setReducedHaptics(reduced: Boolean) {
        _reducedHaptics.value = reduced
        persist("app.haptics.persist.reduced") { store.setReducedHaptics(reduced) }
    }

    @Synchronized
    override fun cycleGenreMode(): HapticGenreMode {
        val next = when (_genreMode.value) {
            HapticGenreMode.AUTO -> HapticGenreMode.UNIFORM
            HapticGenreMode.UNIFORM -> HapticGenreMode.OFF
            HapticGenreMode.OFF -> HapticGenreMode.AUTO
        }
        _genreMode.value = next
        persist("app.haptics.persist.genreMode") { store.setHapticGenreMode(next.wire) }
        return next
    }

    @Synchronized
    override fun resetBeatMemory(trackId: String?) {
        beatTrackId = trackId
        lastBeatIndex = -1
    }

    override fun fire(action: HapticAction, track: Track?, elapsedMs: Double) {
        val decision = synchronized(this) {
            val gateOpen = hydrated && HapticsRuntime.isHapticsHydrated()
            if (!gateOpen) return
            if (action == HapticAction.BEAT_TICK) {
                val id = track?.id
                if (id != beatTrackId) {
                    beatTrackId = id
                    lastBeatIndex = -1
                }
            }
            val settings = HapticsSettings(
                reducedHaptics = _reducedHaptics.value,
                lastBeatIndex = lastBeatIndex,
                genreMode = _genreMode.value,
            )
            val input = if (track == null) {
                HapticTrackInput()
            } else {
                HapticTrackInput(tempoClass = tempoOf(track), genre = track.genre)
            }
            val d = hapticEvent(action, input, elapsedMs, settings, hydrated = gateOpen)
            if (action == HapticAction.BEAT_TICK) {
                d?.beatIndex?.let { lastBeatIndex = it }
            }
            d
        } ?: return
        scope.launch { sink.fire(decision.spec) }
    }

    /**
     * D36/D42 — Focus phase-end pulse. TS `src/player/focus.ts` fires
     * `Haptics.notificationAsync(Success)`, which is the D42 decision table's
     * `notification` / `success` spec. Routed through [fire] so the hydration
     * gate (silent until the boot read settles) and the persisted
     * `reducedHaptics` switch ("nulls ALL") apply here too instead of a raw
     * vibrator bypass; BOOKMARK_SAVE is the table's success branch shared
     * with CRATE_GENERATE.
     */
    fun fireFocusPhaseEnd() {
        fire(HapticAction.BOOKMARK_SAVE, null, 0.0)
    }

    fun close() {
        scope.cancel()
    }
}
