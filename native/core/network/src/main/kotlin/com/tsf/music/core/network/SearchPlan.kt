package com.tsf.music.core.network

import java.text.Normalizer
import java.util.Locale

/**
 * SEARCH V2 · S0 — query understanding (port of `src/search/normalize.ts`,
 * `src/search/plan.ts`, `src/search/recover.ts` and the probe table from
 * `src/search/retrieve.ts`).
 *
 * Wave 2 carries the orchestration pieces the Music aggregator needs for
 * A37–A39 (classification, bounded variants, lyric windows, probes and
 * the two-rung relaxation ladder). The full lexicon/SymSpell engine lands
 * with `:core:search` (Wave 3) and builds on these pure helpers.
 */

private val HINGLISH_FOLDS: Map<String, String> = mapOf(
    "hai" to "hai", "hain" to "hai", "hein" to "hai",
    "hoon" to "hu", "hun" to "hu",
    "nahi" to "nahi", "naheen" to "nahi", "nahin" to "nahi", "nai" to "nahi",
    "kyun" to "kyu", "kion" to "kyu", "kyon" to "kyu", "kiun" to "kyu",
    "tum" to "tum", "thum" to "tum", "tho" to "tum",
    "faya" to "faya", "faaya" to "faya",
    "pyar" to "pyaar",
    "songs" to "song", "gaane" to "gaana", "gane" to "gaana",
)

private val PUNCT_RE = Regex("[.,/\\\\|!?;:()\\[\\]{}<>\"“”‘’…—–_*#@\$%^+=~`]")
private val WORD_SPLIT_RE = Regex("[^a-z0-9'&\\u0900-\\u097f-]+", RegexOption.IGNORE_CASE)
private val TOKEN_SPLIT_RE = Regex("[^a-z0-9\\u0900-\\u097f]+")

fun normalizeQuery(raw: String?): String {
    var s = (raw ?: "").lowercase(Locale.ROOT)
    // 1. NFC + lowercase
    s = Normalizer.normalize(s, Normalizer.Form.NFC)
    // 2. diacritic fold (Devanagari untouched)
    s = Normalizer.normalize(s, Normalizer.Form.NFD)
        .replace(Regex("[\\u0300-\\u036f]"), "")
    s = Normalizer.normalize(s, Normalizer.Form.NFC)
    // 3. strip punctuation except in-word apostrophes/hyphens
    s = PUNCT_RE.replace(s, " ")
    s = Regex("(['-])\\s+").replace(s, " ")
    s = Regex("\\s+(['-])").replace(s, " ")
    s = Regex("(['-]){2,}").replace(s) { it.groupValues[1] }
    // 4. collapse whitespace
    return s.replace(Regex("\\s+"), " ").trim()
}

fun tokenizeNormalized(normalized: String): List<String> =
    normalized.split(WORD_SPLIT_RE).filter { it.isNotEmpty() }

fun foldToken(tok: String): String = HINGLISH_FOLDS[tok] ?: tok

fun normalizeTokens(raw: String?): List<String> =
    tokenizeNormalized(normalizeQuery(raw)).map(::foldToken)

/** Version-cluster key for S2 (release/feat/remix/cover decorations stripped). */
fun clusterKey(title: String?): String {
    var t = Normalizer.normalize(title ?: "", Normalizer.Form.NFC).lowercase(Locale.ROOT)
    t = Regex("\\(from[^)]*\\)").replace(t, " ")
    t = Regex("\\([^)]*(version|remix|cover|reprise|unplugged|mix|edit|live|acoustic|instrumental|motion picture|film|movie)[^)]*\\)").replace(t, " ")
    t = Regex("\\bfeat\\b\\.?\\s.*$").replace(t, " ")
    t = Regex("\\bft\\b\\.?\\s.*$").replace(t, " ")
    t = Regex("\\b(remix|cover|reprise|unplugged|acoustic|instrumental|karaoke|version|mix|edit|live)\\b").replace(t, " ")
    t = Regex("\\s*-\\s*(cover|remix|live|acoustic)\\b.*$").replace(t, " ")
    return normalizeQuery(t)
}

val TYPE_WORDS: Set<String> = setOf(
    "song", "songs", "gaana", "gaane", "track", "video", "mp3", "mp4",
    "download", "audio", "lyrics", "lyric",
)

val CONNECTOR_WORDS: Set<String> = setOf(
    "of", "by", "from", "ka", "ki", "ke", "se", "and", "with", "feat", "ft",
    "saath", "the", "a", "an",
)

// ── artist / vibe lexicon ────────────────────────────────────────────────

@Volatile private var KNOWN_ARTISTS: Set<String> =
    ARTIST_SEEDS.map { normalizeQuery(it.name) }.filter { it.isNotEmpty() }.toSet()

@Volatile private var VIBE_WORDS: Set<String> = emptySet()

fun registerArtistLexicon(names: List<String>) {
    KNOWN_ARTISTS = names.map { normalizeQuery(it) }.filter { it.isNotEmpty() }.toSet()
}

fun registerVibeVocab(words: List<String>) {
    VIBE_WORDS = words.map { normalizeQuery(it) }.filter { it.isNotEmpty() }.toSet()
}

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

fun normalizeKind(tokens: List<String>, raw: String): String {
    if (tokens.isEmpty() || tokens.all { it.length <= 1 }) return "browse"
    val words = tokens.map(::foldToken)
    val vibeHits = words.count { VIBE_WORDS.contains(it) || VIBE_WORDS.contains(foldToken(it)) }
    val hasQuote = Regex("[\"'“”]").containsMatchIn(raw)
    if (vibeHits >= 1 && tokens.size <= 4 && !hasQuote) {
        val nonVibe = words.filter { !(VIBE_WORDS.contains(it) || VIBE_WORDS.contains(foldToken(it))) && !TYPE_WORDS.contains(it) }
        if (nonVibe.isEmpty()) return "vibe"
    }
    val markers = listOf("lyrics", "bol", "lyric", "lines", "line", "song with")
    val hasMarker = words.any { markers.contains(it) }
    if (hasQuote && tokens.size >= 2) return "lyric_fragment"
    if (tokens.size >= 6) return "lyric_fragment"
    if (hasMarker && tokens.size >= 3) {
        val nonMarker = words.filter { !markers.contains(it) }
        if (nonMarker.size >= 3) return "lyric_fragment"
    }
    val artists = artistTokensIn(tokens)
    if (artists.isNotEmpty()) {
        val artistWordCount = artists.sumOf { it.split(" ").size }
        if (tokens.size > artistWordCount) return "artist_title"
        return "entity_artist"
    }
    return "entity_title"
}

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
            for (m in mapped) alts.add(titleTokens.map { if (it == t) m else it })
        }
    }
    return alts.take(2).map { it.joinToString(" ") }
}

private fun idf(tok: String): Double = when {
    TYPE_WORDS.contains(tok) -> 0.1
    tok.length <= 2 -> 0.4
    tok.length == 3 -> 1.0
    tok.length <= 5 -> 1.6
    else -> 2.2 + minOf(1.2, (tok.length - 5) * 0.2)
}

private fun selectWindows(tokens: List<String>): List<String> {
    if (tokens.size < 3) return listOf(tokens.joinToString(" ")).filter { it.isNotEmpty() }
    data class Gram(val text: String, val score: Double, val at: Int)
    val grams = ArrayList<Gram>()
    for (i in 0..(tokens.size - 3)) {
        val slice = tokens.subList(i, i + 3)
        val distinct = slice.sumOf(::idf)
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
    val corrections: List<Pair<String, String>> = emptyList(),
    val cacheKey: String,
    val titleKey: String,
)

fun planSearch(raw: String): SearchPlan {
    val normalized = normalizeQuery(raw)
    val baseTokens = normalized.split(" ").filter { it.isNotEmpty() }
    val tokens = baseTokens.map(::foldToken)
    val kind = normalizeKind(tokens, raw)
    var artistTokens: List<String> = emptyList()
    var titleTokens = tokens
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
    val variants = if (kind == "entity_title" || kind == "artist_title") titleVariants(titleTokens) else emptyList()
    val windows = if (kind == "lyric_fragment") selectWindows(tokens) else emptyList()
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
        cacheKey = "q:$normalized|k:$kind",
        titleKey = "t:${titleTokens.joinToString(" ")}",
    )
}

/** Apply corrections to produce the "Did you mean" string. */
fun correctedQuery(plan: SearchPlan): String? {
    if (plan.corrections.isEmpty()) return null
    val map = plan.corrections.toMap()
    return plan.tokens.map { map[it] ?: it }.joinToString(" ")
}

/** Probe table (hard cap 4 unique probes). */
fun probesFor(plan: SearchPlan): List<String> {
    val title = plan.titleTokens.joinToString(" ")
    return when (plan.kind) {
        "entity_title" -> {
            val out = ArrayList<String>()
            out.add(title.ifEmpty { plan.normalized })
            for (v in plan.variants) if (!out.contains(v)) out.add(v)
            if (!out.contains(plan.normalized)) out.add(plan.normalized)
            out.take(4)
        }
        "entity_artist" -> listOf("${plan.normalized} songs", plan.normalized)
        "artist_title" -> {
            val out = ArrayList<String>()
            if (title.isNotEmpty()) out.add(title)
            val withArtist = if (plan.artistTokens.isNotEmpty()) "$title ${plan.artistTokens.joinToString(" ")}".trim() else ""
            if (withArtist.isNotEmpty() && !out.contains(withArtist)) out.add(withArtist)
            for (v in plan.variants) if (!out.contains(v)) out.add(v)
            out.take(4)
        }
        "lyric_fragment" -> (listOf(plan.normalized) + plan.windows).take(3)
        else -> listOf(plan.normalized)
    }
}

// ── S4 relaxation rungs (src/search/recover.ts) ─────────────────────────

const val THIN_THRESHOLD: Int = 3

private fun rarestToken(tokens: List<String>): String? {
    var rarest: String? = null
    var score = -1.0
    for (t in tokens) {
        val s = when {
            TYPE_WORDS.contains(t) -> 0.1
            t.length <= 2 -> 0.4
            t.length <= 4 -> 1.2
            else -> 2.0
        }
        if (s > score) {
            score = s
            rarest = t
        }
    }
    return rarest
}

private fun dropRarest(plan: SearchPlan): SearchPlan? {
    val candidates = plan.tokens.filter { it.length >= 3 && !TYPE_WORDS.contains(it) }
    val drop = rarestToken(candidates) ?: return null
    if (plan.tokens.size <= 2) return null
    val kept = plan.tokens.filter { it != drop }
    if (kept.isEmpty()) return null
    return planSearch(kept.joinToString(" "))
}

private fun stripTypeWords(plan: SearchPlan): SearchPlan? {
    val kept = plan.tokens.filter { !TYPE_WORDS.contains(it) }
    if (kept.isEmpty() || kept.size == plan.tokens.size) return null
    return planSearch(kept.joinToString(" "))
}

private fun bestFragment(plan: SearchPlan): SearchPlan? {
    val seed = plan.windows.firstOrNull()
        ?: (if (plan.kind == "artist_title") plan.artistTokens.joinToString(" ") else "")
    if (seed.isEmpty() || seed == plan.normalized) return null
    return planSearch(seed)
}

val RELAXATION_RUNGS: List<(SearchPlan) -> SearchPlan?> = listOf(::dropRarest, ::stripTypeWords, ::bestFragment)

// ── title/artist matching shared by rank + rescue ────────────────────────

fun titleQueryTokens(plan: SearchPlan): List<String> {
    val stop = setOf("from", "the", "a", "an")
    val base = plan.titleTokens.ifEmpty { plan.tokens }
    return base.filter { it.length >= 2 && !stop.contains(it) && !TYPE_WORDS.contains(it) }
}

fun acceptableTitleTokens(plan: SearchPlan): Set<String> {
    val orig = titleQueryTokens(plan)
    val set = LinkedHashSet(orig)
    for (v in plan.variants) {
        for (t in normalizeQuery(v).split(TOKEN_SPLIT_RE)) {
            if (t.length >= 2 && !TYPE_WORDS.contains(t)) set.add(t)
        }
    }
    return set
}

fun titleHitCount(origTokens: List<String>, acceptable: Set<String>, hay: Set<String>): Int {
    if (origTokens.isEmpty()) return 0
    val extras = acceptable.filter { !origTokens.contains(it) }.toMutableList()
    var hits = 0
    for (t in origTokens) {
        if (hay.contains(t)) {
            hits += 1
            continue
        }
        val vi = extras.indexOfFirst { hay.contains(it) }
        if (vi != -1) {
            extras.removeAt(vi)
            hits += 1
        }
    }
    return hits
}

fun artistContains(creditLower: String, artistLower: String): Boolean {
    val credit = creditLower.split(TOKEN_SPLIT_RE).filter { it.isNotEmpty() }
    val target = artistLower.split(TOKEN_SPLIT_RE).filter { it.isNotEmpty() }
    if (target.isEmpty() || credit.isEmpty()) return false
    if (target.size > credit.size) return false
    var i = 0
    while (i + target.size <= credit.size) {
        var ok = true
        for (j in target.indices) {
            if (credit[i + j] != target[j]) {
                ok = false
                break
            }
        }
        if (ok) return i + target.size == credit.size
        i += 1
    }
    return false
}
