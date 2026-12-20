package com.tsf.music.core.search

import com.tsf.music.core.model.Track
import com.tsf.music.core.network.AbortSignal
import com.tsf.music.core.network.AutocompleteBundle
import com.tsf.music.core.network.FetchException
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.getAutocomplete
import com.tsf.music.core.network.getSongById
import com.tsf.music.core.network.searchItunes
import com.tsf.music.core.network.searchSaavn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.ConcurrentHashMap

/**
 * SEARCH V2 · S1 — RETRIEVE (parallel fan-out, wall-time = max probe).
 *
 * Exact Kotlin port of `src/search/retrieve.ts` (invariant B9).
 */

const val CACHE_MAX: Int = 200
const val CACHE_TTL_MS: Long = 10L * 60L * 1000L

data class Pool(val pool: String, val tracks: List<Track>)

data class SigDeclaration(
    val sigState: String? = null,
    val partialArtists: List<String>? = null,
)

private data class CacheEntry(
    val at: Long,
    val tracks: List<Track>,
    val sigState: String? = null,
    val partialArtists: List<String>? = null,
)

private val resultCache = LinkedHashMap<String, CacheEntry>()
private val inFlight = ConcurrentHashMap<String, Deferred<List<List<Track>>>>()
private val searchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

private fun cacheGet(key: String): CacheEntry? = synchronized(resultCache) {
    val hit = resultCache[key] ?: return null
    if (NetworkRuntime.nowMs() - hit.at < CACHE_TTL_MS) {
        resultCache.remove(key)
        resultCache[key] = hit
        return hit
    }
    resultCache.remove(key)
    null
}

private fun cacheSet(key: String, entry: CacheEntry) {
    synchronized(resultCache) {
        resultCache.remove(key)
        resultCache[key] = entry
        while (resultCache.size > CACHE_MAX) {
            val oldest = resultCache.keys.firstOrNull() ?: break
            resultCache.remove(oldest)
        }
    }
}

/**
 * Probe strings for a plan (unique, connectors never enter a probe,
 * variants ride title kinds, hard cap 4 — wall time = max probe).
 */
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
            if (title.isNotEmpty() && !out.contains(title)) out.add(title)
            val withArtist = if (plan.artistTokens.isNotEmpty()) {
                "$title ${plan.artistTokens.joinToString(" ")}".trim()
            } else {
                ""
            }
            if (withArtist.isNotEmpty() && !out.contains(withArtist)) out.add(withArtist)
            for (v in plan.variants) if (!out.contains(v)) out.add(v)
            out.take(4)
        }
        "lyric_fragment" -> (listOf(plan.normalized) + plan.windows).take(3)
        else -> listOf(plan.normalized)
    }
}

data class RetrievalResult(
    val pools: List<Pool>,
    val autocomplete: AutocompleteBundle? = null,
    val topQueryTrack: Track? = null,
    val cacheHit: Boolean = false,
    val probes: List<String> = emptyList(),
    val sigState: String? = null,
    val partialArtists: List<String>? = null,
)

/**
 * Run the fan-out for a plan. Never throws — probe failures degrade to
 * empty pools; cache hits and shared in-flight generations answer first.
 */
suspend fun retrieve(
    plan: SearchPlan,
    limit: Int = 30,
    signal: AbortSignal? = null,
): RetrievalResult {
    val cached = cacheGet(plan.cacheKey)
    if (cached != null) {
        return RetrievalResult(
            pools = listOf(Pool("cache", cached.tracks)),
            cacheHit = true,
            probes = emptyList(),
            sigState = cached.sigState,
            partialArtists = cached.partialArtists,
        )
    }
    val existing = inFlight[plan.cacheKey]
    if (existing != null) {
        val tracks = try {
            existing.await().flatten()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("search.retrieve.inflight", t)
            emptyList()
        }
        return RetrievalResult(
            pools = listOf(Pool("cache", tracks)),
            cacheHit = true,
            probes = emptyList(),
        )
    }

    val probeStrings = probesFor(plan)
    val corrected = correctedQuery(plan)
    val allProbes = if (corrected != null && corrected != plan.normalized) {
        probeStrings + corrected
    } else {
        probeStrings
    }
    val jobProbes = allProbes.take(4)

    val job = searchScope.async {
        // TS parity (`retrieve.ts` Promise.all): every probe starts together,
        // so wall time is the slowest probe, never the sum. `map` preserves
        // the p1..pN index order while `awaitAll` keeps one failure local.
        coroutineScope {
            jobProbes.map { q ->
                async {
                    try {
                        searchSaavn(q, limit, signal)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        NetworkRuntime.bestEffortFailure("search.retrieve.probe", t)
                        emptyList<Track>()
                    }
                }
            }.awaitAll()
        }
    }
    inFlight[plan.cacheKey] = job
    job.invokeOnCompletion { inFlight.remove(plan.cacheKey, job) }

    // autocomplete + topquery resolve concurrently with the search probes
    val topQueryJob = searchScope.async {
        val ac = try {
            getAutocomplete(plan.normalized, signal)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("search.retrieve.autocomplete", t)
            null
        }
        var topTrack: Track? = null
        val top = ac?.topQuery
        if (top != null && top.type == "song" && top.id.isNotEmpty() && signal?.aborted != true) {
            topTrack = try {
                getSongById(top.id, signal)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("search.retrieve.topquery", t)
                null
            }
        }
        ac to topTrack
    }

    val poolsRaw = try {
        job.await()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("search.retrieve.pools", t)
        allProbes.take(4).map { emptyList<Track>() }
    }
    val topResult = try {
        topQueryJob.await()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("search.retrieve.topquery", t)
        null to null
    }
    val ac = topResult.first
    val topQueryTrack = topResult.second

    // results feed the lexicon (titles/artists become correction vocab)
    val feedTerms = ArrayList<String?>()
    for (pool in poolsRaw) {
        for (t in pool.take(10)) {
            feedTerms.add(t.title)
            val artists = t.artistsFull?.takeIf { it.isNotEmpty() } ?: listOf(t.artist)
            feedTerms.addAll(artists)
        }
    }
    feedLexicon(feedTerms)

    val pools = ArrayList<Pool>()
    allProbes.take(4).forEachIndexed { i, _ ->
        pools.add(Pool("p${i + 1}", poolsRaw.getOrNull(i) ?: emptyList()))
    }
    if (topQueryTrack != null) {
        pools.add(Pool("topquery", listOf(topQueryTrack)))
    }

    // iTunes top-up ONLY on merged thinness
    val mergedCount = pools.flatMap { it.tracks }.map { it.id }.toSet().size
    if (mergedCount < 8 && signal?.aborted != true) {
        try {
            val it = searchItunes(plan.normalized, 20, signal)
            if (it.isNotEmpty()) pools.add(Pool("itunes", it))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("search.retrieve.itunes", t)
        }
    }

    return RetrievalResult(
        pools = pools,
        autocomplete = ac,
        topQueryTrack = topQueryTrack,
        cacheHit = false,
        probes = allProbes,
    )
}

/** Cache write — called by orchestrator AFTER rank. */
fun rememberResults(
    plan: SearchPlan,
    tracks: List<Track>,
    sig: SigDeclaration = SigDeclaration(),
) {
    if (tracks.isNotEmpty()) {
        cacheSet(
            plan.cacheKey,
            CacheEntry(
                at = NetworkRuntime.nowMs(),
                tracks = tracks.take(30),
                sigState = sig.sigState,
                partialArtists = sig.partialArtists,
            ),
        )
    }
}

fun cacheSize(): Int = synchronized(resultCache) { resultCache.size }

/** Test/eval hook — drain the result cache + in-flight map. */
fun clearSearchCaches() {
    synchronized(resultCache) { resultCache.clear() }
    inFlight.clear()
}
