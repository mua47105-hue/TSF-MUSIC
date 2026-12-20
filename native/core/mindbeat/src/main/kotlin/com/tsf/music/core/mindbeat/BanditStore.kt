package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * THE STATEFUL THOMPSON-SAMPLING BANDIT — ported from the `Bandit` class in
 * `src/ai/core/bandit.ts` (the pure arm math lives in `bandit.ts` parity in
 * `Bandit.kt`; the config constants stay in the `Bandit` object there).
 *
 * Lazy hydration (never on the cold-start path), bounded pre-hydration
 * queues, onboarding seeds (`α=3, β=1`), two-level arms (`t:` + `a:`),
 * hard arm cap with lowest-evidence-first eviction, exponential decay on
 * hydrate/flush, and debounced persistence under `banditArms`.
 */
interface BanditKV {
    suspend fun get(key: String): Map<String, Arm>?
    suspend fun set(key: String, value: Map<String, Arm>)
}

/** In-memory BanditKV mirroring the TS MemKV test/store harness. */
class MemoryBanditKV : BanditKV {
    private val lock = Mutex()
    private val values = LinkedHashMap<String, Map<String, Arm>>()

    override suspend fun get(key: String): Map<String, Arm>? = lock.withLock {
        values[key]?.mapValues { (_, a) -> Arm(a.alpha, a.beta, a.ts) }
    }

    override suspend fun set(key: String, value: Map<String, Arm>) = lock.withLock {
        values[key] = value.mapValues { (_, a) -> Arm(a.alpha, a.beta, a.ts) }
    }
}

private const val BANDIT_KV_KEY = "banditArms"

class BanditStore(
    private val kv: BanditKV,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val arms = LinkedHashMap<String, Arm>()
    private val pending = mutableListOf<ListenRecord>()
    private val seedQueue = mutableListOf<String>()
    private var dirty = false

    var hydrated: Boolean = false
        private set

    /** True when hydrate() could not read the store and started fresh. */
    var hydrationFellBack: Boolean = false
        private set

    /** Lazy hydration — called AFTER first frame (never on cold start). */
    suspend fun hydrate() {
        if (hydrated) return
        hydrated = true
        val now = clock()
        try {
            val stored = kv.get(BANDIT_KV_KEY)
            if (stored != null) {
                for ((key, arm) in stored) {
                    if (arm.alpha.isFinite() && arm.beta.isFinite()) {
                        // Pre-v5.3.0 arms without ts stamp NOW — decay starts
                        // at v5.3.0 and never fabricates a past date.
                        arms[key] = Arm(arm.alpha, arm.beta, arm.ts ?: now)
                    }
                }
            }
            decayArms(now)
            // Onboarding seeds queued before hydration land now.
            for (artist in seedQueue) seedArtistNow(artist)
            seedQueue.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Cold/corrupt kv — keep fresh arms (drain queues below).
            hydrationFellBack = true
            seedQueue.clear()
        }
        // Drain updates that arrived pre-hydration (bounded queue).
        for (record in pending) observeNow(record)
        pending.clear()
    }

    /**
     * Decay EVERY arm toward the prior by elapsed time (the stale-evidence
     * fix). Idempotent per timestamp; called on hydrate and inside flush.
     */
    fun decayArms(nowMs: Long? = null) {
        val now = nowMs ?: clock()
        for ((key, arm) in arms) {
            arms[key] = decayArm(arm, now)
        }
    }

    /** Pre-seed an onboarding artist's arm: α=3, β=1. */
    fun seedArtist(artist: String?) {
        if (artist.isNullOrBlank()) return
        if (!hydrated) {
            if (seedQueue.size < Bandit.SEED_QUEUE_CAP) seedQueue.add(artist)
            return
        }
        seedArtistNow(artist)
    }

    private fun seedArtistNow(artist: String) {
        val key = artistArmKey(artist)
        val cur = arms[key] ?: freshArm()
        // Seeds ADD trust; re-seeding never stacks a farm of alpha.
        if (armEvidence(cur) <= 0.0) {
            arms[key] = Arm(Bandit.SEED_ALPHA, Bandit.SEED_BETA)
            dirty = true
        }
    }

    /** Feed one finalized listen (called from ledger finalization). */
    fun observe(record: ListenRecord) {
        if (!hydrated) {
            if (pending.size < Bandit.PENDING_CAP) pending.add(record)
            return
        }
        observeNow(record)
    }

    private fun observeNow(record: ListenRecord) {
        val ev = gradeEvidence(record.grade)
        if (ev.w == 0.0 || record.trackId.isEmpty() || record.artist.isEmpty()) return
        // Positive evidence feeds α; negative evidence feeds β (same weight
        // magnitude, derived from GRADE_WEIGHTS).
        val alpha = if (ev.positive) ev.w else 0.0
        val beta = if (ev.positive) 0.0 else ev.w
        bump(trackArmKey(record.trackId), alpha, beta)
        bump(artistArmKey(record.artist), alpha, beta)
        dirty = true
    }

    /** Direct arm bump for non-listen signals (e.g. shelf rewards). */
    fun bumpExternal(key: String, dAlpha: Double, dBeta: Double) {
        if (dAlpha == 0.0 && dBeta == 0.0) return
        bump(key, dAlpha, dBeta)
        dirty = true
    }

    private fun bump(key: String, dAlpha: Double, dBeta: Double) {
        val cur = arms.getOrPut(key) { freshArm() }
        cur.alpha += dAlpha
        cur.beta += dBeta
        cur.ts = clock()
    }

    fun arm(key: String): Arm? = arms[key]

    fun artistArm(artist: String): Arm? = arms[artistArmKey(artist)]

    fun trackArm(trackId: String): Arm? = arms[trackArmKey(trackId)]

    /** BAR 2.1 — veto check for a candidate track. */
    fun isTrackVetoed(trackId: String): Boolean {
        val arm = arms[trackArmKey(trackId)] ?: return false
        return isArmVetoed(arm)
    }

    /** The read-only arm map the decision engine scores with. */
    fun snapshot(): Map<String, Arm> = arms

    val size: Int get() = arms.size

    /** Pending pre-hydration observe count / queued seed count (tests/lab). */
    val pendingSize: Int get() = pending.size
    val seedQueueSize: Int get() = seedQueue.size

    /**
     * Debounced flush: waits one debounce window then persists. Callers in
     * coroutine scopes launch this; the immediate [flushNow] hook is used by
     * lifecycle boundaries and tests.
     */
    suspend fun scheduleFlush() {
        delay(Bandit.FLUSH_DEBOUNCE_MS.toLong())
        flushNow()
    }

    /** Immediate flush (idempotent when clean). */
    suspend fun flushNow() {
        if (!dirty) return
        dirty = false
        evictIfNeeded()
        // Persisted arms decay to the moment of the write.
        val now = clock()
        decayArms(now)
        try {
            val out = LinkedHashMap<String, Arm>()
            for ((key, arm) in arms) {
                out[key] = Arm(
                    alpha = Math.round(arm.alpha * 100.0) / 100.0,
                    beta = Math.round(arm.beta * 100.0) / 100.0,
                    ts = arm.ts,
                )
            }
            kv.set(BANDIT_KV_KEY, out)
        } catch (e: CancellationException) {
            dirty = true
            throw e
        } catch (_: Exception) {
            dirty = true // retry on the next flush
        }
    }

    /** Hard cap with lowest-evidence-first eviction. */
    private fun evictIfNeeded() {
        if (arms.size <= Bandit.ARM_CAP) return
        val entries = arms.entries.sortedBy { it.value.alpha + it.value.beta }
        val excess = arms.size - Bandit.ARM_CAP
        for (i in 0 until excess) arms.remove(entries[i].key)
    }

    /** Kill switch: drop pending pre-hydration work + unsaved dirtiness. */
    fun cancelPendingWrites() {
        pending.clear()
        seedQueue.clear()
        dirty = false
    }

    /** Test/lab hook — drop all state. */
    fun resetForTests() {
        arms.clear()
        pending.clear()
        seedQueue.clear()
        hydrated = false
        dirty = false
        hydrationFellBack = false
    }
}
