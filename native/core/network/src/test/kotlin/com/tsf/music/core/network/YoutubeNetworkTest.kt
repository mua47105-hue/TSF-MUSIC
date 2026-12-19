package com.tsf.music.core.network

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * YouTube provider locks (A21, A26, A27) ported from `src/api/youtube.ts`.
 */
class YoutubeNetworkTest {

    private fun fmt(mime: String, itag: Int, bitrate: Int, url: String): JsonObject =
        Json.parseToJsonElement(
            """{"mimeType":"$mime","itag":$itag,"bitrate":$bitrate,"url":"$url"}""",
        ) as JsonObject

    @AfterEach
    fun tearDown() {
        resetYtKillSwitch()
        NetworkRuntime.resetForTests()
    }

    @Test
    @DisplayName("A21: kill switch latches after 3 systemic failures for 1h, resets on success")
    fun a21KillSwitch() {
        val t0 = 10_000L
        resetYtKillSwitch()
        assertTrue(ytAvailable(t0))
        noteYtFailure(t0)
        noteYtFailure(t0)
        assertTrue(ytAvailable(t0)) // two strikes are not enough
        noteYtFailure(t0)
        assertFalse(ytAvailable(t0)) // soft-disabled
        assertFalse(ytAvailable(t0 + 3_599_999L))
        assertTrue(ytAvailable(t0 + 3_600_000L)) // fresh strike window after cooldown
        noteYtSuccess()
        assertTrue(ytAvailable(t0))
        // Three more strikes re-arm after the fresh window.
        noteYtFailure(t0)
        noteYtFailure(t0)
        noteYtFailure(t0)
        assertFalse(ytAvailable(t0))
    }

    @Test
    @DisplayName("A21: ytSearchMusicMore is gated to {tracks:[], error:true} BEFORE any request while disabled")
    fun a21SearchMusicMoreDisabledGate() = runBlocking {
        val t0 = 10_000L
        NetworkRuntime.now = { t0 }
        resetYtKillSwitch()
        var requests = 0
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            requests++
            FetchResponse(200, """{"responseContext":{},"contents":{}}""")
        }
        // Three systemic failures latch the 1h soft-disable.
        noteYtFailure(t0)
        noteYtFailure(t0)
        noteYtFailure(t0)
        assertFalse(ytAvailable(t0))

        val gated = ytSearchMusicMore("CONT-TOKEN")
        assertTrue(gated.tracks.isEmpty())
        assertEquals(true, gated.error)
        assertEquals(0L, gated.latencyMs)
        assertEquals(0, requests, "no request may be issued while soft-disabled")

        // After cooldown a fresh window allows the request through again.
        NetworkRuntime.now = { t0 + 3_600_000L }
        assertTrue(ytAvailable())
        ytSearchMusicMore("CONT-TOKEN")
        assertTrue(requests > 0, "cooldown must restore the provider")
    }

    @Test
    @DisplayName("A26: parseHumanCount handles 6.2M, 93K, lakh and crore with JS Math.round")
    fun a26ParseHumanCount() {
        assertEquals(6_200_000L, parseHumanCount("6.2M"))
        assertEquals(93_000L, parseHumanCount("93K"))
        assertEquals(120_000L, parseHumanCount("1.2 lakh"))
        assertEquals(20_000_000L, parseHumanCount("2 crore"))
        assertEquals(1_000_000L, parseHumanCount("1,000,000"))
        assertNull(parseHumanCount(null))
        assertNull(parseHumanCount(""))
    }

    @Test
    @DisplayName("A27: pickAudio chain itag140 -> audio/mp4 -> audio/webm -> any")
    fun a27PickAudio() {
        // itag 140 wins despite lower bitrate.
        val chain = listOf(
            fmt("audio/mp4;codecs=mp4a", 141, 256_000, "mp4-hi"),
            fmt("audio/mp4;codecs=mp4a", 140, 128_000, "mp4-140"),
            fmt("audio/webm;codecs=opus", 171, 160_000, "webm"),
        )
        assertEquals("mp4-140", pickAudio(chain)?.url)

        // Without 140: highest-bitrate audio/mp4.
        val no140 = listOf(
            fmt("audio/webm;codecs=opus", 171, 160_000, "webm"),
            fmt("audio/mp4;codecs=mp4a", 141, 256_000, "mp4-hi"),
            fmt("audio/mp4;codecs=mp4a", 142, 192_000, "mp4-mid"),
        )
        assertEquals("mp4-hi", pickAudio(no140)?.url)

        // Without mp4: audio/webm.
        val webmOnly = listOf(
            fmt("video/mp4;codecs=avc1", 18, 500_000, "video"),
            fmt("audio/webm;codecs=opus", 171, 128_000, "webm"),
        )
        assertEquals("webm", pickAudio(webmOnly)?.url)

        assertNull(pickAudio(emptyList()))
        assertNull(pickAudio(listOf(fmt("video/mp4;codecs=avc1", 18, 500_000, "video"))))
    }
}
