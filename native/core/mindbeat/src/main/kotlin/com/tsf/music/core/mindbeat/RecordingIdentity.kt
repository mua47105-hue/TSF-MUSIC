package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.Track
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/**
 * Recording identity — exact port of the pure math in
 * `src/api/recording.ts` (title/artist normalization, credit sets,
 * guarded credit nesting, play-count twins and order-preserving
 * reconciliation). Shared by the factual facades and catalog surfaces.
 */

private val RECORDING_ATTRIBUTION_NOISE = Regex(
    "\\s*[(\\[]\\s*(?:from\\s+[\"'][^)\"']{0,60}[\"']|feat\\.?\\s|ft\\.?\\s|with\\s|original motion picture[^)\\]]{0,40}|ost\\s)[^)\\]]*[)\\]]",
    RegexOption.IGNORE_CASE,
)
private val RECORDING_CREDIT_SPLIT = Regex(",|&|\\bfeat\\.?\\b|\\bft\\.?\\b", RegexOption.IGNORE_CASE)
private val RECORDING_DIACRITICS = Regex("[\\u0300-\\u036f]")
private val RECORDING_NON_ALNUM = Regex("[^a-z0-9]+")

private fun stripDiacritics(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFKD).replace(RECORDING_DIACRITICS, "")

fun recordingNormTitle(s: String): String =
    stripDiacritics(s.replace(RECORDING_ATTRIBUTION_NOISE, " "))
        .lowercase(Locale.ROOT)
        .replace(RECORDING_NON_ALNUM, "")
        .take(80)

fun recordingNormSeg(s: String): String =
    stripDiacritics(s)
        .lowercase(Locale.ROOT)
        .replace(RECORDING_NON_ALNUM, "")
        .take(80)

/** First credited artist from the full-credit forms providers send. */
fun recordingPrimaryArtistOf(artist: String?, artistsFull: List<String>? = null): String {
    val src = if (!artistsFull.isNullOrEmpty()) artistsFull[0] else (artist ?: "")
    return (src.split(RECORDING_CREDIT_SPLIT).firstOrNull() ?: "").trim()
}

fun recordingPrimaryArtistOfTrack(track: Track): String =
    recordingPrimaryArtistOf(track.artist, track.artistsFull)

/** Stable recording key — "zalima|prtitam" style (TS: `recordingKey`). */
fun recordingKey(track: Track, salt: String = ""): String {
    val title = recordingNormTitle(track.title)
    val artist = recordingNormSeg(recordingPrimaryArtistOfTrack(track))
    if (title.isEmpty()) return "anon|$artist" + if (salt.isNotEmpty()) "|$salt" else ""
    return "$title|$artist"
}

/** Normalized full credit set of a row (every credited artist). */
fun recordingCreditSetOf(artist: String?, artistsFull: List<String>? = null): Set<String> {
    val src: List<String> = when {
        !artistsFull.isNullOrEmpty() -> artistsFull
        !artist.isNullOrEmpty() -> listOf(artist)
        else -> emptyList()
    }
    val out = LinkedHashSet<String>()
    for (a in src) {
        for (seg in a.split(RECORDING_CREDIT_SPLIT)) {
            val n = recordingNormSeg(seg.trim())
            if (n.isNotEmpty()) out.add(n)
        }
    }
    return out
}

fun recordingCreditSetOf(track: Track): Set<String> =
    recordingCreditSetOf(track.artist, track.artistsFull)

fun recordingTitleKeyOf(title: String?): String = recordingNormTitle(title ?: "")

fun recordingTitleKeyOfTrack(track: Track): String = recordingTitleKeyOf(track.title)

/** Plain nesting test: one credit set ⊆ the other. Empty sets never match. */
fun recordingNestedCredits(a: Set<String>, b: Set<String>): Boolean {
    if (a.isEmpty() || b.isEmpty()) return false
    val (small, big) = if (a.size <= b.size) a to b else b to a
    for (x in small) if (!big.contains(x)) return false
    return true
}

/** Two credit sets describe the SAME recording when one nests inside the other. */
fun recordingSameCredits(
    a: Set<String>,
    b: Set<String>,
    primaryA: String? = null,
    primaryB: String? = null,
): Boolean {
    if (!recordingNestedCredits(a, b)) return false
    if (a.size != b.size) {
        val (small, large) = if (a.size <= b.size) a to b else b to a
        if (small.size == 1) {
            val lone = small.first()
            val primaryBig = if (a.size <= b.size) primaryB else primaryA
            if (!primaryBig.isNullOrEmpty() && recordingNormSeg(primaryBig) != lone) return false
        }
    }
    return true
}

/** Play-count twin guard (same global counter, both ≥100k, Δ ≤1000). */
fun recordingCountTwins(a: Long?, b: Long?): Boolean {
    if (a == null || b == null) return false
    return a >= 100_000L && b >= 100_000L && abs(a - b) <= 1000L
}

/** Order-preserving reconciliation (same algorithm as TS `reconcileRecordings`). */
fun reconcileRecordings(tracks: List<Track>): List<Track> {
    data class Kept(val credits: Set<String>, val primary: String, val plays: Long?)
    val buckets = HashMap<String, MutableList<Kept>>()
    val out = ArrayList<Track>(tracks.size)
    for (t in tracks) {
        val title = recordingTitleKeyOfTrack(t)
        if (title.isEmpty()) {
            out.add(t)
            continue
        }
        val credits = recordingCreditSetOf(t)
        val primary = recordingPrimaryArtistOfTrack(t)
        var drop = false
        for (kept in buckets[title].orEmpty()) {
            if (!recordingNestedCredits(kept.credits, credits)) continue
            if (recordingSameCredits(kept.credits, credits, kept.primary, primary)) {
                drop = true
                break
            }
            if (recordingCountTwins(kept.plays, t.playCount)) {
                drop = true
                break
            }
        }
        if (drop) continue
        buckets.getOrPut(title) { mutableListOf() }.add(Kept(credits, primary, t.playCount))
        out.add(t)
    }
    return out
}
