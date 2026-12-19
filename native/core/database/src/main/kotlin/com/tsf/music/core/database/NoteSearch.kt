package com.tsf.music.core.database

/** E3 — pure full-text search helpers ported from `src/storage/noteIndex.ts`. */

enum class NoteSource(val wire: String) { STORY("story"), MEMORY_TAG("memory_tag") }

data class NoteEntry(
    val entryKey: String,
    val recordingKey: String,
    val text: String,
    val source: NoteSource,
)

data class NoteHit(
    val entryKey: String,
    val recordingKey: String,
    val text: String,
    val source: NoteSource,
    val snippet: String,
)

const val MIN_NOTE_QUERY_CHARS: Int = 3

/** The one place index keys are built (story:<key> / tag:<id>). */
/** TS `noteEntryKey`: 'story' -> `story:`, everything else -> `tag:`. */
fun noteEntryKey(source: NoteSource, id: String): String =
    "${if (source == NoteSource.STORY) "story" else "tag"}:$id"

private val NOTE_TOKEN_RE = Regex("[a-z0-9\\u0900-\\u097f]+")

fun noteTokens(query: String): List<String> =
    NOTE_TOKEN_RE.findAll(query.lowercase()).map { it.value }.toList()

/** Quoted prefix terms AND-joined; operators in user input are neutralized. */
fun ftsQueryFor(query: String): String? {
    val tokens = noteTokens(query)
    if (tokens.isEmpty()) return null
    return tokens.joinToString(" ") { "\"$it\"*" }
}

/** Display snippet around the first query-token hit (radius default 34). */
fun snippetFor(text: String, query: String, radius: Int = 34): String {
    val clean = text.replace(Regex("\\s+"), " ").trim()
    if (clean.length <= radius * 2) return clean
    val lower = clean.lowercase()
    var at = -1
    for (tok in noteTokens(query)) {
        val i = lower.indexOf(tok)
        if (i >= 0 && (at == -1 || i < at)) at = i
    }
    if (at < 0) return clean.take(radius * 2)
    val from = maxOf(0, at - radius)
    val to = minOf(clean.length, at + radius)
    return "${if (from > 0) "…" else ""}${clean.substring(from, to)}${if (to < clean.length) "…" else ""}"
}
