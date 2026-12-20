package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Wave 4 L6 lock tests — C49 JVM performance budgets, ported from
 * `tests/ai/perf.test.ts` (@ 2× headroom where the TS suite asserts it).
 *
 *  • decision engine      p95 < 150 ms (median < 50 ms) over 40 queries
 *  • profile read + decay < 50 ms
 *  • co-play neighbor    < 20 ms
 *  • ledger writes       < 10 ms amortized over 300 heartbeats
 *  • profile rebuild     90d/20k-event corpus < 3 s (margin < 1 s)
 *  • AI playlist e2e     p95 < 10 s over the prompt corpus
 *  • cold start delta    synchronous slice < 80 ms (snapshot + deferred rebuild)
 */
class MindbeatPerfTest {
    private val now = 1_750_000_000_000L
    private val day = 86_400_000L

    private val artistCommunities = listOf(
        listOf("arijit singh", "shreya ghoshal", "pritam", "jubin nautiyal"),
        listOf("diljit dosanjh", "ap dhillon", "guru randhawa", "karan aujla"),
        listOf("eminem", "linkin park", "imagine dragons", "drake"),
        listOf("nusrat fateh ali khan", "kailash kher", "rekha bhardwaj"),
    )

    private fun trackIdFor(artist: String, n: Int): String =
        "t-${artist.replace(Regex("\\s+"), "-")}-$n"

    private fun ratioGrade(ratio: Double): ListenGrade = when {
        ratio >= 0.95 -> ListenGrade.COMPLETED
        ratio >= 0.75 -> ListenGrade.LATE_SKIP
        ratio >= 0.3 -> ListenGrade.MID_SKIP
        ratio < 5.0 / 210.0 -> ListenGrade.INSTANT_REJECT
        else -> ListenGrade.EARLY_SKIP
    }

    private fun listenOf(
        trackId: String,
        artist: String,
        startedTs: Long,
        sessionId: String,
        ratio: Double,
        energy: Double = 0.5,
        valence: Double = 0.5,
    ): ListenRecord {
        val durationMs = 210_000.0
        return ListenRecord(
            trackId = trackId,
            artist = artist,
            title = "Song $trackId",
            sessionId = sessionId,
            surface = SourceSurface.USER_QUEUE,
            startedTs = startedTs,
            listenedMs = Math.round(durationMs * ratio).toDouble(),
            durationMs = durationMs,
            completionRatio = ratio,
            grade = ratioGrade(ratio),
            skipBucket = max(1, min(10, ceil(ratio * 10.0).toInt())),
            wasRecommended = false,
            explorationSlot = false,
            energy = energy,
            valence = valence,
        )
    }

    private fun ninetyDayLedger(): Pair<List<ListenRecord>, List<SessionRecord>> {
        val rand = seededRandom(7)
        val listens = ArrayList<ListenRecord>()
        val sessions = ArrayList<SessionRecord>()
        val start = now - 90 * day
        val totalSessions = 180
        for (s in 0 until totalSessions) {
            val sessionId = "s90-$s"
            val startTs = start + (s * 0.5 * day).toLong() + floor(rand() * 4 * 3_600_000).toLong()
            sessions.add(
                SessionRecord(
                    id = sessionId,
                    startTs = startTs,
                    daypart = BlockName.EVENING,
                    dayKind = if (s % 7 == 5 || s % 7 == 6) DayKind.WEEKEND else DayKind.WEEKDAY,
                    trackCount = 34,
                    totalListenMs = 34 * 190_000.0,
                ),
            )
            val community = artistCommunities[s % 4]
            for (i in 0 until 34) {
                val artist = community[floor(rand() * community.size).toInt()]
                val ratio = if (rand() < 0.72) 1.0 else rand()
                listens.add(
                    listenOf(
                        trackId = trackIdFor(artist, floor(rand() * 10).toInt()),
                        artist = artist,
                        startedTs = startTs + i * 210_000L,
                        sessionId = sessionId,
                        ratio = ratio,
                        energy = 0.25 + rand() * 0.5,
                        valence = 0.25 + rand() * 0.5,
                    ),
                )
            }
        }
        listens.sortBy { it.startedTs }
        return listens to sessions
    }

    private fun perfCandidates(n: Int): List<Candidate> {
        val artists = listOf("arijit singh", "shreya ghoshal", "diljit dosanjh", "eminem", "new artist")
        val pools = listOf(
            CandidatePool.AFFINITY,
            CandidatePool.NEIGHBORHOOD,
            CandidatePool.DAYPART,
            CandidatePool.CULTURAL,
            CandidatePool.DISCOVERY,
        )
        return (0 until n).map { i ->
            Candidate(
                trackId = "perf-$i",
                artist = artists[i % artists.size],
                language = "hindi",
                features = TrackFeatures(
                    energy = (i % 10) / 10.0,
                    valence = 0.5,
                    tempoClass = TempoClass.MID,
                    confidence = 0.6,
                    source = FeatureSource.PRIOR,
                ),
                pool = pools[i % pools.size],
            )
        }
    }

    private fun profileFor(listens: List<ListenRecord>, events: List<LedgerEvent>, sessions: List<SessionRecord>): TasteProfile =
        buildProfile(listens, events, sessions, BuildOptions(now = now))

    @Test
    @DisplayName("C49: profile rebuild 90d/20k-event corpus < 3000 ms (margin < 1000 ms) and sessionCount 180")
    fun c49ProfileRebuild() {
        val (listens, sessions) = ninetyDayLedger()
        assertTrue(listens.size > 5000, "corpus listens=${listens.size}")
        val events = (0 until 14_000).map { i ->
            LedgerEvent(
                id = "pe-$i",
                ts = now - 90 * day + i * 500_000L,
                type = com.tsf.music.core.model.EventType.TRACK_HEARTBEAT,
                sessionId = "s90-0",
                trackId = "t-$i",
                payload = mapOf("elapsedMs" to i),
            )
        }
        val t0 = System.nanoTime()
        val profile = profileFor(listens, events, sessions)
        val dt = (System.nanoTime() - t0) / 1_000_000.0
        println("[perf] profile rebuild: ${"%.1f".format(dt)} ms for ${listens.size} listens + ${events.size} events")
        assertEquals(180, profile.sessionCount)
        assertTrue(dt < PerfBudgets.PROFILE_REBUILD_MS, "profile rebuild $dt ms ≥ ${PerfBudgets.PROFILE_REBUILD_MS} ms")
        // Margin check: a mid-range phone is ~3-5× slower than this box.
        assertTrue(dt < 1000.0, "profile rebuild margin $dt ms ≥ 1000 ms")
    }

    @Test
    @DisplayName("C49: decide p95 < 150 ms and median < 50 ms over 40 queries (500 candidates → 12 picks)")
    fun c49DecisionQuery() {
        val (listens, sessions) = ninetyDayLedger()
        val profile = profileFor(listens, emptyList(), sessions)
        val brain = SessionBrain(now)
        for (l in listens.takeLast(12)) brain.push(l)
        val arms = HashMap<String, Arm>()
        for (a in listOf("arijit singh", "shreya ghoshal", "diljit dosanjh", "eminem", "new artist")) {
            arms["a:$a"] = Arm(3.0, 2.0)
        }
        val flowProfile = profile.copy(
            flowTracks = mutableMapOf(
                "perf-0" to perfCandidates(8).associate { it.trackId to 0.5 }.toMutableMap(),
            ),
        )
        val deps = EngineDeps(profile = flowProfile, session = brain.state, now = now, banditArms = arms)
        val ctx = DecisionContext(
            surface = SourceSurface.SMART_SHUFFLE,
            block = BlockName.EVENING,
            dayKind = DayKind.WEEKDAY,
            seedTrackIds = listOf("x"),
            seedArtists = listOf("arijit singh"),
            requested = 12,
        )
        val candidates = perfCandidates(500)
        val durations = DoubleArray(40)
        for (q in 0 until 40) {
            val t0 = System.nanoTime()
            decide(candidates, ctx, deps)
            durations[q] = (System.nanoTime() - t0) / 1_000_000.0
        }
        durations.sort()
        val p95 = durations[floor(durations.size * 0.95).toInt()]
        val med = durations[durations.size / 2]
        println("[perf] decide(): median ${"%.1f".format(med)} ms, p95 ${"%.1f".format(p95)} ms (500 candidates → 12 picks)")
        assertTrue(p95 < PerfBudgets.DECISION_QUERY_MS, "decide p95 $p95 ms ≥ ${PerfBudgets.DECISION_QUERY_MS} ms")
        assertTrue(med < 50.0, "decide median $med ms ≥ 50 ms")
    }

    @Test
    @DisplayName("C49: profile read + decay topArtists < 50 ms; artistAffinity < 0.1 ms/call; co-play lookup < 20 ms")
    fun c49ReadsAndCoplay() {
        val (listens, sessions) = ninetyDayLedger()
        val profile = profileFor(listens, emptyList(), sessions)

        val t0 = System.nanoTime()
        val top = topArtists(profile, now, 10)
        val topMs = (System.nanoTime() - t0) / 1_000_000.0
        println("[perf] topArtists read: ${"%.2f".format(topMs)} ms → ${top.size} artists")
        assertEquals(10, top.size)
        assertTrue(topMs < PerfBudgets.PROFILE_READ_MS, "topArtists $topMs ms ≥ ${PerfBudgets.PROFILE_READ_MS} ms")

        val t1 = System.nanoTime()
        for (i in 0 until 1000) artistAffinity(profile, "arijit singh", now)
        val perCall = (System.nanoTime() - t1) / 1_000_000.0 / 1000.0
        println("[perf] artistAffinity: ${"%.4f".format(perCall)} ms/call")
        assertTrue(perCall < 0.1, "artistAffinity $perCall ms/call ≥ 0.1 ms")

        val keys = profile.coplayArtists.keys
        assertTrue(keys.isNotEmpty(), "expected coplay artists from 90d corpus")
        val t2 = System.nanoTime()
        var hits = 0
        for (k in keys) {
            val n = profile.coplayArtists[k] ?: continue
            val top5 = n.entries.sortedByDescending { it.value }.take(5)
            if (top5.isNotEmpty()) hits += 1
        }
        val coplayMs = (System.nanoTime() - t2) / 1_000_000.0
        println("[perf] coplay lookups: ${"%.2f".format(coplayMs)} ms for ${keys.size} artists ($hits with neighbors)")
        assertTrue(coplayMs < PerfBudgets.COPLAY_LOOKUP_MS, "coplay $coplayMs ms ≥ ${PerfBudgets.COPLAY_LOOKUP_MS} ms")
        assertTrue(hits > 0)
    }

    @Test
    @DisplayName("C49: ledger writes < 10 ms amortized over 300 heartbeats; trackStarted < 10 ms")
    fun c49LedgerWrites() = runBlocking {
        val store = MemoryLedgerStore()
        var clock = now
        val ledger = EventLedger(store, { clock })
        ledger.init()
        ledger.onAppActive()
        ledger.trackStarted(
            TrackStartMeta(
                trackId = "t-perf",
                artist = "arijit singh",
                title = "Perf",
                durationMs = 210_000.0,
                energy = 0.4,
                valence = 0.4,
                wasRecommended = false,
            ),
            SourceSurface.USER_QUEUE,
        )
        val t0 = System.nanoTime()
        val n = 300
        for (i in 0 until n) {
            clock += 1000
            ledger.heartbeat(((i % 210) * 1000 + 1000).toDouble())
        }
        val amortized = (System.nanoTime() - t0) / 1_000_000.0 / n
        println("[perf] ledger write: ${"%.3f".format(amortized)} ms amortized over $n heartbeats")
        assertTrue(
            amortized < PerfBudgets.LEDGER_WRITE_AMORTIZED_MS,
            "ledger write $amortized ms ≥ ${PerfBudgets.LEDGER_WRITE_AMORTIZED_MS} ms",
        )

        val store2 = MemoryLedgerStore()
        var clock2 = now
        val ledger2 = EventLedger(store2, { clock2 })
        ledger2.init()
        ledger2.onAppActive()
        val t1 = System.nanoTime()
        ledger2.trackStarted(
            TrackStartMeta(
                trackId = "t-ui",
                artist = "arijit singh",
                title = "UI thread",
                durationMs = 210_000.0,
                energy = 0.4,
                valence = 0.4,
                wasRecommended = false,
            ),
            SourceSurface.USER_QUEUE,
        )
        val startMs = (System.nanoTime() - t1) / 1_000_000.0
        println("[perf] trackStarted: ${"%.2f".format(startMs)} ms")
        assertTrue(startMs < 10.0, "trackStarted $startMs ms ≥ 10 ms")
    }

    @Test
    @DisplayName("C49: AI playlist end-to-end p95 < 10 s over the first 8 prompt-corpus prompts")
    fun c49PlaylistEndToEnd() = runBlocking {
        val catalog = object : CatalogApi {
            override suspend fun search(query: String, limit: Int): List<Track> =
                perfCandidates(limit).mapIndexed { i, c ->
                    Track(
                        id = "e2e-$i",
                        title = "Track $i",
                        artist = c.artist,
                        artwork = "",
                        duration = 210.0,
                        source = TrackSource.SAAVN,
                    )
                }

            override suspend fun artistTracks(artist: String, limit: Int): List<Track> = emptyList()
            override suspend fun trending(limit: Int): List<Track> = emptyList()
        }
        val prompts = listOf(
            "sad but hopeful 90s Hindi for a long drive, no remixes",
            "Punjabi gym bangers",
            "chill gaane for late night drive",
            "Arijit Singh heartbreak hits",
            "90s Bollywood romantic classics",
            "Eminem angry motivation",
            "wedding dance party hindi",
            "A R Rahman soulful classics",
        )
        assertTrue(prompts.size >= 6)
        val durations = DoubleArray(prompts.size)
        for ((i, prompt) in prompts.withIndex()) {
            val t0 = System.nanoTime()
            val result = generatePlaylistV2(catalog, prompt)
            durations[i] = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue(result.tracks.isNotEmpty(), "pipeline produced no tracks for '$prompt'")
        }
        durations.sort()
        val p95 = durations[floor(durations.size * 0.95).toInt()]
        println("[perf] ai playlist e2e: p95 ${"%.0f".format(p95)} ms over ${prompts.size} prompts")
        assertTrue(p95 < PerfBudgets.AI_PLAYLIST_END_TO_END_MS, "playlist e2e p95 $p95 ms ≥ ${PerfBudgets.AI_PLAYLIST_END_TO_END_MS} ms")
    }

    @Test
    @DisplayName("C49: cold-start synchronous slice < 80 ms using snapshot + deferred rebuild")
    fun c49ColdStartDelta() = runBlocking {
        val kv = MemoryTrustKV()
        val snapshot = emptyProfile(now - 5000L).apply {
            sessionCount = 12
            artists["arijit singh"] = AffinityEntry(2.5, now - 10_000L, 9, AffinitySource.HEART)
        }
        kv.put("profileSnapshot", snapshot)
        val trust = MindbeatTrust(kv = kv, clock = { now })
        val handle = trust.coldStart(now) {
            snapshot.copy(builtAt = now)
        }
        println("[perf] mindbeat cold-start sync slice: ${"%.2f".format(handle.syncMs)} ms (snapshot=${handle.usedSnapshot})")
        assertTrue(handle.usedSnapshot)
        assertTrue(handle.syncMs < PerfBudgets.COLD_START_DELTA_MS, "coldStart ${handle.syncMs} ms ≥ ${PerfBudgets.COLD_START_DELTA_MS} ms")
        // Deferred rebuild is real work behind first paint, not sync boot.
        val rebuilt = handle.deferredRebuild()
        assertEquals(now, rebuilt.builtAt)
        assertEquals(12, rebuilt.sessionCount)
        assertEquals(rebuilt, trust.profile)
    }
}
