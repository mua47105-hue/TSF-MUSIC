package com.tsf.music.feature.core

import com.tsf.music.core.model.Track
import kotlinx.coroutines.flow.StateFlow

/** Focus Mode phase projected from the :core:audio FocusMode engine (D36). */
enum class PlayerFocusPhase { FOCUS, BREAK }

/**
 * UI-facing player contract owned by :feature:core. Every value is built from
 * stable :core:model types (`Track`), so screens stay decoupled from the audio
 * engine and tests can supply an honest in-memory fake controller.
 */
data class PlayerUiState(
    val queue: List<Track> = emptyList(),
    val active: Track? = null,
    /** Instant-tap optimistic plant shown while the stream URL resolves. */
    val optimistic: Track? = null,
    val isPlaying: Boolean = false,
    val loading: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffle: Boolean = false,
    val repeatOne: Boolean = false,
    val smartShuffle: Boolean = false,
    val autoplay: Boolean = true,
    val smartVolume: Boolean = false,
    val favorites: Set<String> = emptySet(),
    val sleepMinutes: Int? = null,
    val sleepEndAtMs: Long? = null,
    val focusPhase: PlayerFocusPhase? = null,
    val focusMinutes: Int? = null,
    val focusEndAtMs: Long? = null,
    val focusFading: Boolean = false,
    val playbackRate: Double = 1.0,
    val crossfadeSeconds: Int = 0,
)

interface PlayerController {
    val state: StateFlow<PlayerUiState>

    fun playQueue(tracks: List<Track>, startIndex: Int = 0)
    fun togglePlay()
    fun next()
    fun prev()
    fun seekTo(positionMs: Long)
    fun toggleLike(track: Track)
    fun toggleShuffle()
    fun toggleRepeatOne()
    fun removeFromQueue(trackId: String)
    fun setSmartShuffle(enabled: Boolean)
    fun setAutoplay(enabled: Boolean)
    fun setSmartVolume(enabled: Boolean)
    fun armSleepTimer(minutes: Int?)
    fun armFocus(minutes: Int)
    fun cancelFocus()
    fun skipFocusPhase()
    fun setPlaybackRate(rate: Double)
    fun setCrossfadeSeconds(seconds: Int)
}
