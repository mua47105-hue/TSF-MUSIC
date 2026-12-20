package com.tsf.music.core.network

import com.tsf.music.core.model.SessionMemoryLimits

/**
 * A46 — honest resume copy + fresh-row share cap.
 *
 * Never claims "unheard": a fresh row is simply one freshly ADDED to the
 * session spine, and the resume toast says MOSTLY YOUR SESSION.
 */
object SessionCopy {
    /** The exact shipped claim (never "≤30% unheard"). */
    const val FRESH_CLAIM: String = "≤30% freshly added rows"

    /** The exact resume toast. */
    const val RESUME_TOAST: String = "MOSTLY YOUR SESSION"
}

/**
 * Maximum fresh rows permitted for a resume mix of [target] rows with
 * [uniqueSeeds] distinct session seeds. `freshShare` is the shipped
 * literal 0.3; the short-spine cap floor(seeds × 3 / 7) keeps the fresh
 * share ≤30% at every size.
 */
fun maxFreshRowsForResume(target: Int, uniqueSeeds: Int): Int {
    val share = SessionMemoryLimits.freshShare
    val boundByTarget = kotlin.math.floor(kotlin.math.max(0, target) * share).toInt()
    val boundBySpine = kotlin.math.max(0, target - uniqueSeeds)
    // `share / (1 - share)` is exactly 3/7, but evaluating it as a Double
    // drifts below the integer boundary (7 * 0.3/0.7 == 2.9999...). Use exact
    // integer arithmetic so floor(seeds * 3 / 7) is correct at every size.
    val boundBySeeds = (kotlin.math.max(0, uniqueSeeds) * 3) / 7
    return minOf(boundByTarget, boundBySpine, boundBySeeds)
}
