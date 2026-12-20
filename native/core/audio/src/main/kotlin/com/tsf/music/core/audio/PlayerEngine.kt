package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import kotlinx.coroutines.flow.StateFlow

/**
 * Engine abstraction for the Media3 player stack. All controller logic
 * (D1–D19, D21, D26, D28) is testable against this seam; the production
 * implementation is [Media3PlaybackEngine] (dual ExoPlayer + MediaSession).
 */

enum class PlaybackCapability { PLAY, PAUSE, SKIP_TO_NEXT, SKIP_TO_PREVIOUS, SEEK_TO }

enum class RepeatMode(val wire: String) {
    OFF("off"),
    QUEUE("queue"),
    TRACK("track");

    fun next(): RepeatMode = when (this) {
        OFF -> QUEUE
        QUEUE -> TRACK
        TRACK -> OFF
    }
}

data class EngineState(
    val queue: List<Track> = emptyList(),
    val activeIndex: Int = -1,
    val activeId: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val rate: Double = 1.0,
    val volume: Double = 1.0,
)

interface PlaybackEngine {
    val state: StateFlow<EngineState>

    suspend fun setup(): Result<Unit>

    /** Replaces the queue and returns how many rows actually entered the engine. */
    suspend fun setQueue(queue: List<Track>, startIndex: Int, startPositionMs: Long = 0L): Int

    suspend fun addToQueue(track: Track, index: Int): Boolean
    suspend fun removeAt(index: Int): Boolean
    suspend fun getQueue(): List<Track>
    suspend fun getActiveIndex(): Int?
    suspend fun getActiveTrack(): Track?
    suspend fun getPositionMs(): Long
    suspend fun getDurationMs(): Long

    suspend fun play()
    suspend fun pause()
    suspend fun skipToNext()
    suspend fun skipToPrevious()
    suspend fun seekTo(positionMs: Long)
    suspend fun setRate(rate: Double)
    suspend fun setVolume(volume: Double)
    suspend fun setRepeatMode(mode: RepeatMode)
    suspend fun replaceCurrentAndPlay(track: Track, url: String): Boolean
}

/** Pure helper replicating the TS engine state when a row is dropped. */
fun List<Track>.ids(): List<String> = map { it.id }
