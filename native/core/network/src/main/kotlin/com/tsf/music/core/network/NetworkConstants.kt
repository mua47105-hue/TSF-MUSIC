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

/** `STORIES` (F6) caps. */
object StoryLimits {
    const val cap: Int = 1000
    const val maxChars: Int = 500
}

/** `BOOKMARKS` (F7) caps. */
object BookmarkLimits {
    const val perTrackCap: Int = 50
    const val totalCap: Int = 500
    const val maxNoteChars: Int = 120
    const val longPressMs: Long = 550
    const val moveTolerancePx: Float = 10f
    const val snapMs: Long = 1000
}

/** `MEMORY_TAGS` (F20) caps. */
object MemoryTagLimits {
    const val cap: Int = 500
    const val maxNoteChars: Int = 240
}

/** `SESSION_MEMORY` (F15) caps (freshShare literal 0.3). */
object SessionMemoryLimits {
    const val maxSnapshots: Int = 3
    const val minTracks: Int = 3
    const val maxSeedTracks: Int = 25
    const val freshShare: Double = 0.3
    const val resumeCount: Int = 12
}

/** `META_OVERRIDES` (F5) cap. */
const val META_OVERRIDES_CAP: Int = 500
