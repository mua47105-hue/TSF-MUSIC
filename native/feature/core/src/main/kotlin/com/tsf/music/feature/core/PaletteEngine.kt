package com.tsf.music.feature.core

import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Dynamic palette engine — native port of `src/theme/dynamic.ts` (F13/F14/F15).
 *
 * Fetch a tiny artwork variant → quantize RGBA pixels into 4-bit/channel
 * (4096) buckets → score dominant + vibrant → art-direct into the PULSE
 * palette (deep / glow / wash). Every failure maps to a deterministic seeded
 * fallback; extraction never rejects.
 */
data class DynamicPalette(
    val key: String,
    val dominant: String,
    val vibrant: String,
    val deep: String,
    val glow: String,
    val wash: String,
)

data class PixelImage(
    val width: Int,
    val height: Int,
    /** RGBA8888 bytes, 4 per pixel, same layout as jpeg-js decode().data. */
    val rgba: ByteArray,
)

fun interface ArtworkPixelSource {
    suspend fun load(url: String): PixelImage?
}

data class QuantizedColors(
    val dominant: String,
    val vibrant: String,
    val dominantBucket: Int,
    val vibrantBucket: Int,
)

/** RGB triples exposed by the pure color-math helpers (F14). */
data class Rgb(val r: Double, val g: Double, val b: Double)

/** HSL triples (h degrees 0..360, s/l 0..1) used by the art-direction math. */
data class Hsl(val h: Double, val s: Double, val l: Double)

object PaletteEngine {
    const val CACHE_MAX = 64
    const val BUCKET_COUNT = 4096

    const val FENCE_BLACK = 0.05
    const val FENCE_WHITE = 0.96
    const val VIBRANT_MIN_L = 0.14
    const val VIBRANT_MAX_L = 0.9

    val FALLBACKS: List<Pair<String, String>> = listOf(
        "#5B4BC4" to "#8B7CF6",
        "#B3542D" to "#FF9A62",
        "#8F2D56" to "#FF6B8A",
        "#1F6E6B" to "#4DE0C6",
        "#A67C1B" to "#FFC94D",
        "#3D5A98" to "#6FA8FF",
        "#7A3FD1" to "#C86DD7",
        "#2E7D4F" to "#5CE08A",
    )

    fun clamp(v: Double, minValue: Double, maxValue: Double): Double =
        when {
            v < minValue -> minValue
            v > maxValue -> maxValue
            else -> v
        }

    /** JS Math.round semantics (ties toward +infinity) for the ported literals. */
    fun jsRound(v: Double): Double = floor(v + 0.5)

    private fun parseColor(color: String): Rgb {
        val raw = color.removePrefix("#")
        require(raw.length == 6) { "expected 6-digit hex color: $color" }
        val r = raw.substring(0, 2).toInt(16)
        val g = raw.substring(2, 4).toInt(16)
        val b = raw.substring(4, 6).toInt(16)
        return Rgb(r.toDouble(), g.toDouble(), b.toDouble())
    }

    private fun hexOf(r: Double, g: Double, b: Double): String {
        fun one(v: Double): String {
            val n = jsRound(clamp(v, 0.0, 255.0)).toInt()
            return n.toString(16).padStart(2, '0')
        }
        return "#${one(r)}${one(g)}${one(b)}"
    }

    private fun formatAlpha(alpha: Double): String {
        val a = clamp(alpha, 0.0, 1.0)
        return if (a == floor(a)) a.toLong().toString() else a.toString()
    }

    /** hex → rgba() string with clamped alpha. */
    fun withAlpha(color: String, alpha: Double): String {
        val c = parseColor(color)
        return "rgba(${c.r.toInt()},${c.g.toInt()},${c.b.toInt()},${formatAlpha(alpha)})"
    }

    /** Mix two hex colors; t=0 → a, t=1 → b. */
    fun mixHex(a: String, b: String, t: Double): String {
        val ca = parseColor(a)
        val cb = parseColor(b)
        return hexOf(
            ca.r + (cb.r - ca.r) * t,
            ca.g + (cb.g - ca.g) * t,
            ca.b + (cb.b - ca.b) * t,
        )
    }

    /** Sprint's player-gradient top color: sat floor .55, lightness in [.42,.60]. */
    fun boostForPlayer(color: String): String {
        val c = parseColor(color)
        val h = rgbToHsl(c.r, c.g, c.b)
        val s2 = max(h.s, 0.55)
        val l2 = clamp(h.l, 0.42, 0.6)
        val out = hslToRgb(h.h, s2, l2)
        return hexOf(out.r, out.g, out.b)
    }

    fun rgbToHsl(r: Double, g: Double, b: Double): Hsl {
        val rr = r / 255.0
        val gg = g / 255.0
        val bb = b / 255.0
        val mx = maxOf(rr, gg, bb)
        val mn = minOf(rr, gg, bb)
        val l = (mx + mn) / 2.0
        if (mx == mn) return Hsl(0.0, 0.0, l)
        val d = mx - mn
        val s = if (l > 0.5) d / (2.0 - mx - mn) else d / (mx + mn)
        val h = when (mx) {
            rr -> ((gg - bb) / d + (if (gg < bb) 6.0 else 0.0)) * 60.0
            gg -> ((bb - rr) / d + 2.0) * 60.0
            else -> ((rr - gg) / d + 4.0) * 60.0
        }
        return Hsl(h, s, l)
    }

    fun hslToRgb(hue: Double, sat: Double, light: Double): Rgb {
        val hh = (((hue % 360.0) + 360.0) % 360.0) / 360.0
        if (sat == 0.0) {
            val v = jsRound(light * 255.0)
            return Rgb(v, v, v)
        }
        val q = if (light < 0.5) light * (1.0 + sat) else light + sat - light * sat
        val p = 2.0 * light - q
        fun conv(input: Double): Double {
            var tt = input
            if (tt < 0.0) tt += 1.0
            if (tt > 1.0) tt -= 1.0
            return when {
                tt < 1.0 / 6.0 -> p + (q - p) * 6.0 * tt
                tt < 1.0 / 2.0 -> q
                tt < 2.0 / 3.0 -> p + (q - p) * (2.0 / 3.0 - tt) * 6.0
                else -> p
            }
        }
        return Rgb(
            jsRound(conv(hh + 1.0 / 3.0) * 255.0),
            jsRound(conv(hh) * 255.0),
            jsRound(conv(hh - 1.0 / 3.0) * 255.0),
        )
    }

    private fun luminance(r: Double, g: Double, b: Double): Double =
        (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0

    /**
     * HSL art direction: artwork hue preserved, saturation/lightness floors
     * applied so dark or muted covers still produce a lively palette.
     */
    fun paletteFrom(dominant: String, vibrant: String, key: String): DynamicPalette {
        val d = parseColor(dominant)
        val v = parseColor(vibrant)
        val dHsl = rgbToHsl(d.r, d.g, d.b)
        val vHsl = rgbToHsl(v.r, v.g, v.b)

        val gray = vHsl.s < 0.08 && dHsl.s < 0.08
        val glowH = if (gray) 215.0 else vHsl.h
        val glowS = if (gray) 0.32 else max(vHsl.s, 0.48)
        val glowL = clamp(vHsl.l, 0.58, 0.72)
        val glow = hslToRgb(glowH, glowS, glowL)

        val deepH = if (dHsl.s > 0.14) dHsl.h else glowH
        val deepS = if (gray) 0.26 else clamp(max(dHsl.s, 0.3), 0.24, 0.55)
        val deep = hslToRgb(deepH, deepS, 0.085)

        val washH = deepH
        val washS = if (gray) 0.38 else clamp(max(dHsl.s, 0.5), 0.42, 0.68)
        val washL = clamp(dHsl.l, 0.42, 0.54)
        val wash = hslToRgb(washH, washS, washL)

        return DynamicPalette(
            key = key,
            dominant = dominant,
            vibrant = vibrant,
            deep = hexOf(deep.r, deep.g, deep.b),
            glow = hexOf(glow.r, glow.g, glow.b),
            wash = hexOf(wash.r, wash.g, wash.b),
        )
    }

    /**
     * 4-bit/channel quantization (4096 buckets). Transparent (<128) pixels
     * are skipped; buckets whose mean luminance falls outside the fences are
     * excluded. Dominant favors frequency × saturation × mid-luminance;
     * vibrant favors saturation with tempered frequency. If nothing survives
     * the fences, plain bucket frequency is the honest fallback; only a
     * fully transparent/empty image returns null.
     */
    fun quantize(data: ByteArray, pixelCount: Int): QuantizedColors? {
        if (pixelCount <= 0 || data.isEmpty()) return null
        val counts = LongArray(BUCKET_COUNT)
        val sumR = LongArray(BUCKET_COUNT)
        val sumG = LongArray(BUCKET_COUNT)
        val sumB = LongArray(BUCKET_COUNT)
        val satSum = DoubleArray(BUCKET_COUNT)

        val usable = min(pixelCount, data.size / 4)
        for (i in 0 until usable) {
            val p = i * 4
            val a = data[p + 3].toInt() and 0xFF
            if (a < 128) continue
            val r = data[p].toInt() and 0xFF
            val g = data[p + 1].toInt() and 0xFF
            val b = data[p + 2].toInt() and 0xFF
            val idx = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            counts[idx] += 1
            sumR[idx] += r.toLong()
            sumG[idx] += g.toLong()
            sumB[idx] += b.toLong()
            val mx = maxOf(r, g, b)
            val mn = minOf(r, g, b)
            satSum[idx] += if (mx == 0) 0.0 else (mx - mn).toDouble() / mx.toDouble()
        }

        var domScore = -1.0
        var domIdx = -1
        var vibScore = -1.0
        var vibIdx = -1

        for (i in 0 until BUCKET_COUNT) {
            val c = counts[i]
            if (c == 0L) continue
            val r = sumR[i].toDouble() / c.toDouble()
            val g = sumG[i].toDouble() / c.toDouble()
            val b = sumB[i].toDouble() / c.toDouble()
            val l = luminance(r, g, b)
            if (l < FENCE_BLACK || l > FENCE_WHITE) continue
            val avgSat = satSum[i] / c.toDouble()
            val dScore = c.toDouble() * (0.45 + avgSat * 0.8) * (1.0 - abs(l - 0.45) * 0.8)
            if (dScore > domScore) {
                domScore = dScore
                domIdx = i
            }
            if (l < VIBRANT_MIN_L || l > VIBRANT_MAX_L) continue
            val vScore = sqrt(c.toDouble()) * (0.15 + avgSat * 3.4)
            if (vScore > vibScore) {
                vibScore = vScore
                vibIdx = i
            }
        }

        if (domIdx < 0 || vibIdx < 0) {
            // Mirror src/theme/dynamic.ts: scan ascending, first non-empty bucket
            // becomes dominant, every subsequent non-empty bucket advances vibrant,
            // so vibrant ends at the last non-empty bucket. Never pick by frequency.
            for (i in 0 until BUCKET_COUNT) {
                if (counts[i] == 0L) continue
                if (domIdx < 0) domIdx = i
                vibIdx = i
            }
        }
        if (domIdx < 0 || vibIdx < 0) return null

        fun avg(idx: Int, sums: LongArray): Double =
            sums[idx].toDouble() / counts[idx].toDouble()

        val dominant = hexOf(avg(domIdx, sumR), avg(domIdx, sumG), avg(domIdx, sumB))
        val vibrant = hexOf(avg(vibIdx, sumR), avg(vibIdx, sumG), avg(vibIdx, sumB))
        return QuantizedColors(dominant, vibrant, domIdx, vibIdx)
    }

    fun hashSeed(seed: String): Int {
        var h = 2166136261u.toInt()
        for (ch in seed) {
            h = h xor ch.code
            h *= 16777619
        }
        return h
    }

    fun fallbackPalette(seed: String): DynamicPalette {
        val idx = ((hashSeed(seed).toLong() and 0xFFFFFFFFL) % FALLBACKS.size).toInt()
        val pair = FALLBACKS[idx]
        return paletteFrom(pair.first, pair.second, "fallback-$seed")
    }

    /** Downgrade a CDN artwork URL to its smallest variant for cheap decode. */
    fun tinyArtworkUrl(url: String): String = url
        .replaceFirst("500x500", "50x50")
        .replaceFirst("150x150", "50x50")
        .replaceFirst("100x100bb.jpg", "60x60bb.jpg")
        .replaceFirst(Regex("^http:"), "https:")

    /** Player wash stops shared by Collection/Playlist/Player (F20/F24). */
    fun collectionWash(palette: DynamicPalette, liked: Boolean = false, aiGenerated: Boolean = false, acid: String = "#D9FF3D", orange: String = "#FF4D00"): List<Pair<Float, String>> {
        val top = when {
            liked -> withAlpha(orange, 0.22)
            aiGenerated -> withAlpha(acid, 0.35)
            else -> withAlpha(palette.wash, 0.5)
        }
        return listOf(0f to top, 0.8f to "#F4F1EA")
    }

    fun playlistWash(palette: DynamicPalette, aiGenerated: Boolean, acid: String = "#D9FF3D"): List<Pair<Float, String>> {
        val top = if (aiGenerated) withAlpha(acid, 0.35) else withAlpha(palette.wash, 0.5)
        return listOf(0f to top, 0.8f to "#F4F1EA")
    }
}

/** True LRU cache (access refreshes recency), bounded at 64 by default. */
class PaletteLruCache(private val maxEntries: Int = PaletteEngine.CACHE_MAX) {
    private val map = object : LinkedHashMap<String, DynamicPalette>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DynamicPalette>?): Boolean =
            size > maxEntries
    }
    private val lock = Any()

    fun get(key: String): DynamicPalette? = synchronized(lock) { map[key] }

    fun put(key: String, value: DynamicPalette) {
        synchronized(lock) { map[key] = value }
    }

    fun size(): Int = synchronized(lock) { map.size }

    fun keys(): List<String> = synchronized(lock) { map.keys.toList() }

    fun clear() {
        synchronized(lock) { map.clear() }
    }
}

/**
 * Extractor with LRU cache + in-flight dedupe. Concurrent calls for the same
 * artwork share one load; any failure or empty decode resolves to the
 * deterministic seeded fallback, so the returned palette never rejects.
 */
class PaletteExtractor(
    private val source: ArtworkPixelSource,
    val cache: PaletteLruCache = PaletteLruCache(),
) {
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<DynamicPalette>>()

    suspend fun extract(artworkUrl: String, seed: String): DynamicPalette {
        cache.get(artworkUrl)?.let { return it }
        val fresh = CompletableDeferred<DynamicPalette>()
        val existing = inFlight.putIfAbsent(artworkUrl, fresh)
        if (existing != null) return existing.await()

        val result = try {
            val image = source.load(PaletteEngine.tinyArtworkUrl(artworkUrl))
            val quantized = if (image != null) {
                PaletteEngine.quantize(image.rgba, image.width * image.height)
            } else {
                null
            }
            if (quantized != null) {
                PaletteEngine.paletteFrom(quantized.dominant, quantized.vibrant, artworkUrl)
            } else {
                PaletteEngine.fallbackPalette(seed)
            }
        } catch (cancelled: CancellationException) {
            // Structured cancellation must propagate; do not poison the cache with
            // a fallback for a cancelled load, and release any shared waiters.
            inFlight.remove(artworkUrl, fresh)
            fresh.cancel(cancelled)
            throw cancelled
        } catch (failure: Throwable) {
            PaletteEngine.fallbackPalette(seed)
        }
        cache.put(artworkUrl, result)
        inFlight.remove(artworkUrl, fresh)
        fresh.complete(result)
        return result
    }
}

/** Fallback-first palette state with a cancel/generation guard for stale refines. */
class PaletteLoadState(seed: String) {
    var palette: DynamicPalette = PaletteEngine.fallbackPalette(seed)
        private set
    var settled: Boolean = false
        private set
    private var generation: Long = 0L

    val currentGeneration: Long
        get() = generation

    fun begin(seed: String): Long {
        generation += 1
        palette = PaletteEngine.fallbackPalette(seed)
        settled = false
        return generation
    }

    fun apply(token: Long, next: DynamicPalette): Boolean {
        if (token != generation) return false
        palette = next
        settled = true
        return true
    }

    fun reset(seed: String) {
        generation += 1
        palette = PaletteEngine.fallbackPalette(seed)
        settled = false
    }
}

/** Real HTTP + Android bitmap decode source; registered only behind the UI palette provider. */
class HttpArtworkPixelSource : ArtworkPixelSource {
    override suspend fun load(url: String): PixelImage? = withContext(Dispatchers.IO) {
        val bytes = fetchBytes(url) ?: return@withContext null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
        try {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return@withContext null
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val rgba = ByteArray(w * h * 4)
            for (i in pixels.indices) {
                val c = pixels[i]
                val p = i * 4
                rgba[p] = ((c shr 16) and 0xFF).toByte()
                rgba[p + 1] = ((c shr 8) and 0xFF).toByte()
                rgba[p + 2] = (c and 0xFF).toByte()
                rgba[p + 3] = ((c ushr 24) and 0xFF).toByte()
            }
            PixelImage(w, h, rgba)
        } finally {
            bitmap.recycle()
        }
    }

    private fun fetchBytes(url: String): ByteArray? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 5_000
                setRequestProperty("Accept", "image/jpeg,image/png")
            }
            if (connection.responseCode !in 200..299) return null
            ByteArrayOutputStream().use { out ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > 2_000_000) return null
                        out.write(buffer, 0, n)
                    }
                }
                out.toByteArray()
            }
        } catch (networkError: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}

object PaletteRuntime {
    val source: ArtworkPixelSource = HttpArtworkPixelSource()
    val extractor: PaletteExtractor = PaletteExtractor(source)
}
