package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.PlayCountEntry
import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.WeeklyCrate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Calendar
import java.util.Locale

/** TS parity: `(track.duration || 210) * 1000` — unknown durations default to 210 s. */
const val DEFAULT_TRACK_DURATION: Double = 210.0

/**
 * MINDBEAT facade — the app's single intelligence entry point, ported
 * from `src/ai/mindbeat.ts`. Every player/screen hook routes through
 * here. All 15 audited recommendation surfaces honor the kill switch
 * (empty/null, never throw); factual surfaces (stats, wrapped, radar,
 * smartFolders, thisDayLastYear, session snapshots) are never gated.
 */

/** Local catalog/library seams the facade reads without network. */
interface LocalLibrary {
    suspend fun favorites(): List<Track>
    suspend fun playCounts(): Map<String, PlayCountEntry>
    suspend fun recents(): List<Track>
}

object EmptyLocalLibrary : LocalLibrary {
    override suspend fun favorites(): List<Track> = emptyList()
    override suspend fun playCounts(): Map<String, PlayCountEntry> = emptyMap()
    override suspend fun recents(): List<Track> = emptyList()
}

class MemoryLocalLibrary(
    private var favorites: List<Track> = emptyList(),
    private var playCounts: Map<String, PlayCountEntry> = emptyMap(),
    private var recents: List<Track> = emptyList(),
) : LocalLibrary {
    fun setFavorites(value: List<Track>) { favorites = value }
    fun setPlayCounts(value: Map<String, PlayCountEntry>) { playCounts = value }
    fun setRecents(value: List<Track>) { recents = value }
    override suspend fun favorites(): List<Track> = favorites
    override suspend fun playCounts(): Map<String, PlayCountEntry> = playCounts
    override suspend fun recents(): List<Track> = recents
}

data class WeeklyCrateCacheEntry(
    val weekKey: String,
    val crate: WeeklyCrate,
    val prevIds: List<String>,
)

interface WeeklyCrateCacheStore {
    suspend fun get(): WeeklyCrateCacheEntry?
    suspend fun put(entry: WeeklyCrateCacheEntry)
}

class MemoryWeeklyCrateCacheStore : WeeklyCrateCacheStore {
    private val lock = Mutex()
    private var entry: WeeklyCrateCacheEntry? = null
    override suspend fun get(): WeeklyCrateCacheEntry? = lock.withLock { entry }
    override suspend fun put(entry: WeeklyCrateCacheEntry) = lock.withLock {
        this.entry = entry
    }
}

data class MoodJourneyResult(
    val tracks: List<Track>,
    val plan: List<MoodSlot>,
    val skippedSlots: List<Int>,
)

data class DecadeRadioResult(
    val tracks: List<Track>,
    val thin: Boolean,
    val ladder: QueryLadder,
)

data class StatsArtist(val artist: String, val plays: Int)

data class StatsTrack(val track: Track, val plays: Int)

data class MindbeatStats(
    val minutes: Int,
    val streams: Int,
    val topArtists: List<StatsArtist>,
    val topTracks: List<StatsTrack>,
    val byHour: List<Int>,
    val streakDays: Int,
    val skipRate: Double,
    val sessions: Int,
)

private class TrustBanditKV(private val kv: TrustKV) : BanditKV {
    @Suppress("UNCHECKED_CAST")
    override suspend fun get(key: String): Map<String, Arm>? = kv.get(key) as? Map<String, Arm>

    override suspend fun set(key: String, value: Map<String, Arm>) {
        kv.put(key, value)
    }
}

class Mindbeat(
    private val catalog: CatalogApi,
    private val ledgerStore: LedgerStore? = null,
    private val kv: TrustKV = MemoryTrustKV(),
    private val localLibrary: LocalLibrary = EmptyLocalLibrary,
    sessionSnapshotsStore: SessionSnapshotsStore = MemorySessionSnapshotsStore(),
    private val weeklyCacheStore: WeeklyCrateCacheStore = MemoryWeeklyCrateCacheStore(),
    private val lyricMoodKv: LyricMoodKV? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onFailure: (String, Throwable) -> Unit = { _, _ -> },
) {
    private val initMutex = Mutex()
    private var initialized = false

    var ledger: EventLedger? = null
        private set

    private var trust: MindbeatTrust? = null
    private val coldBrain = SessionBrain(clock())
    private val bandit: BanditStore = BanditStore(TrustBanditKV(kv), clock)
    private val sessionMemory: SessionSnapshotsService = createSessionSnapshots(sessionSnapshotsStore)

    private val mixesCache = DailyMixesCache(clock)
    private val nowSoundCache = NowSoundCache(clock)
    private val riseCache = OnTheRiseCache(clock)
    private var weeklyMem: WeeklyCrate? = null
    private var recSkipStrikes = 0

    /** C33 — the lyric-mood delta cache (kv-backed, LRU-1000). */
    private val lyricMood: LyricMoodCache = LyricMoodCache(lyricMoodKv)

    private val soundAlikeEngineLazy = lazy {
        SoundAlikeEngine(
            catalog = SoundAlikeCatalog(
                artistTracks = { artist, limit -> catalog.artistTracks(artist, limit) },
                search = { query, limit -> catalog.search(query, limit) },
            ),
            topArtists = { topArtists(profile, clock(), 4).map { it.artist } },
            clock = clock,
            enabled = { !disabledNow() && ledger != null },
            onPoolError = onFailure,
        )
    }

    val profile: TasteProfile
        get() = trust?.profile ?: emptyProfile(clock())

    val brain: SessionBrain
        get() = trust?.brain ?: coldBrain

    // ── Boot / readiness ────────────────────────────────────────────────

    suspend fun init() {
        initMutex.withLock {
            if (!initialized) {
                doInit()
                initialized = true
            }
        }
    }

    /** Cold-start handle from the last [init] (C49 snapshot + deferred rebuild). */
    @Volatile
    var coldStartHandle: ColdStartHandle? = null
        private set

    private suspend fun doInit() {
        val store = ledgerStore
        if (store != null) {
            try {
                val l = EventLedger(store, clock, onFailure)
                l.init()
                l.onAppActive()
                ledger = l
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                onFailure("facade.init.ledger", t)
                ledger = null
            }
        }
        val t = MindbeatTrust(
            kv = kv,
            ledger = store,
            clock = clock,
            onKillSwitch = { bandit.cancelPendingWrites() },
            onCacheClear = {
                mixesCache.clear()
                nowSoundCache.clear()
                riseCache.clear()
                weeklyMem = null
                if (soundAlikeEngineLazy.isInitialized()) soundAlikeEngineLazy.value.clearCache()
            },
            onFailure = onFailure,
        )
        // C49: the snapshot serves immediately; the full rebuild is the
        // deferred half of the handle — never run synchronously here.
        try {
            coldStartHandle = t.coldStart(clock()) {
                guard("facade.rebuild", t.profile) { buildProfileFor(t) }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t2: Throwable) {
            onFailure("facade.init.trust", t2)
        }
        trust = t
    }

    /**
     * C49 deferred rebuild: run the cold-start handle's rebuild exactly
     * once, off the boot critical path (the app launches this after first
     * frame — `MindbeatPlaybackAdapter.warmHeavyTables`). Safe to call
     * repeatedly; only the first call rebuilds.
     */
    suspend fun runDeferredRebuild(): TasteProfile {
        init()
        val handle = coldStartHandle ?: return profile
        val done = deferredRebuildDone
        if (done != null) return done
        val t = trust
        val generationBefore = t?.profileGeneration() ?: 0L
        val rebuilt = try {
            handle.deferredRebuild()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onFailure("facade.deferredRebuild", t)
            return profile
        }
        if (t != null && t.profileGeneration() != generationBefore) {
            // A reset superseded this rebuild: never cache the pre-reset result (#148).
            return profile
        }
        deferredRebuildDone = rebuilt
        return rebuilt
    }

    private var deferredRebuildDone: TasteProfile? = null

    /** Await the deferred rebuild while the heavy warm pass runs (idempotent). */
    suspend fun warmHeavyTables() {
        loadHindiLexicon()
        runDeferredRebuild()
        guard("facade.warm.bandit", Unit) { bandit.hydrate() }
        lyricMood.hydrate()
        setLyricDeltaProvider { key -> lyricMood.get(key) }
        rebuildObservations()
    }

    /** Tier-3 observation feed rebuilt from the last 90 days of listens. */
    private suspend fun rebuildObservations() {
        val l = ledger ?: return
        val next = LinkedHashMap<String, MutableList<FeatureObservation>>()
        try {
            for (li in l.getListens(90)) {
                val arr = next[li.trackId] ?: mutableListOf()
                if (arr.size < 8) arr.add(FeatureObservation(li.energy, li.completionRatio))
                next[li.trackId] = arr
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onFailure("facade.warm.observations", t)
            return
        }
        if (next.size > 5000) {
            // Law ⑧: trim to the 5000 most recent tracks.
            val keep = next.entries.toList().takeLast(5000)
            next.clear()
            for ((k, v) in keep) next[k] = v
        }
        observations = next
    }

    private var observations: MutableMap<String, MutableList<FeatureObservation>> = LinkedHashMap()

    private suspend fun feedObservation(trackId: String, energy: Double, completion: Double) {
        val arr = observations.getOrPut(trackId) { mutableListOf() }
        if (arr.size >= 8) arr.removeAt(0)
        arr.add(FeatureObservation(energy, completion))
    }

    suspend fun ready() = init()

    /**
     * Builds a fresh profile from the ledger without persisting it. Callers
     * persist via [MindbeatTrust.applyProfileIfCurrent] with the reset epoch
     * captured before this read, so an in-flight reset always wins (#148).
     */
    private suspend fun buildProfileFor(t: MindbeatTrust): TasteProfile {
        val l = ledger ?: return t.profile
        val now = clock()
        val listens = l.getListens(180)
        val sessions = l.getSessions(180)
        val events = l.getEventsSince(now - 180L * 86_400_000L)
        val favorites = guard("facade.rebuild.favorites", emptyList<Track>()) { localLibrary.favorites() }
        val seeds = (kv.get("onboardingSeeds") as? List<*>)?.filterIsInstance<String>() ?: emptyList()
        val genres = (kv.get("onboardingGenres") as? List<*>)?.filterIsInstance<String>() ?: emptyList()
        val seedTs = (kv.get("onboardingSeedTs") as? Number)?.toLong() ?: now
        val built = buildProfile(
            listens = listens,
            events = events,
            sessions = sessions,
            opts = BuildOptions(
                now = now,
                onboardingSeeds = seeds,
                onboardingGenres = genres,
                onboardingSeedTs = seedTs,
                corrections = t.profile.corrections,
            ),
        )
        for (f in favorites.take(200)) {
            val key = f.artist.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty() && built.artists[key]?.source != AffinitySource.HEART) {
                val existing = built.artists[key]
                if (existing == null) {
                    built.artists[key] = AffinityEntry(2.5, now, 1, AffinitySource.HEART)
                } else {
                    existing.w = maxOf(existing.w, 2.5)
                    existing.source = AffinitySource.HEART
                }
            }
        }
        return built
    }

    suspend fun rebuildProfile(): TasteProfile {
        init()
        val t = trust ?: return emptyProfile(clock())
        val generation = t.profileGeneration()
        val fallback = t.profile
        return guard("facade.rebuild", fallback) {
            val built = buildProfileFor(t)
            if (t.applyProfileIfCurrent(built, generation)) built else t.profile
        }
    }

    // ── Kill switch & data ownership ────────────────────────────────────

    private fun disabledNow(): Boolean = trust?.disabled == true

    suspend fun setDisabled(off: Boolean) {
        init()
        trust?.setDisabled(off)
    }

    suspend fun isDisabled(): Boolean {
        init()
        return trust?.isDisabled() ?: false
    }

    fun recsDisabled(): Boolean = disabledNow()

    /** Taste DNA actions (§6.6): boost/mute/un-mute persist in the trust profile. */
    suspend fun boostArtist(artist: String) {
        init()
        trust?.boostArtist(artist)
    }

    suspend fun muteArtist(artist: String) {
        init()
        trust?.muteArtist(artist)
    }

    suspend fun unmuteArtist(artist: String) {
        init()
        trust?.unmuteArtist(artist)
    }

    suspend fun resetProfile() {
        init()
        // #148: cancel/invalidate pending rebuild work before the wipe so
        // no deferred or debounced rebuild can resurrect the old profile.
        rebuildJob?.cancel()
        rebuildJob = null
        pendingRebuild = false
        deferredRebuildDone = null
        trust?.resetProfile(clock())
        recSkipStrikes = 0
        bandit.cancelPendingWrites()
        bandit.resetForTests()
        guard("facade.reset.bandit", Unit) {
            kv.put("banditArms", emptyMap<String, Arm>())
            bandit.hydrate()
        }
        weeklyMem = null
    }

    /** Current bandit arms (read-only diagnostic/decision surface). */
    fun banditSnapshot(): Map<String, Arm> = bandit.snapshot()

    /**
     * C16/C28 onboarding setup: persist the trust-KV seeds, seed each chosen
     * artist's bandit arm (alpha=3, beta=1) and flush, then rebuild the
     * profile so Day-1 surfaces reflect the onboarding tier immediately.
     */
    suspend fun setOnboardingSeeds(artists: List<String>, genres: List<String> = emptyList()) {
        init()
        val now = clock()
        kv.put("onboardingSeeds", artists)
        kv.put("onboardingGenres", genres)
        kv.put("onboardingSeedTs", now)
        // Onboarding is well past first frame: hydrate (idempotent) so the
        // seeds land in arms now rather than queueing behind warm.
        guard("facade.onboarding.banditHydrate", Unit) { bandit.hydrate() }
        for (artist in artists) bandit.seedArtist(artist)
        guard("facade.onboarding.bandit", Unit) { bandit.flushNow() }
        rebuildProfile()
    }

    /**
     * C19/C28-C30/C36 playback finish pipeline: finalize the in-flight listen,
     * push it into the session brain, observe + persist the bandit arms, and
     * update the 2-strike recommended-skip retreat state.
     */
    suspend fun trackFinished(userInitiated: Boolean, cause: String = "end"): ListenRecord? {
        init()
        val l = ledger ?: return null
        val record = guard("facade.trackFinished.finalize", null) {
            l.finalizeTrack(userInitiated, cause)
        } ?: return null
        brain.push(record)
        // A finish is always well past first frame: hydrate (idempotent)
        // so the observation lands in arms now rather than queueing.
        guard("facade.trackFinished.banditHydrate", Unit) { bandit.hydrate() }
        bandit.observe(record)
        guard("facade.trackFinished.bandit", Unit) { bandit.flushNow() }
        if (record.wasRecommended) {
            val bad = record.grade == ListenGrade.INSTANT_REJECT ||
                record.grade == ListenGrade.EARLY_SKIP ||
                record.grade == ListenGrade.MID_SKIP
            recSkipStrikes = if (bad) recSkipStrikes + 1 else 0
        }
        // BAR 7 — the SingAlong dwell fold (weak positive signal).
        foldSingalongDwell(record)
        // Tier-3 observation feed (bounded, per track).
        feedObservation(record.trackId, record.energy, record.completionRatio)
        guard("facade.trackFinished.profile", Unit) { rebuildProfile() }
        return record
    }

    /** BAR 7 — SingAlong view visibility bookkeeping (fold at finish). */
    fun noteSingAlongVisible(visible: Boolean) {
        if (visible) {
            if (singalongSince == null) singalongSince = clock()
        } else if (singalongSince != null) {
            accumulateSingalong(clock() - singalongSince!!, null)
            singalongSince = null
        }
    }

    private var singalongSince: Long? = null
    private val singalongOpenMs = LinkedHashMap<String, Long>()
    private var activeTrackIdForDwell: String = ""

    private fun accumulateSingalong(deltaMs: Long, trackId: String?) {
        if (deltaMs <= 0) return
        val id = trackId ?: activeTrackIdForDwell
        if (id.isEmpty()) return
        singalongOpenMs[id] = (singalongOpenMs[id] ?: 0L) + deltaMs
        // Law ⑧ — the accumulator holds at most a handful of rows; cap 8.
        while (singalongOpenMs.size > 8) {
            val oldest = singalongOpenMs.keys.firstOrNull() ?: break
            singalongOpenMs.remove(oldest)
        }
    }

    private suspend fun foldSingalongDwell(record: ListenRecord) {
        val id = record.trackId
        // An open window at finalize time belongs to THIS track (the finalize
        // precedes the next trackStarted in the player flow): fold it in
        // WITHOUT closing — the view stays open for the next track.
        var openMs = singalongOpenMs[id] ?: 0L
        val since = singalongSince
        if (since != null) openMs += maxOf(0L, clock() - since)
        singalongOpenMs.remove(id)
        if (record.grade != ListenGrade.COMPLETED || !(record.durationMs > 0.0)) return
        val ratio = openMs / record.durationMs
        if (ratio < SingalongDwell.MIN_OPEN_RATIO) return
        val l = ledger ?: return
        guard("facade.singalong.dwell", Unit) {
            l.singalongDwell(TrackBrief(record.trackId, record.artist, null), ratio, record.surface)
        }
        bandit.bumpExternal(trackArmKey(record.trackId), SingalongDwell.WEIGHT, 0.0)
        bandit.bumpExternal(artistArmKey(record.artist), SingalongDwell.WEIGHT, 0.0)
        scheduleRebuild()
    }

    /** Debounced rebuild — rapid likes fire ONE rebuild, not three (TS parity). */
    fun scheduleRebuild() {
        if (rebuildJob?.isActive == true) {
            pendingRebuild = true
            return
        }
        rebuildJob = backgroundScope.launch {
            try {
                guard("facade.rebuild.debounce", Unit) { rebuildProfile() }
                // A request that arrived while the rebuild ran fires exactly
                // one more pass (the TS clearTimeout + setTimeout collapse).
                while (pendingRebuild) {
                    pendingRebuild = false
                    guard("facade.rebuild.debounce", Unit) { rebuildProfile() }
                }
            } finally {
                rebuildJob = null
            }
        }
    }

    @Volatile
    private var pendingRebuild = false
    @Volatile
    private var rebuildJob: kotlinx.coroutines.Job? = null
    private val backgroundJob = kotlinx.coroutines.SupervisorJob()
    private val backgroundScope = kotlinx.coroutines.CoroutineScope(
        backgroundJob + kotlinx.coroutines.Dispatchers.Default,
    )

    /**
     * #148: cancel debounced rebuilds and await their settlement before the
     * runtime closes its ledger database.
     */
    suspend fun shutdown() {
        rebuildJob?.cancel()
        pendingRebuild = false
        backgroundJob.cancel()
        backgroundJob.join()
    }

    /**
     * Player instrumentation: start a listen. TS `trackStarted` parity —
     * the kill switch gates ALL learning writes (C48); duration falls back
     * to the 210 s default when unknown; tier-3 calibration applies over
     * the estimate; recommended tracks emit REC_EXPOSURE (survivorship-
     * safe §5.1); a genre on play lazily backfills the favorite row; the
     * SingAlong dwell window follows the track.
     */
    suspend fun trackStarted(track: Track, surface: SourceSurface) {
        init()
        if (isDisabled() || ledger == null) return
        // BAR 7 — the dwell window follows the track: fold any open
        // window into the PREVIOUS track's accumulator, then re-point it.
        if (singalongSince != null && activeTrackIdForDwell.isNotEmpty() &&
            activeTrackIdForDwell != track.id
        ) {
            accumulateSingalong(clock() - singalongSince!!, activeTrackIdForDwell)
            singalongSince = clock() // the view stays open; time now bills to the new track
        }
        activeTrackIdForDwell = track.id
        // Tier-0..2 estimate, then tier-3 behavioral calibration on top.
        var feats = featuresForTrack(track.artist, track.title, track.album)
        val obs = observations[track.id]
        if (!obs.isNullOrEmpty()) feats = calibrate(feats, obs)
        val meta = TrackStartMeta(
            trackId = track.id,
            artist = track.artist,
            artistId = track.artistId,
            title = track.title,
            language = track.language,
            genre = track.genre,
            year = track.year,
            durationMs = (track.duration.takeIf { it > 0.0 } ?: DEFAULT_TRACK_DURATION) * 1000.0,
            energy = feats.energy,
            valence = feats.valence,
            wasRecommended = track.isRecommended,
            reasonCode = track.reasonCode?.let { wire ->
                ReasonCode.entries.firstOrNull { it.wire == wire }
            },
            explorationSlot = track.exploration,
        )
        ledger!!.trackStarted(meta, surface)
        if (track.isRecommended) {
            guard("facade.trackStarted.recExposed", Unit) {
                ledger!!.recExposed(track.id, surface, 0, track.exploration)
            }
        }
        // Phase 1 — lazy favorite-genre backfill on play.
        val genre = track.genre
        if (!genre.isNullOrEmpty()) {
            onFavoriteGenreBackfill?.invoke(track.id, genre)
        }
    }

    /** Favorite-genre lazy backfill seam (the app installs TsfStore's here). */
    var onFavoriteGenreBackfill: ((trackId: String, genre: String) -> Unit)? = null

    /** Explicit negative: NOT_FOR_ME ledger event + mutedTracks + rebuild. */
    suspend fun notForMe(track: Track, surface: SourceSurface) {
        init()
        if (ledger == null) return
        guard("facade.notForMe", Unit) {
            ledger!!.notForMe(track.id, surface, track.reasonCode)
        }
        trust?.profile?.corrections?.mutedTracks?.add(track.id)
        guard("facade.notForMe.rebuild", Unit) { rebuildProfile() }
    }

    /** C33 — score fetched lyrics, cache the bounded delta, persist. */
    suspend fun noteLyricsFetched(title: String?, artist: String?, lyricsText: String?): Double? =
        lyricMood.noteLyricsFetched(title, artist, lyricsText)

    /** The lyric-mood cache exposed for app wiring/tests. */
    val lyricMoodCache: LyricMoodCache get() = lyricMood

    /** Player instrumentation: progress tick (ledger passthrough, TS parity). */
    suspend fun heartbeat(elapsedMs: Double) {
        ledger?.heartbeat(elapsedMs)
    }

    /** Player instrumentation: seek (ledger passthrough, TS parity). */
    suspend fun seek(fromMs: Double, toMs: Double) {
        ledger?.seek(fromMs, toMs)
    }

    /** Player instrumentation: pending-skip mark (ledger passthrough). */
    fun markPendingSkip() {
        ledger?.markPendingSkip()
    }

    /** Legacy SEARCH_QUERY event (YouTube + VIBE paths); kill-switch gated (B23). */
    suspend fun searchQueried(query: String, resultCount: Int) {
        init()
        if (isDisabled() || ledger == null) return
        guard("facade.searchQueried", Unit) {
            ledger!!.searchQueried(query, resultCount)
        }
    }

    /** SEARCH V2 (§5.6) — correlated query event; kill-switch gated (B23). */
    suspend fun searchQueriedV2(
        query: String,
        normalized: String,
        resultCount: Int,
        planKind: String,
        probes: List<String>,
        latencyMs: Double,
        corrections: List<QueryCorrection>,
        correlationId: String,
    ) {
        init()
        if (isDisabled() || ledger == null) return
        guard("facade.searchQueriedV2", Unit) {
            ledger!!.searchQueriedV2(query, normalized, resultCount, planKind, probes, latencyMs, corrections, correlationId)
        }
    }

    /** SEARCH V2 (§5.6) — correlated click; kill-switch gated (B23). */
    suspend fun searchClickedV2(
        trackId: String,
        rankInResults: Int,
        query: String,
        normalizedQuery: String,
        correlationId: String,
        lyricVerified: Boolean = false,
    ) {
        init()
        if (isDisabled() || ledger == null) return
        guard("facade.searchClickedV2", Unit) {
            ledger!!.searchClickedV2(trackId, rankInResults, query, normalizedQuery, correlationId, lyricVerified)
        }
    }

    /** Legacy S5 click (no correlation context). */
    suspend fun searchClicked(trackId: String, rankInResults: Int) {
        init()
        if (isDisabled() || ledger == null) return
        guard("facade.searchClicked", Unit) {
            ledger!!.searchClicked(trackId, rankInResults)
        }
    }

    /** Raw-event reader for the search learning loop (S5; null when absent). */
    suspend fun eventsSince(ts: Long): List<LedgerEvent>? {
        init()
        val l = ledger ?: return null
        return guard("facade.eventsSince", null) { l.getEventsSince(ts) }
    }

    suspend fun exportJSON(): String {
        init()
        return trust?.exportJSON(clock()) ?: "{}"
    }

    fun shuffleRetreatActive(): Boolean = recSkipStrikes >= ShuffleRetreat.STRIKE_THRESHOLD

    fun noteRecommendationSkip() {
        recSkipStrikes += 1
    }

    fun clearRecommendationSkips() {
        recSkipStrikes = 0
    }

    // ── Context helpers ─────────────────────────────────────────────────

    private fun currentSession(): SessionState = trust?.brain?.state ?: coldBrain.state

    private fun surfaceCtx(listens: List<ListenRecord> = emptyList()): SurfaceCtx = SurfaceCtx(
        api = catalog,
        profile = profile,
        session = currentSession(),
        now = clock(),
        listens = listens,
        banditArms = bandit.snapshot(),
        onExposure = { trackId, surface, rank, exploration ->
            // Survivorship-safe §5.1: every served recommendation emits
            // REC_EXPOSURE (best-effort, never throws into the surface).
            val l = ledger ?: return@SurfaceCtx
            guard("facade.surfaceCtx.recExposed", Unit) {
                l.recExposed(trackId, surface, rank, exploration)
            }
        },
    )

    private suspend fun <T> guard(stage: String, fallback: T, block: suspend () -> T): T =
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onFailure(stage, t)
            fallback
        }

    // ── The 15 audited recommendation surfaces ──────────────────────────

    suspend fun radio(seed: Track, count: Int = 12): List<Track> {
        init()
        if (isDisabled() || ledger == null) return emptyList()
        val listens = guard("facade.radio.listens", emptyList<ListenRecord>()) {
            ledger!!.getListens(7)
        }
        return guard("facade.radio", emptyList()) {
            buildRadioV2(surfaceCtx(listens), seed, count, disabled = isDisabled())
        }
    }

    suspend fun shuffleRecs(upcoming: List<Track>, healFrom: Track? = null): List<Track> {
        init()
        if (isDisabled() || ledger == null) return emptyList()
        val listens = guard("facade.shuffle.listens", emptyList<ListenRecord>()) {
            ledger!!.getListens(7)
        }
        return guard("facade.shuffle", emptyList()) {
            buildShuffleRecs(
                ctx = surfaceCtx(listens),
                upcoming = upcoming,
                opts = ShuffleOptions(healFrom = healFrom, retreat = shuffleRetreatActive()),
                disabled = isDisabled(),
            )
        }
    }

    suspend fun surprisePick(excludeIds: List<String> = emptyList()): Track? {
        init()
        if (isDisabled() || ledger == null) return null
        return guard("facade.surprise", null) {
            val p = profile
            val top = topGenres(p, SURPRISE_TOP_GENRE_COUNT).toSet()
            val away = p.genres.keys
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() && !top.contains(it) }
                .take(3)
            val probes = away + listOf("indie india songs", "lofi songs", "regional hits")
            val pool = LinkedHashMap<String, Track>()
            for (q in probes) {
                try {
                    for (t in catalog.search(q, 15)) {
                        if (!pool.containsKey(t.id)) pool[t.id] = t
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    onFailure("facade.surprise.probe", t)
                }
            }
            if (pool.isEmpty()) return@guard null
            pickSurprise(
                profile = p,
                session = currentSession(),
                catalog = pool.values.toList(),
                opts = SurpriseOpts(now = clock(), excludeIds = excludeIds),
            )
        }
    }

    suspend fun vibeShift(seed: Track?, excludeIds: Set<String>): List<Track> {
        init()
        if (isDisabled() || ledger == null) return emptyList()
        return guard("facade.vibeShift", emptyList()) {
            vibeShift(
                api = catalog,
                profile = profile,
                session = currentSession(),
                now = clock(),
                seed = seed,
                excludeIds = excludeIds,
                disabled = isDisabled(),
                ledgerAvailable = ledger != null,
                soundAlike = { s, c -> soundAlike(s, c) },
                onPoolError = onFailure,
            )
        }
    }

    suspend fun focusPicks(seed: Track?): List<Track> {
        init()
        if (isDisabled() || ledger == null) return emptyList()
        return guard("facade.focusPicks", emptyList()) {
            focusPicks(
                api = catalog,
                profile = profile,
                now = clock(),
                seed = seed,
                disabled = isDisabled(),
                ledgerAvailable = ledger != null,
                onPoolError = onFailure,
            )
        }
    }

    suspend fun moodJourney(
        from: MoodPoint,
        to: MoodPoint,
        count: Int = MoodJourney.DEFAULT_COUNT,
    ): MoodJourneyResult {
        init()
        if (isDisabled()) return MoodJourneyResult(emptyList(), emptyList(), emptyList())
        val plan = planMoodPath(from, to, count)
        if (plan.isEmpty()) return MoodJourneyResult(emptyList(), emptyList(), emptyList())
        val artists = topArtists(profile, clock(), MoodJourney.ARTIST_POOL)
            .map { it.artist }
            .distinctBy { it.lowercase(Locale.ROOT) }
        var candidates = emptyList<Track>()
        val buf = mutableListOf<Track>()
        for (a in artists) {
            if (buf.size >= MoodJourney.CANDIDATE_CAP) break
            val rows = try {
                catalog.artistTracks(a, MoodJourney.ROWS_PER_ARTIST)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                onFailure("facade.moodJourney.artist", t)
                emptyList()
            }
            buf.addAll(rows)
        }
        candidates = SafetyFilter.filterClean(reconcileRecordings(buf))
        if (candidates.isEmpty()) {
            return MoodJourneyResult(emptyList(), plan, plan.map { it.slot })
        }
        val assignment = assignSlots(
            slots = plan,
            candidates = candidates,
            idOf = { it.id },
            featureOf = { t ->
                val f = estimateFeatures(artist = t.artist, title = t.title, album = t.album)
                MoodPoint(f.energy, f.valence)
            },
        )
        return MoodJourneyResult(
            tracks = assignment.picks.map { it.track.copy(isRecommended = true) },
            plan = plan,
            skippedSlots = assignment.skippedSlots,
        )
    }

    suspend fun resumeSession(id: String): List<Track>? {
        init()
        if (isDisabled()) return null
        val snapshot = try {
            sessionMemory.get(id)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onFailure("facade.resumeSession.snapshot", t)
            null
        } ?: return null
        if (snapshot.seedTrackIds.isEmpty()) return null
        val want = snapshot.seedTrackIds.toSet()
        val recents = guard("facade.resumeSession.recents", emptyList<Track>()) { localLibrary.recents() }
        val counts = guard("facade.resumeSession.counts", emptyMap<String, PlayCountEntry>()) {
            localLibrary.playCounts()
        }
        val favs = guard("facade.resumeSession.favorites", emptyList<Track>()) { localLibrary.favorites() }
        val local = recents + counts.values.map { it.track } + favs
        val seen = HashSet<String>()
        val seeds = local.filter { want.contains(it.id) && seen.add(it.id) }
        if (seeds.size < 2) return null
        val vibeArtist = seeds[0].artist.split(Regex(",|&")).firstOrNull()?.trim() ?: ""
        val freshRaw = try {
            catalog.artistTracks(vibeArtist, SessionMemory.ROWS_PER_ARTIST)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onFailure("facade.resumeSession.fresh", t)
            emptyList()
        }
        val fresh = SafetyFilter.filterClean(reconcileRecordings(freshRaw))
        val seedIds = seeds.map { it.id }.toSet()
        val mix = mixResumeSession(
            seeds = seeds,
            freshCandidates = fresh.filter { !seedIds.contains(it.id) },
            idOf = { it.id },
            targetCount = SessionMemory.RESUME_COUNT,
        )
        return mix.mix.mapIndexed { i, t -> t.copy(isRecommended = i >= seeds.size) }
    }

    suspend fun decadeRadio(year: Int, count: Int = DecadeRadio.DEFAULT_COUNT): DecadeRadioResult {
        init()
        val ladder = decadeQuery(year)
        if (isDisabled()) return DecadeRadioResult(emptyList(), thin = true, ladder = ladder)
        val seen = HashSet<String>()
        val out = mutableListOf<Track>()
        for (rung in listOf(ladder.exact, ladder.decade, ladder.genre)) {
            if (out.size >= count) break
            val rows = try {
                catalog.search(rung, DecadeRadio.ROWS_PER_RUNG)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                onFailure("facade.decadeRadio.rung", t)
                emptyList()
            }
            val clean = SafetyFilter.filterClean(reconcileRecordings(rows))
            for (t in clean) {
                if (out.size >= count) break
                if (seen.contains(t.id)) continue
                if (!inDecade(t, ladder.decadeStart)) continue
                seen.add(t.id)
                out.add(t.copy(isRecommended = true))
            }
        }
        return DecadeRadioResult(
            tracks = out,
            thin = out.size < DecadeRadio.THIN_COUNT,
            ladder = ladder,
        )
    }

    fun feedSongQueries(): List<String> =
        feedSongQueries(profile, currentSession(), disabled = disabledNow())

    /** BAR 3 — home shelf calibration bandit (kill-switch gated, one pull/pass). */
    private val shelfCalibration = ShelfCalibration(bandit)

    /** Ranked AI home shelves (input order when cold/disabled — byte-identical). */
    suspend fun rankHomeShelves(shelfIds: List<String>): List<String> {
        init()
        if (isDisabled()) return shelfIds
        return guard("facade.rankHomeShelves", shelfIds) {
            shelfCalibration.rankHomeShelves(shelfIds, clock(), profile.boundaries.toBoundaryOffsets())
        }
    }

    /** The user opened a ranked shelf's collection: reward that context arm. */
    suspend fun noteShelfEngagement(shelfId: String): Boolean {
        init()
        if (isDisabled()) return false
        val ok = guard("facade.noteShelfEngagement", false) {
            shelfCalibration.noteShelfEngagement(shelfId, clock())
        }
        if (ok) guard("facade.noteShelfEngagement.flush", Unit) { bandit.flushNow() }
        return ok
    }

    fun searchVibeContext(): SearchVibeContext? =
        searchVibeContext(currentSession(), disabled = disabledNow())

    /**
     * Player vibe readout (TS `mindbeat.sessionReadout()`): before the trust
     * brain exists the session is honestly cold — WARMUP / energy 0 / 0
     * listens — never a fabricated CALM/50% placeholder.
     */
    fun sessionReadout(): SessionReadout {
        val state = trust?.brain?.state ?: return SessionReadout("WARMUP", 0.0, 0)
        return SessionReadout(
            vibe = state.vibe.wire,
            energy = sessionEnergyOf(state).coerceIn(0.0, 1.0),
            listens = state.window.size,
        )
    }

    suspend fun soundAlike(seed: Track, count: Int = 8): List<Track> {
        init()
        if (isDisabled() || ledger == null) return emptyList()
        return guard("facade.soundAlike", emptyList()) {
            soundAlikeEngineLazy.value.soundAlike(seed, count)
        }
    }

    // ── Cached surfaces ─────────────────────────────────────────────────

    suspend fun dailyMixes(force: Boolean = false): List<DailyMixV2> {
        init()
        if (isDisabled() || ledger == null) return emptyList()
        val cached = mixesCache.peek()
        val sessions = guard("facade.dailyMixes.sessions", emptyList<SessionRecord>()) {
            ledger!!.getSessions(1)
        }
        val since = if (cached != null) sessions.count { it.startTs > cached.at } else 99
        return mixesCache.getOrBuild(since, force) { yesterdayIds ->
            val listens = ledger!!.getListens(7)
            buildDailyMixesV2(surfaceCtx(listens), yesterdayIds, disabled = disabledNow())
        }
    }

    suspend fun weeklyCrate(force: Boolean = false): WeeklyCrate? {
        init()
        if (isDisabled() || ledger == null) return null
        val weekKey = weekKeyOf(clock())
        if (!force) {
            val cached = try {
                weeklyCacheStore.get()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                onFailure("facade.weeklyCrate.read", t)
                null
            }
            if (cached != null && cached.weekKey == weekKey) {
                weeklyMem = cached.crate
                return cached.crate
            }
        }
        return try {
            val listens = ledger!!.getListens(90)
            val prev = try {
                weeklyCacheStore.get()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                onFailure("facade.weeklyCrate.prev", t)
                null
            }
            val prevIds = prev?.prevIds?.toSet() ?: emptySet()
            val crate = buildWeeklyCrate(surfaceCtx(listens), prevIds, disabled = disabledNow())
            if (crate != null) {
                weeklyMem = crate
                weeklyCacheStore.put(
                    WeeklyCrateCacheEntry(
                        weekKey = crate.weekKey,
                        crate = crate,
                        prevIds = crate.tracks.map { it.id },
                    ),
                )
            }
            crate
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onFailure("facade.weeklyCrate", t)
            val mem = weeklyMem
            if (mem != null && mem.weekKey == weekKey) mem else null
        }
    }

    suspend fun nowSound(force: Boolean = false): NowSoundCard? {
        init()
        if (isDisabled() || ledger == null) return null
        return nowSoundCache.getOrBuild(force) {
            val listens = ledger!!.getListens(7)
            buildNowSound(surfaceCtx(listens), disabled = disabledNow())
        }
    }

    suspend fun onTheRise(force: Boolean = false): OnTheRiseCard? {
        init()
        if (isDisabled() || ledger == null) return null
        return riseCache.getOrBuild(force) {
            val listens = ledger!!.getListens(30)
            buildOnTheRise(surfaceCtx(listens), disabled = disabledNow())
        }
    }

    // ── Factual surfaces (NEVER gated by the kill switch) ───────────────

    suspend fun stats(): MindbeatStats? {
        init()
        val l = ledger ?: return null
        return guard("facade.stats", null) {
            val listens = l.getListens(180)
            val sessions = l.getSessions(180)
            var minutes = 0.0
            var streams = 0
            var skipped = 0
            val byHour = MutableList(24) { 0 }
            val artistAgg = LinkedHashMap<String, Int>()
            val trackAgg = LinkedHashMap<String, StatsTrack>()
            val daySet = HashSet<Int>()
            val now = clock()
            for (ls in listens) {
                val counted = ls.listenedMs >= STREAM_COUNT_SECONDS * 1000
                if (counted) {
                    streams += 1
                    minutes += ls.listenedMs / 60000.0
                    val cal = Calendar.getInstance().apply { timeInMillis = ls.startedTs }
                    byHour[cal.get(Calendar.HOUR_OF_DAY)] = byHour[cal.get(Calendar.HOUR_OF_DAY)] + 1
                    daySet.add(dayKeyOfTs(ls.startedTs))
                    artistAgg[ls.artist] = (artistAgg[ls.artist] ?: 0) + 1
                    val existing = trackAgg[ls.trackId]
                    if (existing != null) {
                        trackAgg[ls.trackId] = existing.copy(plays = existing.plays + 1)
                    } else if (!ls.title.isNullOrEmpty()) {
                        val track = Track(
                            id = ls.trackId,
                            title = ls.title,
                            artist = ls.artist,
                            artwork = "",
                            duration = Math.round(ls.durationMs / 1000.0).toDouble(),
                            source = TrackSource.SAAVN,
                            previewOnly = false,
                        )
                        trackAgg[ls.trackId] = StatsTrack(track, 1)
                    }
                }
                if (ls.grade == ListenGrade.INSTANT_REJECT || ls.grade == ListenGrade.EARLY_SKIP) skipped += 1
            }
            var streakDays = 0
            for (i in 0 until 365) {
                val d = dayKeyOfTs(now - i * 86_400_000L)
                if (daySet.contains(d)) streakDays += 1 else if (i > 0) break
            }
            MindbeatStats(
                minutes = Math.round(minutes).toInt(),
                streams = streams,
                topArtists = artistAgg.entries
                    .map { StatsArtist(it.key, it.value) }
                    .sortedByDescending { it.plays }
                    .take(8),
                topTracks = trackAgg.values.sortedByDescending { it.plays }.take(10),
                byHour = byHour,
                streakDays = streakDays,
                skipRate = if (listens.isNotEmpty()) skipped.toDouble() / listens.size else 0.0,
                sessions = sessions.size,
            )
        }
    }

    suspend fun wrapped(rangeDays: Int = 30): WrappedSummary? {
        init()
        val l = ledger ?: throw IllegalStateException("ledger unavailable")
        val listens = l.getListens(maxOf(rangeDays, 0) + 1)
        return buildWrapped(listens, rangeDays, clock())
    }

    suspend fun thisDayLastYear(now: Long = clock()): HistoricalDay? {
        init()
        val l = ledger ?: return null
        @Suppress("UNUSED_VARIABLE")
        val unused = l
        val store = ledgerStore as? HistoricalLedgerStore ?: return null
        return guard("facade.thisDayLastYear", null) {
            val since = now - History.LOOKBACK_YEARS.toLong() * History.DAYS_PER_LOOKBACK_YEAR * 86_400_000L
            val rows = store.getHistoricalDays(since)
            pickThisDay(rows, now)
        }
    }

    suspend fun radarAxes(): RadarAxes? {
        init()
        val l = ledger ?: return null
        return guard("facade.radarAxes", null) {
            val listens = l.getListens(Radar.WINDOW_DAYS)
            computeRadarAxes(profile, listens, clock())
        }
    }

    suspend fun smartFolders(): SmartFoldersResult? {
        init()
        return guard("facade.smartFolders", null) {
            val listens = if (ledger != null) ledger!!.getListens(SmartFolders.GRAVEYARD_WINDOW_DAYS) else emptyList()
            val favorites = localLibrary.favorites()
            val playCounts = localLibrary.playCounts()
            val recents = localLibrary.recents()
            buildSmartFolders(
                SmartFoldersInput(
                    listens = listens,
                    favorites = favorites,
                    playCounts = playCounts,
                    recents = recents,
                    now = clock(),
                ),
            )
        }
    }

    suspend fun sessionSnapshots(): List<SessionSnapshot> = sessionMemory.list()

    suspend fun saveSessionSnapshot(
        vibeLabel: String,
        seedTrackIds: List<String>,
        startedAt: Long,
        endedAt: Long,
    ): SessionSnapshot? {
        if (!shouldSnapshot(seedTrackIds.size)) return null
        return sessionMemory.save(
            SessionSnapshot(
                id = endedAt.toString(),
                vibeLabel = vibeLabel,
                seedTrackIds = seedTrackIds,
                startedAt = startedAt,
                endedAt = endedAt,
            ),
        )
    }

    fun topArtistNames(n: Int = 6): List<String> =
        topArtists(profile, clock(), n).map { it.artist }

    fun featuresForTrack(artist: String, title: String, album: String? = null): TrackFeatures =
        estimateFeatures(artist = artist, title = title, album = album)
}

private fun dayKeyOfTs(ts: Long): Int {
    val cal = Calendar.getInstance().apply { timeInMillis = ts }
    return cal.get(Calendar.YEAR) * 10000 +
        (cal.get(Calendar.MONTH) + 1) * 100 +
        cal.get(Calendar.DAY_OF_MONTH)
}
