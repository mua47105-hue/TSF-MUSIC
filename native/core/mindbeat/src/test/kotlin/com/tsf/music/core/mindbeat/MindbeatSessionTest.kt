package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Wave 4 L3 lock tests — C18, C19, C21 (Session Brain, ported from
 * `tests/ai/session.test.ts` + gauntlet-r2 R4/R8 session contracts).
 */
class MindbeatSessionTest {
    private val day = 86_400_000L
    private val t0 = localTime(2025, 5, 15, 12, 0) // June 15 2025, Sunday noon

    private fun listenOf(
        trackId: String,
        artist: String,
        startedTs: Long,
        ratio: Double,
        energy: Double = 0.5,
        valence: Double = 0.5,
        genre: String? = null,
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
            title = "Song $trackId",
            genre = genre,
            energy = energy,
            valence = valence,
            sessionId = "s-live",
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

    // ── C18 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C18: 12-track window, recency tiers [3,2,1]; dedup 100 freshest + 7-day block (6.9d dup, 7.1d free)")
    fun c18WindowAndDedup() {
        assertEquals(12, SessionConfig.WINDOW_TRACKS)
        assertEquals(listOf(3, 2, 1), SessionConfig.RECENCY_TIERS)

        // Recency tier boundaries for a full 12-track window: newest 4 ×3,
        // middle 4 ×2, oldest 4 ×1.
        val tiers = (0 until 12).map { tierOf(it, 12) }
        assertEquals(listOf(1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3), tiers)

        val brain = SessionBrain(t0)
        for (i in 0 until 15) {
            brain.push(listenOf("t-$i", "prolific", t0 + i * 220_000L, 1.0, energy = 0.2 + i * 0.05, genre = if (i % 2 == 0) "pop" else null))
        }
        // Window and energy trajectory both bounded at 12 (oldest dropped).
        assertEquals(12, brain.state.window.size)
        assertEquals((3 until 15).map { "t-$it" }, brain.state.window.map { it.trackId })
        assertEquals(12, brain.state.energyTrajectory.size)
        assertEquals(0.2 + 3 * 0.05, brain.state.energyTrajectory.first(), 1e-12)
        assertEquals(0.2 + 14 * 0.05, brain.state.energyTrajectory.last(), 1e-12)
        // Each newly pushed listen is the newest index at its arrival length
        // → tier 3, accumulating 15 × 3 in the session artist map.
        assertEquals(45.0, brain.state.sessionArtists["prolific"]!!, 1e-12)
        // 8 even-indexed listens carry genre "pop" × tier 3 = 24.0.
        assertEquals(24.0, brain.state.sessionGenres["pop"]!!, 1e-12)

        // Dedup memory blocks re-serves within the 7-day window.
        val dedup = SessionBrain(t0)
        dedup.served("t-dup", t0)
        assertTrue(dedup.isDuplicate("t-dup", t0 + 3_600_000L))
        assertTrue(dedup.isDuplicate("t-dup", t0 + (6.9 * day).toLong()))
        assertFalse(dedup.isDuplicate("t-dup", t0 + (7.1 * day).toLong()))
        assertFalse(dedup.isDuplicate("t-dup", t0 + 7 * day)) // exact 7d is free
        assertFalse(dedup.isDuplicate("t-other", t0))

        // Freshest-100 cap: the map trims to the freshest 100 only once it
        // exceeds 144 (12×12) entries. After 150 serves a trim happened at
        // #145 → t45..t144 (100), then 5 more → 105; the oldest 45 are gone.
        val capped = SessionBrain(t0)
        for (i in 0 until 150) capped.served("t-$i", t0 + i * 1_000L)
        assertEquals(105, capped.state.dedupSet.size)
        assertFalse(capped.state.dedupSet.containsKey("t-44"))
        assertTrue(capped.state.dedupSet.containsKey("t-45"))
        assertTrue(capped.state.dedupSet.containsKey("t-149"))
        assertFalse(capped.isDuplicate("t-0", t0 + 149_000L + 1_000L))
        assertTrue(capped.isDuplicate("t-149", t0 + 149_000L + (6.9 * day).toLong()))
        assertFalse(capped.isDuplicate("t-149", t0 + 149_000L + (7.1 * day).toLong()))
        // A second overflow at #190 trims to exactly the freshest 100.
        for (i in 150 until 190) capped.served("t-$i", t0 + i * 1_000L)
        assertEquals(100, capped.state.dedupSet.size)
        assertFalse(capped.state.dedupSet.containsKey("t-89"))
        assertTrue(capped.state.dedupSet.containsKey("t-90"))
        assertTrue(capped.state.dedupSet.containsKey("t-189"))
        // Re-serving updates ts.
        capped.served("t-189", t0 + 500 * day)
        assertEquals(t0 + 500 * day, capped.state.dedupSet["t-189"])
    }

    // ── C19 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C19: vibe eval order SKIP_STORM→PEAK→WIND_DOWN→FLOW→EXPLORING→WARMUP; PEAK/decline/lateNight/FLOW/WARMUP bounds")
    fun c19VibeStateMachine() {
        // New brain starts WARMUP.
        val cold = SessionBrain(t0)
        assertEquals(VibeState.WARMUP, cold.state.vibe)
        // WARMUP → FLOW after 4 completions at moderate energy.
        val brain = SessionBrain(t0)
        for (i in 0 until 4) {
            val v = brain.push(listenOf("t-f$i", "arijit singh", t0 + i * 220_000L, 1.0, energy = 0.6))
            if (i < 3) assertEquals(VibeState.WARMUP, v)
        }
        assertEquals(VibeState.FLOW, brain.state.vibe)
        // Sustained ≥0.8 for 3 tracks → PEAK.
        for (i in 0 until 3) {
            brain.push(listenOf("t-p$i", "diljit dosanjh", t0 + (4 + i) * 220_000L, 1.0, energy = 0.85))
        }
        assertEquals(VibeState.PEAK, brain.state.vibe)

        // WIND_DOWN on a declining energy trajectory with ≥0.15 drop.
        val down = SessionBrain(t0)
        down.push(listenOf("t-w0", "a", t0, 1.0, energy = 0.7))
        down.push(listenOf("t-w1", "b", t0 + 220_000L, 1.0, energy = 0.6))
        down.push(listenOf("t-w2", "c", t0 + 440_000L, 1.0, energy = 0.42))
        assertEquals(VibeState.WIND_DOWN, down.state.vibe)
        // Drop smaller than 0.15 does not trigger WIND_DOWN (stays WARMUP).
        val tinyDrop = SessionBrain(t0)
        tinyDrop.push(listenOf("t-d0", "a", t0, 1.0, energy = 0.70))
        tinyDrop.push(listenOf("t-d1", "b", t0 + 220_000L, 1.0, energy = 0.65))
        tinyDrop.push(listenOf("t-d2", "c", t0 + 440_000L, 1.0, energy = 0.60))
        assertEquals(VibeState.WARMUP, tinyDrop.state.vibe)
        // Non-strict decline (equal energy) never triggers WIND_DOWN.
        val flat = SessionBrain(t0)
        flat.push(listenOf("t-q0", "a", t0, 1.0, energy = 0.6))
        flat.push(listenOf("t-q1", "b", t0 + 220_000L, 1.0, energy = 0.6))
        flat.push(listenOf("t-q2", "c", t0 + 440_000L, 1.0, energy = 0.6))
        assertEquals(VibeState.WARMUP, flat.state.vibe)

        // lateNight block: 3+ energies with no older slice OR recent mean below older → WIND_DOWN.
        val lateNight = SessionBrain(localTime(2025, 5, 17, 2, 0)) // June 17 2025 Tuesday 02:00
        assertEquals(BlockName.LATE_NIGHT, lateNight.state.daypart)
        lateNight.push(listenOf("t-ln0", "a", t0, 1.0, energy = 0.9))
        lateNight.push(listenOf("t-ln1", "a", t0 + 220_000L, 1.0, energy = 0.9))
        lateNight.push(listenOf("t-ln2", "a", t0 + 440_000L, 1.0, energy = 0.9))
        assertEquals(VibeState.PEAK, lateNight.state.vibe) // PEAK outranks lateNight
        // Moderate constant late-night energies: older empty at length 3 → WIND_DOWN.
        val lateNight2 = SessionBrain(localTime(2025, 5, 17, 2, 0))
        lateNight2.push(listenOf("t-n0", "a", t0, 1.0, energy = 0.5))
        lateNight2.push(listenOf("t-n1", "a", t0 + 220_000L, 1.0, energy = 0.5))
        lateNight2.push(listenOf("t-n2", "a", t0 + 440_000L, 1.0, energy = 0.5))
        assertEquals(VibeState.WIND_DOWN, lateNight2.state.vibe)
        // 6 entries: recent 3 moderate 0.5 vs older 3 high 0.8 → mean drops → WIND_DOWN.
        val lateNight3 = SessionBrain(localTime(2025, 5, 17, 2, 0))
        for (i in 0 until 3) lateNight3.push(listenOf("t-o$i", "a", t0 + i * 220_000L, 1.0, energy = 0.8))
        for (i in 0 until 3) lateNight3.push(listenOf("t-r$i", "a", t0 + (3 + i) * 220_000L, 1.0, energy = 0.5))
        assertEquals(VibeState.WIND_DOWN, lateNight3.state.vibe)

        // FLOW: ≥70% completions over the last 4 (3 of 4 = 75% → FLOW).
        val flow75 = SessionBrain(t0)
        flow75.push(listenOf("t-a0", "a1", t0, 1.0, energy = 0.5))
        flow75.push(listenOf("t-a1", "a2", t0 + 220_000L, 1.0, energy = 0.5))
        flow75.push(listenOf("t-a2", "a3", t0 + 440_000L, 1.0, energy = 0.5))
        flow75.push(listenOf("t-a3", "a4", t0 + 660_000L, 0.4, energy = 0.5))
        assertEquals(0.75, flow75.state.completionRate, 1e-12)
        assertEquals(VibeState.FLOW, flow75.state.vibe)
        // WARMUP: completion < 0.5 over window ≥4 (1 of 4) and window <4.
        val lowCompletion = SessionBrain(t0)
        lowCompletion.push(listenOf("t-b0", "a1", t0, 1.0, energy = 0.5))
        lowCompletion.push(listenOf("t-b1", "a2", t0 + 220_000L, 0.4, energy = 0.5))
        lowCompletion.push(listenOf("t-b2", "a3", t0 + 440_000L, 0.4, energy = 0.5))
        lowCompletion.push(listenOf("t-b3", "a4", t0 + 660_000L, 0.4, energy = 0.5))
        assertEquals(0.25, lowCompletion.state.completionRate, 1e-12)
        assertEquals(VibeState.WARMUP, lowCompletion.state.vibe)
        // Exactly 2 of 4 completions: last4 ratio .5 < .7, completionRate .5 ≥ .5 → FLOW.
        val halfCompletion = SessionBrain(t0)
        for (i in 0 until 2) halfCompletion.push(listenOf("t-c$i", "a$i", t0 + i * 220_000L, 1.0, energy = 0.5))
        for (i in 2 until 4) halfCompletion.push(listenOf("t-c$i", "a$i", t0 + i * 220_000L, 0.4, energy = 0.5))
        assertEquals(0.5, halfCompletion.state.completionRate, 1e-12)
        assertEquals(VibeState.FLOW, halfCompletion.state.vibe)

        // EXPLORING sits after FLOW and before WARMUP: a tiny window with
        // isExploring=true returns EXPLORING; a 4-completion window stays FLOW.
        val tiny = SessionBrain(t0)
        tiny.push(listenOf("t-e0", "a", t0, 1.0, energy = 0.5))
        assertEquals(VibeState.WARMUP, tiny.state.vibe)
        assertEquals(VibeState.EXPLORING, tiny.computeVibe(true))
        val flow = SessionBrain(t0)
        for (i in 0 until 4) flow.push(listenOf("t-g$i", "a$i", t0 + i * 220_000L, 1.0, energy = 0.5))
        assertEquals(VibeState.FLOW, flow.computeVibe(true))

        // SKIP_STORM outranks PEAK: 3 instant rejects at 0.9 energy would
        // satisfy the PEAK energy test, but the storm gate evaluates first.
        val stormPeak = SessionBrain(t0)
        for (i in 0 until 3) {
            stormPeak.push(listenOf("t-sp$i", "bad$i", t0 + i * 220_000L, 0.004, energy = 0.9, grade = ListenGrade.INSTANT_REJECT))
        }
        assertEquals(VibeState.SKIP_STORM, stormPeak.state.vibe)
    }

    // ── C20 session-side protocol (decide() obedience lands with L4) ────

    @Test
    @DisplayName("L3 storm protocol: ≥3 rejects in last 6 tracks; avoid artists; energy down/up/hold; (6 - rejects) completions heal")
    fun l3StormProtocol() {
        val brain = SessionBrain(t0)
        brain.push(listenOf("t-0", "arijit singh", t0, 1.0, energy = 0.5))
        brain.push(listenOf("t-1", "shreya ghoshal", t0 + 220_000L, 1.0, energy = 0.55))
        brain.push(listenOf("t-2", "badshah", t0 + 440_000L, 0.004, energy = 0.85, grade = ListenGrade.INSTANT_REJECT))
        brain.push(listenOf("t-3", "honey singh", t0 + 660_000L, 0.004, energy = 0.8, grade = ListenGrade.INSTANT_REJECT))
        assertFalse(brain.stormProtocol.active)
        assertEquals(VibeState.FLOW, brain.state.vibe) // 2 rejects < threshold; 2/4 completions ≥ 0.5
        brain.push(listenOf("t-4", "raftaar", t0 + 880_000L, 0.004, energy = 0.75, grade = ListenGrade.INSTANT_REJECT))
        assertEquals(VibeState.SKIP_STORM, brain.state.vibe)
        val storm = brain.stormProtocol
        assertTrue(storm.active)
        assertEquals(setOf("badshah", "honey singh", "raftaar"), storm.avoidArtists)
        assertEquals(EnergyDirection.DOWN, storm.energyDirection) // mean 0.8 ≥ 0.6
        assertEquals(3, brain.rejectsInWindow.size)
        assertEquals(3, brain.state.instantRejects.size)

        // Low-energy storm → steer UP.
        val lowStorm = SessionBrain(t0)
        for (i in 0 until 3) {
            lowStorm.push(listenOf("t-ls$i", "slow$i", t0 + i * 220_000L, 0.004, energy = 0.2, grade = ListenGrade.INSTANT_REJECT))
        }
        assertEquals(EnergyDirection.UP, lowStorm.stormProtocol.energyDirection)
        // Mid-energy storm (mean in (0.35, 0.6)) → HOLD.
        val midStorm = SessionBrain(t0)
        for (i in 0 until 3) {
            midStorm.push(listenOf("t-ms$i", "mid$i", t0 + i * 220_000L, 0.004, energy = 0.5, grade = ListenGrade.INSTANT_REJECT))
        }
        assertEquals(EnergyDirection.HOLD, midStorm.stormProtocol.energyDirection)

        // A single reject is not a storm; protocol inactive with empty set.
        val calm = SessionBrain(t0)
        calm.push(listenOf("t-c", "a", t0, 0.004, energy = 0.9, grade = ListenGrade.INSTANT_REJECT))
        assertFalse(calm.stormProtocol.active)
        assertTrue(calm.stormProtocol.avoidArtists.isEmpty())
        assertEquals(EnergyDirection.HOLD, calm.stormProtocol.energyDirection)

        // Storm heals: 6 healthy completions push all 3 rejects out of the
        // last-6 window (R4) — rejectsInWindow empty, vibe not SKIP_STORM.
        for (i in 0 until 6) {
            brain.push(listenOf("t-h$i", "arijit singh", t0 + (10 + i) * 220_000L, 1.0, energy = 0.5))
        }
        assertEquals(VibeState.FLOW, brain.state.vibe)
        assertFalse(brain.stormProtocol.active)
        assertTrue(brain.rejectsInWindow.isEmpty())

        // 3 rejects followed by 3 completions leaves 3 rejects still inside
        // the 6-track window → still storm; the 4th healthy listen heals it
        // once only 2 rejects remain in the window.
        val edge = SessionBrain(t0)
        for (i in 0 until 3) edge.push(listenOf("t-e$i", "bad$i", t0 + i * 220_000L, 0.004, energy = 0.7, grade = ListenGrade.INSTANT_REJECT))
        for (i in 0 until 3) edge.push(listenOf("t-f$i", "ok$i", t0 + (3 + i) * 220_000L, 1.0, energy = 0.5))
        assertEquals(3, edge.rejectsInWindow.size)
        assertEquals(VibeState.SKIP_STORM, edge.state.vibe)
        edge.push(listenOf("t-f3", "ok4", t0 + 6 * 220_000L, 1.0, energy = 0.5))
        assertEquals(2, edge.rejectsInWindow.size)
        assertEquals(VibeState.FLOW, edge.state.vibe)
    }

    // ── C21 ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C21: same-artist horizon ≤2 per 6-slot window (last-6 slice, exact artist match, configurable horizon)")
    fun c21SameArtistHorizon() {
        assertEquals(2, SessionConfig.MAX_SAME_ARTIST_PER6)
        val brain = SessionBrain(t0)
        brain.push(listenOf("t-0", "arijit singh", t0, 1.0, energy = 0.5))
        assertFalse(brain.artistRecentlyPlayed("arijit singh")) // 1 < 2
        brain.push(listenOf("t-1", "arijit singh", t0 + 220_000L, 1.0, energy = 0.5))
        assertTrue(brain.artistRecentlyPlayed("arijit singh")) // 2 ≥ 2
        assertFalse(brain.artistRecentlyPlayed("shreya ghoshal"))
        // Exact artist match (no normalization in the session horizon).
        assertFalse(brain.artistRecentlyPlayed("Arijit Singh"))
        // Custom horizon.
        assertTrue(brain.artistRecentlyPlayed("arijit singh", horizon = 2))
        assertFalse(brain.artistRecentlyPlayed("arijit singh", horizon = 3))

        // Only the last 6 tracks count: 2 arijit then 6 others pushes the
        // artist out of the horizon even though it remains in the 12-window.
        val sliding = SessionBrain(t0)
        sliding.push(listenOf("t-a0", "arijit singh", t0, 1.0, energy = 0.5))
        sliding.push(listenOf("t-a1", "arijit singh", t0 + 220_000L, 1.0, energy = 0.5))
        assertEquals(2, sliding.state.window.size)
        for (i in 0 until 6) sliding.push(listenOf("t-o$i", "other-$i", t0 + (2 + i) * 220_000L, 1.0, energy = 0.5))
        assertEquals(8, sliding.state.window.size)
        assertEquals(2, sliding.state.window.count { it.artist == "arijit singh" })
        assertFalse(sliding.artistRecentlyPlayed("arijit singh"))
        assertFalse(sliding.artistRecentlyPlayed("other-5")) // only 1 of last 6
        sliding.push(listenOf("t-o5b", "other-5", t0 + 8 * 220_000L, 1.0, energy = 0.5))
        assertTrue(sliding.artistRecentlyPlayed("other-5")) // now 2 of last 6

        // 6 identical pushes → still capped at the horizon check true.
        val dense = SessionBrain(t0)
        for (i in 0 until 6) dense.push(listenOf("t-r$i", "arijit singh", t0 + i * 220_000L, 1.0, energy = 0.5))
        assertTrue(dense.artistRecentlyPlayed("arijit singh"))
    }

    // ── Recency-weighted session energy (session.test.ts) ───────────────

    @Test
    @DisplayName("L3 session energy: empty defaults 0.5; recency tiers weight recent third ×3, middle ×2, oldest ×1")
    fun l3SessionEnergy() {
        assertEquals(0.5, SessionBrain(t0).sessionEnergy)
        val brain = SessionBrain(t0)
        brain.push(listenOf("t-e0", "a", t0, 1.0, energy = 0.2))
        brain.push(listenOf("t-e1", "a", t0 + 220_000L, 1.0, energy = 0.3))
        brain.push(listenOf("t-e2", "a", t0 + 440_000L, 1.0, energy = 0.8))
        brain.push(listenOf("t-e3", "a", t0 + 660_000L, 1.0, energy = 0.9))
        assertTrue(brain.sessionEnergy > 0.55, "energy=${brain.sessionEnergy}")
        // n=4: third=1 → recent=[0.9]×3, mid=[0.8]×2, old=[0.2,0.3]×1:
        // (2.7+1.6+0.5)/7 = 4.8/7 ≈ 0.685714.
        assertEquals(4.8 / 7.0, brain.sessionEnergy, 1e-12)
        // sessionArtistList sorted by descending accumulated weight.
        val names = brain.sessionArtistList
        assertEquals(1, names.size)
        assertEquals("a", names[0].artist)
    }
}
