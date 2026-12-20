package com.tsf.music.core.audio

import kotlin.math.max
import kotlin.math.min

/**
 * ReplayGain pure core — exact port of `src/player/replayGain.ts`.
 * gain(dB) = -14 LUFS − loudness, clamped ±6 dB; missing/NaN/∞ ⇒ 0 dB
 * exactly ⇒ factor 1.0 (honest no-op). Album mode normalizes the whole
 * record uniformly from the mean of rows that carry finite loudness.
 */

data class GainTrackInput(val loudness: Double? = null)

fun computeGain(track: GainTrackInput): Double = computeGain(track.loudness)

fun computeGain(loudness: Double?): Double {
    if (loudness == null || !loudness.isFinite()) return 0.0
    val raw = ReplayGainTuning.TARGET_LUFS - loudness
    return max(-ReplayGainTuning.MAX_CUT_DB, min(ReplayGainTuning.MAX_BOOST_DB, raw))
}

fun gainToLinear(db: Double): Double {
    if (!db.isFinite()) return 1.0
    return Math.pow(10.0, db / 20.0)
}

fun replayGainFactor(loudness: Double?): Double = gainToLinear(computeGain(loudness))

fun replayGainFactor(track: GainTrackInput): Double = gainToLinear(computeGain(track))

fun computeAlbumGain(loudnesses: List<Double?>): Double {
    val present = loudnesses.filter { it != null && it.isFinite() }.map { it!! }
    if (present.isEmpty()) return 0.0
    val albumLufs = present.sum() / present.size
    val raw = ReplayGainTuning.TARGET_LUFS - albumLufs
    return max(-ReplayGainTuning.MAX_CUT_DB, min(ReplayGainTuning.MAX_BOOST_DB, raw))
}

fun isSingleAlbumQueue(activeAlbum: String?, queueAlbums: List<String?>): Boolean {
    if (queueAlbums.size < 2) return false
    val album = (activeAlbum ?: "").trim().lowercase()
    if (album.isEmpty()) return false
    return queueAlbums.all { (it ?: "").trim().lowercase() == album }
}

fun isSingleAlbumQueue(active: com.tsf.music.core.model.Track?, queue: List<com.tsf.music.core.model.Track>): Boolean {
    if (active == null) return false
    return isSingleAlbumQueue(active.album, queue.map { it.album })
}

fun applyReplayGainForTrack(
    loudness: Double?,
    bus: VolumeBus,
): Double {
    val f = replayGainFactor(loudness)
    bus.setReplayGainFactor(f)
    return f
}

fun applyAlbumGainForTracks(
    loudnesses: List<Double?>,
    bus: VolumeBus,
): Double {
    val f = gainToLinear(computeAlbumGain(loudnesses))
    bus.setReplayGainFactor(f)
    return f
}
