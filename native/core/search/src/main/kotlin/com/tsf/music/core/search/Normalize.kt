package com.tsf.music.core.search

import java.text.Normalizer
import java.util.Locale

/**
 * SEARCH V2 · S0 support — deterministic query normalization.
 *
 * Exact Kotlin port of `src/search/normalize.ts` (invariants B1–B3, B12).
 */

/** Bounded Hinglish/common-romanization variance folds. */
val HINGLISH_FOLDS: Map<String, String> = mapOf(
    "hai" to "hai", "hain" to "hai", "hein" to "hai",
    "hoon" to "hu", "hun" to "hu",
    "nahi" to "nahi", "naheen" to "nahi", "nahin" to "nahi", "nai" to "nahi",
    "kyun" to "kyu", "kion" to "kyu", "kyon" to "kyu", "kiun" to "kyu",
    "tum" to "tum", "thum" to "tum", "tho" to "tum",
    "faya" to "faya", "faaya" to "faya",
    "pyar" to "pyaar",
    "songs" to "song", "gaane" to "gaana", "gane" to "gaana",
)

private const val PUNCT_CHARS = ".,/\\|!?;:()[]{}<>\"“”‘’…—–_*#@\$%^+=~`"
private val WORD_SPLIT_RE = Regex("[^a-z0-9'&\\u0900-\\u097f-]+", RegexOption.IGNORE_CASE)
private val DIACRITICS_RE = Regex("[\\u0300-\\u036f]")
private val APOS_HYPHEN_AFTER_WS = Regex("\\s+(['-])")
private val APOS_HYPHEN_BEFORE_WS = Regex("(['-])\\s+")
private val APOS_HYPHEN_RUN = Regex("(['-]){2,}")
private val WS_RE = Regex("\\s+")

/** B1 — Fold chain NFC→lower→NFD diacritic strip→NFC→punct strip→ws. */
fun normalizeQuery(raw: String?): String {
    var s = Normalizer.normalize(raw ?: "", Normalizer.Form.NFC)
        .lowercase(Locale.ROOT)
    s = Normalizer.normalize(s, Normalizer.Form.NFD)
        .replace(DIACRITICS_RE, "")
    s = Normalizer.normalize(s, Normalizer.Form.NFC)
    val stripped = StringBuilder(s.length)
    for (ch in s) {
        stripped.append(if (PUNCT_CHARS.indexOf(ch) >= 0) ' ' else ch)
    }
    s = stripped.toString()
    s = APOS_HYPHEN_BEFORE_WS.replace(s, " ")
    s = APOS_HYPHEN_AFTER_WS.replace(s, " ")
    s = APOS_HYPHEN_RUN.replace(s, "$1")
    return WS_RE.replace(s, " ").trim()
}

/** Tokenize a normalized string into word tokens. */
fun tokenizeNormalized(normalized: String): List<String> =
    normalized.split(WORD_SPLIT_RE).filter { it.isNotEmpty() }

/** B2 — Fold token-level Hinglish variance. */
fun foldToken(tok: String): String = HINGLISH_FOLDS[tok] ?: tok

/** Full pipeline: normalize → tokens (variance-folded). */
fun normalizeTokens(raw: String?): List<String> =
    tokenizeNormalized(normalizeQuery(raw)).map(::foldToken)

/**
 * B12 — Version-cluster key: normalized title with release/feat/remix/
 * cover decorations stripped. Decoration patterns run on the raw
 * lowercase title before punctuation stripping.
 */
fun clusterKey(title: String?): String {
    var t = Normalizer.normalize(title ?: "", Normalizer.Form.NFC).lowercase(Locale.ROOT)
    t = Regex("\\(from[^)]*\\)").replace(t, " ")
    t = Regex(
        "\\([^)]*(version|remix|cover|reprise|unplugged|mix|edit|live|acoustic|instrumental|motion picture|film|movie)[^)]*\\)",
    ).replace(t, " ")
    t = Regex("\\bfeat\\b\\.?\\s.*$").replace(t, " ")
    t = Regex("\\bft\\b\\.?\\s.*$").replace(t, " ")
    t = Regex("\\b(remix|cover|reprise|unplugged|acoustic|instrumental|karaoke|version|mix|edit|live)\\b")
        .replace(t, " ")
    t = Regex("\\s*-\\s*(cover|remix|live|acoustic)\\b.*$").replace(t, " ")
    return normalizeQuery(t)
}

/** B3 — Type words that carry no entity signal. */
val TYPE_WORDS: Set<String> = setOf(
    "song", "songs", "gaana", "gaane", "track", "video", "mp3", "mp4",
    "download", "audio", "lyrics", "lyric",
)

/** B3 — Natural-language connectors stripped from title side + probes. */
val CONNECTOR_WORDS: Set<String> = setOf(
    "of", "by", "from", "ka", "ki", "ke", "se", "and", "with", "feat", "ft",
    "saath", "the", "a", "an",
)
