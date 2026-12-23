package com.tsf.music.feature.core

import com.tsf.music.core.audio.HapticAction
import com.tsf.music.core.audio.HapticGenreMode
import com.tsf.music.core.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * D42 host seam for haptics settings + choreography. `:app` implements this
 * over the persisted `TsfStore` settings, the hydration gate and the Android
 * `HapticSink`; previews/standalone tests use the honest in-memory fallback
 * (same persisted defaults, no vibration hardware).
 */
interface PulseHapticsHost {
    /** persisted reducedHaptics toggle (default false = full haptics) */
    val reducedHaptics: StateFlow<Boolean>

    /** persisted auto → uniform → off genre-aware beat mode (default auto) */
    val genreMode: StateFlow<HapticGenreMode>

    fun setReducedHaptics(reduced: Boolean)

    /** Cycles auto → uniform → off → auto, persists, and returns the new mode. */
    fun cycleGenreMode(): HapticGenreMode

    /**
     * Fires one D42 haptic decision through the host settings/gate/sink.
     * UI-thread only; the playback service never calls this.
     */
    fun fire(action: HapticAction, track: Track?, elapsedMs: Double = 0.0)

    /** Last-beat memory reset on active-track change. */
    fun resetBeatMemory(trackId: String?)
}

/** In-memory defaults for previews/tests; never vibrates. */
class InMemoryPulseHapticsHost : PulseHapticsHost {
    private val _reducedHaptics = MutableStateFlow(false)
    private val _genreMode = MutableStateFlow(HapticGenreMode.AUTO)
    override val reducedHaptics: StateFlow<Boolean> = _reducedHaptics
    override val genreMode: StateFlow<HapticGenreMode> = _genreMode

    override fun setReducedHaptics(reduced: Boolean) {
        _reducedHaptics.value = reduced
    }

    override fun cycleGenreMode(): HapticGenreMode {
        val next = when (_genreMode.value) {
            HapticGenreMode.AUTO -> HapticGenreMode.UNIFORM
            HapticGenreMode.UNIFORM -> HapticGenreMode.OFF
            HapticGenreMode.OFF -> HapticGenreMode.AUTO
        }
        _genreMode.value = next
        return next
    }

    override fun fire(action: HapticAction, track: Track?, elapsedMs: Double) = Unit

    override fun resetBeatMemory(trackId: String?) = Unit
}
