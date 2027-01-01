package com.tsf.music.core.audio

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudioDspVisualizerTest {

    @Test
    fun `D20 crossfade choices clamp and cosine curve literals`() {
        assertEquals(listOf(0, 2, 4, 6, 8, 12), CrossfadeTuning.CHOICES_SECONDS)
        assertEquals(12, CrossfadeTuning.MAX_SECONDS)
        assertEquals(0, CrossfadeTuning.DEFAULT_SECONDS)
        assertEquals(0, clampCrossfadeSeconds(null))
        assertEquals(0, clampCrossfadeSeconds(Double.NaN))
        assertEquals(0, clampCrossfadeSeconds("garbage"))
        assertEquals(0, clampCrossfadeSeconds(-3))
        assertEquals(12, clampCrossfadeSeconds(99))
        assertEquals(2, clampCrossfadeSeconds(1.6))
        assertEquals(4, clampCrossfadeSeconds("4"))
        assertEquals(3, clampCrossfadeSeconds(2.5))
        assertEquals(6, clampCrossfadeSeconds(6.4))

        assertEquals(0.7071067811865476, fadeCurveFactor(0.5), 1e-15)
        assertEquals(0.5, fadeCurveFactor(0.5, "linear"), 1e-15)
        assertEquals(0.0, fadeCurveFactor(1.0), 1e-15)
        assertEquals(1.0, fadeCurveFactor(0.0), 1e-15)
        assertEquals(0.7071067811865476, fadeCurveInFactor(0.5), 1e-15)
        assertEquals(0.5, fadeCurveInFactor(0.5, "linear"), 1e-15)
        for (i in 0..100) {
            val p = i / 100.0
            val out = fadeCurveFactor(p)
            val incoming = fadeCurveInFactor(p)
            assertEquals(1.0, out * out + incoming * incoming, 1e-12)
        }
        assertEquals(1.0, fadeFactorFor(20.0, 100.0, 0.0), 1e-15)
        assertEquals(1.0, fadeFactorFor(20.0, 0.0, 8.0), 1e-15)
        assertEquals(1.0, fadeFactorFor(92.0, 100.0, 8.0), 1e-15)
        assertEquals(0.0, fadeFactorFor(100.0, 100.0, 8.0), 1e-15)
        assertEquals(0.7071067811865476, fadeFactorFor(96.0, 100.0, 8.0), 1e-15)
        // A track shorter than the fade window spends its whole life in the ramp.
        assertEquals(0.5, fadeFactorFor(0.0, 4.0, 12.0), 1e-15)
    }

    @Test
    fun `D20 crossfade engine ramp persistence and resets`() = runBlocking {
        val writes = mutableListOf<Double>()
        val bus = VolumeBus { writes.add(it) }
        val persisted = mutableListOf<Int>()
        val engine = CrossfadeEngine(bus, persist = { persisted.add(it) })
        assertEquals(0, engine.seconds)
        engine.setSeconds(8)
        assertEquals(8, engine.seconds)
        assertEquals(listOf(8), persisted)
        assertEquals(1.0, engine.fadeFactor(50.0, 100.0), 1e-15)
        engine.tick(50.0, 100.0)
        assertNull(bus.activeFadeOwner())
        engine.tick(96.0, 100.0)
        assertEquals(FadeOwner.CROSSFADE, bus.activeFadeOwner())
        assertEquals(0.7071067811865476, bus.activeFadeFactor(), 1e-15)
        assertEquals(0.7071067811865476, writes.last(), 1e-15)
        // Track change / reset releases the bus fade.
        engine.resetRamp()
        assertNull(bus.activeFadeOwner())
        assertEquals(1.0, bus.activeFadeFactor(), 1e-15)
        // Setting -> 0 is an off no-op and clears any ramp.
        engine.tick(96.0, 100.0)
        assertEquals(FadeOwner.CROSSFADE, bus.activeFadeOwner())
        engine.setSeconds(0)
        assertEquals(0, engine.seconds)
        assertNull(bus.activeFadeOwner())
        assertEquals(1.0, engine.fadeFactor(99.0, 100.0), 1e-15)
        engine.tick(99.0, 100.0)
        assertNull(bus.activeFadeOwner())
        assertEquals(0.25, CrossfadeTuning.BACK_JUMP_TOLERANCE_SEC, 1e-15)

        // Back-jump beyond 0.25s resets the ramp; within tolerance it continues.
        engine.setSeconds(8)
        engine.tick(96.0, 100.0)
        assertEquals(FadeOwner.CROSSFADE, bus.activeFadeOwner())
        engine.tick(95.9, 100.0)
        assertEquals(FadeOwner.CROSSFADE, bus.activeFadeOwner())
        engine.tick(50.0, 100.0)
        assertNull(bus.activeFadeOwner())
        assertEquals(1.0, bus.activeFadeFactor(), 1e-15)

        // #174: dual-deck surfaces suppress the bus fade and release any stale
        // crossfade fade so the bus carries only the base product.
        engine.setSeconds(8)
        engine.tick(96.0, 100.0)
        assertEquals(FadeOwner.CROSSFADE, bus.activeFadeOwner())
        engine.tick(96.0, 100.0, applyBusFade = false)
        assertNull(bus.activeFadeOwner())
        assertEquals(1.0, bus.activeFadeFactor(), 1e-15)
        assertEquals(1.0, writes.last(), 1e-15)

        engine.loadPersisted("6")
        assertEquals(6, engine.seconds)
        engine.loadPersisted(null)
        assertEquals(6, engine.seconds)
        engine.loadPersisted("bad")
        assertEquals(0, engine.seconds)
    }

    @Test
    fun `D21 dual player cosine ramp handoff and linear pairing`() {
        val cosine = DualCrossfadeCoordinator()
        cosine.begin()
        assertEquals(1.0, cosine.gainA, 1e-15)
        assertEquals(0.0, cosine.gainB, 1e-15)
        assertFalse(cosine.handoffComplete)
        val mid = cosine.advance(0.5)
        assertEquals(0.7071067811865476, mid.gainA, 1e-15)
        assertEquals(0.7071067811865476, mid.gainB, 1e-15)
        for (i in 0..50) {
            val g = cosine.advance(i / 50.0)
            assertEquals(1.0, g.gainA * g.gainA + g.gainB * g.gainB, 1e-12)
        }
        val end = cosine.advance(1.0)
        assertEquals(0.0, end.gainA, 1e-15)
        assertEquals(1.0, end.gainB, 1e-15)
        assertTrue(cosine.handoffComplete)
        val garbage = cosine.advance(Double.NaN)
        assertEquals(1.0, garbage.gainA, 1e-15)
        assertEquals(0.0, garbage.gainB, 1e-15)
        assertFalse(cosine.handoffComplete)

        val linear = DualCrossfadeCoordinator("linear")
        for (i in 0..20) {
            val p = i / 20.0
            val g = linear.advance(p)
            assertEquals(1.0 - p, g.gainA, 1e-12)
            assertEquals(p, g.gainB, 1e-12)
            assertEquals(1.0, g.gainA + g.gainB, 1e-12)
        }
        assertEquals(0.75, dualRampAt(0.25, "linear").gainA, 1e-15)
        assertEquals(0.25, dualRampAt(0.25, "linear").gainB, 1e-15)
        linear.reset()
        assertEquals(1.0, linear.gainA, 1e-15)
        assertEquals(0.0, linear.gainB, 1e-15)

        // MediaSession facade projection (pure part used by getState()).
        val emptyProjection = projectFacadeState(EngineState())
        assertTrue(emptyProjection.idle)
        assertEquals(Player.STATE_IDLE, emptyProjection.playbackState)
        assertFalse(emptyProjection.playWhenReady)
        assertEquals(Player.REPEAT_MODE_OFF, emptyProjection.repeatMode)
        assertEquals(0, emptyProjection.currentIndex)
        assertEquals(0L, emptyProjection.contentPositionMs)
        assertEquals(1.0, emptyProjection.rate, 1e-15)
        assertEquals(1.0, emptyProjection.volume, 1e-15)

        val facadeQueue = listOf(testTrack("a"), testTrack("b"))
        val playingProjection = projectFacadeState(
            EngineState(
                queue = facadeQueue,
                activeIndex = 1,
                activeId = "b",
                isPlaying = true,
                positionMs = 4_200L,
                durationMs = 9_000L,
                repeatMode = RepeatMode.TRACK,
                rate = 1.5,
                volume = 1.8,
            ),
        )
        assertFalse(playingProjection.idle)
        assertEquals(Player.STATE_READY, playingProjection.playbackState)
        assertTrue(playingProjection.playWhenReady)
        assertEquals(Player.REPEAT_MODE_ONE, playingProjection.repeatMode)
        assertEquals(1, playingProjection.currentIndex)
        assertEquals(4_200L, playingProjection.contentPositionMs)
        assertEquals(1.5, playingProjection.rate, 1e-15)
        assertEquals(1.0, playingProjection.volume, 1e-15)

        val queuedProjection = projectFacadeState(
            EngineState(
                queue = facadeQueue,
                activeIndex = 0,
                activeId = "a",
                isPlaying = false,
                positionMs = -50L,
                repeatMode = RepeatMode.QUEUE,
                volume = -0.25,
            ),
        )
        assertEquals(Player.REPEAT_MODE_ALL, queuedProjection.repeatMode)
        assertEquals(Player.STATE_READY, queuedProjection.playbackState)
        assertEquals(0, queuedProjection.currentIndex)
        assertEquals(0L, queuedProjection.contentPositionMs)
        assertEquals(0.0, queuedProjection.volume, 0.0)

        val staleIndexProjection = projectFacadeState(
            EngineState(queue = facadeQueue, activeIndex = 9, positionMs = 500L),
        )
        assertTrue(staleIndexProjection.idle)
        assertEquals(Player.STATE_IDLE, staleIndexProjection.playbackState)
        assertEquals(0, staleIndexProjection.currentIndex)
        assertEquals(0L, staleIndexProjection.contentPositionMs)
    }

    @Test
    fun `D22 replaygain gain clamp and linear factor literals`() {
        assertEquals(0.0, computeGain(null as Double?), 0.0)
        assertEquals(0.0, computeGain(Double.NaN), 0.0)
        assertEquals(0.0, computeGain(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(0.0, computeGain(GainTrackInput(null)), 0.0)
        assertEquals(4.0, computeGain(-18.0), 1e-15)
        assertEquals(-4.0, computeGain(-10.0), 1e-15)
        assertEquals(0.0, computeGain(-14.0), 1e-15)
        assertEquals(6.0, computeGain(-30.0), 1e-15)
        assertEquals(-6.0, computeGain(0.0), 1e-15)
        assertEquals(6.0, computeGain(-50.0), 1e-15)
        assertEquals(-6.0, computeGain(40.0), 1e-15)
        assertEquals(1.5848931924611136, gainToLinear(4.0), 1e-15)
        assertEquals(0.6309573444801932, gainToLinear(-4.0), 1e-15)
        assertEquals(1.0, gainToLinear(0.0), 0.0)
        assertEquals(1.0, replayGainFactor(null as Double?), 0.0)
        assertEquals(1.0, replayGainFactor(GainTrackInput(Double.NaN)), 0.0)
        assertEquals(1.5848931924611136, replayGainFactor(-18.0), 1e-15)

        val bus = VolumeBus()
        val applied = applyReplayGainForTrack(-18.0, bus)
        assertEquals(1.5848931924611136, applied, 1e-15)
        assertEquals(applied, bus.lastWrittenVolume, 1e-15)
        assertEquals(1.0, applyReplayGainForTrack(null, bus), 0.0)
        assertEquals(1.0, bus.lastWrittenVolume, 0.0)
    }

    @Test
    fun `D23 album replaygain mean clamp and single album predicate`() {
        assertEquals(0.0, computeAlbumGain(emptyList()), 0.0)
        assertEquals(0.0, computeAlbumGain(listOf(null, Double.NaN, Double.POSITIVE_INFINITY)), 0.0)
        assertEquals(4.0, computeAlbumGain(listOf(-18.0)), 1e-15)
        assertEquals(computeGain(-18.0), computeAlbumGain(listOf(-18.0)), 0.0)
        assertEquals(-4.0, computeAlbumGain(listOf(-10.0)), 1e-15)
        assertEquals(4.0, computeAlbumGain(listOf(-20.0, -16.0)), 1e-15)
        assertEquals(4.0, computeAlbumGain(listOf(-16.0, -20.0)), 1e-15)
        assertEquals(0.0, computeAlbumGain(listOf(-14.0, -14.0, -14.0)), 1e-15)
        assertEquals(6.0, computeAlbumGain(listOf(-30.0, -10.0)), 1e-15)
        assertEquals(-6.0, computeAlbumGain(listOf(-2.0, -2.0)), 1e-15)
        assertEquals(4.0, computeAlbumGain(listOf(-18.0, null, Double.NaN)), 1e-15)
        assertEquals(1.5848931924611136, gainToLinear(computeAlbumGain(listOf(-18.0, -18.0))), 1e-15)

        assertTrue(isSingleAlbumQueue("Kind of Blue", listOf("Kind of Blue", "kind of blue ", "KIND OF BLUE")))
        assertFalse(isSingleAlbumQueue("A", listOf("A", "B")))
        assertFalse(isSingleAlbumQueue("A", listOf("A", "", "A")))
        assertFalse(isSingleAlbumQueue("A", listOf("A", null, "A")))
        assertFalse(isSingleAlbumQueue("A", listOf("A")))
        assertFalse(isSingleAlbumQueue(null as String?, emptyList<String?>()))
        assertFalse(isSingleAlbumQueue("", listOf("", "")))
        val q = listOf(testTrack("a", album = " Album "), testTrack("b", album = "album"))
        assertTrue(isSingleAlbumQueue(q[0], q))
        val bus = VolumeBus()
        val f = applyAlbumGainForTracks(listOf(-20.0, -16.0), bus)
        assertEquals(1.5848931924611136, f, 1e-15)
        assertEquals(f, bus.lastWrittenVolume, 1e-15)
        assertEquals(1.0, applyAlbumGainForTracks(listOf(null, null), bus), 0.0)
    }

    @Test
    fun `D24 smart volume curve clamp and toggle`() = runBlocking {
        assertEquals(1.0, smartVolumeMultiplier(null), 0.0)
        assertEquals(1.0, smartVolumeMultiplier(Double.NaN), 0.0)
        assertEquals(1.0, smartVolumeMultiplier(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(0.82, smartVolumeMultiplier(1.0), 1e-12)
        assertEquals(1.05, smartVolumeMultiplier(0.0), 1e-12)
        assertEquals(1.0, smartVolumeMultiplier(0.5), 1e-12)
        assertEquals(1.0, smartVolumeMultiplier(0.85), 1e-12)
        assertEquals(1.0, smartVolumeMultiplier(0.3), 1e-12)
        assertEquals(0.91, smartVolumeMultiplier(0.925), 1e-12)
        assertEquals(1.025, smartVolumeMultiplier(0.15), 1e-12)
        assertEquals(0.8, smartVolumeMultiplier(5.0), 1e-12)
        assertEquals(1.05, smartVolumeMultiplier(-5.0), 1e-12)
        var prev = smartVolumeMultiplier(0.0)
        for (i in 1..100) {
            val m = smartVolumeMultiplier(i / 100.0)
            assertTrue(m <= prev + 1e-9)
            prev = m
        }
        for (e in listOf(0.0, 0.15, 0.3, 0.5, 0.85, 0.925, 1.0, 5.0, -5.0)) {
            assertEquals(1.0, effectiveSmartMultiplier(e, false), 0.0)
        }
        assertEquals(0.82, effectiveSmartMultiplier(1.0, true), 1e-12)

        val writes = mutableListOf<Double>()
        val bus = VolumeBus { writes.add(it) }
        val persisted = mutableListOf<Boolean>()
        val controller = SmartVolumeController(bus, getPersisted = { false }, persist = { persisted.add(it) })
        assertTrue(controller.isActive)
        assertEquals(0.82, controller.applyForTrack(1.0), 1e-12)
        assertEquals(0.82, bus.lastWrittenVolume, 1e-12)
        controller.setActive(false)
        assertEquals(1.0, bus.lastWrittenVolume, 0.0)
        assertEquals(listOf(false), persisted)
        controller.setActive(true)
        assertEquals(0.82, bus.lastWrittenVolume, 1e-12)
        controller.setActive(false)
        assertEquals(1.0, bus.lastWrittenVolume, 0.0)
        controller.applyForTrack(null)
        assertEquals(1.0, bus.lastWrittenVolume, 0.0)

        val restored = SmartVolumeController(bus, getPersisted = { false }, persist = {})
        restored.init()
        restored.init()
        assertFalse(restored.isActive)
    }

    @Test
    fun `D25 volume bus single writer composition precedence and dedup`() {
        assertEquals(0.425, composeVolume(0.85, 0.5), 1e-12)
        assertEquals(1.05, composeVolume(9.0, 1.0), 1e-12)
        assertEquals(0.525, composeVolume(9.0, 0.5), 1e-12)
        assertEquals(0.0, composeVolume(-3.0, 1.0), 0.0)
        assertEquals(ReplayGainTuning.MIN_FACTOR, composeVolume(1.0, 1.0, 0.0), 1e-15)
        val maxCeiling = 1.05 * Math.pow(10.0, 6.0 / 20.0)
        assertEquals(maxCeiling, composeVolume(9.0, 1.0, 9.0), 1e-12)
        assertEquals(ReplayGainTuning.MIN_FACTOR, composeVolume(1.0, 1.0, 0.001), 1e-15)

        val writes = mutableListOf<Double>()
        val bus = VolumeBus { writes.add(it) }
        assertEquals(0, bus.writeCount)
        // unchanged identity product does not write
        bus.setSmartVolumeMultiplier(1.0)
        assertEquals(0, bus.writeCount)
        bus.setSmartVolumeMultiplier(0.85)
        assertEquals(1, bus.writeCount)
        assertEquals(0.85, writes.last(), 1e-12)
        bus.setSmartVolumeMultiplier(0.85)
        assertEquals(1, bus.writeCount)
        bus.setFadeFactor(FadeOwner.SLEEP, 0.5)
        assertEquals(0.425, writes.last(), 1e-12)
        bus.setFadeFactor(FadeOwner.FOCUS, 0.2)
        bus.setFadeFactor(FadeOwner.CROSSFADE, 0.3)
        assertEquals(FadeOwner.SLEEP, bus.activeFadeOwner())
        assertEquals(0.5, bus.activeFadeFactor(), 1e-12)
        bus.clearFadeFactor(FadeOwner.SLEEP)
        assertEquals(FadeOwner.FOCUS, bus.activeFadeOwner())
        assertEquals(0.85 * 0.2, writes.last(), 1e-12)
        bus.clearFadeFactor(FadeOwner.FOCUS)
        assertEquals(FadeOwner.CROSSFADE, bus.activeFadeOwner())
        assertEquals(0.85 * 0.3, writes.last(), 1e-12)
        bus.clearFadeFactor(FadeOwner.CROSSFADE)
        assertNull(bus.activeFadeOwner())
        assertEquals(1.0, bus.activeFadeFactor(), 1e-12)
        assertEquals(0.85, writes.last(), 1e-12)

        bus.setFadeFactor(FadeOwner.SLEEP, 2.0)
        assertEquals(1.0, bus.activeFadeFactor(), 1e-12)
        bus.setFadeFactor(FadeOwner.SLEEP, -3.0)
        assertEquals(0.0, bus.activeFadeFactor(), 0.0)
        assertEquals(0.0, writes.last(), 0.0)
        bus.clearFadeFactor(FadeOwner.SLEEP)

        bus.setReplayGainFactor(Double.NaN)
        assertEquals(1.0, bus.activeFadeFactor(), 1e-12)
        bus.setSmartVolumeMultiplier(Double.NaN)
        assertEquals(1.0, writes.last(), 1e-12)
        bus.setSmartVolumeMultiplier(1.05)
        assertEquals(1.05, writes.last(), 1e-12)
        bus.setReplayGainFactor(1.5848931924611136)
        assertEquals(1.05 * 1.5848931924611136, writes.last(), 1e-12)
        bus.setSmartVolumeMultiplier(9.0)
        assertEquals(1.05 * 1.5848931924611136, bus.lastWrittenVolume, 1e-12)
    }

    @Test
    fun `D26 gain limiter DSP and replaygain factor path`() = runBlocking {
        val core = GainLimiterCore()
        assertEquals(1.0, core.replayGainFactor, 0.0)
        core.setReplayGainFactor(100.0)
        assertEquals(ReplayGainTuning.MAX_FACTOR, core.replayGainFactor, 1e-12)
        core.setReplayGainFactor(-100.0)
        assertEquals(ReplayGainTuning.MIN_FACTOR, core.replayGainFactor, 1e-12)
        core.setReplayGainFactor(Double.NaN)
        assertEquals(1.0, core.replayGainFactor, 0.0)
        core.setReplayGainDb(4.0)
        assertEquals(1.5848931924611136, core.replayGainFactor, 1e-12)
        core.reset()
        assertEquals(1.0, core.replayGainFactor, 0.0)
        assertEquals(0.98, core.limiterCeiling, 0.0)

        assertEquals(0.5, core.limit(0.5), 0.0)
        assertEquals(0.95, core.limit(0.95), 0.0)
        assertEquals(-0.95, core.limit(-0.95), 0.0)
        val soft = core.limit(1.0)
        assertTrue(soft > 0.95 && soft < 0.98)
        val huge = core.limit(1000.0)
        assertTrue(huge <= 0.98 && huge > 0.979)
        assertTrue(core.limit(-1000.0) >= -0.98)

        val samples = floatArrayOf(0.25f, 2.0f, -2.0f)
        core.setReplayGainFactor(1.5)
        core.processInPlace(samples)
        assertEquals(0.375, samples[0].toDouble(), 1e-6)
        assertTrue(samples[1] <= 0.98f && samples[1] > 0.95f)
        assertTrue(samples[2] >= -0.98f && samples[2] < -0.95f)
        assertEquals(0.98, core.lastPeak, 1e-9)

        val pcm = byteArrayOf(0x00, 0x40, 0xFF.toByte(), 0x7F, 0x00, 0x80.toByte()) // 16384, 32767, -32768
        val pcmCore = GainLimiterCore(1.0)
        pcmCore.processPcm16(pcm)
        val s0 = ((pcm[1].toInt() shl 8) or (pcm[0].toInt() and 0xFF)).toShort().toInt()
        val s1 = ((pcm[3].toInt() shl 8) or (pcm[2].toInt() and 0xFF)).toShort().toInt()
        val s2 = ((pcm[5].toInt() shl 8) or (pcm[4].toInt() and 0xFF)).toShort().toInt()
        assertTrue(s0 in 1..32767)
        assertTrue(s1 <= 32767 && s1 > 31000)
        assertTrue(s2 >= -32767 && s2 < -31000)

        val proc = ReplayGainAudioProcessor()
        proc.setReplayGainFactor(0.5)
        assertEquals(ReplayGainTuning.MIN_FACTOR, proc.replayGainFactor, 1e-12)

        // Real AudioProcessor path: signed 16-bit PCM is gain-staged and soft-limited.
        val pcmFormat = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)
        val pcmProc = ReplayGainAudioProcessor()
        assertEquals(pcmFormat, pcmProc.configure(pcmFormat))
        assertTrue(pcmProc.isActive)
        pcmProc.flush()
        pcmProc.setReplayGainFactor(1.0)
        val pcmIn = ByteBuffer.allocateDirect(6).order(ByteOrder.nativeOrder())
        pcmIn.putShort(16_384).putShort(32_767).putShort((-32_768).toShort())
        pcmIn.flip()
        pcmProc.queueInput(pcmIn)
        assertEquals(0, pcmIn.remaining())
        val pcmOut = pcmProc.getOutput()
        assertEquals(6, pcmOut.remaining())
        val pcmOutShorts = ShortArray(3)
        pcmOut.order(ByteOrder.nativeOrder()).asShortBuffer().get(pcmOutShorts)
        assertEquals(16_384, pcmOutShorts[0].toInt())
        assertTrue(pcmOutShorts[1].toInt() in 31_000..32_766)
        assertTrue(pcmOutShorts[2].toInt() in -32_767..-31_000)

        // +4 dB gain applies inside the processor: 0.25 * 1.584893192... -> 12983.
        val gainProc = ReplayGainAudioProcessor()
        gainProc.configure(pcmFormat)
        gainProc.flush()
        gainProc.setReplayGainFactor(gainToLinear(4.0))
        val gainIn = ByteBuffer.allocateDirect(2).order(ByteOrder.nativeOrder())
        gainIn.putShort(8_192)
        gainIn.flip()
        gainProc.queueInput(gainIn)
        val gainOut = gainProc.getOutput().order(ByteOrder.nativeOrder()).asShortBuffer().get()
        assertEquals(Math.round(0.25 * 1.5848931924611136 * 32767.0).toInt(), gainOut.toInt())

        // Empty input stays a no-op; unsupported encodings pass through byte-identical.
        gainProc.queueInput(ByteBuffer.allocateDirect(0))
        assertEquals(0, gainProc.getOutput().remaining())
        val pcm8Format = AudioProcessor.AudioFormat(44_100, 1, C.ENCODING_PCM_8BIT)
        val passProc = ReplayGainAudioProcessor()
        assertEquals(pcm8Format, passProc.configure(pcm8Format))
        passProc.flush()
        passProc.setReplayGainFactor(gainToLinear(4.0))
        val passBytes = byteArrayOf(1, 2, 3, 4)
        val passIn = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).put(passBytes)
        passIn.flip()
        passProc.queueInput(passIn)
        val passOut = passProc.getOutput()
        val passRead = ByteArray(passOut.remaining())
        passOut.get(passRead)
        assertTrue(passRead.contentEquals(passBytes))

        // Float PCM path is also gain-staged and limited.
        val floatFormat = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT)
        val floatProc = ReplayGainAudioProcessor()
        assertEquals(floatFormat, floatProc.configure(floatFormat))
        floatProc.flush()
        floatProc.setReplayGainFactor(1.0)
        val floatIn = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        floatIn.asFloatBuffer().put(floatArrayOf(0.25f, -2.0f))
        floatIn.position(0)
        floatProc.queueInput(floatIn)
        val floatOutBuf = floatProc.getOutput().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val floatOut = FloatArray(2)
        floatOutBuf.get(floatOut)
        assertEquals(0.25f, floatOut[0], 1e-6f)
        assertTrue(floatOut[1] <= -0.95f && floatOut[1] >= -0.98f)

        val bus = VolumeBus()
        val world = AudioWorld()
        val dsp = GainLimiterCore()
        world.replayGainDsp = dsp
        world.mindbeat.loudnessById["t1"] = -18.0
        val controller = world.controller
        controller.ensureSetup()
        controller.handleActiveTrack(testTrack("t1"), listOf(testTrack("t1")))
        assertEquals(1.5848931924611136, dsp.replayGainFactor, 1e-12)
        assertEquals(1.0, world.bus.lastWrittenVolume, 0.0)
    }

    @Test
    fun `D27 visualizer energy mapping wash frozen and bar math`() {
        assertEquals(24, VisualizerTuning.BAR_COUNT)
        val fast = visualizerState(
            VisualizerFeatures(energy = 0.9, valence = 0.7, tempoClass = TempoClass.FAST),
            elapsedMs = 0.0,
            settings = VisualizerSettings(reducedMotion = false, hasBakedFeatures = true),
        )
        assertEquals(43.12, fast.amplitude, 1e-12)
        assertEquals(1.67, fast.speed, 1e-12)
        assertEquals(0.7, fast.valenceBias, 1e-12)
        assertEquals(24, fast.phases.size)
        assertEquals(0.0, fast.phases[0], 0.0)
        assertEquals(1.0 / 24.0, fast.phases[1], 1e-15)
        assertEquals(23.0 / 24.0, fast.phases[23], 1e-15)
        assertFalse(fast.frozen)

        val low = visualizerState(
            VisualizerFeatures(energy = 0.0, valence = -2.0, tempoClass = TempoClass.SLOW),
            elapsedMs = 0.0,
            settings = VisualizerSettings(reducedMotion = false, hasBakedFeatures = true),
        )
        assertTrue(low.amplitude < fast.amplitude)
        assertTrue(low.speed < fast.speed)
        assertEquals(0.0, low.valenceBias, 0.0)
        val highVal = visualizerState(
            VisualizerFeatures(energy = 0.5, valence = 5.0, tempoClass = TempoClass.MID),
            elapsedMs = 0.0,
            settings = VisualizerSettings(reducedMotion = false, hasBakedFeatures = true),
        )
        assertEquals(1.0, highVal.valenceBias, 0.0)
        assertEquals(1.2, highVal.speed, 1e-12)

        val later = visualizerState(
            VisualizerFeatures(energy = 0.9, valence = 0.7, tempoClass = TempoClass.FAST),
            elapsedMs = 1000.0,
            settings = VisualizerSettings(reducedMotion = false, hasBakedFeatures = true),
        )
        assertTrue(later.amplitude != fast.amplitude)

        val wash = visualizerState(
            VisualizerFeatures(energy = 1.0, valence = 0.9, tempoClass = TempoClass.FAST),
            elapsedMs = 1000.0,
            settings = VisualizerSettings(reducedMotion = false, hasBakedFeatures = false),
        )
        assertEquals(6.0, wash.amplitude, 0.0)
        assertEquals(0.6, wash.speed, 0.0)
        assertEquals(0.5, wash.valenceBias, 0.0)
        assertFalse(wash.frozen)
        val washNull = visualizerState(
            null,
            1000.0,
            VisualizerSettings(reducedMotion = false, hasBakedFeatures = true),
        )
        assertEquals(6.0, washNull.amplitude, 0.0)
        assertEquals(0.6, washNull.speed, 0.0)

        val frozen = visualizerState(
            VisualizerFeatures(energy = 1.0, valence = 0.9, tempoClass = TempoClass.FAST),
            elapsedMs = 500.0,
            settings = VisualizerSettings(reducedMotion = true, hasBakedFeatures = true),
        )
        assertEquals(0.0, frozen.amplitude, 0.0)
        assertEquals(0.0, frozen.speed, 0.0)
        assertTrue(frozen.frozen)
        assertEquals(0.9, frozen.valenceBias, 1e-12)
        val frozenNoFeat = visualizerState(
            null,
            0.0,
            VisualizerSettings(reducedMotion = true, hasBakedFeatures = false),
        )
        assertEquals(0.5, frozenNoFeat.valenceBias, 0.0)
        assertEquals(0.0, frozenNoFeat.amplitude, 0.0)

        val t1 = barTransform(0.1, 46.0)
        assertEquals(0.35, t1.scaleY, 1e-12)
        assertEquals((1.0 - 0.35) * 46.0 / 2.0, t1.translateY, 1e-12)
        val t2 = barTransform(0.5, 46.0)
        assertEquals(0.5, t2.scaleY, 1e-12)
        assertEquals(0.25 * 46.0, t2.translateY, 1e-12)
        val t3 = barTransform(1.5, 46.0)
        assertEquals(1.0, t3.scaleY, 1e-12)
        assertEquals(0.0, t3.translateY, 1e-12)

        val d1 = barDurations(fast.copy(speed = 1.0, amplitude = 1.0, phases = emptyList()))
        assertEquals(462L, d1.upMs)
        assertEquals(638L, d1.downMs)
        val d2 = barDurations(fast.copy(speed = 0.8, amplitude = 1.0, phases = emptyList()))
        assertEquals(578L, d2.upMs)
        assertEquals(798L, d2.downMs)
    }

    @Test
    fun `D28 real fft tap stateflow and pseudo fallback`() {
        assertEquals(2048, VisualizerTuning.FFT_WINDOW)
        assertEquals(30, VisualizerTuning.BAND_TARGET_FPS)
        val analyzer = FftAnalyzer()
        val silence = analyzer.bands(FloatArray(2048))
        assertEquals(24, silence.size)
        assertTrue(silence.all { it == 0f })

        val pcm = FloatArray(2048) { i -> 0.5f * sin(2.0 * PI * 440.0 * i / 44100.0).toFloat() }
        val bands = analyzer.bands(pcm)
        assertEquals(24, bands.size)
        assertTrue(bands.any { it > 0f })
        assertTrue(bands.all { it in 0f..1f })
        assertTrue(analyzer.bands(pcm).contentEquals(bands))

        val core = VisualizerTapCore(windowSize = 4)
        core.pushPcm(floatArrayOf(1f, 2f))
        assertTrue(core.window().contentEquals(floatArrayOf(0f, 0f, 1f, 2f)))
        core.pushPcm(floatArrayOf(3f, 4f, Float.NaN, 5f))
        assertTrue(core.window().contentEquals(floatArrayOf(3f, 4f, 0f, 5f)))
        assertEquals(4, core.samplesBuffered)
        core.reset()
        assertTrue(core.window().contentEquals(floatArrayOf(0f, 0f, 0f, 0f)))

        var now = 0L
        val tap = VisualizerTap(now = { now }, frameIntervalMs = 33L)
        assertTrue(tap.usePseudoFallback())
        assertTrue(tap.bands.value.all { it == 0f })
        assertEquals(24, tap.bands.value.size)
        tap.pushPcm(FloatArray(1024), atMs = 0L)
        assertEquals(0, tap.frameCount)
        assertFalse(tap.usePseudoFallback())
        val emitted = tap.pushPcm(FloatArray(1024) { i -> 0.4f * sin(2.0 * PI * 440.0 * i / 44100.0).toFloat() }, atMs = 0L)
        assertTrue(emitted)
        assertEquals(1, tap.frameCount)
        assertEquals(24, tap.snapshot().size)
        assertFalse(tap.pushPcm(FloatArray(32), atMs = 10L))
        assertEquals(1, tap.frameCount)
        assertTrue(tap.pushPcm(FloatArray(32), atMs = 33L))
        assertEquals(2, tap.frameCount)
        tap.markTapAvailable(false)
        assertTrue(tap.usePseudoFallback())
        assertTrue(tap.snapshot().all { it == 0f })

        // Real AudioProcessor tap: PCM passes through byte-identical while tapping.
        val pcmFormat = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)
        val tapped = mutableListOf<ByteArray>()
        val tapProc = FftTapAudioProcessor { bytes -> tapped.add(bytes) }
        assertEquals(pcmFormat, tapProc.configure(pcmFormat))
        assertTrue(tapProc.isActive)
        tapProc.flush()
        val original = ByteArray(8) { (it + 1).toByte() }
        val tapIn = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).put(original)
        tapIn.flip()
        tapProc.queueInput(tapIn)
        assertEquals(0, tapIn.remaining())
        val tapOut = tapProc.getOutput()
        val tapOutBytes = ByteArray(tapOut.remaining())
        tapOut.get(tapOutBytes)
        assertTrue(tapOutBytes.contentEquals(original))
        assertEquals(1, tapped.size)
        assertTrue(tapped.single().contentEquals(original))

        // Float PCM is converted to 16-bit for the tap; output bytes stay untouched.
        val floatTapped = mutableListOf<ByteArray>()
        val floatTapProc = FftTapAudioProcessor { bytes -> floatTapped.add(bytes) }
        val floatFormat = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(floatFormat, floatTapProc.configure(floatFormat))
        floatTapProc.flush()
        val floatIn = ByteBuffer.allocateDirect(12).order(ByteOrder.nativeOrder())
        floatIn.asFloatBuffer().put(floatArrayOf(1f, -1f, 0.5f))
        floatIn.position(0)
        floatTapProc.queueInput(floatIn)
        val floatOut = floatTapProc.getOutput()
        val floatOutBytes = ByteArray(floatOut.remaining())
        floatOut.get(floatOutBytes)
        val echoedFloats = ByteBuffer.wrap(floatOutBytes).order(ByteOrder.nativeOrder()).asFloatBuffer()
        assertEquals(1f, echoedFloats.get(), 0f)
        assertEquals(-1f, echoedFloats.get(), 0f)
        assertEquals(0.5f, echoedFloats.get(), 0f)
        val capturedPcm = floatTapped.single()
        assertEquals(6, capturedPcm.size)
        val converted = ByteBuffer.wrap(capturedPcm).order(ByteOrder.nativeOrder()).asShortBuffer()
        assertEquals(32_767, converted.get().toInt())
        assertEquals(-32_767, converted.get().toInt())
        assertEquals(16_383, converted.get().toInt())

        // Empty buffer taps nothing; non-PCM encodings pass through without tapping.
        val emptyTap = mutableListOf<ByteArray>()
        val emptyProc = FftTapAudioProcessor { bytes -> emptyTap.add(bytes) }
        emptyProc.configure(pcmFormat)
        emptyProc.flush()
        emptyProc.queueInput(ByteBuffer.allocateDirect(0))
        assertEquals(0, emptyProc.getOutput().remaining())
        assertTrue(emptyTap.isEmpty())
        val pcm8Tap = mutableListOf<ByteArray>()
        val pcm8Proc = FftTapAudioProcessor { bytes -> pcm8Tap.add(bytes) }
        val pcm8Format = AudioProcessor.AudioFormat(44_100, 1, C.ENCODING_PCM_8BIT)
        pcm8Proc.configure(pcm8Format)
        pcm8Proc.flush()
        val pcm8In = ByteBuffer.allocateDirect(2).order(ByteOrder.nativeOrder()).put(byteArrayOf(5, 6))
        pcm8In.flip()
        pcm8Proc.queueInput(pcm8In)
        assertEquals(2, pcm8Proc.getOutput().remaining())
        assertTrue(pcm8Tap.isEmpty())

        // End-to-end: real processor -> tap ring -> 2048-pt FFT -> 24-band StateFlow.
        val liveTap = VisualizerTap(now = { 0L }, frameIntervalMs = 33L)
        val liveProc = FftTapAudioProcessor { bytes -> liveTap.pushPcm16(bytes, atMs = 0L) }
        liveProc.configure(pcmFormat)
        liveProc.flush()
        val sine = ShortArray(2048) { i ->
            (0.4 * sin(2.0 * PI * 440.0 * i / 44_100.0) * 32767.0).toInt().toShort()
        }
        val sineBytes = ByteBuffer.allocateDirect(sine.size * 2).order(ByteOrder.nativeOrder())
        sineBytes.asShortBuffer().put(sine)
        sineBytes.position(0)
        liveProc.queueInput(sineBytes)
        assertEquals(sine.size * 2, liveProc.getOutput().remaining())
        assertFalse(liveTap.usePseudoFallback())
        assertEquals(1, liveTap.frameCount)
        assertEquals(24, liveTap.bands.value.size)
        assertTrue(liveTap.bands.value.any { it > 0f })
    }
}
