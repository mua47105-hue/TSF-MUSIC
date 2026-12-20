package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.GradeWeights
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.sqrt

/**
 * Wave 4 L4b lock tests — C28–C30 (stateful bandit, decay/flush,
 * shelf calibration) ported from `tests/ai/bandit_veto_locks.test.ts`
 * and `tests/wave_v530_spotify_re_locks.test.ts` (BAR 3).
 */
class MindbeatBanditTest {
    private val day = 86_400_000L
    private val now = 1_750_000_000_000L
    private val t0 = 1_700_000_000_000L

    private fun listenOf(
        grade: ListenGrade,
        trackId: String = "t-x",
        artist: String = "artist x",
        ts: Long = now - day,
        sessionId: String = "s1",
    ): ListenRecord = ListenRecord(
        trackId = trackId,
        artist = artist,
        energy = 0.5,
        valence = 0.5,
        sessionId = sessionId,
        surface = SourceSurface.USER_QUEUE,
        startedTs = ts,
        listenedMs = 210_000.0,
        durationMs = 210_000.0,
        completionRatio = 1.0,
        grade = grade,
        wasRecommended = false,
        explorationSlot = false,
    )

    private class MapKV : BanditKV {
        val store = mutableMapOf<String, Map<String, Arm>>()
        var failGet = false
        var failSet = false
        override suspend fun get(key: String): Map<String, Arm>? {
            if (failGet) throw IllegalStateException("cold kv")
            return store[key]
        }
        override suspend fun set(key: String, value: Map<String, Arm>) {
            if (failSet) throw IllegalStateException("disk full")
            store[key] = value
        }
    }

    private fun newStore(kv: BanditKV = MapKV(), clock: () -> Long = { now }) =
        BanditStore(kv, clock)

    // ── C28 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C28: grade evidence derives from GRADE_WEIGHTS; observe feeds α/β on both t: (veto) + a: (rank) arms")
    fun c28GradeEvidenceAndObserve() {
        assertEquals(GradeEvidence(true, GradeWeights.COMPLETED), gradeEvidence(ListenGrade.COMPLETED))
        assertEquals(GradeEvidence(true, 3.0), gradeEvidence(ListenGrade.REPLAY))
        assertEquals(GradeEvidence(true, GradeWeights.HEART), gradeEvidence(ListenGrade.HEART))
        assertEquals(GradeEvidence(true, GradeWeights.DOWNLOAD), gradeEvidence(ListenGrade.DOWNLOAD))
        assertEquals(GradeEvidence(true, GradeWeights.LATE_SKIP), gradeEvidence(ListenGrade.LATE_SKIP))
        assertEquals(GradeEvidence(false, 3.0), gradeEvidence(ListenGrade.HEART_CONTRADICT))
        assertEquals(GradeEvidence(false, 0.5), gradeEvidence(ListenGrade.MID_SKIP))
        assertEquals(GradeEvidence(false, 1.5), gradeEvidence(ListenGrade.EARLY_SKIP))
        assertEquals(GradeEvidence(false, 3.0), gradeEvidence(ListenGrade.INSTANT_REJECT))
        assertEquals(GradeEvidence(false, 4.0), gradeEvidence(ListenGrade.NOT_FOR_ME))

        val b = newStore()
        runBlocking { b.hydrate() }
        b.observe(listenOf(ListenGrade.COMPLETED, "t-1", "Arijit Singh"))
        val tArm = b.trackArm("t-1")!!
        val aArm = b.artistArm("Arijit Singh")!!
        assertEquals(1.0 + GradeWeights.COMPLETED, tArm.alpha, 1e-12)
        assertEquals(1.0, tArm.beta, 1e-12)
        assertEquals(1.0 + GradeWeights.COMPLETED, aArm.alpha, 1e-12)
        assertEquals(now, tArm.ts)
        assertEquals(now, aArm.ts)

        // Negative grades feed beta by |w| at both levels.
        b.observe(listenOf(ListenGrade.INSTANT_REJECT, "t-1", "Arijit Singh"))
        assertEquals(3.0, b.trackArm("t-1")!!.alpha, 1e-12)
        assertEquals(4.0, b.trackArm("t-1")!!.beta, 1e-12)
        assertEquals(4.0, b.artistArm("arijit singh")!!.beta, 1e-12)

        // Fresh arms are Beta(1,1).
        val fresh = freshArm()
        assertEquals(1.0, fresh.alpha)
        assertEquals(1.0, fresh.beta)
        assertNull(fresh.ts)
    }

    @Test
    @DisplayName("C28: deterministic Marsaglia-Tsang Beta sampling — same seed same θ; Beta(3,1) high, Beta(1,3) low")
    fun c28DeterministicBetaSampling() {
        val arm = Arm(5.0, 3.0, null)
        val r1 = seededRandom(hash32("stream-a"))
        val r2 = seededRandom(hash32("stream-a"))
        val r3 = seededRandom(hash32("stream-b"))
        val seq1 = List(3) { sampleBetaTheta(r1, arm) }
        val seq2 = List(3) { sampleBetaTheta(r2, arm) }
        val seq3 = List(3) { sampleBetaTheta(r3, arm) }
        assertEquals(seq1, seq2)
        assertNotEquals(seq1, seq3)
        for (t in seq1 + seq3) {
            assertTrue(t in 0.0..1.0, "theta=$t")
        }

        val rng = seededRandom(hash32("mean-check"))
        val high = mutableListOf<Double>()
        val low = mutableListOf<Double>()
        repeat(400) {
            high.add(sampleBetaTheta(rng, Arm(3.0, 1.0, null)))
            low.add(sampleBetaTheta(rng, Arm(1.0, 3.0, null)))
        }
        assertTrue(high.average() > 0.65, "mean high=${high.average()}")
        assertTrue(low.average() < 0.35, "mean low=${low.average()}")

        // Uniform prior short-circuit returns the raw stream draw.
        val uniformRng = seededRandom(hash32("u"))
        val refRng = seededRandom(hash32("u"))
        assertEquals(refRng(), sampleBetaTheta(uniformRng, Arm(1.0, 1.0, null)), 1e-15)
        // Degenerate arm falls back to 0.5 / mean.
        assertEquals(0.5, sampleBetaTheta(uniformRng, Arm(0.0, 1.0, null)), 1e-15)
    }

    @Test
    @DisplayName("C28: hard veto = reject rate > 0.75 AND α+β−2 ≥ 6 — accidental tap forgiven, 2 straight rejects vetoed, mixed 3+2 spared")
    fun c28HardVetoThresholds() {
        // 3 straight rejects: α=1, β=10 → rate 10/11, evidence 9 → vetoed.
        val b = newStore()
        runBlocking { b.hydrate() }
        repeat(3) { b.observe(listenOf(ListenGrade.INSTANT_REJECT, "t-skip", "skipped artist")) }
        val arm = b.trackArm("t-skip")!!
        assertEquals(1.0, arm.alpha, 1e-12)
        assertEquals(10.0, arm.beta, 1e-12)
        assertEquals(10.0 / 11.0, rejectRate(arm), 1e-5)
        assertEquals(9.0, armEvidence(arm), 1e-12)
        assertTrue(isArmVetoed(arm))
        assertTrue(b.isTrackVetoed("t-skip"))

        // One accidental instant tap: rate 4/5=0.80 but evidence 3 < 6 → forgiven.
        val tap = newStore()
        runBlocking { tap.hydrate() }
        tap.observe(listenOf(ListenGrade.INSTANT_REJECT, "t-tap"))
        assertTrue(rejectRate(tap.trackArm("t-tap")!!) > 0.75)
        assertFalse(tap.isTrackVetoed("t-tap"))

        // Single mild MID_SKIP: α=1, β=1.5 → rate 0.6, evidence 0.5 → not vetoed.
        val mild = newStore()
        runBlocking { mild.hydrate() }
        mild.observe(listenOf(ListenGrade.MID_SKIP, "t-1s"))
        assertEquals(1.5, mild.trackArm("t-1s")!!.beta, 1e-12)
        assertEquals(0.6, rejectRate(mild.trackArm("t-1s")!!), 1e-12)
        assertFalse(mild.isTrackVetoed("t-1s"))

        // 2 instant rejects: α=1, β=7 → 7/8=0.875, evidence 6 → vetoed.
        val two = newStore()
        runBlocking { two.hydrate() }
        repeat(2) { two.observe(listenOf(ListenGrade.INSTANT_REJECT, "t-2s")) }
        assertEquals(0.875, rejectRate(two.trackArm("t-2s")!!), 1e-12)
        assertTrue(two.isTrackVetoed("t-2s"))

        // 3 rejects + 2 completions: α=5, β=10 → 0.667 < 0.75 → spared.
        val mixed = newStore()
        runBlocking { mixed.hydrate() }
        repeat(3) { mixed.observe(listenOf(ListenGrade.INSTANT_REJECT, "t-mixed")) }
        repeat(2) { mixed.observe(listenOf(ListenGrade.COMPLETED, "t-mixed")) }
        assertEquals(5.0, mixed.trackArm("t-mixed")!!.alpha, 1e-12)
        assertEquals(10.0, mixed.trackArm("t-mixed")!!.beta, 1e-12)
        assertFalse(mixed.isTrackVetoed("t-mixed"))

        // Seeded onboarding arm {3,1}: rate 0.25, evidence 2 → never vetoed.
        val seeded = Arm(3.0, 1.0, null)
        assertEquals(0.25, rejectRate(seeded), 1e-12)
        assertEquals(2.0, armEvidence(seeded), 1e-12)
        assertFalse(isArmVetoed(seeded))
    }

    @Test
    @DisplayName("C28: onboarding seed α=3 β=1 queues pre-hydration, never stacks; armCap 2000 evicts lowest evidence first")
    fun c28SeedingAndArmCap() {
        val kv = MapKV()
        val b = newStore(kv)
        // Pre-hydration seed + pending update land during hydrate().
        b.seedArtist("Arijit Singh")
        b.observe(listenOf(ListenGrade.COMPLETED, "t-pending", "Pending Artist"))
        assertEquals(1, b.seedQueueSize)
        assertEquals(1, b.pendingSize)
        runBlocking { b.hydrate() }
        assertEquals(3.0, b.artistArm("arijit singh")!!.alpha, 1e-12)
        assertEquals(1.0, b.artistArm("arijit singh")!!.beta, 1e-12)
        assertEquals(1.0 + GradeWeights.COMPLETED, b.trackArm("t-pending")!!.alpha, 1e-12)
        assertEquals(0, b.pendingSize)
        assertEquals(0, b.seedQueueSize)

        runBlocking { b.flushNow() }
        val stored = kv.store["banditArms"]!!
        assertEquals(3.0, stored[artistArmKey("arijit singh")]!!.alpha, 1e-12)

        // Re-seeding never stacks alpha after positive evidence exists.
        b.observe(listenOf(ListenGrade.COMPLETED, "t-2", "Arijit Singh"))
        val before = b.artistArm("arijit singh")!!.alpha
        assertTrue(before > 3.0)
        b.seedArtist("Arijit Singh")
        assertEquals(before, b.artistArm("arijit singh")!!.alpha, 1e-12)
        // Blank artists are ignored.
        b.seedArtist("   ")
        assertNull(b.artistArm("   "))

        // Flood above ARM_CAP: both t:/a: arms are created; flush evicts
        // down to 2000 lowest-evidence arms; the strong arm survives.
        val flood = newStore()
        runBlocking { flood.hydrate() }
        for (i in 0 until Bandit.ARM_CAP + 50) {
            flood.observe(listenOf(ListenGrade.LATE_SKIP, "t-flood-$i", "flood artist $i"))
        }
        flood.observe(listenOf(ListenGrade.HEART, "t-loved", "loved flood artist"))
        assertTrue(flood.size > Bandit.ARM_CAP)
        runBlocking { flood.flushNow() }
        assertTrue(flood.size <= Bandit.ARM_CAP, "size=${flood.size}")
        assertEquals(Bandit.ARM_CAP, flood.size)
        assertNotNull(flood.trackArm("t-loved"))
        assertNotNull(flood.artistArm("loved flood artist"))
    }

    // ── C29 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C29: decayArm α'=1+(α−1)·0.5^(Δt/30d) — Δt≤0 no-op, 30d halve, 60d quarter, 15d √½, sequential compounds")
    fun c29ArmDecayMath() {
        val legacy = Arm(11.0, 3.0, null)
        assertEquals(legacy, decayArm(legacy, t0))
        val fresh = Arm(11.0, 3.0, t0)
        assertEquals(fresh, decayArm(fresh, t0))
        assertEquals(fresh, decayArm(fresh, t0 - day)) // clock went backwards

        val half = decayArm(fresh, t0 + 30 * day)
        assertEquals(1.0 + 10.0 * 0.5, half.alpha, 1e-12)
        assertEquals(1.0 + 2.0 * 0.5, half.beta, 1e-12)
        assertEquals(t0 + 30 * day, half.ts)

        val quarter = decayArm(Arm(11.0, 1.0, t0), t0 + 60 * day)
        assertEquals(3.5, quarter.alpha, 1e-12)
        assertEquals(1.0, quarter.beta, 1e-12)

        val fifteen = decayArm(Arm(11.0, 1.0, t0), t0 + 15 * day)
        assertEquals(1.0 + 10.0 * sqrt(0.5), fifteen.alpha, 1e-12)

        assertEquals(30.0, HalfLife.BANDIT_ARM)

        // Sequential decays compound: 15d then 15d == one 30d decay.
        val arm = Arm(11.0, 1.0, t0)
        val step = decayArm(decayArm(arm, t0 + 15 * day), t0 + 30 * day)
        val once = decayArm(arm, t0 + 30 * day)
        assertEquals(once.alpha, step.alpha, 1e-9)
        assertEquals(once.beta, step.beta, 1e-9)
        val twice = decayArm(once, t0 + 30 * day)
        assertEquals(once.alpha, twice.alpha, 1e-9)
        assertEquals(once.ts, t0 + 30 * day)
    }

    @Test
    @DisplayName("C29: hydrate decays stamped arms by elapsed ts, stamps legacy no-ts arms now; flush decays + persists ts")
    fun c29PersistenceAndHydrateDecay() {
        val kv = MapKV()
        var clock = t0
        val b = newStore(kv) { clock }
        runBlocking { b.hydrate() }
        b.bumpExternal("t:abc", 2.0, 0.0)
        assertEquals(3.0, b.arm("t:abc")!!.alpha, 1e-12)
        assertEquals(1.0, b.arm("t:abc")!!.beta, 1e-12)
        assertEquals(t0, b.arm("t:abc")!!.ts)
        runBlocking { b.flushNow() }
        val stored = kv.store["banditArms"]!!
        assertEquals(3.0, stored["t:abc"]!!.alpha, 1e-6)
        assertEquals(t0, stored["t:abc"]!!.ts)

        // Flush at +30d decays to the write moment and persists ts = now.
        clock = t0 + 30 * day
        b.bumpExternal("t:def", 1.0, 0.0)
        runBlocking { b.flushNow() }
        val stored2 = kv.store["banditArms"]!!
        // t:abc had ts=t0; now +30d → alpha 1+(3−1)·0.5 = 2.0.
        assertEquals(2.0, stored2["t:abc"]!!.alpha, 1e-6)
        assertEquals(t0 + 30 * day, stored2["t:abc"]!!.ts)

        // A new store hydrating with +60d clock decays the persisted arm again.
        clock = t0 + 60 * day
        val b2 = newStore(kv) { clock }
        runBlocking { b2.hydrate() }
        // Persisted alpha 2.0 at t0+30d → 30d later: 1+(2−1)·0.5 = 1.5.
        assertEquals(1.5, b2.arm("t:abc")!!.alpha, 1e-6)
        assertEquals(t0 + 60 * day, b2.arm("t:abc")!!.ts)

        // Legacy pre-v5.3.0 arm (no ts) stamps NOW on hydrate with no fabricated decay.
        val legacyKV = MapKV()
        legacyKV.store["banditArms"] = mapOf("a:old" to Arm(11.0, 3.0, null))
        val legacy = newStore(legacyKV) { t0 }
        runBlocking { legacy.hydrate() }
        assertEquals(11.0, legacy.arm("a:old")!!.alpha, 1e-12)
        assertEquals(3.0, legacy.arm("a:old")!!.beta, 1e-12)
        assertEquals(t0, legacy.arm("a:old")!!.ts)
    }

    // ── C30 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C30: shelf arms s:<shelf>:<block> bump with ts; cold ⇒ input order; warm deterministic + engaged shelf first")
    fun c30ShelfRanking() {
        assertEquals("s:mixes:morning", shelfArmKey("mixes", "morning"))
        assertEquals("s:crate:night", shelfArmKey("crate", "night"))
        assertEquals("t:xyz", trackArmKey("xyz"))
        assertEquals("a:arijit singh", artistArmKey("Arijit Singh"))

        val b = newStore()
        b.bumpExternal("s:mixes:morning", 1.0, 0.0)
        val arm = b.arm("s:mixes:morning")!!
        assertEquals(2.0, arm.alpha, 1e-12)
        assertEquals(1.0, arm.beta, 1e-12)
        assertEquals(now, arm.ts)

        val ids = listOf("crate", "mixes", "onTheRise", "because")
        val cold = newStore()
        runBlocking { cold.hydrate() }
        val coldShelf = ShelfCalibration(cold)
        // Cold ⇒ input order, byte-identical.
        assertEquals(ids, coldShelf.rankHomeShelves(ids, t0))
        assertEquals(0, coldShelf.ipsSize)

        val warm = newStore()
        runBlocking { warm.hydrate() }
        val block = blockOf(t0, dayKindOf(t0)).wire
        warm.bumpExternal(shelfArmKey("mixes", block), 20.0, 0.0)
        val shelf = ShelfCalibration(warm)
        val r1 = shelf.rankHomeShelves(ids, t0)
        val r2 = shelf.rankHomeShelves(ids, t0)
        assertEquals(r1, r2) // deterministic per day-block
        assertEquals("mixes", r1.first()) // engaged shelf wins the top anchor
        assertEquals(4, r1.size)
        assertEquals(ids.toSet(), r1.toSet())
        // Later block keeps the same set (tail order may vary by seed).
        val r3 = shelf.rankHomeShelves(ids, t0 + 40 * 3600_000L)
        assertEquals(ids.toSet(), r3.toSet())
        assertEquals(4, r3.size)
    }

    @Test
    @DisplayName("C30: engagement bumps opened shelf +1 / others β+1, clears pass; IPS ring capped 200 and off-policy value finite")
    fun c30ShelfEngagementAndIps() {
        val b = newStore()
        runBlocking { b.hydrate() }
        val block = blockOf(t0, dayKindOf(t0)).wire
        val ids = listOf("crate", "mixes", "onTheRise", "because")
        b.bumpExternal(shelfArmKey("mixes", block), 20.0, 0.0)
        val shelf = ShelfCalibration(b)
        shelf.rankHomeShelves(ids, t0)
        val crateBefore = b.arm(shelfArmKey("crate", block))?.alpha ?: 1.0
        assertTrue(shelf.noteShelfEngagement("crate", t0))
        val crate = b.arm(shelfArmKey("crate", block))!!
        val mixes = b.arm(shelfArmKey("mixes", block))!!
        assertEquals(crateBefore + ShelfReward.POSITIVE, crate.alpha, 1e-9)
        assertEquals(1.0, crate.beta, 1e-9)
        assertEquals(2.0, mixes.beta, 1e-9)
        // Pass cleared: second note is a no-op; unknown shelf returns false.
        assertFalse(shelf.noteShelfEngagement("crate", t0))
        assertFalse(shelf.noteShelfEngagement("nonexistent", t0))

        assertEquals(0.0, shelf.homeShelfIpsValue("nonexistent", "morning"), 1e-12)
        // Rank pass + engagement pass: crate has reward 1 on the second
        // entry with propensity 1/5 → mean (0 + 5)/2 = 2.5.
        assertEquals(2.5, shelf.homeShelfIpsValue("crate", block), 1e-12)
        assertEquals(ShelfRank.IPS_CAP, 200)
        assertEquals(ShelfReward.POSITIVE, 1.0)
        assertEquals(ShelfReward.NEGATIVE, 1.0)

        // IPS ring hard cap 200 (oldest dropped).
        val capped = newStore()
        runBlocking { capped.hydrate() }
        capped.bumpExternal(shelfArmKey("mixes", block), 20.0, 0.0)
        val shelf2 = ShelfCalibration(capped)
        repeat(60) { shelf2.rankHomeShelves(ids, t0) }
        assertEquals(200, shelf2.ipsSize)
        assertTrue(shelf2.homeShelfIpsValue("mixes", block).isFinite())
    }

    // ── Lifecycle parity (non-credit anchors) ────────────────────────────

    @Test
    @DisplayName("L4b bandit lifecycle: pending/seed queue caps, cancelPendingWrites, kv failure retry, reset, reschedule hydration idempotence")
    fun l4bBanditLifecycle() {
        val kv = MapKV()
        val b = newStore(kv)
        // Pending observe cap 100, seed queue cap 50 while unhydrated.
        repeat(Bandit.PENDING_CAP + 10) { i ->
            b.observe(listenOf(ListenGrade.COMPLETED, "t-p$i", "artist p$i"))
        }
        repeat(Bandit.SEED_QUEUE_CAP + 10) { i -> b.seedArtist("seed artist $i") }
        assertEquals(Bandit.PENDING_CAP, b.pendingSize)
        assertEquals(Bandit.SEED_QUEUE_CAP, b.seedQueueSize)
        b.cancelPendingWrites()
        assertEquals(0, b.pendingSize)
        assertEquals(0, b.seedQueueSize)
        runBlocking { b.hydrate() }
        assertEquals(0, b.size)

        // hydrate is idempotent; a failing kv get falls back to fresh arms.
        val broken = newStore(kv)
        runBlocking { broken.hydrate() }
        broken.observe(listenOf(ListenGrade.COMPLETED, "t-h", "artist h"))
        broken.resetForTests()
        assertFalse(broken.hydrated)
        assertEquals(0, broken.size)
        val failingKV = MapKV().apply { failGet = true }
        val fresh = newStore(failingKV)
        runBlocking { fresh.hydrate() }
        assertTrue(fresh.hydrationFellBack)
        assertEquals(0, fresh.size)

        // Failed flush keeps dirty so the next flush retries.
        val flaky = failingKV.apply { failGet = false; failSet = true }
        fresh.bumpExternal("a:x", 1.0, 0.0)
        runBlocking { fresh.flushNow() }
        assertNull(flaky.store["banditArms"])
        flaky.failSet = false
        runBlocking { fresh.flushNow() }
        assertNotNull(flaky.store["banditArms"])
        assertEquals(2.0, flaky.store["banditArms"]!!["a:x"]!!.alpha, 1e-9)

        // flushNow is idempotent when clean.
        val revisionBackup = flaky.store["banditArms"]
        runBlocking { fresh.flushNow() }
        assertEquals(revisionBackup, flaky.store["banditArms"])

        // MemoryBanditKV round-trips arm state.
        val mem = MemoryBanditKV()
        val m1 = newStore(mem)
        runBlocking { m1.hydrate() }
        m1.seedArtist("Memory Artist")
        runBlocking { m1.flushNow() }
        val m2 = newStore(mem)
        runBlocking { m2.hydrate() }
        assertEquals(3.0, m2.artistArm("memory artist")!!.alpha, 1e-12)
        assertEquals(1.0, m2.artistArm("memory artist")!!.beta, 1e-12)
    }
}
