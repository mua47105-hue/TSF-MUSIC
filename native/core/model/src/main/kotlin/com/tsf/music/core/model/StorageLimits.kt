package com.tsf.music.core.model

/**
 * Shared product/storage caps moved out of `:core:network` (#13).
 *
 * These constants are domain/storage limits, not network tuning; keeping
 * them in `:core:model` lets `:core:database` depend on the shared model
 * leaf without an architectural edge back into `:core:network`.
 */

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
