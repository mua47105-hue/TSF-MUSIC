package com.tsf.music

import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.ai.ConcertSpec
import com.tsf.music.feature.ai.encodeConcert
import com.tsf.music.feature.core.ConcertShareHost
import kotlinx.coroutines.CancellationException

/**
 * #65 shipped F18 concert-share host: encodes the live queue with the real
 * `:feature:ai` codec and hands the exact TS message to the OS share sheet.
 * Every refusal/failure returns an honest toast instead of claiming success.
 */
internal class TsfConcertShareHost(
    private val now: () -> Long = System::currentTimeMillis,
    private val share: suspend (String) -> Unit,
) : ConcertShareHost {
    override suspend fun shareConcert(queue: List<Track>): String? {
        return try {
            when {
                queue.isEmpty() -> "NOTHING TO SHARE YET — QUEUE SOME SONGS"
                queue.size > ConcertSpec.MAX_TRACKS ->
                    "THE ROOM IS FULL — CONCERT CODES CARRY ${ConcertSpec.MAX_TRACKS} SONGS"
                else -> {
                    val stamp = now()
                    val code = encodeConcert(
                        playlist = queue,
                        startAt = stamp + ConcertSpec.SHARE_LEAD_IN_MS,
                        now = stamp,
                    ) ?: return "THE CODE WOULD BE TOO BIG — SHARE A SMALLER QUEUE"
                    val message = "CONCERT CODE — start this queue together " +
                        "(±${ConcertSpec.CLOCK_DRIFT_MS}ms clock drift is real):\n\n$code"
                    share(message)
                    null
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("concert.share", t)
            "COULD NOT BUILD THE CONCERT CODE"
        }
    }
}
