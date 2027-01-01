package com.tsf.music.feature.core

import com.tsf.music.core.model.Track
import kotlinx.coroutines.flow.StateFlow

/** Focus Mode phase projected from the :core:audio FocusMode engine (D36). */
enum class PlayerFocusPhase { FOCUS, BREAK }

/**
 * F24 — player repeat cycle mirrors the shipped TS `off → queue → track → off`
 * order (`src/player/PlayerProvider.tsx`). `QUEUE` is repeat-all; `TRACK` also
 * renders the repeat-one dot.
 */
enum class PlayerRepeatMode {
    OFF,
    QUEUE,
    TRACK;

    fun next(): PlayerRepeatMode = when (this) {
        OFF -> QUEUE
        QUEUE -> TRACK
        TRACK -> OFF
    }

    val active: Boolean get() = this != OFF
    val isRepeatOne: Boolean get() = this == TRACK
}

/** Live session vibe readout shown by the player strip. */
data class PlayerVibe(
    val vibe: String = "WARMUP",
    val energy: Double = 0.0,
    val listens: Int = 0,
)

/** Wire vibe states → listener-facing broadsheet labels (Task 28). */
object PlayerVibeSpec {
    val LABELS: Map<String, String> = mapOf(
        "WARMUP" to "WARMING UP",
        "FLOW" to "IN FLOW",
        "PEAK" to "PEAK",
        "WIND_DOWN" to "WINDING DOWN",
        "SKIP_STORM" to "NOT FEELING IT",
        "EXPLORING" to "EXPLORING",
    )

    val COLD: PlayerVibe = PlayerVibe()

    fun label(vibe: String): String = LABELS[vibe] ?: vibe
}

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
    val repeatMode: PlayerRepeatMode = PlayerRepeatMode.OFF,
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
    /** #120: Surprise Me in-flight latch (disables double taps / shows PICKING…). */
    val surpriseBusy: Boolean = false,
    /** #120: latest one-shot Surprise Me feedback copy for the toast host. */
    val surpriseNotice: String? = null,
    /** #120: monotonically increasing event id so identical notices re-toast. */
    val surpriseNoticeSeq: Long = 0L,
) {
    /** F24 compatibility projection: the dot shows only for repeat-one (`TRACK`). */
    val repeatOne: Boolean get() = repeatMode.isRepeatOne
}

/**
 * #119 — raw LRCLIB payload pair for the active player track. Plain lyrics
 * drive the 3-line excerpt; synced LRC drives the SingAlong card. Both null
 * (or an LRC-stamp-only file with no timed lines) is the honest terminal
 * miss that the Player card retries on tap.
 */
data class PlayerTrackLyrics(
    val plainLyrics: String? = null,
    val syncedLrc: String? = null,
)

private val LRC_LINE_PREFIX = Regex("^(?:\\s*\\[[^\\]]*\\])+\\s*")

/**
 * #119 — port of `src/screens/PlayerScreen.tsx` excerpt derivation: strip
 * leading LRC stamps, drop blank and stamp-only lines, keep at most
 * [maxLines] lines joined with newlines. Null when nothing remains.
 */
fun lyricsExcerptFromPlain(raw: String?, maxLines: Int = 3): String? {
    if (raw.isNullOrBlank()) return null
    val lines = raw.split(Regex("\\r?\\n"))
        .map { it.replace(LRC_LINE_PREFIX, "").trim() }
        .filter { it.isNotEmpty() && !it.startsWith("[") }
    if (lines.isEmpty()) return null
    return lines.take(maxLines.coerceAtLeast(0)).joinToString("\n").ifBlank { null }
}

interface PlayerController {
    val state: StateFlow<PlayerUiState>

    fun playQueue(tracks: List<Track>, startIndex: Int = 0)
    fun togglePlay()
    fun next()
    fun prev()
    fun seekTo(positionMs: Long)
    fun toggleLike(track: Track)
    fun toggleShuffle()
    fun cycleRepeat()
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

    /**
     * #34 — real queue intelligence actions. The shipped controller routes
     * these through the MINDBEAT facade into the `:core:audio` queue engine
     * (vibe shift inserts fresh picks after the active row, vibe sort
     * re-orders the upcoming rows by proxy-feature energy, surprise me
     * jumps to a fresh pick). Default implementations are honest no-ops so
     * preview/demo controllers do not fake intelligence.
     */
    fun vibeShiftQueue() {}
    fun optimizeQueueByVibe() {}
    fun surpriseMe() {}

    /**
     * #34 — real proxy-feature energy estimate for the player meter (tier
     * 0..3 feature chain). Null keeps the screen's honest default instead of
     * a fabricated hash-based number.
     */
    fun energyFor(track: Track): Double? = null

    /**
     * #107 — live MINDBEAT session readout for the player vibe strip.
     * Default is the honest cold session (WARMUP / E 0% / 0 listens).
     */
    fun sessionReadout(): PlayerVibe = PlayerVibeSpec.COLD
}
