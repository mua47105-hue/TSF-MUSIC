package com.tsf.music.core.audio

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * G8 defensive-parse lock tests (#11): missing/NaN loudness and gain fall
 * back to the honest no-op (0 dB / factor 1.0), garbage config parses to
 * defaults, and a backwards wall clock never pushes bookmark caps past cap.
 */
class AudioDefensiveParseG8Test {

    @Test
    @DisplayName("G8: missing loudness is the honest 0 dB no-op (gain factor exactly 1.0)")
    fun g8MissingLoudnessNoOp() {
        assertEquals(0.0, computeGain(null))
        assertEquals(0.0, computeGain(Double.NaN))
        assertEquals(0.0, computeGain(Double.POSITIVE_INFINITY))
        assertEquals(1.0, replayGainFactor(null))
        assertEquals(1.0, replayGainFactor(Double.NaN))
        assertEquals(0.0, computeAlbumGain(listOf(null, Double.NaN, null)))
        assertEquals(1.0, gainToLinear(computeAlbumGain(listOf(null, null))))
    }

    @Test
    @DisplayName("G8: NaN/garbage gain falls back to factor 1.0 in math and DSP")
    fun g8NaNGainIsUnity() {
        assertEquals(1.0, gainToLinear(Double.NaN))
        assertEquals(1.0, gainToLinear(Double.POSITIVE_INFINITY))
        val dsp = GainLimiterCore(Double.NaN)
        assertEquals(1.0, dsp.replayGainFactor)
        dsp.setReplayGainFactor(Double.NaN)
        assertEquals(1.0, dsp.replayGainFactor)
        dsp.setReplayGainFactor(Double.NEGATIVE_INFINITY)
        assertEquals(1.0, dsp.replayGainFactor)
        val samples = floatArrayOf(0.25f, -0.25f)
        dsp.processInPlace(samples)
        assertEquals(0.25f, samples[0])
        assertEquals(-0.25f, samples[1])
    }

    @Test
    @DisplayName("G8: garbage crossfade/playback-rate config parses to honest defaults")
    fun g8GarbageConfigDefaults() {
        assertEquals(0, clampCrossfadeSeconds("not-a-number"))
        assertEquals(0, clampCrossfadeSeconds(Double.NaN))
        assertEquals(12, clampCrossfadeSeconds(999))
        assertEquals(1.0, nearestAllowedRate("garbage"))
        assertEquals(1.0, nearestAllowedRate(Double.NaN))
    }

    @Test
    @DisplayName("G8: backwards wall clock keeps bookmark caps at cap and keeps the fresh row")
    fun g8BackwardsClockBookmarkCap() = runBlocking {
        val svc = createBookmarks(MemoryBookmarksStore())
        for (i in 1..50) svc.add("k", i * 1000.0, "n$i", 1_000L + i)
        assertEquals(50, svc.list("k").size)
        // Fresh bookmark with an OLDER wall-clock timestamp must not consume an eviction.
        svc.add("k", 51_000.0, "fresh", 0L)
        assertEquals(50, svc.count())
        assertTrue(svc.list("k").any { it.note == "fresh" })
    }
}
