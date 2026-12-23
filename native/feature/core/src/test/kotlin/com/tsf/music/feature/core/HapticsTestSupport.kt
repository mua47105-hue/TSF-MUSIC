package com.tsf.music.feature.core

import com.tsf.music.core.audio.HapticAction
import com.tsf.music.core.audio.HapticGenreMode
import com.tsf.music.core.model.Track
import kotlinx.coroutines.flow.StateFlow

/** Test host: delegates to the in-memory host and records call-site dispatches. */
class RecordingPulseHapticsHost : PulseHapticsHost {
    private val delegate = InMemoryPulseHapticsHost()

    override val reducedHaptics: StateFlow<Boolean> = delegate.reducedHaptics
    override val genreMode: StateFlow<HapticGenreMode> = delegate.genreMode

    val fired = mutableListOf<Fired>()
    val resetTracks = mutableListOf<String?>()

    data class Fired(
        val action: HapticAction,
        val track: Track?,
        val elapsedMs: Double,
    )

    override fun setReducedHaptics(reduced: Boolean) = delegate.setReducedHaptics(reduced)

    override fun cycleGenreMode(): HapticGenreMode = delegate.cycleGenreMode()

    override fun fire(action: HapticAction, track: Track?, elapsedMs: Double) {
        fired += Fired(action, track, elapsedMs)
        delegate.fire(action, track, elapsedMs)
    }

    override fun resetBeatMemory(trackId: String?) {
        resetTracks += trackId
        delegate.resetBeatMemory(trackId)
    }
}
