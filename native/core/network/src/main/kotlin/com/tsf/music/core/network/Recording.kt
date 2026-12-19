package com.tsf.music.core.network

import com.tsf.music.core.model.Track
import java.text.Normalizer
import java.util.Locale

/**
 * RECORDING IDENTITY — exact port of `src/api/recording.ts`.
 *
 * A40–A43: normalized title + primary artist key, guarded nested credit
 * reconciliation, and play-count twin escape.
 */

private val ATTRIBUTION_NOISE = Regex(
    "\\s*[(\\[]\\s*(?:from\\s+[\"'][^)\"']{0,60}[\"']|feat\\.?\\s|ft\\.?\\s|with\\s|original motion picture[^)\\]]{0,40}|ost\\s)[^)\\]]*[)\\]]",
    RegexOption.IGNORE_CASE,
)

private val DIACRITICS = Regex("[\\u0300-\\u036f]")
private val NON_ALNUM = Regex("[^a-z0-9]+")
private val CREDIT_SPLIT = Regex(",|&|\\bfeat\\.?\\b|\\bft\\.?\\b", RegexOption.IGNORE_CASE)

private fun nfkdStrip(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFKD).replace(DIACRITICS, "")

private fun normTitleValue(s: String): String =
    nfkdStrip(s.replace(ATTRIBUTION_NOISE, " "))
        .lowercase(Locale.ROOT)
        .replace(NON_ALNUM, "")
        .take(80)

/** `normSeg` — no attribution-noise stripping (used for artist credits). */
fun normSeg(s: String): String =
    nfkdStrip(s)
        .lowercase(Locale.ROOT)
        .replace(NON_ALNUM, "")
        .take(80)

/** First credited artist from the full-credit forms providers send. */
fun primaryArtistOf(artist: String? = null, artistsFull: List<String>? = null): String {
    val src = if (!artistsFull.isNullOrEmpty()) artistsFull[0] else (artist ?: "")
    return (src.split(CREDIT_SPLIT).firstOrNull() ?: "").trim()
}

/** Stable recording key — "zalima|pritam" style. */
fun recordingKey(
    title: String? = null,
    artist: String? = null,
    artistsFull: List<String>? = null,
    salt: String = "",
): String {
    val titleNorm = normTitleValue(title ?: "")
    val artistNorm = normSeg(primaryArtistOf(artist, artistsFull))
    if (titleNorm.isEmpty()) return "anon|$artistNorm${if (salt.isNotEmpty()) "|$salt" else ""}"
    return "$titleNorm|$artistNorm"
}

fun recordingKey(track: Track, salt: String = ""): String =
    recordingKey(track.title, track.artist, track.artistsFull, salt)

/** Title bucket of a row — the normTitle half of recordingKey. */
fun titleKeyOf(title: String?): String = normTitleValue(title ?: "")

/** Normalized FULL credit set of a row. */
fun creditSetOf(artist: String? = null, artistsFull: List<String>? = null): Set<String> {
    val src: List<String> = when {
        !artistsFull.isNullOrEmpty() -> artistsFull
        !artist.isNullOrBlank() -> listOf(artist)
        else -> emptyList()
    }
    val out = linkedSetOf<String>()
    for (a in src) {
        for (seg in a.split(CREDIT_SPLIT)) {
            val n = normSeg(seg.trim())
            if (n.isNotEmpty()) out.add(n)
        }
    }
    return out
}

fun creditSetOf(track: Track): Set<String> = creditSetOf(track.artist, track.artistsFull)

/** Plain nesting test: one credit set subset of the other. */
fun nestedCredits(a: Set<String>, b: Set<String>): Boolean {
    if (a.isEmpty() || b.isEmpty()) return false
    val (small, big) = if (a.size <= b.size) a to b else b to a
    return small.all { big.contains(it) }
}

/**
 * A41 — `sameCredits`: nested sets plus the singleton guard: when the
 * smaller set is one artist, that artist must also be the primary credit
 * of the larger row.
 */
fun sameCredits(
    a: Set<String>,
    b: Set<String>,
    primaryA: String? = null,
    primaryB: String? = null,
): Boolean {
    if (!nestedCredits(a, b)) return false
    if (a.size != b.size) {
        val aSmaller = a.size <= b.size
        val small = if (aSmaller) a else b
        if (small.size == 1) {
            val lone = small.first()
            val primaryBig = if (aSmaller) primaryB else primaryA
            if (!primaryBig.isNullOrEmpty() && normSeg(primaryBig) != lone) return false
        }
    }
    return true
}

/** A42 — play-count twins. */
fun countTwins(a: Long?, b: Long?): Boolean {
    if (a == null || b == null) return false
    return a >= 100_000L && b >= 100_000L && kotlin.math.abs(a - b) <= 1000L
}

/** A43 — order-preserving reconciliation; pure and idempotent. */
fun reconcileRecordings(tracks: List<Track>): List<Track> {
    data class Kept(val credits: Set<String>, val primary: String, val plays: Long?)
    val buckets = HashMap<String, MutableList<Kept>>()
    val out = ArrayList<Track>(tracks.size)
    for (t in tracks) {
        val title = titleKeyOf(t.title)
        if (title.isEmpty()) {
            out.add(t)
            continue
        }
        val credits = creditSetOf(t)
        val primary = primaryArtistOf(t.artist, t.artistsFull)
        var drop = false
        for (kept in buckets[title] ?: emptyList()) {
            if (!nestedCredits(kept.credits, credits)) continue
            if (sameCredits(kept.credits, credits, kept.primary, primary)) {
                drop = true
                break
            }
            if (countTwins(kept.plays, t.playCount)) {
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
