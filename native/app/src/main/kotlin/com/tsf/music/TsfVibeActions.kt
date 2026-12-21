package com.tsf.music

import com.tsf.music.core.mindbeat.Mindbeat
import com.tsf.music.core.model.Track

/**
 * #34 — MINDBEAT queue-intelligence seam consumed by the shipped
 * [TsfPlayerController]. The default production implementation routes every
 * call through the real [Mindbeat] facade; tests substitute deterministic
 * fakes. Splitting the seam keeps the controller unit-testable without
 * faking the 1000-line facade class.
 */
interface TsfVibeActions {
    /** Fresh picks around the current vibe (facade `vibeShift`). */
    suspend fun vibeShift(seed: Track?, excludeIds: Set<String>): List<Track>

    /** One exploration pick outside the top genres (facade `surprisePick`). */
    suspend fun surprisePick(excludeIds: List<String>): Track?

    /** Tier 0..3 proxy-feature energy estimate for the player meter. */
    fun energyFor(track: Track): Double?
}

/** Real production seam over the process-wide MINDBEAT facade. */
class TsfMindbeatVibeActions(private val mindbeat: Mindbeat) : TsfVibeActions {
    override suspend fun vibeShift(seed: Track?, excludeIds: Set<String>): List<Track> =
        mindbeat.vibeShift(seed, excludeIds)

    override suspend fun surprisePick(excludeIds: List<String>): Track? =
        mindbeat.surprisePick(excludeIds)

    override fun energyFor(track: Track): Double? = try {
        mindbeat.featuresForTrack(track.artist, track.title, track.album).energy
    } catch (t: Throwable) {
        if (t is kotlinx.coroutines.CancellationException) throw t
        null
    }
}
