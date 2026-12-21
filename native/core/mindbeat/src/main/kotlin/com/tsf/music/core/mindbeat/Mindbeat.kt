package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.PlayCountEntry
import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.WeeklyCrate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Calendar
import java.util.Locale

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
        try {
            t.coldStart(clock()) { rebuildProfileFor(t) }
        } catch (c: CancellationException) {
            throw c
        } catch (t2: Throwable) {
            onFailure("facade.init.trust", t2)
        }
        trust = t
        guard("facade.init.bandit", Unit) { bandit.hydrate() }
    }

    suspend fun ready() = init()

    private suspend fun rebuildProfileFor(t: MindbeatTrust): TasteProfile {
        val l = ledger ?: return t.profile
        return guard("facade.rebuild", t.profile) {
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
            t.updateProfile(built)
            built
        }
    }

    suspend fun rebuildProfile(): TasteProfile {
        init()
        val t = trust ?: return emptyProfile(clock())
        return rebuildProfileFor(t)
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
        bandit.observe(record)
        guard("facade.trackFinished.bandit", Unit) { bandit.flushNow() }
        if (record.wasRecommended) {
            val bad = record.grade == ListenGrade.INSTANT_REJECT ||
                record.grade == ListenGrade.EARLY_SKIP ||
                record.grade == ListenGrade.MID_SKIP
            recSkipStrikes = if (bad) recSkipStrikes + 1 else 0
        }
        guard("facade.trackFinished.profile", Unit) { rebuildProfile() }
        return record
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

    fun searchVibeContext(): SearchVibeContext? =
        searchVibeContext(currentSession(), disabled = disabledNow())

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
