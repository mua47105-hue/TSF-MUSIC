package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Vibe Search (§9.8) — the NLP mode for Search. Ported verbatim from
 * `src/ai/surfaces/search.ts`.
 *
 * Keyword mode stays the default; Vibe mode routes the query through the
 * S1 intent parser (same code as the AI playlist generator) and returns a
 * small ranked set + the parsed intent. "songs like kun faya kun" resolves
 * via similarity; typos like "sahd songs" resolve through fuzzy mood
 * matching.
 */

data class VibeShortcut(
    val label: String,
    val query: String,
)

data class VibeResult(
    val tracks: List<Track>,
    val intent: Intent,
    val shortcut: VibeShortcut? = null,
)

/** Levenshtein-lite: single-edit tolerance for typo'd moods ("sahd"→"sad"). */
internal fun fuzzyMood(word: String): String? {
    val w = word.lowercase(Locale.ROOT)
    for (mo in MOOD_PRIORS) {
        for (mword in mo.words) {
            if (editDistance(w, mword) <= 1 && w.length >= 3) return mo.key
        }
    }
    return null
}

internal fun editDistance(a: String, b: String): Int {
    if (abs(a.length - b.length) > 1) return 9
    val dp = Array(a.length + 1) { IntArray(b.length + 1) }
    for (i in 0..a.length) dp[i][0] = i
    for (j in 0..b.length) dp[0][j] = j
    for (i in 1..a.length) {
        for (j in 1..b.length) {
            dp[i][j] = minOf(
                dp[i - 1][j] + 1,
                dp[i][j - 1] + 1,
                dp[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1,
            )
        }
    }
    return dp[a.length][b.length]
}

private val LIKE_SHORTCUT_RE = Regex("(?:songs? like|like|jaise gaane)\\s+(.+)")
private val LIKE_SHORTCUT_FALLBACK_RE = Regex("(.+?)\\s+(?:jaise gaane|type songs?|similar)")

suspend fun vibeSearch(
    catalog: CatalogApi,
    query: String,
    limit: Int = 20,
): VibeResult {
    var intent = parseIntent(query)

    // Typo rescue: if nothing parsed, try fuzzy mood words.
    if (intent.moods.isEmpty() && intent.artists.isEmpty()) {
        val words = query.lowercase(Locale.ROOT).split(Regex("\\s+"))
        val hit = words.mapNotNull { fuzzyMood(it) }.firstOrNull()
        if (hit != null) {
            intent = parseIntent(hit)
        }
    }

    // Similarity shortcut: "songs like X" / "X jaise gaane".
    val lowered = query.lowercase(Locale.ROOT)
    val likeMatch = LIKE_SHORTCUT_RE.find(lowered) ?: LIKE_SHORTCUT_FALLBACK_RE.find(lowered)
    var shortcut: VibeShortcut? = null
    if (likeMatch != null) {
        val target = likeMatch.groupValues[1].trim()
        shortcut = VibeShortcut(label = "More like $target", query = target)
    }

    val searchQueries = mutableListOf<String>()
    if (shortcut != null) searchQueries.add(shortcut.query)
    if (intent.artists.isNotEmpty()) searchQueries.addAll(intent.artists.take(2))
    val moodBits = intent.moods.mapNotNull { k -> MOOD_PRIORS.firstOrNull { it.key == k } }
    if (moodBits.isNotEmpty()) {
        searchQueries.add(
            "${moodBits.joinToString(" ") { it.key }} ${intent.languages.firstOrNull() ?: ""} songs".trim(),
        )
    }
    if (searchQueries.isEmpty()) searchQueries.add(query)

    val perQuery = ceil(limit * 0.8).toInt()
    val results = coroutineScope {
        searchQueries.take(4).map { q ->
            async {
                try {
                    catalog.search(q, perQuery)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        }.awaitAll()
    }

    val seen = HashSet<String>()
    val merged = mutableListOf<Track>()
    for (r in results) {
        for (t in r) {
            if (seen.contains(t.id)) continue
            seen.add(t.id)
            merged.add(t)
        }
    }

    // Rank by intent fit (energy/valence proximity + artist match).
    val targetE = intent.energyTarget
        ?: if (moodBits.isNotEmpty()) moodBits.sumOf { it.energy } / moodBits.size else 0.5
    val targetV = if (moodBits.isNotEmpty()) moodBits.sumOf { it.valence } / moodBits.size else 0.5
    val ranked = merged
        .map { t ->
            val f = estimateFeatures(artist = t.artist, title = t.title, album = t.album)
            var s = 0.0
            if (intent.artists.any { a -> t.artist.lowercase(Locale.ROOT).contains(a.lowercase(Locale.ROOT)) }) s += 6.0
            s += maxOf(0.0, 5.0 - abs(f.energy - targetE) * 10.0)
            s += maxOf(0.0, 4.0 - abs(f.valence - targetV) * 8.0)
            t to s
        }
        .sortedByDescending { it.second }
        .map { it.first }
        .take(limit)

    return VibeResult(tracks = ranked, intent = intent, shortcut = shortcut)
}
