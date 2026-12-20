package com.tsf.music.core.search

import java.util.Locale

/**
 * SEARCH V2 · S0 — PREPARE: query understanding.
 *
 * Exact Kotlin port of `src/search/plan.ts` (invariants B4–B6).
 */

@Volatile private var KNOWN_ARTISTS: Set<String> = emptySet()
@Volatile private var VIBE_WORDS: Set<String> = emptySet()
@Volatile private var LYRIC_MARKERS: Set<String> = emptySet()

internal fun knownArtistLexicon(): Set<String> = KNOWN_ARTISTS
internal fun knownVibeVocab(): Set<String> = VIBE_WORDS

fun registerArtistLexicon(names: List<String>) {
    KNOWN_ARTISTS = names.map(::normalizeQuery).filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
}

fun registerVibeVocab(words: List<String>) {
    VIBE_WORDS = words.map(::normalizeQuery).filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
}

fun registerLyricMarkers(words: List<String>) {
    LYRIC_MARKERS = words.map(::normalizeQuery).filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
}

private val DEFAULT_LYRIC_MARKERS = listOf("lyrics", "bol", "lyric", "lines", "line", "song with")

private fun artistTokensIn(tokens: List<String>): List<String> {
    val found = ArrayList<String>()
    val joined = tokens.joinToString(" ")
    for (a in KNOWN_ARTISTS) {
        if (a.length < 3) continue
        val first = a.split(" ").firstOrNull() ?: ""
        if (a.contains(" ")) {
            if (joined.contains(a)) found.add(a)
        } else if (first.isNotEmpty() && tokens.contains(a)) {
            found.add(a)
        }
    }
    return found
}

private fun isVibeToken(tok: String): Boolean =
    VIBE_WORDS.contains(tok) || VIBE_WORDS.contains(foldToken(tok))

/** B4 — ordered intent classifier. */
internal fun classify(tokens: List<String>, raw: String): String {
    if (tokens.isEmpty() || tokens.all { it.length <= 1 }) return "browse"
    val words = tokens.map(::foldToken)
    val vibeHits = words.count(::isVibeToken)
    val hasQuote = Regex("[\"'“”]").containsMatchIn(raw)

    // 1. vibe dominates and short, with no lyric shape
    if (vibeHits >= 1 && tokens.size <= 4 && !hasQuote) {
        val nonVibe = words.filter { !isVibeToken(it) && !TYPE_WORDS.contains(it) }
        if (nonVibe.isEmpty()) return "vibe"
    }

    // 2. lyric_fragment — quoted, ≥6 tokens, or explicit marker
    val hasMarker = words.any { LYRIC_MARKERS.contains(it) || DEFAULT_LYRIC_MARKERS.contains(it) }
    if (hasQuote && tokens.size >= 2) return "lyric_fragment"
    if (tokens.size >= 6) return "lyric_fragment"
    if (hasMarker && tokens.size >= 3) {
        val nonMarker = words.filter { !DEFAULT_LYRIC_MARKERS.contains(it) && !LYRIC_MARKERS.contains(it) }
        if (nonMarker.size >= 3) return "lyric_fragment"
    }

    // 3. artist_title — ≥1 known artist matched AND remaining tokens exist
    val artists = artistTokensIn(tokens)
    if (artists.isNotEmpty()) {
        val artistWordCount = artists.sumOf { it.split(" ").size }
        if (tokens.size > artistWordCount) return "artist_title"
        return "entity_artist"
    }

    // 5. everything else — provider title matching
    return "entity_title"
}

internal fun idfish(tok: String): Double = when {
    TYPE_WORDS.contains(tok) -> 0.1
    tok.length <= 2 -> 0.4
    tok.length == 3 -> 1.0
    tok.length <= 5 -> 1.6
    else -> 2.2 + minOf(1.2, (tok.length - 5) * 0.2)
}

/** B3 — Strip connector words, preserving the rest. */
fun stripConnectors(tokens: List<String>): List<String> =
    tokens.filter { !CONNECTOR_WORDS.contains(it) }

/** B5 — bounded romanization variant expansion (≤2 whole-query variants). */
private val ORTHO_MAP: Map<String, List<String>> = mapOf(
    "chaiye" to listOf("chahiye", "chaahiye"),
    "chahiye" to listOf("chaiye", "chaahiye"),
    "chaahiye" to listOf("chahiye", "chaiye"),
    "cahiye" to listOf("chahiye"),
    "chahie" to listOf("chahiye"),
    "chahe" to listOf("chaahiye", "chahiye"),
    "chaha" to listOf("chaaha"),
    "raha" to listOf("rahaa"),
    "rahaa" to listOf("raha"),
    "ja" to listOf("jaa"),
    "jaa" to listOf("ja"),
    "piya" to listOf("piyaa"),
    "piyaa" to listOf("piya"),
    "de" to listOf("dhe"),
    "sachiya" to listOf("sachiyaa"),
    "hamesa" to listOf("hamesha"),
    "hamesha" to listOf("hamesa"),
    "dilruba" to listOf("dil ruba"),
)

fun titleVariants(titleTokens: List<String>): List<String> {
    if (titleTokens.isEmpty() || titleTokens.size > 4) return emptyList()
    val alts = ArrayList<List<String>>()
    var expansions = 0
    for (t in titleTokens) {
        val mapped = ORTHO_MAP[t]
        if (mapped != null && expansions < 2) {
            expansions += 1
            for (m in mapped) {
                alts.add(titleTokens.map { if (it == t) m else it })
            }
        }
    }
    return alts.take(2).map { it.joinToString(" ") }
}

/** B6 — Lyric windows: ≤2 non-overlapping distinctive 3-grams. */
internal fun selectWindows(tokens: List<String>): List<String> {
    if (tokens.size < 3) return listOf(tokens.joinToString(" ")).filter { it.isNotEmpty() }
    data class Gram(val text: String, val score: Double, val at: Int)
    val grams = ArrayList<Gram>()
    for (i in 0..(tokens.size - 3)) {
        val slice = tokens.subList(i, i + 3)
        val distinct = slice.sumOf(::idfish)
        val posBias = if (i > 0 && i + 3 < tokens.size) 0.35 else 0.0
        grams.add(Gram(slice.joinToString(" "), distinct + posBias, i))
    }
    grams.sortWith(compareByDescending<Gram> { it.score }.thenBy { it.at })
    val picked = ArrayList<Gram>()
    for (g in grams) {
        if (picked.size >= 2) break
        if (picked.none { kotlin.math.abs(it.at - g.at) < 3 }) picked.add(g)
    }
    return picked.map { it.text }
}

data class SearchPlan(
    val raw: String,
    val normalized: String,
    val tokens: List<String>,
    val kind: String,
    val titleTokens: List<String>,
    val artistTokens: List<String>,
    val connectorTokens: List<String>,
    val variants: List<String>,
    val windows: List<String>,
    val corrections: List<Correction>,
    val cacheKey: String,
    val titleKey: String,
)

/** Build the full SearchPlan (pure). */
fun planSearch(raw: String): SearchPlan {
    val normalized = normalizeQuery(raw)
    val baseTokens = normalized.split(" ").filter { it.isNotEmpty() }
    val tokens = baseTokens.map(::foldToken)

    val corrections = ArrayList<Correction>()
    for (t in tokens) {
        val fix = correctToken(t)
        if (fix != null && fix != t) corrections.add(Correction(t, fix))
    }

    val kind = classify(tokens, raw)

    var artistTokens: List<String> = emptyList()
    var titleTokens: List<String> = tokens
    var connectorTokens: List<String> = emptyList()
    if (kind == "artist_title" || kind == "entity_artist") {
        artistTokens = artistTokensIn(tokens)
        if (kind == "artist_title") {
            val artistWords = artistTokens.joinToString(" ").split(" ").toSet()
            val rest = tokens.filter { !artistWords.contains(it) }
            connectorTokens = rest.filter { CONNECTOR_WORDS.contains(it) }
            titleTokens = rest.filter { !CONNECTOR_WORDS.contains(it) }
        }
    }
    if (kind == "entity_title") {
        val kept = tokens.filter { !CONNECTOR_WORDS.contains(it) }
        if (kept.isNotEmpty()) {
            connectorTokens = tokens.filter { CONNECTOR_WORDS.contains(it) }
            titleTokens = kept
        }
    }

    val variants = if (kind == "entity_title" || kind == "artist_title") {
        titleVariants(titleTokens)
    } else {
        emptyList()
    }

    val windows = if (kind == "lyric_fragment") selectWindows(tokens) else emptyList()

    val titleNorm = titleTokens.joinToString(" ")
    return SearchPlan(
        raw = raw,
        normalized = normalized,
        tokens = tokens,
        kind = kind,
        titleTokens = titleTokens,
        artistTokens = artistTokens,
        connectorTokens = connectorTokens,
        variants = variants,
        windows = windows,
        corrections = corrections,
        cacheKey = "q:$normalized|k:$kind",
        titleKey = "t:$titleNorm",
    )
}

/** Apply corrections to produce the "Did you mean" string. */
fun correctedQuery(plan: SearchPlan): String? {
    if (plan.corrections.isEmpty()) return null
    val map = plan.corrections.associate { it.from to it.to }
    return plan.tokens.map { map[it] ?: it }.joinToString(" ")
}

/** Display helper used by UI (exported in TS learn.ts). */
fun norm(raw: String): String = normalizeQuery(raw)

/** Locale helper for deterministic lowercasing in callers. */
internal fun String.lowerRoot(): String = lowercase(Locale.ROOT)
