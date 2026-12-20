package com.tsf.music.core.search

import com.tsf.music.core.mindbeat.ARTIST_PRIORS
import com.tsf.music.core.mindbeat.GENRE_PRIORS
import com.tsf.music.core.mindbeat.MOOD_PRIORS
import com.tsf.music.core.model.SearchReasonCode
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.ARTIST_SEEDS
import com.tsf.music.core.network.LyricOrigin
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.searchLyricByFragment
import com.tsf.music.core.network.searchSaavn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * SEARCH V2 — the engine orchestrator (S0→S5).
 *
 * Exact Kotlin port of `src/api/music.ts` searchMusicV2 (invariant B27):
 *   S0 plan (classify + SymSpell)  →  S1 parallel probes (abortable)
 *   →  S2 id-dedupe + version-cluster (+ lyric verify V1/V2)
 *   →  S3 rank (deterministic + truthful reasons)  →  paint
 *   →  S4 relaxation ladder if thin  →  S5 learn (after paint)
 */

private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private val corrCounter = AtomicLong(0)

private fun correlationId(): String =
    "${NetworkRuntime.nowMs().toString(36)}-${corrCounter.incrementAndGet().toString(36)}"

/** Assemble the SymSpell lexicon + classifier vocab (lazy, once). */
private val lexiconInitLock = Any()
@Volatile private var lexiconInitDone = false
private var lexiconInitInFlight: CompletableDeferred<Unit>? = null

/** TS `music.ts` defaults: mood keys/words + genre keys become vibe vocab. */
private fun defaultVibeWords(): List<String> {
    val words = LinkedHashSet<String>()
    for (mood in MOOD_PRIORS) {
        words.add(mood.key)
        words.addAll(mood.words)
    }
    words.addAll(GENRE_PRIORS.keys)
    return words.toList()
}

/** TS `music.ts` defaults: prior artists + provider seeds + caller extras. */
private fun defaultArtists(extraArtists: List<String>): List<String> =
    ARTIST_PRIORS.keys.toList() + ARTIST_SEEDS.map { it.name } + extraArtists

/**
 * Cold-start initialization, shared by concurrent callers exactly like the
 * TS memoized promise: the first caller owns the work, later callers await
 * the same result. A failed/cancelled init clears the in-flight slot so a
 * later call can retry instead of being permanently marked initialized.
 */
suspend fun initSearchEngine(
    deps: LearnDeps? = null,
    extraArtists: List<String> = emptyList(),
) {
    val waiter: CompletableDeferred<Unit>
    val owner: Boolean
    synchronized(lexiconInitLock) {
        if (lexiconInitDone) return
        val inFlight = lexiconInitInFlight
        if (inFlight != null) {
            owner = false
            waiter = inFlight
        } else {
            owner = true
            waiter = CompletableDeferred()
            lexiconInitInFlight = waiter
        }
    }
    if (!owner) {
        waiter.await()
        return
    }
    try {
        if (knownArtistLexicon().isEmpty()) {
            registerArtistLexicon(defaultArtists(extraArtists))
        } else if (extraArtists.isNotEmpty()) {
            registerArtistLexicon(knownArtistLexicon().toList() + extraArtists)
        }
        if (knownVibeVocab().isEmpty()) {
            registerVibeVocab(defaultVibeWords())
        }
        var restored = false
        if (deps != null) {
            val snap = try {
                deps.kvGet<String>(SNAPSHOT_KEY)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                NetworkRuntime.bestEffortFailure("search.engine.initSnapshot", t)
                null
            }
            if (!snap.isNullOrEmpty()) restored = restoreLexicon(snap)
        }
        if (!restored && !lexiconReady()) {
            buildLexicon(listOf(knownArtistLexicon().toList(), knownVibeVocab().toList()))
        }
        synchronized(lexiconInitLock) {
            lexiconInitDone = true
            lexiconInitInFlight = null
        }
        waiter.complete(Unit)
    } catch (t: Throwable) {
        synchronized(lexiconInitLock) {
            lexiconInitInFlight = null
        }
        waiter.completeExceptionally(t)
        throw t
    }
}

/** Test-only cold-process reset; never called from production paths. */
internal fun resetSearchEngineForTests() {
    synchronized(lexiconInitLock) {
        lexiconInitDone = false
        lexiconInitInFlight = null
    }
    registerArtistLexicon(emptyList())
    registerVibeVocab(emptyList())
    resetLexiconForTests()
}

/** Persist the lexicon snapshot (fire-and-forget after searches). */
private fun persistLexicon(deps: LearnDeps) {
    engineScope.launch {
        try {
            deps.kvSet(SNAPSHOT_KEY, snapshotLexicon())
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            NetworkRuntime.bestEffortFailure("search.engine.persistLexicon", t)
        }
    }
}

private fun toTrackList(ranked: List<RankedRow>): List<Track> = withReasonLines(ranked)

private data class Learning(
    val engagement: Map<String, Double>,
    val muted: Set<String>,
    val resolved: ResolvedFragment?,
)

/**
 * The V2 search pipeline. Never throws — failures degrade to empty.
 */
suspend fun searchMusicV2(
    query: String,
    opts: SearchV2Options = SearchV2Options(),
): SearchV2Result {
    val t0 = NetworkRuntime.nowMs()
    val deps = opts.deps
    initSearchEngine(deps)
    val plan = planSearch(query)
    val corrId = correlationId()
    val corrected = correctedQuery(plan)

    if (plan.kind == "browse") {
        return SearchV2Result(
            tracks = emptyList(),
            degraded = false,
            latencyMs = 0,
            plan = plan,
            corrected = corrected,
            correlationId = corrId,
            probes = emptyList(),
        )
    }

    // ── S5 learning reads fire CONCURRENTLY with S1
    val learning: Deferred<Learning>? =
        if (deps != null && !deps.disabled()) {
            engineScope.async {
                val engagement = try {
                    engagementForQuery(deps, plan.normalized)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    NetworkRuntime.bestEffortFailure("search.engine.engagement", t)
                    emptyMap()
                }
                val muted = try {
                    deps.mutedArtists()
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    NetworkRuntime.bestEffortFailure("search.engine.muted", t)
                    emptySet()
                }
                val resolved = try {
                    recallResolve(deps, plan.normalized)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    NetworkRuntime.bestEffortFailure("search.engine.recall", t)
                    null
                }
                Learning(engagement, muted, resolved)
            }
        } else {
            null
        }

    // ── S1 lyric fragment resolver fires in parallel with probes
    val originJob: Deferred<LyricOrigin?>? =
        if (plan.kind == "lyric_fragment") {
            engineScope.async {
                try {
                    searchLyricByFragment(plan.normalized, opts.signal)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    NetworkRuntime.bestEffortFailure("search.engine.origin", t)
                    null
                }
            }
        } else {
            null
        }

    val retrieval = retrieve(plan, limit = 30, signal = opts.signal)

    if (retrieval.cacheHit && opts.signal?.aborted != true) {
        val tracks = retrieval.pools.firstOrNull()?.tracks ?: emptyList()
        return SearchV2Result(
            tracks = tracks,
            degraded = false,
            latencyMs = NetworkRuntime.nowMs() - t0,
            plan = plan,
            topReason = tracks.firstOrNull()?.reason,
            corrected = corrected,
            correlationId = corrId,
            probes = emptyList(),
            sigState = retrieval.sigState,
            partialArtists = retrieval.partialArtists,
        )
    }

    // ── S2 verify + origin probe when LRCLIB identified the song
    val pools = retrieval.pools.toMutableList()
    val origin: LyricOrigin? = if (plan.kind == "lyric_fragment") {
        try {
            originJob?.await()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("search.engine.originAwait", t)
            null
        }
    } else {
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
            NetworkRuntime.bestEffortFailure("search.engine.originResolve", t)
        }
    }

    val verified = verifySet(plan, pools)

    val learned = if (learning != null) {
        try {
            learning.await()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("search.engine.learning", t)
            Learning(emptyMap(), emptySet(), null)
        }
    } else {
        Learning(emptyMap(), emptySet(), null)
    }
    val engagement = learned.engagement
    val muted = learned.muted
    val resolved = learned.resolved

    val affinity = LinkedHashMap<String, Double>()
    if (deps != null) {
        for (row in verified.rows) {
            val artists = row.artistsFull ?: listOf(row.artist)
            for (a in artists) {
                val key = a.lowercase(Locale.ROOT)
                if (!affinity.containsKey(key)) {
                    val v = try {
                        deps.artistAffinity(key)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        NetworkRuntime.bestEffortFailure("search.engine.affinity", t)
                        0.0
                    }
                    if (v > 0) affinity[key] = v
                }
            }
        }
    }

    fun rankCtx(): RankContext = RankContext(
        engagement = engagement,
        artistAffinity = affinity,
        mutedArtists = muted,
        sessionVibe = deps?.sessionVibe(),
        energyOf = if (deps != null) {
            { row -> deps.trackEnergy(row.title, row.artist) }
        } else {
            null
        },
    )

    // ── S3 rank
    val earlyRanked = rankRows(plan, verified.rows, rankCtx())

    if (opts.onEarly != null && earlyRanked.isNotEmpty() && opts.signal?.aborted != true) {
        opts.onEarly.invoke(
            SearchV2Result(
                tracks = toTrackList(earlyRanked),
                degraded = false,
                latencyMs = NetworkRuntime.nowMs() - t0,
                probes = retrieval.probes,
                plan = plan,
                corrected = corrected,
                correlationId = corrId,
            ),
        )
    }

    // ── SIG GATE (M3)
    var ranked: List<RankedRow> = earlyRanked
    var sigState: String? = null
    var partialArtists: List<String>? = null
    var rescueTracks: List<Track>? = null
    val artistPlan = plan.kind == "artist_title"
    if (artistPlan && opts.signal?.aborted != true) {
        val unmet = sigUnmet(plan, earlyRanked)
        if (unmet) {
            val rescue = runRescueLadder(plan, RescueDeps(signal = opts.signal))
            if (rescue.tracks.isNotEmpty()) {
                rescueTracks = rescue.tracks
                val merged = verifySet(
                    plan,
                    listOf(
                        Pool("rescue", rescue.tracks),
                        Pool("organic", toTrackList(earlyRanked)),
                    ),
                )
                ranked = rankRows(plan, merged.rows, rankCtx())
                sigState = SIG_RESCUED
            } else {
                sigState = if (earlyRanked.any { it.queryMatch >= 0.5 }) SIG_PARTIAL else SIG_ZERO
                if (sigState == SIG_PARTIAL) {
                    val seen = HashSet<String>()
                    val list = ArrayList<String>()
                    for (r in earlyRanked.filter { it.queryMatch >= 0.5 }) {
                        val artists = r.artistsFull ?: listOf(r.artist)
                        for (a in artists) {
                            val key = a.lowercase(Locale.ROOT)
                            if (seen.add(key)) list.add(a)
                        }
                    }
                    partialArtists = list.take(8)
                }
            }
        } else {
            sigState = SIG_HIT
        }
    } else if (plan.kind == "entity_title" && earlyRanked.isNotEmpty() && opts.signal?.aborted != true) {
        if (titleAuthorityMissing(earlyRanked)) {
            val rescue = runRescueLadder(plan, RescueDeps(signal = opts.signal))
            if (rescue.tracks.isNotEmpty()) {
                rescueTracks = rescue.tracks
                val merged = verifySet(
                    plan,
                    listOf(
                        Pool("rescue", rescue.tracks),
                        Pool("organic", toTrackList(earlyRanked)),
                    ),
                )
                ranked = rankRows(plan, merged.rows, rankCtx())
                sigState = SIG_RESCUED
            }
        } else {
            sigState = SIG_HIT
        }
    }

    // SIG paint contract: rescued row IS the declared answer.
    if (sigState == SIG_RESCUED) {
        var ri = ranked.indexOfFirst { it.track.rescued }
        if (ri == -1 && rescueTracks != null) {
            val ids = ranked.map { it.id }.toSet()
            val reinjected = rescueTracks
                .filter { !ids.contains(it.id) }
                .map { t ->
                    RankedRow(
                        candidate = Candidate(t, poolRank = 0, pool = "rescue"),
                        score = 10.0,
                        artistMatch = 1.0,
                        queryMatch = 1.0,
                        reasonCode = SearchReasonCode.MATCHES_SEARCH,
                    )
                }
            ranked = reinjected + ranked
            ri = if (reinjected.isNotEmpty()) 0 else -1
        }
        if (ri > 0) {
            val hit = ranked[ri]
            ranked = listOf(hit.copy(reasonCode = SearchReasonCode.MATCHES_SEARCH)) +
                ranked.filterIndexed { i, _ -> i != ri }
        }
    }

    // fragment→track cache (§5.6 — lyric plans ONLY)
    val remembered = resolved
    if (remembered != null && plan.kind == "lyric_fragment") {
        val row = ranked.firstOrNull { it.id == remembered.trackId }
        val artistOk = plan.artistTokens.isEmpty() ||
            (row?.artistMatch ?: 0.0) >= 1.0 ||
            ranked.isEmpty()
        if (artistOk) {
            val idx = ranked.indexOfFirst { it.id == remembered.trackId }
            if (idx > 0) {
                val hit = ranked[idx]
                val moved = hit.copy(
                    candidate = hit.candidate.copy(poolRank = 0),
                    score = hit.score + 1.5,
                    reasonCode = SearchReasonCode.YOUR_PAST_CLICK,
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
                        candidate = Candidate(rememberedTrack, poolRank = 0, pool = "memory"),
                        score = 5.0,
                        artistMatch = 0.0,
                        queryMatch = 0.0,
                        reasonCode = SearchReasonCode.YOUR_PAST_CLICK,
                    ),
                )
            }
        }
    }

    // ORIGIN BOOST (S1): LRCLIB identified the song the fragment belongs to
    if (origin != null && ranked.isNotEmpty()) {
        val oTitle = origin.title.lowercase(Locale.ROOT).trim()
        val oArtistFirst = origin.artist.lowercase(Locale.ROOT).split(",").firstOrNull()?.trim() ?: ""
        var boosted = false
        ranked = ranked.map { r ->
            val rt = r.title.lowercase(Locale.ROOT)
            val baseTitle = rt.split(" (", limit = 2).firstOrNull() ?: rt
            val titleHit = rt.contains(oTitle) || oTitle.contains(baseTitle)
            val artistHit = r.artist.lowercase(Locale.ROOT).contains(oArtistFirst)
            if (titleHit && artistHit && !boosted) {
                boosted = true
                r.copy(
                    candidate = r.candidate.copy(
                        track = r.track.copy(lyricMatch = true, matchedLine = origin.line),
                    ),
                    score = r.score + 2.5,
                    reasonCode = SearchReasonCode.LYRIC_MATCH,
                )
            } else {
                r
            }
        }
        if (boosted) {
            ranked = ranked.sortedWith(
                compareByDescending<RankedRow> { it.score }.thenBy { it.id },
            )
        }
    }

    var tracks = toTrackList(ranked)
    var relaxedFrom: String? = null
    var relaxedQuery: String? = null

    // HONEST ZERO (S6 / SIG M2.1): never render unrelated rows as matches.
    val qn = plan.normalized
    val artistAxisHit = qn.length >= 3 &&
        ranked.any { r ->
            (r.artistsFull ?: listOf(r.artist))
                .any { c -> c.lowercase(Locale.ROOT).startsWith(qn) }
        }
    val anyRelevant = ranked.any { it.queryMatch >= 0.34 } || artistAxisHit
    if (!anyRelevant && ranked.isNotEmpty()) {
        tracks = emptyList()
    }

    // ── S4 recovery ladder (thin/zero only — never after a SIG rescue)
    if (tracks.size < THIN_THRESHOLD && opts.signal?.aborted != true && sigState != SIG_RESCUED) {
        val deadline = NetworkRuntime.nowMs() + 1500
        var rungsUsed = 0
        var rungPlan: SearchPlan = plan
        for (rung in RELAXATION_RUNGS) {
            if (tracks.size >= THIN_THRESHOLD || rungsUsed >= 2) break
            if (NetworkRuntime.nowMs() >= deadline) break
            val next: SearchPlan = rung(rungPlan) ?: continue
            if (next.cacheKey == rungPlan.cacheKey) continue
            rungPlan = next
            rungsUsed += 1
            try {
                val r2 = retrieve(next, 20, opts.signal)
                if (opts.signal?.aborted == true) break
                val v2 = verifySet(next, r2.pools)
                val rk2 = rankRows(next, v2.rows, rankCtx())
                if (rk2.size > tracks.size) {
                    tracks = toTrackList(rk2)
                    relaxedFrom = plan.raw.trim()
                    relaxedQuery = next.normalized
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("search.engine.relaxation", t)
            }
        }
    }

    val degraded = tracks.isNotEmpty() && tracks.all { it.source == TrackSource.ITUNES }
    if (opts.signal?.aborted != true) {
        rememberResults(plan, tracks, SigDeclaration(sigState, partialArtists))
    }

    val result = SearchV2Result(
        tracks = tracks,
        degraded = degraded,
        latencyMs = NetworkRuntime.nowMs() - t0,
        plan = plan,
        topReason = tracks.firstOrNull()?.reason,
        corrected = corrected,
        relaxedFrom = relaxedFrom,
        relaxedQuery = relaxedQuery,
        correlationId = corrId,
        probes = retrieval.probes,
        sigState = sigState,
        partialArtists = partialArtists,
    )

    // ── S5 learn (void — never on the critical path)
    if (deps != null && !deps.disabled()) {
        persistLexicon(deps)
    }

    return result
}
