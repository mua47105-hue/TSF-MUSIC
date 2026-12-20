package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SourceSurface
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * Wave 4 L4 lock tests — C20, C22–C27 (decision engine, ported from
 * `tests/ai/decision.test.ts` and `tests/ai/gauntlet-r2.test.ts`
 * R3/R8/R10/R11/R12). C15 stays open until shuffle/focus land in L5.
 */
class MindbeatDecisionTest {
    private val day = 86_400_000L
    private val now = 1_750_000_000_000L

    // ── fixtures ────────────────────────────────────────────────────────

    private fun listenOf(
        trackId: String,
        artist: String,
        startedTs: Long,
        sessionId: String,
        ratio: Double = 1.0,
        energy: Double = 0.5,
        grade: ListenGrade? = null,
    ): ListenRecord {
        val durationMs = 210_000.0
        val computedGrade = grade ?: when {
            ratio >= 0.95 -> ListenGrade.COMPLETED
            ratio >= 0.75 -> ListenGrade.LATE_SKIP
            ratio >= 0.3 -> ListenGrade.MID_SKIP
            ratio < 5.0 / 210.0 -> ListenGrade.INSTANT_REJECT
            else -> ListenGrade.EARLY_SKIP
        }
        return ListenRecord(
            trackId = trackId,
            artist = artist,
            energy = energy,
            valence = 0.5,
            sessionId = sessionId,
            surface = SourceSurface.USER_QUEUE,
            startedTs = startedTs,
            listenedMs = Math.round(durationMs * ratio).toDouble(),
            durationMs = durationMs,
            completionRatio = ratio,
            grade = computedGrade,
            wasRecommended = false,
            explorationSlot = false,
        )
    }

    private fun features(energy: Double = 0.5) = TrackFeatures(
        energy = energy,
        valence = 0.5,
        tempoClass = TempoClass.MID,
        confidence = 0.6,
        source = FeatureSource.PRIOR,
    )

    private fun candidate(
        trackId: String,
        artist: String,
        energy: Double = 0.5,
        language: String? = "hindi",
        genre: String? = null,
        sharedTagDims: Int? = null,
        pool: CandidatePool = CandidatePool.AFFINITY,
    ) = Candidate(
        trackId = trackId,
        artist = artist,
        language = language,
        genre = genre,
        features = features(energy),
        pool = pool,
        sharedTagDims = sharedTagDims,
    )

    private fun ctx(
        requested: Int = 10,
        seedTrackIds: List<String> = listOf("seed-1"),
        seedArtists: List<String> = listOf("arijit singh"),
        block: BlockName = BlockName.EVENING,
        dayKind: DayKind = DayKind.WEEKDAY,
        surface: SourceSurface = SourceSurface.SMART_SHUFFLE,
    ) = DecisionContext(
        surface = surface,
        block = block,
        dayKind = dayKind,
        seedTrackIds = seedTrackIds,
        seedArtists = seedArtists,
        requested = requested,
    )

    private val seedArtists5 = listOf(
        "arijit singh", "diljit dosanjh", "new artist 1", "new artist 2", "shreya ghoshal",
    )

    private fun candidates(n: Int = 40): List<Candidate> = (0 until n).map { i ->
        Candidate(
            trackId = "c-$i",
            artist = seedArtists5[i % seedArtists5.size],
            language = "hindi",
            features = TrackFeatures(
                energy = 0.3 + (i % 10) * 0.05,
                valence = 0.4,
                tempoClass = TempoClass.MID,
                confidence = 0.6,
                source = FeatureSource.PRIOR,
            ),
            pool = when (i % 3) {
                0 -> CandidatePool.AFFINITY
                1 -> CandidatePool.DISCOVERY
                else -> CandidatePool.NEIGHBORHOOD
            },
        )
    }

    private fun uniqueCandidates(
        n: Int,
        language: String = "hindi",
        energy: (Int) -> Double = { 0.5 },
    ): List<Candidate> = (0 until n).map { i ->
        candidate(
            trackId = "c-$i",
            artist = "artist-$i",
            energy = energy(i),
            language = language,
            pool = CandidatePool.DISCOVERY,
        )
    }

    private fun seedProfile(): TasteProfile {
        val listens = mutableListOf<ListenRecord>()
        for (s in 0 until 8) {
            for (i in 0 until 8) {
                listens.add(
                    listenOf(
                        "t-seed$s-$i",
                        "arijit singh",
                        now - (30 - s * 3) * day + i * 240_000L,
                        "ss$s",
                        1.0,
                    ),
                )
            }
        }
        for (i in 0 until 6) {
            listens.add(
                listenOf(
                    "t-dj$i",
                    "diljit dosanjh",
                    now - 2 * day + i * 240_000L,
                    "sd",
                    1.0,
                    0.7,
                ),
            )
        }
        val sessions = listens.map { it.sessionId }.distinct().mapIndexed { i, id ->
            SessionRecord(
                id = id,
                startTs = now - 30 * day + i * 3 * day,
                daypart = BlockName.EVENING,
                dayKind = DayKind.WEEKDAY,
                trackCount = 8,
                totalListenMs = 8 * 210_000.0,
            )
        }
        return buildProfile(listens, emptyList(), sessions, BuildOptions(now = now))
    }

    private val gauntletArtists = listOf(
        "arijit singh", "shreya ghoshal", "pritam", "jubin nautiyal",
        "diljit dosanjh", "ap dhillon", "guru randhawa", "karan aujla",
        "badshah", "honey singh", "raftaar", "emiway bantai",
        "nusrat fateh ali khan", "kailash kher", "the weeknd", "kishore kumar",
    )

    private fun profileForGauntlet(): TasteProfile {
        val listens = mutableListOf<ListenRecord>()
        gauntletArtists.take(6).forEachIndexed { ai, artist ->
            for (i in 0 until 8) {
                listens.add(
                    listenOf(
                        "t-p$ai-$i",
                        artist,
                        now - 5 * day + i * 240_000L,
                        "sp$ai",
                        1.0,
                        0.5,
                    ),
                )
            }
        }
        val sessions = listens.map { it.sessionId }.distinct().mapIndexed { i, id ->
            SessionRecord(
                id = id,
                startTs = now - 30 * day + i * day,
                daypart = BlockName.EVENING,
                dayKind = DayKind.WEEKDAY,
                trackCount = 8,
                totalListenMs = 8 * 210_000.0,
            )
        }
        return buildProfile(listens, emptyList(), sessions, BuildOptions(now = now))
    }

    private fun gauntletCandidates(n: Int = 60): List<Candidate> = (0 until n).map { i ->
        Candidate(
            trackId = "c-$i",
            artist = gauntletArtists[i % gauntletArtists.size],
            language = "hindi",
            features = TrackFeatures(
                energy = (i % 10) * 0.1,
                valence = 0.5,
                tempoClass = TempoClass.MID,
                confidence = 0.6,
                source = FeatureSource.PRIOR,
            ),
            pool = if (i % 2 == 0) CandidatePool.AFFINITY else CandidatePool.DISCOVERY,
        )
    }

    private fun stormSession(): SessionBrain {
        val brain = SessionBrain(now)
        brain.push(listenOf("t-0", "arijit singh", now, "s", 1.0, 0.5))
        brain.push(listenOf("t-1", "shreya ghoshal", now + 220_000L, "s", 1.0, 0.55))
        brain.push(listenOf("t-2", "badshah", now + 440_000L, "s", 0.004, 0.85, ListenGrade.INSTANT_REJECT))
        brain.push(listenOf("t-3", "honey singh", now + 660_000L, "s", 0.004, 0.8, ListenGrade.INSTANT_REJECT))
        brain.push(listenOf("t-4", "raftaar", now + 880_000L, "s", 0.004, 0.75, ListenGrade.INSTANT_REJECT))
        return brain
    }

    private fun lowStorm(): SessionBrain {
        val brain = SessionBrain(now)
        for (i in 0 until 3) {
            brain.push(
                listenOf(
                    "t-low$i",
                    "slow$i",
                    now + i * 220_000L,
                    "s",
                    0.004,
                    0.2,
                    ListenGrade.INSTANT_REJECT,
                ),
            )
        }
        return brain
    }

    // ── C20 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C20: storm ≥3 rejects in last 6; decide excludes avoidArtists + first 2 picks steer energy (down ≥0.6 / up ≤0.35 / <0.75); 6 completions heal")
    fun c20StormProtocolObedience() {
        val brain = stormSession()
        assertEquals(VibeState.SKIP_STORM, brain.state.vibe)
        assertTrue(brain.stormProtocol.active)
        assertEquals(setOf("badshah", "honey singh", "raftaar"), brain.stormProtocol.avoidArtists)
        assertEquals(EnergyDirection.DOWN, brain.stormProtocol.energyDirection)

        val profile = profileForGauntlet()
        val ranked = decide(
            gauntletCandidates(60),
            ctx(requested = 8, seedTrackIds = listOf("t-0"), seedArtists = listOf("arijit singh")),
            EngineDeps(profile = profile, session = brain.state, now = now),
        )
        assertTrue(ranked.size >= 4, "ranked=${ranked.size}")
        val stormArtists = setOf("badshah", "honey singh", "raftaar")
        assertFalse(ranked.any { it.artist in stormArtists }, "storm artists must be hard-excluded from the pool")
        assertTrue(ranked.take(2).all { it.features.energy < 0.75 }, "first two picks must steer below 0.75")
        val stormEnergy = (0.85 + 0.8 + 0.75) / 3.0
        assertTrue(ranked.take(2).all { it.features.energy < stormEnergy - 0.1 })

        // Hard exclusion before healing: only storm artists as candidates → empty list.
        val stormOnly = listOf(
            candidate("c-bad1", "badshah", energy = 0.5),
            candidate("c-bad2", "honey singh", energy = 0.5),
            candidate("c-bad3", "raftaar", energy = 0.5),
        )
        assertTrue(
            decide(
                stormOnly,
                ctx(requested = 3, seedTrackIds = emptyList(), seedArtists = emptyList()),
                EngineDeps(profile, brain.state, now),
            ).isEmpty(),
        )

        // Low-energy storm (≤0.35) → steer UP for the first 2 slots.
        val lowBrain = lowStorm()
        assertEquals(EnergyDirection.UP, lowBrain.stormProtocol.energyDirection)
        val lowPicks = decide(
            gauntletCandidates(60),
            ctx(requested = 8, seedTrackIds = emptyList(), seedArtists = emptyList()),
            EngineDeps(emptyProfile(now), lowBrain.state, now),
        )
        assertTrue(lowPicks.size >= 4)
        assertTrue(lowPicks.take(2).all { it.features.energy > 0.3 }, "low storm must steer up past 0.3")
        assertTrue(lowPicks.take(2).all { it.features.energy > 0.2 + 0.1 })

        // Six healthy completions push the rejects out of the last-6 window → healed.
        for (i in 0 until 6) {
            brain.push(listenOf("t-h$i", "arijit singh", now + (10 + i) * 220_000L, "s", 1.0, 0.5))
        }
        assertNotEquals(VibeState.SKIP_STORM, brain.state.vibe)
        assertFalse(brain.stormProtocol.active)
        // After healing the same storm-only candidates flow through.
        val healed = decide(
            stormOnly,
            ctx(requested = 3, seedTrackIds = emptyList(), seedArtists = emptyList()),
            EngineDeps(profile, brain.state, now),
        )
        assertEquals(3, healed.size)
    }

    // ── C22 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C22: score = 1.0·clamp(affinity,0,2.5) + 1.2·sessionFit + 0.8·daypartFit + 0.6·freshness + 0.4·sourceTrust + 0.4·flowNorm + 0.5·theta")
    fun c22ScoreFormula() {
        val base = emptyProfile(now)
        base.artists["meera"] = AffinityEntry(1.0, now, 2)
        base.genres["pop"] = AffinityEntry(1.0, now, 2)
        base.daypart["evening|weekday"] = BlockCell(
            artistWeights = mutableMapOf(),
            genreWeights = mutableMapOf(),
            energyMean = 0.5,
            energyStd = 0.1,
            valenceMean = 0.5,
            valenceStd = 0.2,
            sessionCount = 4,
        )
        val opts = DecideOptions(sourceTrust = mapOf("smart_shuffle" to SourceTrustStat(3, 4)))
        val pick = decide(
            listOf(candidate("c-base", "meera", energy = 0.5, genre = "pop")),
            ctx(requested = 1),
            EngineDeps(profile = base, session = SessionBrain(now).state, now = now),
            opts,
        ).single()
        // 1.0·clamp(sqrt(1.0) + 0.4·1.0, 0, 2.5)=1.4; sessionFit 0;
        // daypartFit 0.6; freshness 1; trust 3/4; flow 0; theta 0.5.
        val expected = 1.0 * 1.4 + 1.2 * 0.0 + 0.8 * 0.6 + 0.6 * 1.0 + 0.4 * 0.75 + 0.4 * 0.0 + 0.5 * 0.5
        assertEquals(3.03, expected, 1e-12)
        assertEquals(expected, pick.score, 1e-9)
        assertEquals(ReasonCode.FITS_BLOCK, pick.reasonCode)

        // clamp(affinity, 0, 2.5): raw 3.0 + 0.4 → clamped to 2.5.
        base.artists["meera"]!!.w = 9.0
        val clamped = decide(
            listOf(candidate("c-clamp", "meera", energy = 0.5, genre = "pop")),
            ctx(requested = 1),
            EngineDeps(base, SessionBrain(now).state, now),
            opts,
        ).single()
        assertEquals(2.5 + 0.8 * 0.6 + 0.6 + 0.4 * 0.75 + 0.25, clamped.score, 1e-9)

        // sessionFit: -(max(0, |ΔE|−0.2)²)·4, weighted ×1.2.
        val fitBrain = SessionBrain(now)
        for (i in 0 until 3) fitBrain.push(listenOf("t-fit$i", "someone", now + i * 220_000L, "s", 1.0, 0.2))
        assertEquals(0.2, sessionEnergyOf(fitBrain.state), 1e-12)
        val fitPick = decide(
            listOf(candidate("c-fit", "unknown", energy = 0.6)),
            ctx(requested = 1),
            EngineDeps(emptyProfile(now), fitBrain.state, now),
        ).single()
        // sessionFit = -(max(0, 0.4−0.2)²)·4 = -0.16 → ×1.2 = -0.192;
        // freshness 0.6 + default trust 0.5×0.4 + theta 0.25 = 1.05.
        assertEquals(1.05 - 0.192, fitPick.score, 1e-9)

        // daypartFit: outside ±σ uses max(-0.4, 0.6−2·excess) and adds
        // clamp(√cellArtistWeight·0.3, 0, 0.5).
        val dpProfile = emptyProfile(now)
        dpProfile.daypart["evening|weekday"] = BlockCell(
            artistWeights = mutableMapOf("weighted" to 4.0),
            genreWeights = mutableMapOf(),
            energyMean = 0.5,
            energyStd = 0.05,
            valenceMean = 0.5,
            valenceStd = 0.2,
            sessionCount = 3,
        )
        val dpPick = decide(
            listOf(candidate("c-dp", "weighted", energy = 0.7)),
            ctx(requested = 1),
            EngineDeps(dpProfile, SessionBrain(now).state, now),
        ).single()
        // eDelta 0.2, excess 0.15 → 0.6−0.3=0.3; artist weight 4 → √4·0.3=0.6 clamped 0.5
        // → daypartFit 0.8. SessionFit for .7 vs .5 = 0 (|ΔE|=0.2).
        assertEquals(0.8 * 0.8 + 0.6 + 0.2 + 0.25, dpPick.score, 1e-9)

        // daypartFit lower bound -0.4.
        val floorProfile = emptyProfile(now)
        floorProfile.daypart["evening|weekday"] = BlockCell(
            artistWeights = mutableMapOf(),
            genreWeights = mutableMapOf(),
            energyMean = 0.0,
            energyStd = 0.0,
            valenceMean = 0.5,
            valenceStd = 0.2,
            sessionCount = 1,
        )
        val floorPick = decide(
            listOf(candidate("c-dp-floor", "unknown", energy = 1.0)),
            ctx(requested = 1),
            EngineDeps(floorProfile, SessionBrain(now).state, now),
        ).single()
        // daypartFit: excess 1.0 → max(-0.4, 0.6−2)= -0.4; sessionFit:
        // |1.0−0.5|=.5 excess .3 → -(0.09)·4=-0.36 → ×1.2=-0.432.
        assertEquals(0.8 * -0.4 + 1.2 * -0.36 + 0.6 + 0.2 + 0.25, floorPick.score, 1e-9)

        // flowNorm = edgeWeight / maxOutWeight (capped by the seed's max edge).
        val flowProfile = emptyProfile(now)
        flowProfile.exploration.epsilon = 0.1
        flowProfile.flowTracks["seed-1"] = mutableMapOf("c-flow" to 2.0, "c-max" to 8.0)
        val flowPicks = decide(
            listOf(candidate("c-flow", "unknown", energy = 0.5), candidate("c-max", "unknown", energy = 0.5)),
            ctx(requested = 2),
            EngineDeps(flowProfile, SessionBrain(now).state, now),
        ).associateBy { it.trackId }
        assertEquals(1.05 + 0.4 * 0.25, flowPicks["c-flow"]!!.score, 1e-9)
        assertEquals(1.05 + 0.4 * 1.0, flowPicks["c-max"]!!.score, 1e-9)

        // freshness: 1 for never played; clamp(1−d/7, 0, 1)·0.4 for served >7d.
        val oldServed = decide(
            listOf(candidate("c-old", "unknown", energy = 0.5)),
            ctx(requested = 1),
            EngineDeps(emptyProfile(now), SessionBrain(now).state, now),
            DecideOptions(serveRecency = mapOf("c-old" to now - 8 * day)),
        ).single()
        assertEquals(0.45, oldServed.score, 1e-9)
        assertEquals(ReasonCode.BACK_FOR_MORE, oldServed.reasonCode)

        // theta: no arm ⇒ 0.5; a fresh arm draws from the separate bandit stream.
        val banditPick = decide(
            listOf(candidate("c-bandit", "unknown", energy = 0.5)),
            ctx(requested = 1),
            EngineDeps(
                profile = emptyProfile(now),
                session = SessionBrain(now).state,
                now = now,
                banditArms = mapOf(artistArmKey("unknown") to freshArm()),
            ),
        ).single()
        val theta = seededRandom(hash32("smart_shuffle:bandit:seed-1:$now"))()
        assertEquals(0.6432092662435025, theta, 1e-12)
        assertEquals(0.8 + 0.5 * theta, banditPick.score, 1e-12)
    }

    // ── C23 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C23: hygiene = excludeTrackIds + mutedTracks + mutedArtists + storm artists + 7-day serve recency (skipProfiles not read)")
    fun c23Hygiene() {
        val profile = emptyProfile(now)
        profile.corrections.mutedTracks.add("c-muted-track")
        profile.corrections.mutedArtists.add("Muted Artist")
        // Divergence honored: skipProfiles is stored but never read by decide().
        profile.skipProfiles["kept artist"] = SkipProfileEntry(
            buckets = mutableListOf(90, 80, 70, 60, 50, 40, 30, 20, 10, 0),
            listens = 100,
        )
        val brain = lowStorm()
        brain.served("c-dedup", now - 1000L)
        val pool = listOf(
            candidate("c-exclude", "ok-artist-1"),
            candidate("c-muted-track", "ok-artist-2"),
            candidate("c-muted-artist", "Muted Artist"),
            candidate("c-storm", "slow0"),
            candidate("c-recent", "ok-artist-3"),
            candidate("c-dedup", "ok-artist-4"),
            candidate("c-exact7", "ok-artist-5"),
            candidate("c-old", "ok-artist-6"),
            candidate("c-keep", "kept artist"),
            candidate("c-ok", "ok-artist-7"),
        )
        val ranked = decide(
            pool,
            ctx(requested = 10),
            EngineDeps(profile, brain.state, now),
            DecideOptions(
                excludeTrackIds = setOf("c-exclude"),
                serveRecency = mapOf(
                    "c-recent" to now - 1000L,
                    "c-exact7" to now - 7 * day,
                    "c-old" to now - 8 * day,
                ),
            ),
        )
        val ids = ranked.map { it.trackId }.toSet()
        assertFalse(ids.contains("c-exclude"))
        assertFalse(ids.contains("c-muted-track"))
        assertFalse(ids.contains("c-muted-artist"))
        assertFalse(ids.contains("c-storm"))
        assertFalse(ids.contains("c-recent"))
        assertFalse(ids.contains("c-dedup"))
        assertTrue(ids.contains("c-exact7"), "exact 7d is outside the > now−7d block")
        assertTrue(ids.contains("c-old"))
        assertTrue(ids.contains("c-keep"), "skipProfiles must not filter candidates")
        assertTrue(ids.contains("c-ok"))
    }

    // ── C24 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C24: ε clamped [0.1, 0.5]; cold ≥0.45 with ≥3 explore slots of 12; mature 0.10–0.16; corrupted 0.95 ≤5 of 10")
    fun c24EpsilonClamp() {
        val cold = buildProfile(emptyList(), emptyList(), emptyList(), BuildOptions(now = now, isColdStart = true))
        assertTrue(cold.exploration.epsilon >= 0.45)
        val coldPicks = decide(
            uniqueCandidates(60),
            ctx(requested = 12),
            EngineDeps(cold, SessionBrain(now).state, now),
        )
        val coldExplore = coldPicks.count { it.explorationSlot }
        assertTrue(coldExplore >= 3, "cold explore slots=$coldExplore")
        assertTrue(coldExplore <= 6)

        val mature = seedProfile()
        assertTrue(mature.exploration.epsilon >= 0.10)
        assertTrue(mature.exploration.epsilon <= 0.16)

        val corrupted = seedProfile()
        corrupted.exploration.epsilon = 0.95
        val corruptPicks = decide(
            uniqueCandidates(60),
            ctx(requested = 10),
            EngineDeps(corrupted, SessionBrain(now).state, now),
        )
        val corruptExplore = corruptPicks.count { it.explorationSlot }
        assertTrue(corruptExplore <= 5, "ceiling 0.5 → at most 5 explore slots, got $corruptExplore")
        assertEquals(5, corruptExplore)

        // Lower clamp: 0.0 clamps to floor 0.10 → 20 requested ⇒ 2 explore slots.
        val floorProfile = emptyProfile(now)
        floorProfile.exploration.epsilon = 0.0
        val floorPicks = decide(
            uniqueCandidates(60),
            ctx(requested = 20),
            EngineDeps(floorProfile, SessionBrain(now).state, now),
        )
        assertEquals(2, floorPicks.count { it.explorationSlot })

        // forceExploration raises ε to at least 0.35 (clamped ≤0.5).
        val forced = emptyProfile(now)
        forced.exploration.epsilon = 0.15
        val forcedPicks = decide(
            uniqueCandidates(60),
            ctx(requested = 10),
            EngineDeps(forced, SessionBrain(now).state, now),
            DecideOptions(forceExploration = true),
        )
        assertEquals(3, forcedPicks.count { it.explorationSlot })
    }

    private fun rankedAffinityProfile(): TasteProfile {
        val p = emptyProfile(now)
        for (i in 0 until 60) {
            p.artists["artist-$i"] = AffinityEntry((60 - i) * 0.1, now, 5)
        }
        return p
    }

    @Test
    @DisplayName("C24: explore pool = 35th–80th percentile; cross-language ≤ floor(slots/5); picks interleave every max(2, exploit/explore)")
    fun c24ExploreSlotsBandCrossLanguageInterleave() {
        val profile = rankedAffinityProfile()
        val ranked = decide(
            uniqueCandidates(60),
            ctx(requested = 12),
            EngineDeps(profile, SessionBrain(now).state, now),
        )
        assertEquals(12, ranked.size)
        // 6 explore + 6 exploit, interleave every max(2, 6/6) = 2 exploits:
        // an explore follows the 2nd/4th/6th exploit; the 3 surplus explore
        // picks are appended by the engine's while-loop (source parity).
        val flags = ranked.map { it.explorationSlot }
        assertEquals(
            listOf(
                false, false, true, false, false, true,
                false, false, true, true, true, true,
            ),
            flags,
        )
        assertEquals(listOf("c-0", "c-1", "c-2", "c-3", "c-4", "c-5"), ranked.filter { !it.explorationSlot }.map { it.trackId })
        val start = (60 * 0.35).toInt()
        val end = minOf(60, (60 * 0.8).toInt())
        val band = (start until end).map { "c-$it" }.toSet()
        val exploreIds = ranked.filter { it.explorationSlot }.map { it.trackId }
        assertEquals(6, exploreIds.size)
        assertTrue(exploreIds.all { it in band }, "explore picks must come from 35–80th percentile band: $exploreIds")

        // Cross-language cap: all candidates are "spanish" while top language is "hindi".
        val langProfile = rankedAffinityProfile()
        langProfile.languages["hindi"] = AffinityEntry(10.0, now, 10)
        val crossPicks = decide(
            uniqueCandidates(60, language = "spanish"),
            ctx(requested = 12),
            EngineDeps(langProfile, SessionBrain(now).state, now),
        )
        val exploreSlots = 6
        val expectedCap = exploreSlots / Math.round(1.0 / Exploration.CROSS_LANGUAGE_MAX).toInt()
        assertEquals(1, expectedCap)
        assertEquals(expectedCap, crossPicks.count { it.explorationSlot })
        assertEquals(12, crossPicks.size)
        // The single explore pick is not allowed to clump at the tail: with 11 exploit + 1 explore
        // the interleave inserts it at index 11 (every = max(2, 11/1) = 11).
        assertEquals(true, crossPicks.last().explorationSlot)
    }

    @Test
    @DisplayName("C24: same-artist cap ≤2 per 6-slot window re-enforced on the final interleaved list + backfill")
    fun c24SameArtistCapFinalOrder() {
        val profile = profileForGauntlet()
        profile.exploration.epsilon = 0.5
        val brain = SessionBrain(now)
        brain.push(listenOf("t-x", "arijit singh", now, "s", 1.0, 0.5))
        val ranked = decide(
            gauntletCandidates(60),
            ctx(requested = 12, seedTrackIds = emptyList(), seedArtists = emptyList()),
            EngineDeps(profile, brain.state, now),
        )
        assertTrue(ranked.size >= 6, "ranked=${ranked.size}")
        assertTrue(ranked.any { it.explorationSlot }, "heavy exploration must include explore slots")
        for (i in 0..(ranked.size - 6)) {
            val window = ranked.subList(i, i + 6)
            val counts = window.groupingBy { it.artist }.eachCount()
            for ((artist, n) in counts) {
                assertTrue(n <= 2, "artist $artist appears $n times in window starting $i")
            }
        }
    }

    @Test
    @DisplayName("C24: hard-vetoed tracks (>75% reject, ≥3 net evidence) excluded from every pool — outranks flow bonus + profile affinity")
    fun c24VetoOutranksFlowAndAffinity() {
        val profile = emptyProfile(now)
        profile.artists["top artist"] = AffinityEntry(6.25, now, 10) // sqrt = 2.5 affinity
        profile.flowTracks["seed-1"] = mutableMapOf("c-veto" to 10.0, "c-other" to 1.0)
        val vetoArm = Arm(alpha = 1.0, beta = 7.0) // rejectRate 0.875, evidence 6 → vetoed
        assertTrue(isArmVetoed(vetoArm))
        val pool = mutableListOf(candidate("c-veto", "top artist", energy = 0.5))
        for (i in 0 until 40) pool.add(candidate("c-ok-$i", "ok-$i", energy = 0.5))
        val ranked = decide(
            pool,
            ctx(requested = 10),
            EngineDeps(
                profile = profile,
                session = SessionBrain(now).state,
                now = now,
                banditArms = mapOf(trackArmKey("c-veto") to vetoArm),
            ),
        )
        assertFalse(ranked.any { it.trackId == "c-veto" })
        assertTrue(ranked.size >= 6)

        // Without the veto arm, the same candidate would rank first.
        val unvetoed = decide(
            pool,
            ctx(requested = 10),
            EngineDeps(profile, SessionBrain(now).state, now),
        )
        assertEquals("c-veto", unvetoed.first().trackId)
    }

    // ── C25 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C25: 9 closed reason codes with exact truth conditions; non-empty social-proof-free reason lines")
    fun c25TruthConditionsAndReasonLines() {
        val empty = emptyProfile(now)
        val emptySession = SessionBrain(now).state
        val baseDeps = EngineDeps(empty, emptySession, now)

        // FLOW_NEXT: directed edge above the median of the seed's out-edges.
        val flowProfile = emptyProfile(now)
        flowProfile.flowTracks["seed-1"] = mutableMapOf("c-flow" to 5.0, "x" to 1.0, "y" to 1.0, "z" to 0.5)
        flowProfile.coplayTracks["seed-1"] = mutableMapOf("c-flow" to 99.0) // lower priority
        assertEquals(
            ReasonCode.FLOW_NEXT,
            truthCondition(candidate("c-flow", "unknown"), EngineDeps(flowProfile, emptySession, now), ctx(), emptyMap()),
        )
        // Edge equal to median (sorted[2] = 1.0) does not qualify.
        assertNotEquals(
            ReasonCode.FLOW_NEXT,
            truthCondition(candidate("x", "unknown", energy = 0.9), EngineDeps(flowProfile, emptySession, now), ctx(), emptyMap()),
        )

        // NEIGHBOR: undirected co-play edge above median.
        val nbProfile = emptyProfile(now)
        nbProfile.coplayTracks["seed-1"] = mutableMapOf("c-nb" to 4.0, "a" to 1.0, "b" to 1.0, "c" to 0.5)
        assertEquals(
            ReasonCode.NEIGHBOR,
            truthCondition(candidate("c-nb", "unknown"), EngineDeps(nbProfile, emptySession, now), ctx(), emptyMap()),
        )
        assertNotEquals(
            ReasonCode.NEIGHBOR,
            truthCondition(candidate("a", "unknown", energy = 0.9), EngineDeps(nbProfile, emptySession, now), ctx(), emptyMap()),
        )

        // BECAUSE_HEARTED: heart source with ≥1 evidence; outranks BACK_FOR_MORE,
        // but NEIGHBOR outranks BECAUSE_HEARTED.
        val heartProfile = emptyProfile(now)
        heartProfile.artists["loved"] = AffinityEntry(2.0, now, 1, AffinitySource.HEART)
        val recent = mapOf("c-heart" to now - 10 * day)
        assertEquals(
            ReasonCode.BECAUSE_HEARTED,
            truthCondition(candidate("c-heart", "loved"), EngineDeps(heartProfile, emptySession, now), ctx(), recent),
        )
        heartProfile.coplayTracks["seed-1"] = mutableMapOf("c-heart" to 9.0, "x" to 1.0, "y" to 1.0)
        assertEquals(
            ReasonCode.NEIGHBOR,
            truthCondition(candidate("c-heart", "loved"), EngineDeps(heartProfile, emptySession, now), ctx(), recent),
        )

        // BACK_FOR_MORE: served 7–14 days ago (inclusive bounds).
        assertEquals(
            ReasonCode.BACK_FOR_MORE,
            truthCondition(candidate("c-back", "unknown"), baseDeps, ctx(), mapOf("c-back" to now - 7 * day)),
        )
        assertEquals(
            ReasonCode.BACK_FOR_MORE,
            truthCondition(candidate("c-back", "unknown"), baseDeps, ctx(), mapOf("c-back" to now - 14 * day)),
        )
        assertNotEquals(
            ReasonCode.BACK_FOR_MORE,
            truthCondition(candidate("c-back", "unknown"), baseDeps, ctx(), mapOf("c-back" to now - (6.9 * day).toLong())),
        )
        assertNotEquals(
            ReasonCode.BACK_FOR_MORE,
            truthCondition(candidate("c-back", "unknown"), baseDeps, ctx(), mapOf("c-back" to now - 14 * day - 1)),
        )

        // BECAUSE_PLAYED: top-10 artist AND ≥3 evidence events.
        val topProfile = emptyProfile(now)
        for (i in 0 until 12) {
            topProfile.artists["artist-$i"] = AffinityEntry((12 - i) * 1.0, now, 5)
        }
        assertEquals(
            ReasonCode.BECAUSE_PLAYED,
            truthCondition(candidate("c-top", "artist-0"), EngineDeps(topProfile, emptySession, now), ctx(), emptyMap()),
        )
        topProfile.artists["artist-0"]!!.evidenceCount = 2
        assertNotEquals(
            ReasonCode.BECAUSE_PLAYED,
            truthCondition(candidate("c-top", "artist-0"), EngineDeps(topProfile, emptySession, now), ctx(), emptyMap()),
        )
        topProfile.artists["artist-11"]!!.evidenceCount = 9 // well-evidenced but outside top-10
        assertNotEquals(
            ReasonCode.BECAUSE_PLAYED,
            truthCondition(candidate("c-low", "artist-11"), EngineDeps(topProfile, emptySession, now), ctx(), emptyMap()),
        )

        // SOUND_ALIKE: ≥2 shared tag dimensions.
        assertEquals(
            ReasonCode.SOUND_ALIKE,
            truthCondition(candidate("c-sound", "unknown", sharedTagDims = 2), baseDeps, ctx(), emptyMap()),
        )
        assertNotEquals(
            ReasonCode.SOUND_ALIKE,
            truthCondition(candidate("c-sound", "unknown", sharedTagDims = 1), baseDeps, ctx(), emptyMap()),
        )

        // FITS_BLOCK: |e − cellMean| ≤ max(0.15, cellStd).
        val blockProfile = emptyProfile(now)
        blockProfile.daypart["evening|weekday"] = BlockCell(
            artistWeights = mutableMapOf(),
            genreWeights = mutableMapOf(),
            energyMean = 0.6,
            energyStd = 0.05,
            valenceMean = 0.5,
            valenceStd = 0.2,
            sessionCount = 3,
        )
        assertEquals(
            ReasonCode.FITS_BLOCK,
            truthCondition(candidate("c-block", "unknown", energy = 0.68), EngineDeps(blockProfile, emptySession, now), ctx(), emptyMap()),
        )
        assertEquals(
            ReasonCode.FRESH_FIND,
            truthCondition(candidate("c-block", "unknown", energy = 0.8), EngineDeps(blockProfile, emptySession, now), ctx(), emptyMap()),
        )
        blockProfile.daypart["evening|weekday"]!!.energyStd = 0.3
        assertEquals(
            ReasonCode.FITS_BLOCK,
            truthCondition(candidate("c-block", "unknown", energy = 0.85), EngineDeps(blockProfile, emptySession, now), ctx(), emptyMap()),
        )

        // SESSION_CONTINUITY: |e − sessionEnergy| ≤ 0.2.
        assertEquals(
            ReasonCode.SESSION_CONTINUITY,
            truthCondition(candidate("c-cont", "unknown", energy = 0.7), baseDeps, ctx(), emptyMap()),
        )
        assertEquals(
            ReasonCode.FRESH_FIND,
            truthCondition(candidate("c-fresh", "unknown", energy = 0.71), baseDeps, ctx(), emptyMap()),
        )
        val sessBrain = SessionBrain(now)
        for (i in 0 until 3) sessBrain.push(listenOf("t-s$i", "someone", now + i * 220_000L, "s", 1.0, 0.2))
        assertEquals(0.2, sessionEnergyOf(sessBrain.state), 1e-12)
        assertEquals(
            ReasonCode.SESSION_CONTINUITY,
            truthCondition(candidate("c-cont2", "unknown", energy = 0.39), EngineDeps(empty, sessBrain.state, now), ctx(), emptyMap()),
        )
        assertEquals(
            ReasonCode.FRESH_FIND,
            truthCondition(candidate("c-fresh2", "unknown", energy = 0.41), EngineDeps(empty, sessBrain.state, now), ctx(), emptyMap()),
        )

        // Closed set + human lines.
        val codes = ReasonCode.entries
        assertEquals(9, codes.size)
        val banned = Regex("fans also|others like", RegexOption.IGNORE_CASE)
        for (code in codes) {
            val line = reasonLine(code, "Arijit Singh")
            assertTrue(line.length > 4, "empty line for $code")
            assertFalse(banned.containsMatchIn(line), "social proof in $code: $line")
            assertTrue(reasonLine(code).isNotBlank())
        }
        assertEquals("Because you play Arijit Singh a lot", reasonLine(ReasonCode.BECAUSE_PLAYED, "Arijit Singh"))
        assertEquals("Keeps your flow going", reasonLine(ReasonCode.FLOW_NEXT))
        assertEquals("A fresh find — see if it sticks", reasonLine(ReasonCode.FRESH_FIND))

        // Emitted picks all pass their own truth condition.
        val p = seedProfile()
        val b = SessionBrain(now)
        b.push(listenOf("t-1", "arijit singh", now, "s", 1.0, 0.5))
        val d = EngineDeps(p, b.state, now)
        val ranked = decide(candidates(40), ctx(), d)
        val lastServed = LinkedHashMap<String, Long>()
        for ((id, ts) in b.state.dedupSet) lastServed.putIfAbsent(id, ts)
        for (r in ranked) {
            assertEquals(truthCondition(r, d, ctx(), lastServed), r.reasonCode, "reason for ${r.trackId}")
        }
    }

    // ── C26 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C26: determinism — seeded mulberry32 hash32(surface:seedIds:builtAt) + separate bandit stream; score desc → trackId asc")
    fun c26Determinism() {
        val profile = seedProfile()
        val brain = SessionBrain(now)
        brain.push(listenOf("t-1", "arijit singh", now, "s", 1.0, 0.5))
        val deps = EngineDeps(profile, brain.state, now)
        val r1 = decide(candidates(), ctx(), deps)
        val r2 = decide(candidates(), ctx(), deps)
        assertEquals(r1.map { it.trackId }, r2.map { it.trackId })
        assertEquals(r1.map { it.score }, r2.map { it.score })
        assertEquals(r1.map { it.explorationSlot }, r2.map { it.explorationSlot })
        assertEquals(r1.map { it.reasonCode }, r2.map { it.reasonCode })
        // Rebuilt profile from the same events → identical order.
        val r3 = decide(candidates(), ctx(), EngineDeps(seedProfile(), brain.state, now))
        assertEquals(r1.map { it.trackId }, r3.map { it.trackId })

        // Reference vectors from src/ai/core/time.ts mulberry32.
        val exploreStream = seededRandom(hash32("smart_shuffle:seed-1:$now"))
        assertEquals(0.1917464907746762, exploreStream(), 1e-12)
        val banditStream = seededRandom(hash32("smart_shuffle:bandit:seed-1:$now"))
        assertEquals(0.6432092662435025, banditStream(), 1e-12)

        // The bandit stream is independent: a fresh arm scores 0.8 + 0.5·θ.
        val banditPick = decide(
            listOf(candidate("c-bandit", "unknown", energy = 0.5)),
            ctx(requested = 1),
            EngineDeps(
                profile = emptyProfile(now),
                session = SessionBrain(now).state,
                now = now,
                banditArms = mapOf(artistArmKey("unknown") to freshArm()),
            ),
        ).single()
        assertEquals(0.8 + 0.5 * 0.6432092662435025, banditPick.score, 1e-12)

        // Tie-break: equal scores sort by trackId ascending.
        val tieProfile = emptyProfile(now)
        tieProfile.exploration.epsilon = 0.1 // requested=3 ⇒ floor(0.3)=0 explore slots
        val tie = decide(
            listOf(
                candidate("c-z", "artist-z"),
                candidate("c-a", "artist-a"),
                candidate("c-m", "artist-m"),
            ),
            ctx(requested = 3),
            EngineDeps(tieProfile, SessionBrain(now).state, now),
        )
        assertEquals(listOf("c-a", "c-m", "c-z"), tie.map { it.trackId })
        assertEquals(1, tie.map { it.score }.distinct().size)
        assertEquals(1.05, tie.first().score, 1e-9)
    }

    // ── C27 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C27: vibe governance — FLOW/PEAK consecutive |ΔE| ≤ 0.25; WIND_DOWN no upward jump > 0.2; storm slots steer ≥0.1 away")
    fun c27VibeGovernance() {
        // 9-pick fixture in exact score order. X1 (energy .9) is the unwelcome
        // jump; X2/X3 share X1's artist near the tail, so the same-artist cap
        // keeps backfill from re-adding X1 once governance drops it.
        val p = emptyProfile(now)
        p.artists["a"] = AffinityEntry(6.25, now, 5) // 2.5
        p.artists["x"] = AffinityEntry(4.84, now, 5) // 2.2
        p.artists["b"] = AffinityEntry(4.0, now, 5) // 2.0
        p.artists["c"] = AffinityEntry(3.8025, now, 5) // 1.95
        p.artists["d"] = AffinityEntry(3.61, now, 5) // 1.9
        p.artists["e"] = AffinityEntry(3.4225, now, 5) // 1.85
        p.artists["f"] = AffinityEntry(3.24, now, 5) // 1.8
        p.exploration.epsilon = 0.1 // requested=9 ⇒ floor(0.9)=0 explore slots
        val baseSession = SessionBrain(now).state
        val pool = listOf(
            candidate("c-a1", "a", energy = 0.50),
            candidate("c-x1", "x", energy = 0.90),
            candidate("c-a2", "b", energy = 0.45),
            candidate("c-a3", "c", energy = 0.40),
            candidate("c-a4", "d", energy = 0.35),
            candidate("c-a5", "e", energy = 0.30),
            candidate("c-a6", "f", energy = 0.25),
            candidate("c-x2", "x", energy = 0.00),
            candidate("c-x3", "x", energy = 0.00),
        )
        val expectedKept = listOf("c-a1", "c-a2", "c-a3", "c-a4", "c-a5", "c-a6", "c-x2", "c-x3")
        for (vibe in listOf(VibeState.FLOW, VibeState.PEAK)) {
            val ranked = decide(pool, ctx(requested = 9), EngineDeps(p, baseSession.copy(vibe = vibe), now))
            assertEquals(expectedKept, ranked.map { it.trackId }, "vibe=$vibe")
            assertFalse(ranked.any { it.trackId == "c-x1" })
            for (i in 0 until ranked.size - 1) {
                val delta = abs(ranked[i + 1].features.energy - ranked[i].features.energy)
                assertTrue(delta <= 0.25, "vibe=$vibe delta=$delta at $i")
            }
        }

        // WIND_DOWN: same skip order; downward moves are allowed, upward jumps > 0.2 dropped.
        val down = decide(pool, ctx(requested = 9), EngineDeps(p, baseSession.copy(vibe = VibeState.WIND_DOWN), now))
        assertEquals(expectedKept, down.map { it.trackId })
        assertFalse(down.any { it.trackId == "c-x1" })
        for (i in 0 until down.size - 1) {
            assertFalse(down[i + 1].features.energy > down[i].features.energy + 0.2, "upward jump at $i")
        }
        // Exactly 0.25 is allowed in FLOW/PEAK (ENERGY_TOLERANCE 0.2 + 0.05 slack).
        val boundary = decide(
            listOf(
                candidate("c-lo", "a", energy = 0.25),
                candidate("c-mid", "b", energy = 0.50),
                candidate("c-hi", "c", energy = 0.70),
            ),
            ctx(requested = 2),
            EngineDeps(p, baseSession.copy(vibe = VibeState.FLOW), now),
        )
        assertEquals(listOf("c-lo", "c-mid"), boundary.map { it.trackId })

        // Storm slots steer ≥0.1 away for the first 2 emitted picks.
        val highBrain = stormSession()
        val profile = profileForGauntlet()
        val high = decide(
            gauntletCandidates(60),
            ctx(requested = 8, seedTrackIds = listOf("t-0"), seedArtists = listOf("arijit singh")),
            EngineDeps(profile, highBrain.state, now),
        )
        assertTrue(high.size >= 4)
        val stormEnergy = (0.85 + 0.8 + 0.75) / 3.0
        assertTrue(high.take(2).all { it.features.energy < stormEnergy - 0.1 })

        val lowBrain = lowStorm()
        val low = decide(
            gauntletCandidates(60),
            ctx(requested = 8, seedTrackIds = emptyList(), seedArtists = emptyList()),
            EngineDeps(emptyProfile(now), lowBrain.state, now),
        )
        assertTrue(low.size >= 4)
        assertTrue(low.take(2).all { it.features.energy > 0.2 + 0.1 })
    }

    // ── Helpers + correction parity (non-credit anchors) ────────────────

    @Test
    @DisplayName("L4 decision helpers: sessionEnergyOf tiers, buildServeRecency 7d window, currentEpsilon schedule, toPicks rounding, boost/mute")
    fun l4DecisionHelpers() {
        assertEquals(0.5, sessionEnergyOf(SessionBrain(now).state))
        val brain = SessionBrain(now)
        brain.push(listenOf("t-e0", "a", now, "s", 1.0, 0.2))
        brain.push(listenOf("t-e1", "a", now + 220_000L, "s", 1.0, 0.3))
        brain.push(listenOf("t-e2", "a", now + 440_000L, "s", 1.0, 0.8))
        brain.push(listenOf("t-e3", "a", now + 660_000L, "s", 1.0, 0.9))
        assertEquals(4.8 / 7.0, sessionEnergyOf(brain.state), 1e-12)

        val listens = listOf(
            listenOf("t-old", "a", now - 10 * day, "s1"),
            listenOf("t-new", "a", now - 2 * day, "s2"),
            listenOf("t-new", "a", now - day, "s3"),
        )
        val recency = buildServeRecency(listens)
        assertEquals(mapOf("t-new" to now - day), recency)

        val mature = seedProfile()
        assertEquals(0.5, currentEpsilon(mature, 5))
        assertEquals(0.15, currentEpsilon(mature, 6))
        val lowEps = seedProfile()
        lowEps.exploration.epsilon = 0.05
        assertEquals(0.1, currentEpsilon(lowEps, 9))

        val ranked = RankedCandidate.from(candidate("c-r", "a"), 1.23456, vetoed = false).apply {
            reasonCode = ReasonCode.BECAUSE_PLAYED
            explorationSlot = true
        }
        val row = toPicks(listOf(ranked)).single()
        assertEquals("c-r", row.trackId)
        assertEquals("a", row.artist)
        assertEquals(1.235, row.score, 1e-12)
        assertEquals(ReasonCode.BECAUSE_PLAYED, row.reasonCode)
        assertTrue(row.explorationSlot)

        // Boost ×2 reorders; muted artist never appears.
        val boostProfile = emptyProfile(now)
        boostProfile.exploration.epsilon = 0.1
        boostProfile.artists["alpha"] = AffinityEntry(1.0, now, 5)
        boostProfile.artists["beta"] = AffinityEntry(1.0, now, 5)
        boostProfile.corrections.boosts["beta"] = 2.0
        val boosted = decide(
            listOf(candidate("c-alpha", "alpha"), candidate("c-beta", "beta")),
            ctx(requested = 2),
            EngineDeps(boostProfile, SessionBrain(now).state, now),
        )
        assertEquals(listOf("c-beta", "c-alpha"), boosted.map { it.trackId })

        val mutedProfile = seedProfile()
        mutedProfile.corrections.mutedArtists.add("arijit singh")
        val muted = decide(
            candidates(),
            ctx(requested = 8),
            EngineDeps(mutedProfile, SessionBrain(now).state, now),
        )
        assertFalse(muted.any { it.artist == "arijit singh" })
    }
}
