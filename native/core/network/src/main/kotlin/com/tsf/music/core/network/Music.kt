package com.tsf.music.core.network

import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.RescueRung
import com.tsf.music.core.model.SearchResult
import com.tsf.music.core.model.SigState
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.YtKind
import com.tsf.music.core.model.reconcileRecordings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow

/**
 * SEARCH V2 orchestration + legacy aggregator — port of `src/api/music.ts`
 * with the S1–S4 stages it drives (`retrieve.ts`, `verify.ts`, `rank.ts`,
 * `rescue.ts`, `recover.ts`, `learn.ts` seam).
 *
 * Wave 2 invariants: A36 (legacy shortcut), A37 (cache-first / parallel
 * lyric probe / SIG rescue paint / fragment memory / origin boost),
 * A38 (honest zero), A39 (thin recovery ladder + abort hygiene).
 */

// ── learning seam (src/search/learn.ts) ──────────────────────────────────

data class SearchEvent(
    val type: String,
    val ts: Long,
    val trackId: String? = null,
    val payload: JsonObject = JsonObject(emptyMap()),
)

interface SearchLearnDeps {
    suspend fun kvGet(key: String): JsonElement?
    suspend fun kvSet(key: String, value: JsonElement)
    suspend fun eventsSince(ts: Long): List<SearchEvent>
    fun disabled(): Boolean
}

data class ResolvedFragment(
    val trackId: String,
    val saavnId: String? = null,
    val title: String,
    val artist: String,
    val at: Long,
)

private const val FRAGMENT_KEY = "searchResolves"
private const val MAX_RESOLVES = 500
private const val ENGAGEMENT_WINDOW_DAYS = 21
private const val HALF_LIFE_DAYS = 21

private fun fragmentMap(el: JsonElement?): MutableMap<String, JsonObject> {
    val out = LinkedHashMap<String, JsonObject>()
    val obj = el as? JsonObject ?: return out
    for ((k, v) in obj) if (v is JsonObject) out[k] = v
    return out
}

suspend fun rememberResolve(deps: SearchLearnDeps, normalizedQuery: String, track: Track) {
    if (deps.disabled()) return
    try {
        val map = fragmentMap(deps.kvGet(FRAGMENT_KEY))
        val entry = buildJsonObject {
            put("trackId", track.id)
            track.saavnId?.let { put("saavnId", it) }
            put("title", track.title)
            put("artist", track.artist)
            put("at", NetworkRuntime.nowMs())
        }
        map[normalizedQuery] = entry
        if (map.size > MAX_RESOLVES) {
            map.keys.sortedBy { map[it]?.str("at")?.toLongOrNull() ?: 0L }
                .take(map.size - MAX_RESOLVES)
                .forEach { map.remove(it) }
        }
        deps.kvSet(FRAGMENT_KEY, JsonObject(map))
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        // Learning is best-effort by contract — but reported, never silent.
        NetworkRuntime.bestEffortFailure("search.learn.persist", t)
    }
}

suspend fun recallResolve(deps: SearchLearnDeps, normalizedQuery: String): ResolvedFragment? {
    return try {
        val map = fragmentMap(deps.kvGet(FRAGMENT_KEY))
        val o = map[normalizedQuery] ?: return null
        val id = o.str("trackId") ?: return null
        val title = o.str("title") ?: return null
        val artist = o.str("artist") ?: ""
        ResolvedFragment(
            trackId = id,
            saavnId = o.str("saavnId"),
            title = title,
            artist = artist,
            at = o["at"]?.longOrNullLenient() ?: 0L,
        )
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        null
    }
}

suspend fun engagementForQuery(
    deps: SearchLearnDeps,
    normalizedQuery: String,
    now: Long = NetworkRuntime.nowMs(),
): Map<String, Double> {
    return try {
        if (deps.disabled()) return emptyMap()
        val since = now - ENGAGEMENT_WINDOW_DAYS.toLong() * 24 * 3600 * 1000
        val events = deps.eventsSince(since)
        val out = HashMap<String, Double>()
        val lambda = ln(2.0) / (HALF_LIFE_DAYS.toDouble() * 24 * 3600 * 1000)
        for (e in events) {
            if (e.type != "SEARCH_CLICK" || e.trackId.isNullOrEmpty()) continue
            val q = e.payload.str("normalizedQuery") ?: continue
            if (q != normalizedQuery) continue
            val age = now - e.ts
            val decay = if (age <= 0) 1.0 else exp(-lambda * age)
            out[e.trackId] = minOf(1.2, (out[e.trackId] ?: 0.0) + 0.6 * decay)
        }
        out
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        emptyMap()
    }
}

// ── S1 retrieve (src/search/retrieve.ts) ────────────────────────────────

private const val CACHE_MAX = 200
private const val CACHE_TTL_MS = 10L * 60L * 1000L
private val searchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

private data class CacheEntry(
    val at: Long,
    val tracks: List<Track>,
    val sigState: String? = null,
    val partialArtists: List<String>? = null,
)

private val resultCache = object : LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
        size > CACHE_MAX
}

private val inFlight = ConcurrentHashMap<String, Deferred<List<List<Track>>>>()

private fun cacheGet(key: String): CacheEntry? {
    synchronized(resultCache) {
        val hit = resultCache[key] ?: return null
        if (NetworkRuntime.nowMs() - hit.at < CACHE_TTL_MS) return hit
        resultCache.remove(key)
        return null
    }
}

private fun cacheSet(key: String, entry: CacheEntry) {
    synchronized(resultCache) {
        resultCache.remove(key)
        resultCache[key] = entry
    }
}

data class Pool(val pool: String, val tracks: List<Track>)

data class RetrievalResult(
    val pools: List<Pool>,
    val cacheHit: Boolean = false,
    val probes: List<String> = emptyList(),
    val sigState: String? = null,
    val partialArtists: List<String>? = null,
)

private suspend fun retrieve(
    plan: SearchPlan,
    limit: Int = 30,
    signal: AbortSignal? = null,
): RetrievalResult {
    val cached = cacheGet(plan.cacheKey)
    if (cached != null) {
        return RetrievalResult(
            pools = listOf(Pool("cache", cached.tracks)),
            cacheHit = true,
            sigState = cached.sigState,
            partialArtists = cached.partialArtists,
        )
    }
    val existing = inFlight[plan.cacheKey]
    if (existing != null) {
        val tracks = try {
            existing.await().flatten()
        } catch (caught: Throwable) {
            if (caught is CancellationException) throw caught
            emptyList()
        }
        return RetrievalResult(pools = listOf(Pool("cache", tracks)), cacheHit = true)
    }

    val probeStrings = probesFor(plan)
    val corrected = correctedQuery(plan)
    val allProbes = if (corrected != null && corrected != plan.normalized) {
        probeStrings + corrected
    } else {
        probeStrings
    }
    val jobProbes = allProbes.take(4)

    var jobRef: Deferred<List<List<Track>>>? = null
    val job = searchScope.async {
        jobProbes.map { q ->
            try {
                searchSaavn(q, limit, signal)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList<Track>()
            }
        }
    }
    jobRef = job
    inFlight[plan.cacheKey] = job
    job.invokeOnCompletion {
        inFlight.remove(plan.cacheKey, job)
    }

    val topQueryJob = searchScope.async {
        val ac = try {
            getAutocomplete(plan.normalized, signal)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        var topTrack: Track? = null
        val top = ac?.topQuery
        if (top != null && top.type == "song" && top.id.isNotEmpty() && signal?.aborted != true) {
            topTrack = try {
                getSongById(top.id, signal)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }
        topTrack
    }

    val poolsRaw = try {
        job.await()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        allProbes.map { emptyList<Track>() }
    }
    val topQueryTrack = try {
        topQueryJob.await()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    val pools = ArrayList<Pool>()
    allProbes.take(4).forEachIndexed { i, _ ->
        pools.add(Pool("p${i + 1}", poolsRaw.getOrNull(i) ?: emptyList()))
    }
    if (topQueryTrack != null) pools.add(Pool("topquery", listOf(topQueryTrack)))

    val mergedCount = pools.flatMap { p -> p.tracks.map { it.id } }.toSet().size
    if (mergedCount < 8 && signal?.aborted != true) {
        val it = try {
            searchItunes(plan.normalized, 20, signal)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        if (it.isNotEmpty()) pools.add(Pool("itunes", it))
    }
    return RetrievalResult(pools = pools, cacheHit = false, probes = allProbes)
}

private fun rememberResults(
    plan: SearchPlan,
    tracks: List<Track>,
    sigState: String?,
    partialArtists: List<String>?,
) {
    if (tracks.isEmpty()) return
    cacheSet(
        plan.cacheKey,
        CacheEntry(
            at = NetworkRuntime.nowMs(),
            tracks = tracks.take(30),
            sigState = sigState,
            partialArtists = partialArtists,
        ),
    )
}

fun clearSearchCaches() {
    synchronized(resultCache) { resultCache.clear() }
    inFlight.clear()
}

fun searchCacheSize(): Int = synchronized(resultCache) { resultCache.size }

// ── S2 verify (src/search/verify.ts) ────────────────────────────────────

data class Candidate(
    val track: Track,
    val poolRank: Int = 0,
    val pool: String = "test",
)

data class VerifiedSet(val rows: List<Candidate>, val clusters: Int)

fun mergePools(pools: List<Pool>): List<Candidate> {
    val byId = LinkedHashMap<String, Candidate>()
    for (p in pools) {
        p.tracks.forEachIndexed { i, t ->
            if (t.id.isEmpty()) return@forEachIndexed
            val existing = byId[t.id]
            if (existing == null) {
                byId[t.id] = Candidate(t.copy(), i, p.pool)
            } else if (i < existing.poolRank) {
                byId[t.id] = existing.copy(poolRank = i, pool = "${existing.pool}+${p.pool}")
            }
        }
    }
    return byId.values.toList()
}

fun clusterVersions(rows: List<Candidate>): List<Candidate> {
    val byTitle = LinkedHashMap<String, MutableList<Candidate>>()
    for (r in rows) {
        byTitle.getOrPut(clusterKey(r.track.title)) { ArrayList() }.add(r)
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
            val track = r.track
            val artistList: List<String> = track.artistsFull?.takeIf { it.isNotEmpty() }
                ?: track.artist.split(Regex(",\\s*"))
            val names = artistList
                .map { a -> a.trim().split(" ").lastOrNull { it.isNotEmpty() }?.lowercase(Locale.ROOT) ?: "" }
                .filter { it.isNotEmpty() }
                .toMutableSet()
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
                    .thenByDescending { it.track.playCount ?: 0L }
                    .thenBy { it.track.year ?: 9999 },
            )
            val rep = sorted[0]
            out.add(rep.copy(track = rep.track.copy(versionCount = c.rows.size)))
        }
    }
    out.sortBy { it.poolRank }
    return out
}

fun snippetEcho(plan: SearchPlan, row: Candidate): Double {
    if (plan.kind != "lyric_fragment") return 0.0
    val frag = normalizeQuery(plan.normalized).split(" ").filter { it.length >= 3 }.toSet()
    if (frag.isEmpty()) return 0.0
    val hay = "${row.track.lyricsSnippet ?: ""} ${row.track.title}".lowercase(Locale.ROOT)
        .split(Regex("\\W+")).toSet()
    val hits = frag.count { hay.contains(it) }
    return hits.toDouble() / frag.size
}

fun verifySet(plan: SearchPlan, pools: List<Pool>): VerifiedSet {
    val merged = mergePools(pools)
    val organic = merged.filter { !it.track.rescued && it.track.rescueRung == null }
    val rescued = merged.filter { it.track.rescued || it.track.rescueRung != null }
    val reconciled = reconcileRecordings(organic.map { it.track } + rescued.map { it.track })
    val keptIds = reconciled.map { it.id }.toSet()
    val ordered = merged.filter { keptIds.contains(it.track.id) }
    val clustered = clusterVersions(ordered)
    return VerifiedSet(clustered, clustered.size)
}

// ── S3 rank (src/search/rank.ts) ────────────────────────────────────────

val REASON_LINES: Map<String, String> = mapOf(
    "MATCHES_SEARCH" to "Best match for your search",
    "LYRIC_MATCH" to "Matches the lyric you typed",
    "YOU_LISTEN" to "You listen to this artist a lot",
    "YOUR_PAST_CLICK" to "You chose this for this search before",
    "PROVIDER_TOP" to "Top result from the catalog",
)

data class RankContext(
    val engagement: Map<String, Double> = emptyMap(),
    val artistAffinity: Map<String, Double> = emptyMap(),
    val mutedArtists: Set<String> = emptySet(),
)

data class RankedRow(
    val track: Track,
    val pool: String,
    val poolRank: Int,
    var score: Double,
    var artistMatch: Double,
    var queryMatch: Double,
    var reasonCode: String,
) {
    val id: String get() = track.id
}

private fun providerRankScore(poolRank: Int): Double = maxOf(0.15, 0.91.pow(poolRank))

private fun titleCoverage(plan: SearchPlan, row: Candidate, am: Double): Double {
    if (plan.kind == "entity_artist") return if (am >= 1) 1.0 else 0.0
    val wanted = titleQueryTokens(plan)
    if (wanted.isEmpty()) return 0.0
    val hay = normalizeQuery(row.track.title)
        .split(Regex("[^a-z0-9\\u0900-\\u097f]+"))
        .filter { it.isNotEmpty() }
        .toSet()
    val hits = titleHitCount(wanted, acceptableTitleTokens(plan), hay)
    return minOf(1.0, hits.toDouble() / wanted.size)
}

private fun artistMatchScore(plan: SearchPlan, row: Candidate): Double {
    if (plan.artistTokens.isEmpty()) return 0.0
    val credits: List<String> = row.track.artistsFull?.takeIf { it.isNotEmpty() }
        ?: row.track.artist.split(Regex(",\\s*"))
    val featured = row.track.featuredArtists ?: emptyList()
    var score = 0.0
    for (a in plan.artistTokens) {
        val hit = credits.any { artistContains(normalizeQuery(it), a) } ||
            featured.any { artistContains(normalizeQuery(it), a) }
        if (hit) score += 1.0
    }
    return score
}

private fun titlePrecision(plan: SearchPlan, row: Candidate): Double {
    val wanted = acceptableTitleTokens(plan)
    val titleTokens = normalizeQuery(row.track.title).split(" ").filter { it.length >= 2 }
    if (titleTokens.isEmpty()) return 0.0
    val matched = titleTokens.count { wanted.contains(it) }
    return matched.toDouble() / titleTokens.size
}

private fun personalization(ctx: RankContext, row: Candidate): Double {
    val list: List<String> = row.track.artistsFull?.takeIf { it.isNotEmpty() }
        ?: listOf(row.track.artist)
    var best = 0.0
    for (a in list) {
        val v = ctx.artistAffinity[a.lowercase(Locale.ROOT)] ?: 0.0
        if (v > best) best = v
    }
    val capped = minOf(best, 2.5) / 2.5
    if (ctx.mutedArtists.isNotEmpty()) {
        for (a in list) if (ctx.mutedArtists.contains(a.lowercase(Locale.ROOT))) return -0.5
    }
    return capped
}

private fun qualityScore(row: Candidate): Double {
    var q = 0.0
    val plays = row.track.playCount
    if (plays != null && plays > 0) q += minOf(1.0, log10(plays.toDouble()) / 9.0)
    if (row.track.has320 != false && row.track.source == TrackSource.SAAVN) q += 0.15
    if (!row.track.previewOnly) q += 0.15
    return q
}

private fun pickReason(
    plan: SearchPlan,
    v2: Boolean,
    v1: Double,
    pers: Double,
    eng: Double,
    pr: Double,
    am: Double,
    qm: Double,
): String {
    if (plan.kind == "lyric_fragment" && v2) return "LYRIC_MATCH"
    if (eng >= 0.5) return "YOUR_PAST_CLICK"
    if (pers >= 0.4) return "YOU_LISTEN"
    if (plan.artistTokens.isNotEmpty()) {
        if (am >= 1 && qm >= 0.5) return "MATCHES_SEARCH"
    } else if (v1 >= 0.5 || pr >= 0.99) {
        return "MATCHES_SEARCH"
    }
    return "PROVIDER_TOP"
}

fun rankRows(
    plan: SearchPlan,
    rows: List<Candidate>,
    ctx: RankContext = RankContext(),
): List<RankedRow> {
    val scored = rows.map { row ->
        val pr = providerRankScore(row.poolRank)
        val am = artistMatchScore(plan, row)
        val qm = titleCoverage(plan, row, am)
        val pers = personalization(ctx, row)
        val eng = minOf(1.2, ctx.engagement[row.track.id] ?: 0.0)
        val qual = qualityScore(row)
        val precision = titlePrecision(plan, row)
        val v1 = if (plan.kind == "lyric_fragment") snippetEcho(plan, row) else 0.0
        val lyricBonus = if (plan.kind == "lyric_fragment") v1 * 1.0 else 0.0
        val score = 3.0 * pr +
            2.5 * qm * (0.55 + 0.45 * precision) +
            2.0 * am +
            1.0 * pers +
            1.2 * eng +
            0.5 * qual +
            lyricBonus
        RankedRow(
            track = row.track,
            pool = row.pool,
            poolRank = row.poolRank,
            score = score,
            artistMatch = am,
            queryMatch = qm,
            reasonCode = pickReason(plan, false, v1, pers, eng, pr, am, qm),
        )
    }.toMutableList()
    if (plan.artistTokens.isNotEmpty()) {
        val full = scored.filter { it.artistMatch >= 1 && it.queryMatch >= 0.5 }
        val cap = full.minOfOrNull { it.score } ?: Double.POSITIVE_INFINITY
        val titleOnlyCap = scored.filter { it.queryMatch >= 0.5 }
            .minOfOrNull { it.score } ?: Double.POSITIVE_INFINITY
        if (cap.isFinite()) {
            for (r in scored) if (r.artistMatch == 0.0 && r.score >= cap) r.score = cap - 0.001
        }
        if (titleOnlyCap.isFinite()) {
            for (r in scored) {
                if (r.artistMatch >= 1 && r.queryMatch < 0.5 && r.score >= titleOnlyCap) {
                    r.score = titleOnlyCap - 0.001
                }
            }
        }
    }
    for (r in scored) {
        if (r.track.rescued && r.queryMatch >= 0.5) r.score += 0.75
    }
    scored.sortWith(
        compareByDescending<RankedRow> { it.score }
            .thenBy { it.id },
    )
    return scored
}

private fun toTrackList(rows: List<RankedRow>, planKind: String? = null): List<Track> =
    rows.map { r ->
        r.track.copy(
            reason = REASON_LINES[r.reasonCode],
            reasonCode = r.reasonCode,
            planKind = planKind ?: r.track.planKind,
        )
    }

// ── SIG rescue ladder (src/search/rescue.ts) ────────────────────────────

const val AUTHORITY_FLOOR: Long = 250_000L

private val RUNG_PICK_DEMOTIONS =
    Regex("\\b(slowed|reverb|lofi|lo-fi|remix|nightcore|8d|bass ?boosted|sped ?up|unplugged|cover|karaoke|instrumental|tribute|reaction|lofi mix)\\b", RegexOption.IGNORE_CASE)

fun sigUnmet(plan: SearchPlan, rows: List<RankedRow>): Boolean {
    if (plan.kind != "artist_title" || plan.artistTokens.isEmpty()) return false
    if (rows.isEmpty()) return true
    return rows.none { it.artistMatch >= 1 && it.queryMatch >= 0.5 }
}

fun titleAuthorityMissing(rows: List<RankedRow>): Boolean {
    val matching = rows.filter { it.queryMatch >= 0.5 }
    if (matching.isEmpty()) return false
    return matching.take(6).all { (it.track.playCount ?: 0L) < AUTHORITY_FLOOR }
}

fun verifyRescueRow(plan: SearchPlan, track: Track): Boolean {
    val orig = titleQueryTokens(plan)
    if (orig.isEmpty()) return true
    val hay = normalizeQuery(track.title).split(Regex("[^a-z0-9\\u0900-\\u097f]+"))
        .filter { it.isNotEmpty() }.toSet()
    val hits = titleHitCount(orig, acceptableTitleTokens(plan), hay)
    val titleOk = hits.toDouble() / orig.size >= 0.5
    if (plan.artistTokens.isEmpty()) return titleOk
    if (!titleOk) return false
    val credits: List<String> = track.artistsFull?.takeIf { it.isNotEmpty() }
        ?: track.artist.split(Regex(",\\s*"))
    return plan.artistTokens.any { a -> credits.any { c -> artistContains(normalizeQuery(c), a) } }
}

private fun rescueRowAuthoritative(plan: SearchPlan, t: Track): Boolean {
    if (plan.artistTokens.isNotEmpty()) return true
    if (t.source == TrackSource.ITUNES) return true
    if (t.source == TrackSource.YOUTUBE) {
        val pc = t.playCount
        return pc == null || pc >= AUTHORITY_FLOOR
    }
    return (t.playCount ?: 0L) >= AUTHORITY_FLOOR
}

private fun bestFirst(rows: List<Track>): List<Track> = rows.sortedWith(
    compareBy<Track> { if (RUNG_PICK_DEMOTIONS.containsMatchIn(it.title)) 1 else 0 }
        .thenBy { if (it.ytKind == YtKind.VIDEO) 1 else 0 }
        .thenByDescending { it.playCount ?: 0L },
)

private fun markRescue(track: Track, rung: RescueRung): Track =
    track.copy(rescued = true, rescueRung = rung)

private suspend fun rungYoutube(plan: SearchPlan, deadline: Long, signal: AbortSignal?): List<Track> {
    if (!ytAvailable() || NetworkRuntime.nowMs() >= deadline) return emptyList()
    val q = "${plan.titleTokens.joinToString(" ")} ${plan.artistTokens.joinToString(" ")}".trim()
    if (q.isEmpty()) return emptyList()
    val res = try {
        ytSearchMusic(q, 10, signal)
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        return emptyList()
    }
    val verified = bestFirst(
        res.tracks.filter { verifyRescueRow(plan, it) && rescueRowAuthoritative(plan, it) },
    )
    if (verified.isEmpty()) return emptyList()
    var systemic = false
    for (t in verified.take(3)) {
        val out = try {
            val id = t.youtubeId ?: if (t.id.startsWith("yt-")) t.id.substring(3) else ""
            ytResolveStream(id, signal)
        } catch (caught: Throwable) {
            if (caught is CancellationException) throw caught
            ResolveOutcome(false, reason = "network")
        }
        if (out.ok && !out.audio?.url.isNullOrEmpty()) {
            return listOf(markRescue(t.copy(streamUrl = out.audio.url), RescueRung.YOUTUBE))
        }
        if (out.reason == "bot-walled" || out.reason == "disabled") systemic = true
    }
    if (plan.artistTokens.isEmpty() && !systemic) {
        return listOf(markRescue(verified[0], RescueRung.YOUTUBE))
    }
    return emptyList()
}

private suspend fun rungItunes(plan: SearchPlan, deadline: Long, signal: AbortSignal?): List<Track> {
    if (NetworkRuntime.nowMs() >= deadline) return emptyList()
    val q = "${plan.titleTokens.joinToString(" ")} ${plan.artistTokens.joinToString(" ")}".trim()
    if (q.isEmpty()) return emptyList()
    val rows = try {
        searchItunes(q, 10, signal)
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        return emptyList()
    }
    return rows.filter { verifyRescueRow(plan, it) }.map { markRescue(it, RescueRung.ITUNES) }
}

private suspend fun rungVariant(plan: SearchPlan, deadline: Long, signal: AbortSignal?): List<Track> {
    if (NetworkRuntime.nowMs() >= deadline) return emptyList()
    for (v in plan.variants.take(2)) {
        val q = if (plan.artistTokens.isNotEmpty()) "$v ${plan.artistTokens.joinToString(" ")}" else v
        val rows = try {
            searchSaavn(q, 15, signal)
        } catch (caught: Throwable) {
            if (caught is CancellationException) throw caught
            emptyList()
        }
        val verified = rows.filter { verifyRescueRow(plan, it) && rescueRowAuthoritative(plan, it) }
        if (verified.isNotEmpty()) return verified.map { markRescue(it, RescueRung.VARIANT) }
    }
    return emptyList()
}

private suspend fun rungAlbum(plan: SearchPlan, deadline: Long, signal: AbortSignal?): List<Track> {
    if (NetworkRuntime.nowMs() >= deadline) return emptyList()
    val q = if (plan.artistTokens.isNotEmpty()) plan.artistTokens.joinToString(" ") else plan.titleTokens.joinToString(" ")
    val albums = try {
        searchAlbumResults(q, 3, signal)
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        emptyList()
    }
    for (alb in albums.take(3)) {
        if (NetworkRuntime.nowMs() >= deadline) break
        val tracks = try {
            getAlbumTracks(alb.id)
        } catch (caught: Throwable) {
            if (caught is CancellationException) throw caught
            emptyList()
        }
        val verified = tracks.filter { verifyRescueRow(plan, it) && rescueRowAuthoritative(plan, it) }
        if (verified.isNotEmpty()) return verified.map { markRescue(it, RescueRung.ALBUM) }
    }
    return emptyList()
}

data class RescueOutcome(val tracks: List<Track>, val rung: RescueRung? = null)

suspend fun runRescueLadder(
    plan: SearchPlan,
    signal: AbortSignal? = null,
    deadlineOverride: Long? = null,
): RescueOutcome {
    val deadline = deadlineOverride ?: (NetworkRuntime.nowMs() + 3000)
    val rungs: List<Pair<RescueRung, suspend (SearchPlan, Long, AbortSignal?) -> List<Track>>> = listOf(
        RescueRung.YOUTUBE to ::rungYoutube,
        RescueRung.ITUNES to ::rungItunes,
        RescueRung.VARIANT to ::rungVariant,
        RescueRung.ALBUM to ::rungAlbum,
    )
    for ((rung, fire) in rungs) {
        if (signal?.aborted == true || NetworkRuntime.nowMs() >= deadline) break
        try {
            val tracks = fire(plan, deadline, signal)
            if (tracks.isNotEmpty()) return RescueOutcome(tracks, rung)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // A failed rung yields no row; report it and keep climbing.
            NetworkRuntime.bestEffortFailure("rescue.rung", t)
        }
    }
    return RescueOutcome(emptyList(), null)
}

// ── engine deps + result ────────────────────────────────────────────────

interface EngineDeps : SearchLearnDeps {
    fun artistAffinity(artist: String): Double = 0.0
    fun mutedArtists(): Set<String> = emptySet()
}

data class SearchV2Options(
    val signal: AbortSignal? = null,
    val deps: EngineDeps? = null,
    val onEarly: ((SearchV2Result) -> Unit)? = null,
)

data class SearchV2Result(
    val tracks: List<Track>,
    val degraded: Boolean,
    val latencyMs: Long,
    val plan: SearchPlan,
    val corrected: String? = null,
    val correlationId: String,
    val probes: List<String> = emptyList(),
    val topReason: String? = null,
    val sigState: String? = null,
    val partialArtists: List<String>? = null,
    val relaxedFrom: String? = null,
    val relaxedQuery: String? = null,
)

private var corrSeq = 0L

private fun correlationId(): String =
    "${NetworkRuntime.nowMs().toString(36)}-${(++corrSeq).toString(36)}-${(corrSeq * 2654435761L and 0xFFFFFF).toString(36)}"

private fun withReasonCode(row: RankedRow, code: String): RankedRow {
    row.reasonCode = code
    return row
}

suspend fun searchMusicV2(query: String, opts: SearchV2Options = SearchV2Options()): SearchV2Result {
    val t0 = NetworkRuntime.nowMs()
    val deps = opts.deps
    val plan = planSearch(query)
    val corrId = correlationId()
    val base = { tracks: List<Track>, degraded: Boolean, latency: Long ->
        SearchV2Result(
            tracks = tracks,
            degraded = degraded,
            latencyMs = latency,
            plan = plan,
            corrected = correctedQuery(plan),
            correlationId = corrId,
        )
    }

    if (plan.kind == "browse") {
        return base(emptyList(), false, 0)
    }

    val learningDeferred = if (deps != null && !deps.disabled()) {
        searchScope.async {
            val eng = engagementForQuery(deps, plan.normalized)
            val muted = try {
                deps.mutedArtists()
            } catch (caught: Throwable) {
                if (caught is CancellationException) throw caught
                emptySet()
            }
            val resolved = recallResolve(deps, plan.normalized)
            Triple(eng, muted, resolved)
        }
    } else null

    val originDeferred = if (plan.kind == "lyric_fragment") {
        searchScope.async {
            try {
                searchLyricByFragment(plan.normalized, opts.signal)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }
    } else null

    val retrieval = retrieve(plan, 30, opts.signal)
    if (retrieval.cacheHit && opts.signal?.aborted != true) {
        val tracks = retrieval.pools.firstOrNull()?.tracks ?: emptyList()
        return base(tracks, false, NetworkRuntime.nowMs() - t0).copy(
            topReason = tracks.firstOrNull()?.reason,
            sigState = retrieval.sigState,
            partialArtists = retrieval.partialArtists,
        )
    }

    val pools = ArrayList(retrieval.pools)
    val origin = try {
        originDeferred?.await()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }
    if (origin != null && opts.signal?.aborted != true) {
        try {
            val firstArtist = origin.artist.split(",").firstOrNull()?.trim() ?: ""
            val originTracks = searchSaavn("${origin.title} $firstArtist".trim(), 15, opts.signal)
            if (originTracks.isNotEmpty()) pools.add(Pool("origin", originTracks))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Origin expansion is opportunistic; the primary pool is intact.
            NetworkRuntime.bestEffortFailure("search.origin.resolve", t)
        }
    }

    val verified = verifySet(plan, pools)
    val (engagement, muted, resolved) = try {
        learningDeferred?.await() ?: Triple(emptyMap(), emptySet(), null)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        Triple(emptyMap(), emptySet(), null)
    }
    val affinity = HashMap<String, Double>()
    if (deps != null) {
        for (row in verified.rows) {
            val artists = row.track.artistsFull ?: listOf(row.track.artist)
            for (a in artists) {
                val key = a.lowercase(Locale.ROOT)
                if (!affinity.containsKey(key)) {
                    val v = try {
                        deps.artistAffinity(key)
                    } catch (caught: Throwable) {
                        if (caught is CancellationException) throw caught
                        0.0
                    }
                    if (v > 0) affinity[key] = v
                }
            }
        }
    }
    val rankCtx = RankContext(engagement, affinity, muted)

    val earlyRanked = rankRows(plan, verified.rows, rankCtx)
    if (opts.onEarly != null && earlyRanked.isNotEmpty() && opts.signal?.aborted != true) {
        opts.onEarly.invoke(
            base(toTrackList(earlyRanked, plan.kind), false, NetworkRuntime.nowMs() - t0).copy(
                probes = retrieval.probes,
            ),
        )
    }

    var ranked: List<RankedRow> = earlyRanked
    var sigState: String? = null
    var partialArtists: List<String>? = null
    var rescueTracks: List<Track>? = null

    if (plan.kind == "artist_title" && opts.signal?.aborted != true) {
        val unmet = sigUnmet(plan, earlyRanked)
        if (unmet) {
            val rescue = runRescueLadder(plan, opts.signal)
            if (rescue.tracks.isNotEmpty()) {
                rescueTracks = rescue.tracks
                val merged = verifySet(
                    plan,
                    listOf(
                        Pool("rescue", rescue.tracks),
                        Pool("organic", toTrackList(earlyRanked, plan.kind)),
                    ),
                )
                ranked = rankRows(plan, merged.rows, rankCtx)
                sigState = "rescued"
            } else {
                sigState = if (earlyRanked.any { it.queryMatch >= 0.5 }) "partial" else "zero"
                if (sigState == "partial") {
                    val seen = HashSet<String>()
                    val list = ArrayList<String>()
                    for (r in earlyRanked.filter { it.queryMatch >= 0.5 }) {
                        val artists = r.track.artistsFull ?: listOf(r.track.artist)
                        for (a in artists) {
                            val key = a.lowercase(Locale.ROOT)
                            if (seen.add(key)) list.add(a)
                        }
                    }
                    partialArtists = list.take(8)
                }
            }
        } else {
            sigState = "hit"
        }
    } else if (plan.kind == "entity_title" && earlyRanked.isNotEmpty() && opts.signal?.aborted != true) {
        if (titleAuthorityMissing(earlyRanked)) {
            val rescue = runRescueLadder(plan, opts.signal)
            if (rescue.tracks.isNotEmpty()) {
                rescueTracks = rescue.tracks
                val merged = verifySet(
                    plan,
                    listOf(
                        Pool("rescue", rescue.tracks),
                        Pool("organic", toTrackList(earlyRanked, plan.kind)),
                    ),
                )
                ranked = rankRows(plan, merged.rows, rankCtx)
                sigState = "rescued"
            }
        } else {
            sigState = "hit"
        }
    }

    // SIG paint contract (P0-2 re-injection + rank-1 promotion)
    if (sigState == "rescued") {
        var ri = ranked.indexOfFirst { it.track.rescued }
        if (ri == -1 && rescueTracks != null) {
            val ids = ranked.map { it.id }.toSet()
            val reinjected = rescueTracks
                .filter { !ids.contains(it.id) }
                .map {
                    RankedRow(
                        track = it,
                        pool = "rescue",
                        poolRank = 0,
                        score = 10.0,
                        artistMatch = 1.0,
                        queryMatch = 1.0,
                        reasonCode = "MATCHES_SEARCH",
                    )
                }
            ranked = reinjected + ranked
            ri = if (reinjected.isNotEmpty()) 0 else -1
        }
        if (ri > 0) {
            val hit = ranked[ri]
            val moved = listOf(withReasonCode(hit, "MATCHES_SEARCH")) + ranked.filterIndexed { i, _ -> i != ri }
            ranked = moved
        }
    }

    // fragment memory injection (lyric plans only)
    val remembered = resolved
    if (remembered != null && plan.kind == "lyric_fragment") {
        val row = ranked.firstOrNull { it.id == remembered.trackId }
        val artistOk = plan.artistTokens.isEmpty() || (row?.artistMatch ?: 0.0) >= 1 || ranked.isEmpty()
        if (artistOk) {
            val idx = ranked.indexOfFirst { it.id == remembered.trackId }
            if (idx > 0) {
                val hit = ranked[idx]
                val moved = hit.copy(
                    poolRank = 0,
                    score = hit.score + 1.5,
                    reasonCode = "YOUR_PAST_CLICK",
                )
                ranked = listOf(moved) + ranked.filterIndexed { i, _ -> i != idx }
            } else if (idx == -1 && ranked.isEmpty()) {
                val rememberedTrack = Track(
                    id = remembered.trackId,
                    title = remembered.title,
                    artist = remembered.artist,
                    artwork = "",
                    duration = 0.0,
                    source = TrackSource.SAAVN,
                    saavnId = remembered.saavnId,
                )
                ranked = listOf(
                    RankedRow(
                        track = rememberedTrack,
                        pool = "memory",
                        poolRank = 0,
                        score = 5.0,
                        artistMatch = 0.0,
                        queryMatch = 0.0,
                        reasonCode = "YOUR_PAST_CLICK",
                    ),
                )
            }
        }
    }

    // ORIGIN BOOST (LRCLIB fragment match)
    if (origin != null && ranked.isNotEmpty()) {
        val oTitle = origin.title.lowercase(Locale.ROOT).trim()
        val oArtistFirst = origin.artist.lowercase(Locale.ROOT).split(",").firstOrNull()?.trim() ?: ""
        var boosted = false
        ranked = ranked.map { r ->
            val rt = r.track.title.lowercase(Locale.ROOT)
            val baseTitle = rt.split(" (", limit = 2).firstOrNull() ?: rt
            val titleHit = rt.contains(oTitle) || oTitle.contains(baseTitle)
            val artistHit = r.track.artist.lowercase(Locale.ROOT).contains(oArtistFirst)
            if (titleHit && artistHit && !boosted) {
                boosted = true
                r.copy(
                    track = r.track.copy(lyricMatch = true, matchedLine = origin.line),
                    score = r.score + 2.5,
                    reasonCode = "LYRIC_MATCH",
                )
            } else r
        }
        if (boosted) {
            ranked = ranked.sortedWith(compareByDescending<RankedRow> { it.score }.thenBy { it.id })
        }
    }

    var tracks = toTrackList(ranked, plan.kind)
    var relaxedFrom: String? = null
    var relaxedQuery: String? = null

    // HONEST ZERO (S6 / SIG M2.1)
    val qn = plan.normalized
    val artistAxisHit = qn.length >= 3 && ranked.any { r ->
        (r.track.artistsFull ?: listOf(r.track.artist))
            .any { c -> c.lowercase(Locale.ROOT).startsWith(qn) }
    }
    val anyRelevant = ranked.any { it.queryMatch >= 0.34 } || artistAxisHit
    if (!anyRelevant && ranked.isNotEmpty()) {
        tracks = emptyList()
    }

    // S4 recovery ladder (thin/zero only — never after a SIG rescue)
    if (tracks.size < THIN_THRESHOLD && opts.signal?.aborted != true && sigState != "rescued") {
        val deadline = NetworkRuntime.nowMs() + 1500
        var rungsUsed = 0
        var rungPlan = plan
        for (rung in RELAXATION_RUNGS) {
            if (tracks.size >= THIN_THRESHOLD || rungsUsed >= 2) break
            if (NetworkRuntime.nowMs() >= deadline) break
            val next = rung(rungPlan) ?: continue
            if (next.cacheKey == rungPlan.cacheKey) continue
            rungPlan = next
            rungsUsed += 1
            try {
                val r2 = retrieve(next, 20, opts.signal)
                if (opts.signal?.aborted == true) break
                val v2 = verifySet(next, r2.pools)
                val rk2 = rankRows(next, v2.rows, rankCtx)
                if (rk2.size > tracks.size) {
                    tracks = toTrackList(rk2, next.kind)
                    relaxedFrom = plan.raw.trim()
                    relaxedQuery = next.normalized
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // A failed relaxation rung is reported; the ladder continues.
                NetworkRuntime.bestEffortFailure("relaxation.rung", t)
            }
        }
    }

    val degraded = tracks.isNotEmpty() && tracks.all { it.source == TrackSource.ITUNES }
    if (opts.signal?.aborted != true) {
        rememberResults(plan, tracks, sigState, partialArtists)
    }

    return base(tracks, degraded, NetworkRuntime.nowMs() - t0).copy(
        probes = retrieval.probes,
        topReason = tracks.firstOrNull()?.reason,
        sigState = sigState,
        partialArtists = partialArtists,
        relaxedFrom = relaxedFrom,
        relaxedQuery = relaxedQuery,
    )
}

// ── legacy aggregator (A36) ──────────────────────────────────────────────

private fun dedupeKey(t: Track): String =
    "${t.title.lowercase(Locale.ROOT).trim()}|${t.artist.lowercase(Locale.ROOT).trim()}"

suspend fun searchMusic(query: String): SearchResult {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return SearchResult(emptyList(), false)

    val saavn = try {
        searchSaavn(trimmed)
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        emptyList()
    }
    if (saavn.size >= 8) return SearchResult(saavn, false)

    val itunes = try {
        searchItunes(trimmed)
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        emptyList()
    }
    val seen = saavn.map(::dedupeKey).toMutableSet()
    val merged = saavn.toMutableList()
    for (t in itunes) {
        val key = dedupeKey(t)
        if (seen.add(key)) merged.add(t)
    }
    return SearchResult(merged, saavn.isEmpty() && itunes.isNotEmpty())
}
