package com.tsf.music

import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.recordingKey
import com.tsf.music.core.mindbeat.CatalogApi
import com.tsf.music.core.mindbeat.lookupBakedFeatures
import com.tsf.music.core.mindbeat.QueryCorrection
import com.tsf.music.core.mindbeat.vibeSearch as runVibeSearch
import com.tsf.music.core.network.AbortController
import com.tsf.music.core.network.AbortSignal
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.PerfMarks
import com.tsf.music.core.network.mergeUniqueTracks
import com.tsf.music.core.network.searchHasMore
import com.tsf.music.core.network.searchSaavn
import com.tsf.music.core.network.ytAvailable
import com.tsf.music.core.network.ytSearchMusic
import com.tsf.music.core.network.ytSearchMusicMore
import com.tsf.music.core.search.Candidate
import com.tsf.music.core.search.EngineDeps
import com.tsf.music.core.search.FRAGMENT_KEY
import com.tsf.music.core.search.LearnEvent
import com.tsf.music.core.search.ResolvedFragment
import com.tsf.music.core.search.SessionVibe
import com.tsf.music.core.search.SNAPSHOT_KEY
import com.tsf.music.core.search.SearchV2Options
import com.tsf.music.core.search.SearchV2Result
import com.tsf.music.core.search.YtAppendController
import com.tsf.music.core.search.YtAppendPage
import com.tsf.music.core.search.YtAppendPorts
import com.tsf.music.core.search.YtAppendState
import com.tsf.music.core.search.cancelPrefetch as cancelSearchPrefetch
import com.tsf.music.core.search.normalizeQuery
import com.tsf.music.core.search.prefetchSearch
import com.tsf.music.core.search.rememberResolve
import com.tsf.music.core.search.searchMusicV2
import com.tsf.music.core.search.shouldPrefetch
import com.tsf.music.core.search.verifyLyrics
import com.tsf.music.feature.core.NoteHit
import com.tsf.music.feature.core.PulseLyricsVerifier
import com.tsf.music.feature.core.PulseSearchBackend
import com.tsf.music.feature.core.PulseSearchPage
import com.tsf.music.feature.core.PulseSearchResponse
import com.tsf.music.feature.core.PulseVibePage
import com.tsf.music.feature.core.SearchSource
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Real `:app` implementation of the F18 Index search seam (#28).
 *
 * Wires the shipped search UI to the production `:core:search` pipeline
 * (`searchMusicV2`, post-paint `verifyLyrics`, catalog `prefetchSearch`,
 * `YtAppendController` continuations, seatbelt law in the UI),
 * `:core:network` providers and the real persisted store/content DB.
 *
 * `EngineDeps` persists the lexicon snapshot + fragment resolves through
 * the app's real SharedPreferences KV and honestly reports the unwired
 * MINDBEAT profile/ledger reads as neutral defaults.
 */
class TsfSearchBackend(
    private val runtime: TsfContainer.Runtime,
) : PulseSearchBackend {

    private class StoreEngineDeps(
        private val runtime: TsfContainer.Runtime,
    ) : EngineDeps {
        private val mindbeat get() = runtime.mindbeat.mindbeat

        override suspend fun <T> kvGet(key: String): T? = withContext(Dispatchers.IO) {
            when (key) {
                SNAPSHOT_KEY -> {
                    @Suppress("UNCHECKED_CAST")
                    runtime.kv.get(key) as? T
                }
                FRAGMENT_KEY -> {
                    val raw = runtime.kv.get(key) ?: return@withContext null
                    @Suppress("UNCHECKED_CAST")
                    decodeResolves(raw) as? T
                }
                else -> null
            }
        }

        override suspend fun kvSet(key: String, value: Any?) = withContext(Dispatchers.IO) {
            when (key) {
                SNAPSHOT_KEY -> {
                    val snap = value as? String
                    if (snap != null) runtime.kv.set(key, snap)
                }
                FRAGMENT_KEY -> {
                    @Suppress("UNCHECKED_CAST")
                    val map = value as? Map<String, ResolvedFragment>
                    if (map != null) runtime.kv.set(key, encodeResolves(map))
                }
                else -> NetworkRuntime.bestEffortFailure(
                    "app.search.kv",
                    IllegalArgumentException("unsupported search KV key: $key"),
                )
            }
        }

        /** S5 learning reads the real MINDBEAT ledger (SEARCH_CLICK joins). */
        override suspend fun eventsSince(ts: Long): List<LearnEvent> {
            val events = try {
                mindbeat.eventsSince(ts)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.search.eventsSince", t)
                null
            } ?: return emptyList()
            return events.map { e ->
                LearnEvent(
                    type = e.type.wire,
                    ts = e.ts,
                    trackId = e.trackId,
                    payload = e.payload,
                )
            }
        }

        /** The kill switch is the app-wide persisted MINDBEAT switch (C35/B23). */
        override fun disabled(): Boolean = mindbeat.recsDisabled()

        override fun artistAffinity(artist: String): Double {
            val profile = mindbeat.profile
            val key = artist.trim().lowercase(Locale.ROOT)
            return profile.artists[key]?.w ?: 0.0
        }

        override fun mutedArtists(): Set<String> =
            mindbeat.profile.corrections.mutedArtists.map { it.trim().lowercase(Locale.ROOT) }.toSet()

        /** BAR 3.8 — the room's target energy via the facade's vibe context. */
        override fun sessionVibe(): SessionVibe? {
            val ctx = mindbeat.searchVibeContext() ?: return null
            return SessionVibe(targetEnergy = ctx.targetEnergy, maxBonus = ctx.maxBonus)
        }

        override fun trackEnergy(title: String, artist: String): Double? =
            lookupBakedFeatures(title, artist)?.e
    }

    private val deps: EngineDeps = StoreEngineDeps(runtime)
    private val lock = Any()

    /**
     * #116 — VIBE catalog adapter mirroring TS `searchSaavnClean(qq, limit)`:
     * provider search deduped through `:core:network` and filtered by the
     * shared safety filter before intent ranking.
     */
    private class CleanSaavnCatalog(
        private val signal: AbortSignal?,
    ) : CatalogApi {
        override suspend fun search(query: String, limit: Int): List<Track> =
            SafetyFilter.filterClean(searchSaavn(query, limit = limit, signal = signal))

        override suspend fun artistTracks(artist: String, limit: Int): List<Track> =
            search("$artist songs", limit)

        override suspend fun trending(limit: Int): List<Track> =
            SafetyFilter.filterClean(searchSaavn("trending songs", limit = limit, signal = signal)).take(limit)
    }

    /**
     * Backend-owned, cancellable event scope (#144). A single confined lane
     * serializes query/click ledger writes and fragment persistence, and
     * [close] cancels pending work with the app shell instead of leaking
     * detached per-event jobs.
     */
    private val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    private var activeGen: Int = 0
    private var activeQuery: String? = null
    private var activeSource: SearchSource? = null
    private var activeAbort: AbortController? = null
    private var activeYt: YtSession? = null
    private var activeCatalogRows: List<Track> = emptyList()

    /** One live YouTube search continuation session. */
    private inner class YtSession(
        val gen: Int,
        val controller: AbortController,
    ) : YtAppendPorts {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val stateLock = Any()
        private var cont: String? = null
        private var rows: List<Track> = emptyList()
        private var hasMore: Boolean = false
        private var endNote: String? = null

        val appendController = YtAppendController(this, scope)

        fun init(continuation: String?, initialRows: List<Track>) {
            synchronized(stateLock) {
                cont = continuation
                rows = initialRows
                hasMore = continuation != null && initialRows.isNotEmpty()
                endNote = null
            }
        }

        fun continuation(): String? = synchronized(stateLock) { cont }
        fun rowsSnapshot(): List<Track> = synchronized(stateLock) { rows }
        fun stateSnapshot(): YtAppendState = synchronized(stateLock) { YtAppendState(hasMore, endNote) }
        fun close() {
            scope.cancel()
        }

        override suspend fun fetchMore(cont: String, signal: AbortSignal?): YtAppendPage {
            val more = ytSearchMusicMore(cont, 30, signal)
            return YtAppendPage(
                tracks = more.tracks,
                continuation = more.continuation,
                error = more.error == true,
            )
        }

        override fun getCont(): String? = synchronized(stateLock) { cont }

        override fun setCont(c: String?) {
            synchronized(stateLock) { cont = c }
        }

        override fun getRows(): List<Track> = synchronized(stateLock) { rows }

        override fun publishRows(rows: List<Track>) {
            synchronized(stateLock) { this.rows = rows }
        }

        override fun publishState(s: YtAppendState) {
            synchronized(stateLock) {
                hasMore = s.hasMore
                endNote = s.endNote
            }
        }

        override fun isCurrentGen(gen: Int): Boolean = synchronized(lock) {
            activeGen == gen && activeYt === this
        }

        override fun getSignal(): AbortSignal? = controller.signal

        override var setBusy: ((Boolean) -> Unit)? = null
    }

    private fun abortActiveLocked() {
        activeAbort?.abort()
        activeAbort = null
        activeYt?.close()
        activeYt = null
        activeCatalogRows = emptyList()
        activeQuery = null
        activeSource = null
        // B23/#110: replaced/cancelled/YouTube searches never inherit a
        // stale catalog click correlation.
        activeCorrelation = null
    }

    /** Tears down the owned event scope when the shell is disposed. */
    fun close() {
        synchronized(lock) { abortActiveLocked() }
        eventScope.cancel()
    }

    override suspend fun search(
        query: String,
        source: SearchSource,
        page: Int,
        onEarly: (PulseSearchPage) -> Unit,
    ): PulseSearchResponse {
        val q = query.trim()
        if (q.isEmpty()) return PulseSearchResponse(PulseSearchPage())
        if (page <= 1) {
            // F32/[TSF-PERF]: search latency = search-run → first results
            // mark (port of SearchScreen.tsx:409).
            PerfMarks.mark("search-run", q)
            val ctrl = AbortController()
            val gen: Int
            synchronized(lock) {
                abortActiveLocked()
                activeGen += 1
                gen = activeGen
                activeQuery = q
                activeSource = source
                activeAbort = ctrl
            }
            return when (source) {
                SearchSource.CATALOG -> searchCatalogFirst(q, gen, ctrl, onEarly)
                SearchSource.YOUTUBE -> searchYoutubeFirst(q, gen, ctrl)
            }
        }
        return when (source) {
            SearchSource.CATALOG -> searchCatalogMore(q, page)
            SearchSource.YOUTUBE -> searchYoutubeMore(q)
        }
    }

    private suspend fun searchCatalogFirst(
        query: String,
        gen: Int,
        ctrl: AbortController,
        onEarly: (PulseSearchPage) -> Unit,
    ): PulseSearchResponse {
        val result: SearchV2Result = searchMusicV2(
            query,
            SearchV2Options(
                signal = ctrl.signal,
                deps = deps,
                onEarly = { early ->
                    if (!ctrl.signal.aborted && isCurrent(gen)) {
                        // F32/[TSF-PERF]: progressive rows painted early
                        // (port of SearchScreen.tsx:494).
                        PerfMarks.mark("search-early", early.tracks.size.toString())
                        onEarly(early.toPage())
                    }
                },
            ),
        )
        if (ctrl.signal.aborted || !isCurrent(gen)) {
            return PulseSearchResponse(PulseSearchPage())
        }
        // S5 learning (B23/C35): the correlated QUERY event + the click
        // join context (kill-switch gated inside the facade).
        reportQueryEvent(result, query)
        // F32/[TSF-PERF]: the final outcome settled (port of
        // SearchScreen.tsx:520).
        PerfMarks.mark("search-final", result.tracks.size.toString())
        val page = result.toPage(hasMore = result.tracks.isNotEmpty())
        synchronized(lock) {
            if (activeGen == gen) {
                activeCatalogRows = result.tracks
                activeCorrelation = CorrelationContext(
                    query = query,
                    // B23/#111: join key is the engine's own plan.normalized
                    // (NFC/lower/diacritic strip/punctuation fold), never an
                    // independent trim+lowercase approximation.
                    normalized = result.plan?.normalized ?: normalizeQuery(query),
                    correlationId = result.correlationId,
                    isLyric = result.plan?.kind == "lyric_fragment",
                )
            }
        }
        val plan = result.plan
        val verifier = if (plan != null && plan.kind == "lyric_fragment" && result.tracks.isNotEmpty()) {
            PulseLyricsVerifier { tracks ->
                val candidates = tracks.take(5).map { track ->
                    Candidate(track = track, poolRank = 0, pool = "post")
                }
                verifyLyrics(plan, candidates, ctrl.signal)
                    .filterValues { it.matched }
                    .mapValues { it.value.line }
                    .filterValues { it.isNotBlank() }
            }
        } else {
            null
        }
        return PulseSearchResponse(page = page, verifyLyrics = verifier)
    }

    private suspend fun searchCatalogMore(
        query: String,
        page: Int,
    ): PulseSearchResponse {
        val ctrl: AbortController
        val prevRows: List<Track>
        val gen: Int
        synchronized(lock) {
            val abort = activeAbort
            if (abort == null || activeSource != SearchSource.CATALOG || activeQuery != query) {
                return PulseSearchResponse(PulseSearchPage(hasMore = false))
            }
            ctrl = abort
            prevRows = activeCatalogRows
            gen = activeGen
        }
        if (ctrl.signal.aborted) return PulseSearchResponse(PulseSearchPage(hasMore = false))
        val raw = searchSaavn(query, 30, ctrl.signal, page)
        if (ctrl.signal.aborted) return PulseSearchResponse(PulseSearchPage(hasMore = false))
        val muted = deps.mutedArtists()
        val allowed = if (muted.isEmpty()) {
            raw
        } else {
            raw.filter { track ->
                val artists = (track.artistsFull ?: emptyList()) + track.artist
                artists.none { muted.contains(it.lowercase(Locale.ROOT)) }
            }
        }
        val merged = mergeUniqueTracks(prevRows, allowed)
        val fresh = merged.size - prevRows.size
        val hasMore = searchHasMore(raw.size, fresh) && merged.isNotEmpty()
        synchronized(lock) {
            if (activeGen == gen && activeAbort === ctrl) {
                activeCatalogRows = merged
            }
        }
        return PulseSearchResponse(
            page = PulseSearchPage(
                tracks = allowed,
                verifiedCount = merged.size,
                hasMore = hasMore,
                endNote = if (!hasMore) "END OF RESULTS" else null,
                receivedCount = raw.size,
            ),
        )
    }

    private suspend fun searchYoutubeFirst(
        query: String,
        gen: Int,
        ctrl: AbortController,
    ): PulseSearchResponse {
        if (!ytAvailable()) {
            return PulseSearchResponse(
                PulseSearchPage(degraded = false, hasMore = false, ytUnavailable = true),
            )
        }
        val ytr = ytSearchMusic(query, 25, ctrl.signal)
        if (ctrl.signal.aborted || !isCurrent(gen)) {
            return PulseSearchResponse(PulseSearchPage())
        }
        // F32/[TSF-PERF]: the YouTube-mode outcome settled (port of
        // SearchScreen.tsx:448).
        PerfMarks.mark("search-yt", ytr.tracks.size.toString())
        val session = YtSession(gen, ctrl)
        session.init(ytr.continuation, ytr.tracks)
        synchronized(lock) {
            if (activeGen != gen || ctrl.signal.aborted) {
                session.close()
                return PulseSearchResponse(PulseSearchPage())
            }
            activeYt = session
        }
        val hasMore = ytr.continuation != null && ytr.tracks.isNotEmpty()
        return PulseSearchResponse(
            page = PulseSearchPage(
                tracks = ytr.tracks,
                verifiedCount = ytr.tracks.size,
                correctedTo = ytr.correctedTo,
                hasMore = hasMore,
                endNote = null,
                ytUnavailable = ytr.tracks.isEmpty() && !ytAvailable(),
            ),
        )
    }

    private suspend fun searchYoutubeMore(query: String): PulseSearchResponse {
        val session = synchronized(lock) {
            if (activeSource != SearchSource.YOUTUBE || activeQuery != query) null else activeYt
        } ?: return PulseSearchResponse(PulseSearchPage(hasMore = false))
        if (session.continuation() == null) {
            return PulseSearchResponse(
                PulseSearchPage(
                    hasMore = false,
                    endNote = com.tsf.music.core.search.YT_END_NOTE,
                ),
            )
        }
        val before = session.rowsSnapshot()
        session.appendController.append(session.gen).await()
        if (!isCurrent(session.gen)) {
            return PulseSearchResponse(
                PulseSearchPage(hasMore = false, endNote = session.stateSnapshot().endNote),
            )
        }
        val after = session.rowsSnapshot()
        val seenIds = before.map { it.id }.toHashSet()
        val seenKeys = before.map { recordingKey(it) }.toHashSet()
        val fresh = after.filter { track ->
            val idOk = seenIds.add(track.id)
            val keyOk = seenKeys.add(recordingKey(track))
            idOk && keyOk
        }
        val state = session.stateSnapshot()
        return PulseSearchResponse(
            page = PulseSearchPage(
                tracks = fresh,
                verifiedCount = fresh.size,
                hasMore = state.hasMore && after.isNotEmpty(),
                endNote = state.endNote,
                receivedCount = fresh.size,
            ),
        )
    }

    override suspend fun vibeSearch(query: String, limit: Int): PulseVibePage {
        val q = query.trim()
        if (q.isEmpty()) return PulseVibePage()
        PerfMarks.mark("search-run", q)
        val ctrl = AbortController()
        val gen: Int
        synchronized(lock) {
            abortActiveLocked()
            activeGen += 1
            gen = activeGen
            activeQuery = q
            activeSource = SearchSource.CATALOG
            activeAbort = ctrl
        }
        val result = runVibeSearch(CleanSaavnCatalog(ctrl.signal), q, limit)
        if (ctrl.signal.aborted || !isCurrent(gen)) return PulseVibePage()
        PerfMarks.mark("search-vibe", result.tracks.size.toString())
        val chips = buildList {
            addAll(result.intent.moods.take(2))
            addAll(result.intent.languages.take(1))
            result.shortcut?.let { add(it.label) }
        }
        // TS SearchScreen.tsx:487 records the legacy SEARCH_QUERY for VIBE.
        eventScope.launch {
            try {
                mindbeatFacade().searchQueried(q, result.tracks.size)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.search.vibeEvent", t)
            }
        }
        return PulseVibePage(tracks = result.tracks, chips = chips)
    }

    private fun isCurrent(gen: Int): Boolean = synchronized(lock) { activeGen == gen }

    private fun SearchV2Result.toPage(hasMore: Boolean = false): PulseSearchPage = PulseSearchPage(
        tracks = tracks,
        verifiedCount = tracks.size,
        degraded = degraded,
        correctedTo = corrected,
        partialArtists = partialArtists.orEmpty(),
        sigState = sigState,
        probes = probes,
        topReason = topReason,
        relaxedQuery = relaxedQuery,
        hasMore = hasMore && tracks.isNotEmpty(),
        endNote = null,
        ytUnavailable = false,
        receivedCount = tracks.size,
    )

    override fun prefetch(query: String) {
        if (shouldPrefetch(query)) {
            prefetchSearch(query, deps)
        } else {
            cancelSearchPrefetch()
        }
    }

    override fun cancelPrefetch() {
        cancelSearchPrefetch()
    }

    override fun cancelActive() {
        synchronized(lock) {
            activeGen += 1
            abortActiveLocked()
            activeCorrelation = null
        }
    }

    override fun clearClickContext() {
        synchronized(lock) {
            activeCorrelation = null
        }
    }

    /** Last correlated query context (v2 join key for clicks). */
    @Volatile
    private var activeCorrelation: CorrelationContext? = null

    private data class CorrelationContext(
        val query: String,
        val normalized: String,
        val correlationId: String,
        val isLyric: Boolean,
    )

    override fun noteResultClick(track: Track, rankInResults: Int) {
        // Fire-and-forget: the ledger write must never block the click.
        val ctx = synchronized(lock) { activeCorrelation }
        eventScope.launch {
            try {
                if (ctx != null) {
                    mindbeatFacade().searchClickedV2(
                        trackId = track.id,
                        rankInResults = rankInResults,
                        query = ctx.query,
                        normalizedQuery = ctx.normalized,
                        correlationId = ctx.correlationId,
                        lyricVerified = track.lyricMatch == true,
                    )
                    // B23/#112: lyric-fragment clicks remember the resolution
                    // (FRAGMENT_KEY capped at 500 inside rememberResolve);
                    // kill-switch gated inside Learn too.
                    if (ctx.isLyric) {
                        rememberResolve(deps, ctx.normalized, track)
                    }
                } else {
                    mindbeatFacade().searchClicked(track.id, rankInResults)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.search.click", t)
            }
        }
    }

    private fun mindbeatFacade() = runtime.mindbeat.mindbeat

    /** Fire-and-forget correlated SEARCH_QUERY event (S5). */
    private fun reportQueryEvent(result: SearchV2Result, q: String) {
        val facade = runtime.mindbeat.mindbeat
        val probes = result.probes
        val plan = result.plan
        val planKind = plan?.kind ?: ""
        val latency = result.latencyMs.toDouble()
        val correlationId = result.correlationId
        val normalized = plan?.normalized ?: normalizeQuery(q)
        val corrections = plan?.corrections.orEmpty().map { QueryCorrection(from = it.from, to = it.to) }
        eventScope.launch {
            try {
                facade.searchQueriedV2(
                    query = q,
                    normalized = normalized,
                    resultCount = result.tracks.size,
                    planKind = planKind,
                    probes = probes,
                    latencyMs = latency,
                    corrections = corrections,
                    correlationId = correlationId,
                )
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.search.queryEvent", t)
            }
        }
    }

    override suspend fun recentSearches(): List<String> = withContext(Dispatchers.IO) {
        runtime.store.getRecentSearches()
    }

    override suspend fun recordRecent(query: String) {
        withContext(Dispatchers.IO) {
            runtime.store.pushRecentSearch(query)
        }
    }

    override suspend fun clearRecents() {
        withContext(Dispatchers.IO) {
            runtime.store.clearRecentSearches()
        }
    }

    override suspend fun noteHits(query: String): List<NoteHit> = withContext(Dispatchers.IO) {
        if (query.trim().length < 3) return@withContext emptyList()
        try {
            runtime.content.noteSearch(query, 8).map { hit ->
                NoteHit(
                    id = hit.entryKey,
                    text = hit.snippet.ifBlank { hit.text },
                    trackId = hit.recordingKey,
                )
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("app.search.notes", t)
            emptyList()
        }
    }

    private companion object {
        fun encodeResolves(map: Map<String, ResolvedFragment>): String =
            JsonObject(
                map.mapValues { (_, item) ->
                    buildJsonObject {
                        put("trackId", item.trackId)
                        item.saavnId?.let { put("saavnId", it) }
                        put("title", item.title)
                        put("artist", item.artist)
                        put("at", item.at)
                    }
                },
            ).toString()

        fun decodeResolves(raw: String): Map<String, ResolvedFragment> {
            return try {
                val root = Json.parseToJsonElement(raw) as? JsonObject ?: return emptyMap()
                val out = LinkedHashMap<String, ResolvedFragment>()
                for ((key, value) in root) {
                    val obj = value as? JsonObject ?: continue
                    val trackId = obj["trackId"]?.jsonPrimitive?.contentOrNull ?: continue
                    val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: continue
                    val artist = obj["artist"]?.jsonPrimitive?.contentOrNull ?: continue
                    val at = obj["at"]?.jsonPrimitive?.longOrNull ?: continue
                    val saavnId = obj["saavnId"]?.jsonPrimitive?.contentOrNull
                    out[key] = ResolvedFragment(
                        trackId = trackId,
                        saavnId = saavnId,
                        title = title,
                        artist = artist,
                        at = at,
                    )
                }
                out
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                NetworkRuntime.bestEffortFailure("app.search.kv.decode", t)
                emptyMap()
            }
        }
    }
}
