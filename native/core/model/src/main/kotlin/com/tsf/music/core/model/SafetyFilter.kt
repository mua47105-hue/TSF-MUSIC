package com.tsf.music.core.model

import java.util.Locale

/**
 * Content safety — exact port of `src/safety.ts` (TSF Music v5.3.0).
 *
 * Two layers:
 *  1. Provider explicit flag (honored on algorithmic surfaces; search keeps
 *     explicit rows for user intent and badges them).
 *  2. Local blocklist: entries >= 3 chars, left-boundary regex
 *     `(^|[^a-z])term` (IGNORE_CASE, prefix-matching right side) plus the
 *     compact-dodge pass over the lowercased `[a-z]`-only string.
 *
 * Everything algorithmic (shelves, mixes, radio, smart shuffle, AI playlists,
 * feed songs) must pass [isClean] / [filterClean]; collections gate through
 * [collectionIsClean]. Search results are not filtered by [SafetyFilter].
 */
data class ExplicitFlagged(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val explicit: Boolean = false,
)

object SafetyFilter {
    val RAW_BLOCKLIST: List<String> = listOf(
        // English profanity / explicit
        "fuck", "fuk", "fck", "shit", "bitch", "bastard", "asshole",
        "nigg", "dick", "pussy", "cunt", "whore", "slut",
        "porn", "porno", "xxx", "nude", "naked", "boobs", "titties",
        "sex", "sexy moan", "orgasm", "moaning", "erotic",
        "weed", "cocaine", "meth", "vagina", "penis", "jerk off", "blowjob", "handjob",
        // Romanized Hindi / Punjabi abuse
        "chutiya", "chutiye", "bhosdi", "bhosda", "bhosada", "bhens", "behenchod", "bhenchod",
        "madarchod", "maderchod", "gaand", "gandu", "randi",
        "lund", "lauda", "lawda", "loda", "choot", "chutmar", "betichod",
        "harami", "haramkhor", "kutte", "kutti", "kamina", "saala", "saali",
        "tatte", "tatti", "jhaat", "jhant",
        "maa chod", "motherfucker", "bsdk",
    )

    val BOUNDARY_SAFE: List<String> =
        RAW_BLOCKLIST.map { it.trim() }.filter { it.length >= 3 }

    private val compactStems: List<String> =
        listOf("fuck", "bhosdi", "madarchod", "behenchod", "chutiy", "randi", "gandu")

    private val separatorRun = Regex("[_\\-./]+")
    private val nonAsciiLetter = Regex("[^a-z]")

    private val patterns: List<Regex> = BOUNDARY_SAFE.map { word ->
        Regex("(^|[^a-z])${escapeRegex(word)}", RegexOption.IGNORE_CASE)
    }

    private fun escapeRegex(word: String): String = buildString {
        for (ch in word) {
            if (ch in ".^$*+?()[]{}|\\") append('\\')
            append(ch)
        }
    }

    /** True when the text contains blocked terms (word-boundary aware). */
    fun hasBlockedTerm(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        val lowered = text.lowercase(Locale.ROOT)
        val normalized = " ${lowered.replace(separatorRun, " ")} "
        for (pattern in patterns) {
            if (pattern.containsMatchIn(normalized)) return true
        }
        // Compact forms people use to dodge filters.
        val compact = lowered.replace(nonAsciiLetter, "")
        for (stem in compactStems) {
            if (compact.contains(stem)) return true
        }
        return false
    }

    /** A track/collection is clean when no blocked term AND no explicit flag. */
    fun isClean(item: ExplicitFlagged): Boolean {
        if (item.explicit) return false
        return !hasBlockedTerm(item.title) &&
            !hasBlockedTerm(item.artist) &&
            !hasBlockedTerm(item.album)
    }

    fun isClean(track: Track): Boolean = isClean(
        ExplicitFlagged(
            title = track.title,
            artist = track.artist,
            album = track.album,
            explicit = track.explicit,
        ),
    )

    fun filterClean(tracks: List<Track>): List<Track> = tracks.filter(::isClean)

    /** `collectionIsClean` in `src/api/saavn.ts`: title + subtitle only. */
    fun collectionIsClean(collection: Collection): Boolean = isClean(
        ExplicitFlagged(title = collection.title, artist = collection.subtitle),
    )

    fun filterCleanCollections(collections: List<Collection>): List<Collection> =
        collections.filter(::collectionIsClean)
}
