package com.tsf.music.core.search

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.RescueRung
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.reconcileRecordings
import com.tsf.music.core.network.AbortSignal
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.fetchPlainLyrics
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.Locale

/**
 * SEARCH V2 · S2 — NORMALIZE + VERIFY (on-device, ≤80 ms for 60 cands).
 *
 * Exact Kotlin port of `src/search/verify.ts` (invariants B10–B13):
 *   1. ID-dedupe across probe pools
 *   2. Version clustering by normalized-title key + artist-surname union
 *   3. Lyric verification (V1 snippet echo + V2 bounded LRCLIB containment)
 */

/** A candidate row carrying its probe provenance for ranking. */
data class Candidate(
    val track: Track,
    val poolRank: Int = 0,
    val pool: String = "p1",
) {
    val id: String get() = track.id
    val title: String get() = track.title
    val artist: String get() = track.artist
    val artistsFull: List<String>? get() = track.artistsFull
    val featuredArtists: List<String>? get() = track.featuredArtists
    val lyricsSnippet: String? get() = track.lyricsSnippet
    val playCount: Long? get() = track.playCount
    val year: Int? get() = track.year
    val rescued: Boolean get() = track.rescued
    val rescueRung: RescueRung? get() = track.rescueRung
}

/** S2 output — the verified candidate set + cluster count. */
data class VerifiedSet(
    val rows: List<Candidate>,
    val clusters: Int,
)

data class LyricVerdict(
    val matched: Boolean,
    val line: String,
)

/** Merge probe pools: id-dedupe (keeps best pool rank). */
fun mergePools(pools: List<Pool>): List<Candidate> {
    val byId = LinkedHashMap<String, Candidate>()
    for (p in pools) {
        p.tracks.forEachIndexed { i, t ->
            if (t.id.isEmpty()) return@forEachIndexed
            val existing = byId[t.id]
            if (existing == null) {
                byId[t.id] = Candidate(t, i, p.pool)
            } else if (i < existing.poolRank) {
                // same id seen earlier in another pool — keep the better rank,
                // remember it appeared in both pools (soft popularity signal)
                byId[t.id] = existing.copy(poolRank = i, pool = "${existing.pool}+${p.pool}")
            }
        }
    }
    return byId.values.toList()
}

/**
 * Cluster duplicate releases (S5). Two-step:
 *   1. group by clusterKey(title)
 *   2. inside a title group, union rows whose artist surnames overlap
 */
fun clusterVersions(rows: List<Candidate>): List<Candidate> {
    val byTitle = LinkedHashMap<String, MutableList<Candidate>>()
    for (r in rows) {
        byTitle.getOrPut(clusterKey(r.title)) { ArrayList() }.add(r)
    }
    val out = ArrayList<Candidate>()
    for ((_, group) in byTitle) {
        if (group.size == 1) {
            out.add(group[0])
            continue
        }
        data class Cluster(val rows: MutableList<Candidate>, val names: MutableSet<String>)

        val clusters = ArrayList<Cluster>()
        for (r in group) {
            val src = r.artistsFull?.takeIf { it.isNotEmpty() }
                ?: r.artist.split(Regex(",\\s*"))
            val names = src.mapNotNull { a ->
                val last = a.trim().split(" ").lastOrNull()?.lowercase(Locale.ROOT) ?: ""
                last.ifEmpty { null }
            }.toMutableSet()
            val home = clusters.firstOrNull { c -> names.any { c.names.contains(it) } }
            if (home != null) {
                home.rows.add(r)
                home.names.addAll(names)
            } else {
                clusters.add(Cluster(mutableListOf(r), names))
            }
        }
        for (c in clusters) {
            val sorted = c.rows.sortedWith(
                compareBy<Candidate> { it.poolRank }
                    .thenByDescending { it.playCount ?: 0L }
                    .thenBy { it.year ?: 9999 },
            )
            val rep = sorted[0]
            out.add(rep.copy(track = rep.track.copy(versionCount = c.rows.size)))
        }
    }
    out.sortBy { it.poolRank }
    return out
}

private fun fragmentTokens(fragment: String): Set<String> =
    normalizeQuery(fragment)
        .split(" ")
        .filter { it.length >= 3 }
        .toSet()

/**
 * V1 lyric scoring (free): overlap between the fragment tokens and the
 * row's lyricsSnippet + title text. Returns 0..1.
 */
fun snippetEcho(plan: SearchPlan, row: Candidate): Double {
    if (plan.kind != "lyric_fragment") return 0.0
    val frag = fragmentTokens(plan.normalized)
    if (frag.isEmpty()) return 0.0
    val hay = "${row.track.lyricsSnippet ?: ""} ${row.title}"
        .lowercase(Locale.ROOT)
        .split(Regex("\\W+"))
        .toSet()
    val hits = frag.count { hay.contains(it) }
    return hits.toDouble() / frag.size
}

/**
 * V2 lyric verification: LRCLIB containment for the top-3 clusters.
 * Bounded + non-throwing; resolves after paint is fine.
 */
suspend fun verifyLyrics(
    plan: SearchPlan,
    rows: List<Candidate>,
    signal: AbortSignal? = null,
): Map<String, LyricVerdict> {
    val verdicts = java.util.concurrent.ConcurrentHashMap<String, LyricVerdict>()
    if (plan.kind != "lyric_fragment" || rows.isEmpty()) return verdicts
    val frag = plan.normalized
    val top = rows.take(3)
    coroutineScope {
        top.map { row ->
            async {
                if (signal?.aborted == true) return@async
                val artist = row.artistsFull?.firstOrNull()
                    ?: row.artist.split(",").firstOrNull()
                    ?: row.artist
                val lyrics = try {
                    fetchPlainLyrics(row.title, artist, signal)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    NetworkRuntime.bestEffortFailure("search.verify.lyrics", t)
                    null
                }
                if (lyrics.isNullOrEmpty()) return@async
                val normLyrics = normalizeQuery(lyrics)
                val lyricWordSet = normLyrics.split(Regex("\\W+")).toSet()
                val fragTokens = frag.split(" ").filter { it.length >= 3 }
                if (fragTokens.isEmpty()) return@async
                // containment: ≥70% of distinctive fragment tokens present
                // as WORDS in the lyrics (substring would match ram in dramatic)
                val hits = fragTokens.count { lyricWordSet.contains(it) }
                val ratio = hits.toDouble() / fragTokens.size
                if (ratio >= 0.7) {
                    // matched line = the lyric line with the most fragment tokens
                    val lines = lyrics.split(Regex("\\r?\\n")).filter { it.isNotEmpty() }
                    var bestLine = lines.firstOrNull() ?: ""
                    var bestHits = -1
                    for (line in lines) {
                        val nl = normalizeQuery(line)
                        val h = fragTokens.count { nl.contains(it) }
                        if (h > bestHits) {
                            bestHits = h
                            bestLine = line.trim()
                        }
                    }
                    verdicts[row.id] = LyricVerdict(matched = true, line = bestLine)
                }
            }
        }.awaitAll()
    }
    return verdicts
}

/**
 * Full S2 pass (sync stages; V2 lyric verification is the follow-up the
 * orchestrator runs after paint).
 */
fun verifySet(plan: SearchPlan, pools: List<Pool>): VerifiedSet {
    val merged = mergePools(pools)
    // Reconcile is RESCUE-AWARE: organic rows first so a rescued row can
    // never evict its playable organic twin, then restore merge order.
    val isRescue = { t: Candidate -> t.track.rescued || t.track.rescueRung != null }
    val organicRows = merged.filter { !isRescue(it) }
    val rescuedRows = merged.filter { isRescue(it) }
    val reconciled = reconcileRecordings(organicRows.map { it.track } + rescuedRows.map { it.track })
    val keptIds = reconciled.map { it.id }.toSet()
    val ordered = merged.filter { keptIds.contains(it.id) }
    val clustered = clusterVersions(ordered)
    return VerifiedSet(rows = clustered, clusters = clustered.size)
}
