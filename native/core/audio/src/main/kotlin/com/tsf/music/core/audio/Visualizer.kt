package com.tsf.music.core.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pseudo-visualizer core — port of `src/player/visualizer.ts`.
 * Deterministic mapping from baked features to motion values (D27);
 * real PCM → 2048-point FFT → 24 bands analyzer (D28).
 */

data class VisualizerFeatures(
    val energy: Double,
    val valence: Double,
    val tempoClass: TempoClass,
)

data class VisualizerSettings(
    val reducedMotion: Boolean,
    val hasBakedFeatures: Boolean,
)

data class VisualizerState(
    val amplitude: Double,
    val speed: Double,
    val frozen: Boolean,
    val phases: List<Double>,
    val valenceBias: Double,
)

private fun clamp01(v: Double): Double =
    if (v.isFinite()) max(0.0, min(1.0, v)) else 0.0

private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t

fun visualizerState(
    features: VisualizerFeatures?,
    elapsedMs: Double,
    settings: VisualizerSettings,
): VisualizerState {
    val phases = List(VisualizerTuning.BAR_COUNT) { it.toDouble() / VisualizerTuning.BAR_COUNT }
    val wave = 0.5 + 0.5 * sin(elapsedMs / VisualizerTuning.WAVE_PERIOD_MS)

    if (settings.reducedMotion) {
        return VisualizerState(
            amplitude = 0.0,
            speed = 0.0,
            frozen = true,
            phases = phases,
            valenceBias = if (features != null) clamp01(features.valence) else 0.5,
        )
    }
    if (!settings.hasBakedFeatures || features == null) {
        return VisualizerState(
            amplitude = VisualizerTuning.WASH_AMPLITUDE,
            speed = VisualizerTuning.WASH_SPEED,
            frozen = false,
            phases = phases,
            valenceBias = 0.5,
        )
    }
    val energy = clamp01(features.energy)
    val lowEdge = VisualizerTuning.MIN_AMPLITUDE +
        (VisualizerTuning.MAX_AMPLITUDE - VisualizerTuning.MIN_AMPLITUDE) *
        VisualizerTuning.BREATH_DEPTH * wave
    val amplitude = lerp(lowEdge, VisualizerTuning.MAX_AMPLITUDE, energy)
    var speed = lerp(VisualizerTuning.MIN_SPEED, VisualizerTuning.MAX_SPEED, energy)
    if (features.tempoClass == TempoClass.FAST) speed += VisualizerTuning.TEMPO_FAST_BONUS
    return VisualizerState(
        amplitude = amplitude,
        speed = speed,
        frozen = false,
        phases = phases,
        valenceBias = clamp01(features.valence),
    )
}

data class BarTransform(val scaleY: Double, val translateY: Double)

fun barTransform(value: Double, amplitude: Double): BarTransform {
    val scale = max(VisualizerTuning.MIN_BAR_SCALE, min(1.0, value))
    return BarTransform(
        scaleY = scale,
        translateY = ((1.0 - scale) * amplitude) / 2.0,
    )
}

data class BarDurations(val upMs: Long, val downMs: Long)

fun barDurations(state: VisualizerState): BarDurations {
    val base = VisualizerTuning.LOOP_BASE_MS / max(VisualizerTuning.SPEED_FLOOR, state.speed)
    return BarDurations(
        upMs = jsRound(base * VisualizerTuning.UP_STROKE_SHARE),
        downMs = jsRound(base * (1.0 - VisualizerTuning.UP_STROKE_SHARE)),
    )
}

/**
 * Real FFT tap core: 2048-sample window → radix-2 real FFT → 24
 * log-spaced magnitude bands normalized to [0,1]. No pseudo-randomness;
 * silence maps to zeros. Rendering contracts consume the same
 * VisualizerState/barTransform math, so the pseudo fallback stays
 * byte-identical when no tap is available.
 */
class FftAnalyzer(
    private val windowSize: Int = VisualizerTuning.FFT_WINDOW,
    private val bandCount: Int = VisualizerTuning.BAR_COUNT,
) {
    private val re = DoubleArray(windowSize)
    private val im = DoubleArray(windowSize)

    init {
        require(windowSize > 1 && (windowSize and (windowSize - 1)) == 0) {
            "FFT window must be a power of two"
        }
        require(bandCount > 0)
    }

    /** Magnitude bands in [0,1] from raw PCM samples in [-1,1]. */
    fun bands(pcm: FloatArray): FloatArray {
        val n = windowSize
        for (i in 0 until n) {
            val s = if (i < pcm.size) pcm[i].toDouble() else 0.0
            // Hann window reduces spectral leakage for the 24-band tap
            val w = 0.5 * (1.0 - cos(2.0 * PI * i / (n - 1)))
            re[i] = s * w
            im[i] = 0.0
        }
        fftInPlace(re, im)
        val half = n / 2
        val mags = DoubleArray(half)
        var peak = 0.0
        for (k in 1 until half) {
            val m = sqrt(re[k] * re[k] + im[k] * im[k]) / (n / 2.0)
            mags[k] = m
            if (m > peak) peak = m
        }
        val out = FloatArray(bandCount)
        if (peak <= 1e-12) return out
        // log-spaced band edges across bins 1..half-1
        val logMin = ln(1.0)
        val logMax = ln(half.toDouble())
        for (b in 0 until bandCount) {
            val lo = expEdge(logMin + (logMax - logMin) * b / bandCount, 1, half - 1)
            val hi = expEdge(logMin + (logMax - logMin) * (b + 1) / bandCount, lo, half - 1)
            var sum = 0.0
            var count = 0
            for (k in lo..hi) {
                sum += mags[k]
                count += 1
            }
            val avg = if (count > 0) sum / count else 0.0
            out[b] = max(0.0, min(1.0, avg / peak)).toFloat()
        }
        return out
    }

    private fun expEdge(logV: Double, minBin: Int, maxBin: Int): Int {
        val v = floor(Math.pow(Math.E, logV)).toInt()
        return max(minBin, min(maxBin, v))
    }

    private fun fftInPlace(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wRe = cos(ang)
            val wIm = sin(ang)
            var i = 0
            while (i < n) {
                var curRe = 1.0
                var curIm = 0.0
                for (k in 0 until len / 2) {
                    val uRe = real[i + k]
                    val uIm = imag[i + k]
                    val vRe = real[i + k + len / 2] * curRe - imag[i + k + len / 2] * curIm
                    val vIm = real[i + k + len / 2] * curIm + imag[i + k + len / 2] * curRe
                    real[i + k] = uRe + vRe
                    imag[i + k] = uIm + vIm
                    real[i + k + len / 2] = uRe - vRe
                    imag[i + k + len / 2] = uIm - vIm
                    val nextRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = nextRe
                }
                i += len
            }
            len = len shl 1
        }
    }
}
