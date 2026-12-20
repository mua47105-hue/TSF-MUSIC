package com.tsf.music.core.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Real visualizer tap (D28): PCM ring buffer → 2048-pt FFT → 24 bands
 * exposed as a StateFlow at ~30 fps. The pseudo/calmest-wash fallback
 * remains only when no tap is available.
 */
class VisualizerTapCore(
    private val windowSize: Int = VisualizerTuning.FFT_WINDOW,
    bandCount: Int = VisualizerTuning.BAR_COUNT,
) {
    private val analyzer = FftAnalyzer(windowSize, bandCount)
    private val ring = FloatArray(windowSize)
    private var writeIndex = 0
    private var filled = 0

    val samplesBuffered: Int get() = filled

    fun pushPcm(samples: FloatArray) {
        for (s in samples) {
            ring[writeIndex] = if (s.isFinite()) s else 0f
            writeIndex = (writeIndex + 1) % windowSize
            if (filled < windowSize) filled += 1
        }
    }

    fun pushPcm16(bytes: ByteArray) {
        val samples = FloatArray(bytes.size / 2)
        var i = 0
        while (i < samples.size) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            val v = ((hi shl 8) or lo).toShort().toInt() / 32768f
            samples[i] = v
            i += 1
        }
        pushPcm(samples)
    }

    /** Ordered window (oldest → newest), zero-padded until full. */
    fun window(): FloatArray {
        val out = FloatArray(windowSize)
        if (filled < windowSize) {
            val start = windowSize - filled
            for (i in 0 until filled) {
                out[start + i] = ring[(writeIndex - filled + i + windowSize) % windowSize]
            }
        } else {
            for (i in 0 until windowSize) {
                out[i] = ring[(writeIndex + i) % windowSize]
            }
        }
        return out
    }

    fun computeBands(): FloatArray = analyzer.bands(window())

    fun reset() {
        ring.fill(0f)
        writeIndex = 0
        filled = 0
    }
}

class VisualizerTap(
    private val core: VisualizerTapCore = VisualizerTapCore(),
    private val now: () -> Long = { System.currentTimeMillis() },
    private val frameIntervalMs: Long = 33L,
) {
    private val _bands = MutableStateFlow(FloatArray(VisualizerTuning.BAR_COUNT))
    val bands: StateFlow<FloatArray> = _bands

    private val _tapAvailable = MutableStateFlow(false)
    val tapAvailable: StateFlow<Boolean> = _tapAvailable

    private var lastFrameAt: Long = -1L
    var frameCount: Int = 0
        private set

    fun markTapAvailable(available: Boolean) {
        _tapAvailable.value = available
        if (!available) {
            core.reset()
            _bands.value = FloatArray(VisualizerTuning.BAR_COUNT)
        }
    }

    /** Feed PCM (e.g. from FftTapAudioProcessor); emits at ~30fps. */
    fun pushPcm(samples: FloatArray, atMs: Long = now()): Boolean {
        _tapAvailable.value = true
        core.pushPcm(samples)
        return emitIfReady(atMs)
    }

    fun pushPcm16(bytes: ByteArray, atMs: Long = now()): Boolean {
        _tapAvailable.value = true
        core.pushPcm16(bytes)
        return emitIfReady(atMs)
    }

    private fun emitIfReady(atMs: Long): Boolean {
        if (core.samplesBuffered < VisualizerTuning.FFT_WINDOW) return false
        if (lastFrameAt >= 0L && atMs - lastFrameAt < frameIntervalMs) return false
        lastFrameAt = atMs
        _bands.value = core.computeBands()
        frameCount += 1
        return true
    }

    /** Latest raw band snapshot (copy) for rendering/tests. */
    fun snapshot(): FloatArray = _bands.value.copyOf()

    /** True when renderer must use the calibrated pseudo/calmest-wash path. */
    fun usePseudoFallback(): Boolean = !_tapAvailable.value
}

/**
 * Media3 pass-through processor that taps decoded PCM for the FFT while
 * leaving the audio stream untouched.
 */
class FftTapAudioProcessor(
    private val onPcm16: (ByteArray) -> Unit,
) : BaseAudioProcessor() {
    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat = inputAudioFormat

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val bytes = ByteArray(remaining)
        inputBuffer.get(bytes)
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
            onPcm16(bytes)
        } else if (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) {
            val floats = bytesToFloat(bytes, bytes.size)
            val pcm16 = ByteArray(floats.size * 2)
            for (i in floats.indices) {
                val v = maxOf(-1f, minOf(1f, floats[i]))
                val s = (v * 32767f).toInt()
                pcm16[i * 2] = (s and 0xFF).toByte()
                pcm16[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
            onPcm16(pcm16)
        }
        val out = replaceOutputBuffer(remaining)
        out.put(bytes)
        out.flip()
    }

    override fun onFlush() {
        Unit
    }

    override fun onReset() {
        Unit
    }

    private fun bytesToFloat(bytes: ByteArray, length: Int): FloatArray {
        val n = length / 4
        val fb = ByteBuffer.wrap(bytes, 0, length).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val out = FloatArray(n)
        fb.get(out)
        return out
    }
}
