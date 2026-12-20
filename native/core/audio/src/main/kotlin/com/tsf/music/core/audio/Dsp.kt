package com.tsf.music.core.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tanh

/**
 * DSP gain chain (D26): ReplayGain factor is applied as a real audio
 * processor gain stage followed by a soft limiter, instead of writing a
 * smaller `setVolume` value. The math/literals are identical to
 * ReplayGain (10^(dB/20), −14 LUFS target, ±6 dB clamp).
 */
interface ReplayGainDsp {
    fun setReplayGainFactor(factor: Double)
}

class GainLimiterCore(initialFactor: Double = 1.0) : ReplayGainDsp {
    var replayGainFactor: Double = 1.0
        private set

    /** Output samples never exceed this ceiling; soft knee starts below it. */
    var limiterCeiling: Double = 0.98
        private set

    private var peakSeen: Double = 0.0
    val lastPeak: Double get() = peakSeen

    init {
        setReplayGainFactor(initialFactor)
    }

    override fun setReplayGainFactor(factor: Double) {
        replayGainFactor = if (!factor.isFinite()) {
            1.0
        } else {
            max(ReplayGainTuning.MIN_FACTOR, min(ReplayGainTuning.MAX_FACTOR, factor))
        }
    }

    fun setReplayGainDb(db: Double) {
        setReplayGainFactor(gainToLinear(db))
    }

    fun reset() {
        replayGainFactor = 1.0
        peakSeen = 0.0
        limiterCeiling = 0.98
    }

    fun resetPeak() {
        peakSeen = 0.0
    }

    /** Soft limiter: linear below the knee, tanh-shaped asymptote to ceiling. */
    fun limit(sample: Double): Double {
        val a = abs(sample)
        if (a <= limiterCeiling - 0.03) return sample
        val knee = limiterCeiling - 0.03
        val headroom = max(1e-6, limiterCeiling - knee)
        val shaped = knee + headroom * tanh((a - knee) / headroom)
        return if (sample < 0.0) -shaped else shaped
    }

    fun processInPlace(samples: FloatArray): FloatArray {
        for (i in samples.indices) {
            val scaled = samples[i].toDouble() * replayGainFactor
            val limited = limit(scaled)
            val clipped = max(-limiterCeiling, min(limiterCeiling, limited))
            if (abs(clipped) > peakSeen) peakSeen = abs(clipped)
            samples[i] = clipped.toFloat()
        }
        return samples
    }

    /** Signed 16-bit little-endian PCM processed in place. */
    fun processPcm16(bytes: ByteArray) {
        val count = bytes.size / 2
        var i = 0
        while (i < count) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            val normalized = sample.toDouble() / 32768.0
            val limited = limit(normalized * replayGainFactor)
            if (abs(limited) > peakSeen) peakSeen = abs(limited)
            val bounded = max(-32767.0, min(32767.0, Math.round(limited * 32767.0).toDouble()))
            val out = bounded.toInt()
            bytes[i * 2] = (out and 0xFF).toByte()
            bytes[i * 2 + 1] = ((out shr 8) and 0xFF).toByte()
            i += 1
        }
    }
}

/** Media3 audio processor implementing the real gain+limiter stage. */
class ReplayGainAudioProcessor : BaseAudioProcessor(), ReplayGainDsp {
    private val core = GainLimiterCore()

    val replayGainFactor: Double get() = core.replayGainFactor

    override fun setReplayGainFactor(factor: Double) {
        core.setReplayGainFactor(factor)
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat = inputAudioFormat

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val bytes = ByteArray(remaining)
        inputBuffer.get(bytes)
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        ) {
            if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
                core.processPcm16(bytes)
            } else {
                val floats = bytes.size / 4
                val fb = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asFloatBuffer()
                val samples = FloatArray(floats)
                fb.get(samples)
                core.processInPlace(samples)
                val outFb = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asFloatBuffer()
                outFb.put(samples)
            }
        }
        val out = replaceOutputBuffer(remaining)
        out.put(bytes)
        out.flip()
    }

    override fun onFlush() {
        core.resetPeak()
    }

    override fun onReset() {
        core.resetPeak()
    }
}
