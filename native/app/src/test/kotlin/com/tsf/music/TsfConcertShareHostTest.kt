package com.tsf.music

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.ai.ConcertSpec
import com.tsf.music.feature.ai.decodeConcert
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1 #65: the shipped concert-share host uses the real `encodeConcert` codec,
 * matches the TS share message/timing, and returns honest refusal/error toasts.
 */
class TsfConcertShareHostTest {
    private fun track(
        id: String,
        title: String = "Concert Song",
        artist: String = "Concert Artist",
        artwork: String = "",
        saavnId: String? = "saavn-1",
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = artwork,
        duration = 180.0,
        source = TrackSource.SAAVN,
        saavnId = saavnId,
        streamUrl = "https://stream.secret/should-never-ship.m4a",
    )

    @Test
    fun concertShareHostEncodesQueueAtLeadInAndSharesExactTsMessage() = runBlocking {
        val now = 1_700_000_000_123L
        val messages = mutableListOf<String>()
        val host = TsfConcertShareHost(now = { now }, share = { messages += it })
        val input = track("concert-1")

        val refusal = host.shareConcert(listOf(input))

        assertNull("valid queue must share, got $refusal", refusal)
        val prefix = "CONCERT CODE — start this queue together (±500ms clock drift is real):\n\n"
        val message = messages.single()
        assertTrue("unexpected share copy: $message", message.startsWith(prefix))
        val code = message.removePrefix(prefix)
        assertTrue("code must fit the decode cap", code.length <= ConcertSpec.MAX_CODE_CHARS)
        assertFalse("stream handle leaked into code", message.contains("should-never-ship"))
        val payload = decodeConcert(code)
        assertNotNull("shared code must decode", payload)
        assertEquals(now, payload!!.at)
        assertEquals(now + ConcertSpec.SHARE_LEAD_IN_MS, payload.startAt)
        assertEquals(1, payload.tracks.size)
        assertEquals("concert-1", payload.tracks.single().id)
        assertEquals("Concert Song", payload.tracks.single().title)
        assertEquals("Concert Artist", payload.tracks.single().artist)
        assertEquals("saavn-1", payload.tracks.single().saavnId)
    }

    @Test
    fun concertShareHostReturnsHonestRefusalsForEmptyFullAndOversizedQueues() = runBlocking {
        val messages = mutableListOf<String>()
        val host = TsfConcertShareHost(now = { 1_700_000_000_000L }, share = { messages += it })

        assertEquals(
            "NOTHING TO SHARE YET — QUEUE SOME SONGS",
            host.shareConcert(emptyList()),
        )
        assertEquals(
            "THE ROOM IS FULL — CONCERT CODES CARRY 50 SONGS",
            host.shareConcert(List(ConcertSpec.MAX_TRACKS + 1) { track("over-$it") }),
        )

        val giant = track(
            id = "id-" + "x".repeat(ConcertSpec.MAX_ID_CHARS),
            title = "t".repeat(ConcertSpec.MAX_TITLE_CHARS),
            artist = "a".repeat(ConcertSpec.MAX_ARTIST_CHARS),
            artwork = "https://art.test/" + "w".repeat(ConcertSpec.MAX_ARTWORK_CHARS),
            saavnId = "s".repeat(ConcertSpec.MAX_ID_CHARS),
        )
        val oversized = List(ConcertSpec.MAX_TRACKS) { index ->
            giant.copy(id = "id-$index-" + "x".repeat(ConcertSpec.MAX_ID_CHARS))
        }
        assertEquals(
            "THE CODE WOULD BE TOO BIG — SHARE A SMALLER QUEUE",
            host.shareConcert(oversized),
        )
        assertTrue("refusals must never open the share sheet", messages.isEmpty())
    }

    @Test
    fun concertShareHostReportsShareFailureHonestlyAndLogsStage() = runBlocking {
        val failures = mutableListOf<Pair<String, Throwable>>()
        val previous = NetworkRuntime.onBestEffortFailure
        NetworkRuntime.onBestEffortFailure = { stage, cause -> failures += stage to cause }
        val refusal = try {
            val host = TsfConcertShareHost(
                now = { 1_700_000_000_000L },
                share = { error("no share target") },
            )
            host.shareConcert(listOf(track("concert-fail")))
        } finally {
            NetworkRuntime.onBestEffortFailure = previous
        }

        assertEquals("COULD NOT BUILD THE CONCERT CODE", refusal)
        assertTrue(failures.any { it.first == "concert.share" })
    }
}
