package com.tsf.music.core.mindbeat

import java.util.Calendar
import java.util.TimeZone

/**
 * V5.3.0 BAR 3 — home shelf calibration bandit (BaRT-style), ported from
 * the shelf-ranking methods in `src/ai/mindbeat.ts`.
 *
 * Each shelf per daypart block is one treatment arm `s:<shelfId>:<block>`.
 * Cold arms never reorder (exact input order); warm arms rank by one
 * deterministic Thompson draw seeded `hash32(block|utcDay|ids)` per day,
 * and the bounded IPS ring records propensities for the off-policy value.
 */
data class ShelfPass(
    val ids: List<String>,
    val block: String,
    val at: Long,
)

data class ShelfIpsEntry(
    val arm: String,
    val reward: Double,
    val propensity: Double,
    val block: String,
)

class ShelfCalibration(private val bandit: BanditStore) {
    var lastShelfPass: ShelfPass? = null
        private set

    private val ipsLog = ArrayDeque<ShelfIpsEntry>()

    val ipsSize: Int get() = ipsLog.size

    fun ipsSnapshot(): List<ShelfIpsEntry> = ipsLog.toList()

    /**
     * Rank the AI home shelves via their context bandit arms. Deterministic
     * per day-block; cold arms (no learned evidence) return input order
     * byte-identically. The pass records propensities into the bounded IPS
     * ring for [noteShelfEngagement].
     */
    fun rankHomeShelves(
        shelfIds: List<String>,
        now: Long,
        boundaries: BoundaryOffsets? = null,
    ): List<String> {
        if (shelfIds.isEmpty() || shelfIds.size < 2) return shelfIds
        val block = blockOf(now, dayKindOf(now), boundaries).wire
        val arms = shelfIds.map { bandit.arm(shelfArmKey(it, block)) }
        // Cold-check: no shelf has learned evidence ⇒ input order (the
        // honest v5.2.1 fallback — a fresh user is never re-ordered by a
        // coin flip).
        if (!arms.any { it != null && armEvidence(it) > 0.0 }) {
            lastShelfPass = ShelfPass(shelfIds, block, now)
            return shelfIds
        }
        // Thompson ordering: one θ draw per shelf (seeded), sort desc.
        val dayKey = utcDayKey(now)
        val rng = seededRandom(hash32("$block|$dayKey|${shelfIds.joinToString(",")}"))
        val scored = shelfIds.mapIndexed { i, id ->
            val arm = arms[i] ?: freshArm()
            id to sampleBetaTheta(rng, arm)
        }
        val ranked = scored
            .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })
            .map { it.first }
        val propensities = ranked.associateWith { 1.0 / (ranked.size + 1) }
        lastShelfPass = ShelfPass(ranked, block, now)
        recordShelfIps(ranked, propensities, block, null)
        return ranked
    }

    /**
     * Reward 1 for the opened shelf's context arm, 0 for the other arms of
     * the same pass (one pull per pass); clears the pass. Returns true when
     * the shelf belonged to the last pass.
     */
    fun noteShelfEngagement(shelfId: String, now: Long): Boolean {
        val pass = lastShelfPass ?: return false
        if (shelfId !in pass.ids) return false
        for (id in pass.ids) {
            val key = shelfArmKey(id, pass.block)
            if (id == shelfId) bandit.bumpExternal(key, ShelfReward.POSITIVE, 0.0)
            else bandit.bumpExternal(key, 0.0, ShelfReward.NEGATIVE)
        }
        val propensities = pass.ids.associateWith { 1.0 / (pass.ids.size + 1) }
        recordShelfIps(pass.ids, propensities, pass.block, shelfId)
        lastShelfPass = null // one pull per pass
        return true
    }

    private fun recordShelfIps(
        ids: List<String>,
        propensities: Map<String, Double>,
        block: String,
        engagedId: String?,
    ) {
        for (id in ids) {
            ipsLog.addLast(
                ShelfIpsEntry(
                    arm = shelfArmKey(id, block),
                    reward = if (id == engagedId) 1.0 else 0.0,
                    propensity = propensities[id] ?: (1.0 / (ids.size + 1)),
                    block = block,
                ),
            )
        }
        while (ipsLog.size > ShelfRank.IPS_CAP) ipsLog.removeFirst()
    }

    /**
     * The off-policy value of always-ranking-shelf-X (IPS mean of
     * reward/propensity over that arm's entries; 0 when no log entries).
     */
    fun homeShelfIpsValue(shelfId: String, block: String): Double {
        val arm = shelfArmKey(shelfId, block)
        var num = 0.0
        var den = 0
        for (e in ipsLog) {
            if (e.arm != arm) continue
            num += e.reward / e.propensity
            den += 1
        }
        return if (den > 0) num / den else 0.0
    }

    private fun utcDayKey(ts: Long): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = ts }
        val y = cal.get(Calendar.YEAR)
        val m = (cal.get(Calendar.MONTH) + 1).toString().padStart(2, '0')
        val d = cal.get(Calendar.DAY_OF_MONTH).toString().padStart(2, '0')
        return "$y-$m-$d"
    }
}
