package com.tsf.music.core.network

/**
 * Shared tuning constants for the network layer, ported verbatim from
 * `src/ai/core/constants.ts` (TSF Music v5.3.0).
 */

/** v5.2.1 FIX-A4 — every provider fetch is bounded by this budget. */
const val PROVIDER_FETCH_TIMEOUT_MS: Int = 10_000

/** `YT_CIPHER.ttlMs` — parsed decipher program TTL (6h). */
const val CIPHER_CACHE_TTL_MS: Long = 6L * 60L * 60L * 1000L

/** `IMAGE_PREWARM` (F3) — ahead/cap/ttl/netRefreshMs (literal 30_000). */
object ImagePrewarmLimits {
    const val ahead: Int = 5
    const val cap: Int = 60
    const val ttlMs: Long = 10 * 60_000L
    const val netRefreshMs: Long = 30_000L
}
