package com.tsf.music.feature.core

import com.tsf.music.core.model.Track

/**
 * F18 CONCERT MODE share seam (#65).
 *
 * The host encodes [queue] with the real `:feature:ai` `encodeConcert` codec
 * and opens the OS share sheet. Returning `null` means the hand-off launched;
 * returning a message is an honest refusal/error toast (empty queue, >50
 * songs, oversized code, or a failed share hand-off).
 */
fun interface ConcertShareHost {
    suspend fun shareConcert(queue: List<Track>): String?
}
