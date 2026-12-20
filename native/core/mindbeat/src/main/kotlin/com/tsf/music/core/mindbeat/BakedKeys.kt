package com.tsf.music.core.mindbeat

import java.text.Normalizer
import java.util.Locale

/**
 * Baked-table key shapes — the runtime half of the bake contract, ported
 * verbatim from `src/search/normalize.ts` + `src/ai/core/bakedKeys.ts`.
 *
 * recordingKey    = normalizeQuery(title) + '|' + normalizeQuery(primaryArtist)
 * titleKey        = normalizeQuery(title)
 * clusterTitleKey = clusterKey(title)   (decoration-stripped)
 */

private val COMBINING_MARKS = Regex("[\\u0300-\\u036f]")

private val PUNCTUATION = Regex(
    """[.,/\\|!?;:()\[\]{}<>"“”‘’…—–_*#@${'$'}%^+=~`]""",
)

private val APOSTROPHE_HYPHEN_TRAILING = Regex("""(['-])\s+""")
private val APOSTROPHE_HYPHEN_LEADING = Regex("""\s+(['-])""")
private val REPEATED_APOSTROPHE_HYPHEN = Regex("""(['-]){2,}""")
private val WHITESPACE = Regex("""\s+""")

/** Normalize a raw user string into canonical search text. */
fun normalizeQuery(raw: String?): String {
    var s = raw ?: ""
    // 1. NFC + lowercase
    s = Normalizer.normalize(s, Normalizer.Form.NFC).lowercase(Locale.ROOT)
    // 2. Diacritic fold (é→e, ā→a …) — Devanagari passes through untouched
    s = Normalizer.normalize(s, Normalizer.Form.NFD)
        .replace(COMBINING_MARKS, "")
    s = Normalizer.normalize(s, Normalizer.Form.NFC)
    // 3. Strip punctuation EXCEPT apostrophes/hyphens inside words
    s = PUNCTUATION.replace(s, " ")
    s = APOSTROPHE_HYPHEN_TRAILING.replace(s, " ")
    s = APOSTROPHE_HYPHEN_LEADING.replace(s, " ")
    s = REPEATED_APOSTROPHE_HYPHEN.replace(s) { it.groupValues[1] }
    // 4. Collapse whitespace
    s = WHITESPACE.replace(s, " ").trim()
    return s
}

/** Version-cluster key: release/feat/remix/cover decorations stripped. */
fun clusterKey(title: String?): String {
    var t = Normalizer.normalize(title ?: "", Normalizer.Form.NFC)
        .lowercase(Locale.ROOT)
    // drop parenthetical/suffix release decorations
    t = Regex("""\(from[^)]*\)""").replace(t, " ")
    t = Regex(
        """\([^)]*(version|remix|cover|reprise|unplugged|mix|edit|live|acoustic|instrumental|motion picture|film|movie)[^)]*\)""",
    ).replace(t, " ")
    t = Regex("""\bfeat\b\.?\s.*$""").replace(t, " ")
    t = Regex("""\bft\b\.?\s.*$""").replace(t, " ")
    t = Regex(
        """\b(remix|cover|reprise|unplugged|acoustic|instrumental|karaoke|version|mix|edit|live)\b""",
    ).replace(t, " ")
    t = Regex("""\s*-\s*(cover|remix|live|acoustic)\b.*$""").replace(t, " ")
    // normalize the remainder (strips leftover punctuation, folds variance)
    return normalizeQuery(t)
}

fun recordingKeyOf(title: String?, primaryArtist: String?): String {
    val t = normalizeQuery(title ?: "")
    val a = normalizeQuery(primaryArtist ?: "")
    if (t.isEmpty() || a.isEmpty()) return ""
    return "$t|$a"
}

fun titleKeyOf(title: String?): String = normalizeQuery(title ?: "")

fun clusterTitleKeyOf(title: String?): String = clusterKey(title ?: "")
