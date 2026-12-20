package com.tsf.music.core.mindbeat

import java.util.Locale

/**
 * The Proxy Feature Space (§6.4) — "Sonic Signal Synthesis", ported from
 * `src/ai/core/features.ts`.
 *
 * Priority chain: baked table (confidence 0.8, dataset) → artist prior
 * (0.7) → genre prior (0.5) → default (0.25) → title/album metadata rules
 * (+0.1 confidence, capped 0.95) → behavioral calibration (capped ±0.05
 * against ground-truth-ish dataset/lyric sources).
 */

private val DEFAULT_PRIOR = ArtistPrior(energy = 0.5, valence = 0.5, tempo = TempoClass.MID)

private val WHITESPACE = Regex("\\s+")

typealias LyricDeltaProvider = (recordingKey: String) -> Double?

@Volatile
private var lyricDeltaProvider: LyricDeltaProvider? = null

/** Phase 5 — inject the in-memory lyric-delta provider after cache hydrate. */
fun setLyricDeltaProvider(provider: LyricDeltaProvider?) {
    lyricDeltaProvider = provider
}

fun currentLyricDeltaProvider(): LyricDeltaProvider? = lyricDeltaProvider

data class FeatureEstimateInput(
    val artist: String? = null,
    val title: String? = null,
    val album: String? = null,
    val genres: List<String>? = null,
)

data class FeatureObservation(
    val energy: Double,
    val completion: Double,
)

/** Sources whose estimates are ground-truth-ish (BAR 2.2 calibration cap). */
fun isGroundTruthSource(source: FeatureSource): Boolean =
    source == FeatureSource.DATASET || source == FeatureSource.LYRIC

/** Normalize an artist string for prior lookup. */
private fun normArtist(artist: String?): String =
    (artist ?: "").lowercase(Locale.ROOT).replace(WHITESPACE, " ").trim()

/** Prior-tier estimate (artist → every genre word → default). */
fun priorEstimate(artist: String? = null, genres: List<String>? = null): TrackFeatures {
    val a = normArtist(artist)
    val artistPrior = ARTIST_PRIORS[a]
    if (artistPrior != null) {
        return TrackFeatures(
            energy = artistPrior.energy,
            valence = artistPrior.valence,
            tempoClass = artistPrior.tempo,
            confidence = 0.7,
            source = FeatureSource.PRIOR,
        )
    }
    if (!genres.isNullOrEmpty()) {
        for (g in genres) {
            val hit = GENRE_PRIORS[g.lowercase(Locale.ROOT).trim()]
            if (hit != null) {
                return TrackFeatures(
                    energy = hit.energy,
                    valence = hit.valence,
                    tempoClass = hit.tempo,
                    confidence = 0.5,
                    source = FeatureSource.PRIOR,
                )
            }
        }
    }
    return TrackFeatures(
        energy = DEFAULT_PRIOR.energy,
        valence = DEFAULT_PRIOR.valence,
        tempoClass = DEFAULT_PRIOR.tempo,
        confidence = 0.25,
        source = FeatureSource.PRIOR,
    )
}

/**
 * Tier 0+1+2: baked table (when loaded) → prior → title-keyword
 * heuristics. Pure, instant, synchronous. A track the table knows gets
 * dataset confidence 0.8 and NO title-rule nudges.
 */
fun estimateFeatures(input: FeatureEstimateInput): TrackFeatures {
    // Phase 2 rung 0 — the baked knowledge table (null before lazy load).
    val baked = lookupBakedFeatures(title = input.title, artist = input.artist)
    var out: TrackFeatures
    if (baked != null) {
        out = bakedToTrackFeatures(baked)
    } else {
        val prior = priorEstimate(input.artist, input.genres)
        var energy = prior.energy
        var valence = prior.valence
        val text = "${input.title ?: ""} ${input.album ?: ""}"
        var adjusted = false
        for (rule in TITLE_RULES) {
            if (rule.pattern.containsMatchIn(text)) {
                energy += rule.dEnergy
                valence += rule.dValence
                adjusted = true
            }
        }
        out = TrackFeatures(
            energy = clamp(energy, 0.0, 1.0),
            valence = clamp(valence, 0.0, 1.0),
            tempoClass = tempoFromClass(energy),
            confidence = clamp(prior.confidence + if (adjusted) 0.1 else 0.0, 0.0, 0.95),
            source = if (adjusted) FeatureSource.METADATA else prior.source,
        )
    }
    // Phase 5 rung — the lyric-mood nudge (bounded ±0.25, valence only).
    val provider = lyricDeltaProvider
    val title = input.title
    val artist = input.artist
    if (provider != null && !title.isNullOrEmpty() && !artist.isNullOrEmpty()) {
        val key = recordingKeyOf(title, artist)
        if (key.isNotEmpty()) {
            val delta = provider(key)
            if (delta != null && delta != 0.0) out = blendLyricValence(out, delta)
        }
    }
    return out
}

fun estimateFeatures(
    artist: String? = null,
    title: String? = null,
    album: String? = null,
    genres: List<String>? = null,
): TrackFeatures = estimateFeatures(
    FeatureEstimateInput(artist = artist, title = title, album = album, genres = genres),
)

fun tempoFromClass(energy: Double): TempoClass = when {
    energy < 0.35 -> TempoClass.SLOW
    energy < 0.65 -> TempoClass.MID
    else -> TempoClass.FAST
}

/**
 * Tier 3: behavioral calibration. Pull the estimate toward observed
 * completion-weighted energy/valence. Ground-truth-ish sources ('dataset'
 * or 'lyric') are capped at ±0.05 per channel (BAR 2.2).
 */
fun calibrate(
    base: TrackFeatures,
    observations: List<FeatureObservation>,
): TrackFeatures {
    if (observations.isEmpty()) return base
    val totalW = observations.sumOf { it.completion }
    if (totalW <= 0.001) return base
    val obsEnergy = observations.sumOf { it.energy * it.completion } / totalW
    val obsValence = observations.count { it.completion >= 0.75 }.toDouble() / observations.size
    val evidence = clamp(observations.size / 6.0, 0.0, 1.0)
    val trust = clamp(base.confidence * (1.0 - evidence) + 0.85 * evidence, 0.0, 1.0)
    var energy = clamp(base.energy * (1.0 - evidence) + obsEnergy * evidence, 0.0, 1.0)
    // Valence calibration is gentler — completion says "it worked", not "it's happy".
    var valence = clamp(
        base.valence * (1.0 - evidence * 0.4) +
            (base.valence * 0.6 + obsValence * 0.4) * evidence * 0.4,
        0.0,
        1.0,
    )

    val groundTruth = isGroundTruthSource(base.source)
    if (groundTruth) {
        val cap = Calibration.GROUND_TRUTH_CAP
        energy = clamp(energy, base.energy - cap, base.energy + cap)
        valence = clamp(valence, base.valence - cap, base.valence + cap)
    }

    return TrackFeatures(
        energy = energy,
        valence = valence,
        tempoClass = tempoFromClass(energy),
        confidence = trust,
        source = if (!groundTruth && evidence > 0.3) FeatureSource.CALIBRATED else base.source,
    )
}
