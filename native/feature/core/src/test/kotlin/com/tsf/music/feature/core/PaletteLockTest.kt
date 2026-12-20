package com.tsf.music.feature.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private fun pixelBytes(vararg pixels: IntArray): ByteArray {
    val out = ByteArray(pixels.size * 4)
    pixels.forEachIndexed { index, pixel ->
        val at = index * 4
        out[at] = pixel[0].toByte()
        out[at + 1] = pixel[1].toByte()
        out[at + 2] = pixel[2].toByte()
        out[at + 3] = (if (pixel.size > 3) pixel[3] else 255).toByte()
    }
    return out
}

private fun hsvHsl(hex: String): Hsl {
    val raw = hex.removePrefix("#")
    val r = raw.substring(0, 2).toInt(16).toDouble()
    val g = raw.substring(2, 4).toInt(16).toDouble()
    val b = raw.substring(4, 6).toInt(16).toDouble()
    return PaletteEngine.rgbToHsl(r, g, b)
}

class F13_LockTest {
    @Test
    fun F13_quantizeUses4096BucketsAndSkipsAlphaBelow128() {
        assertEquals(4096, PaletteEngine.BUCKET_COUNT)
        val pixels = ArrayList<IntArray>()
        repeat(100) { pixels.add(intArrayOf(240, 64, 0, 127)) } // transparent orange — skipped
        repeat(10) { pixels.add(intArrayOf(30, 60, 220)) }
        val quantized = PaletteEngine.quantize(pixelBytes(*pixels.toTypedArray()), pixels.size)
        assertNotNull(quantized)
        val q = quantized!!
        val expectedBucket = ((30 shr 4) shl 8) or ((60 shr 4) shl 4) or (220 shr 4)
        assertEquals(317, expectedBucket)
        assertEquals(317, q.dominantBucket)
        assertEquals(317, q.vibrantBucket)
        assertEquals("#1e3cdc", q.dominant)
        assertEquals("#1e3cdc", q.vibrant)

        assertNull(PaletteEngine.quantize(pixelBytes(intArrayOf(12, 34, 56, 0)), 1))
        assertNull(PaletteEngine.quantize(ByteArray(0), 0))
        assertNull(PaletteEngine.quantize(ByteArray(8), 0))
    }

    @Test
    fun F13_luminanceFencesSkipBlackAndWhiteWithFirstLastBucketFallback() {
        val mostlyBlack = ArrayList<IntArray>()
        repeat(20) { mostlyBlack.add(intArrayOf(0, 0, 0)) }
        repeat(5) { mostlyBlack.add(intArrayOf(240, 64, 0)) }
        val fenced = PaletteEngine.quantize(pixelBytes(*mostlyBlack.toTypedArray()), mostlyBlack.size)!!
        assertEquals(0xF40, fenced.dominantBucket)
        assertEquals("#f04000", fenced.dominant)
        assertEquals("#f04000", fenced.vibrant)

        // TS parity: with every pixel fenced out, dominant is the FIRST non-empty
        // bucket (black) and vibrant is the LAST non-empty bucket (white) — never
        // the single highest-frequency bucket.
        val noSurvivors = ArrayList<IntArray>()
        repeat(5) { noSurvivors.add(intArrayOf(0, 0, 0)) }
        repeat(10) { noSurvivors.add(intArrayOf(255, 255, 255)) }
        val fallback = PaletteEngine.quantize(pixelBytes(*noSurvivors.toTypedArray()), noSurvivors.size)!!
        assertEquals(0x000, fallback.dominantBucket)
        assertEquals(0xFFF, fallback.vibrantBucket)
        assertEquals("#000000", fallback.dominant)
        assertEquals("#ffffff", fallback.vibrant)

        // Every bucket empty (all alpha < 128) must still yield null.
        assertNull(PaletteEngine.quantize(pixelBytes(intArrayOf(0, 0, 0, 0)), 1))
    }

    @Test
    fun F13_dominantScoreFavorsFrequencyWhileVibrantScoreFavorsSaturation() {
        val pixels = ArrayList<IntArray>()
        repeat(8) { pixels.add(intArrayOf(100, 100, 140)) } // muted blue, 8 px
        repeat(4) { pixels.add(intArrayOf(240, 40, 0)) } // vivid orange, 4 px
        val q = PaletteEngine.quantize(pixelBytes(*pixels.toTypedArray()), pixels.size)!!
        assertEquals(0x668, q.dominantBucket)
        assertEquals(0xF20, q.vibrantBucket)
        assertEquals("#64648c", q.dominant)
        assertEquals("#f02800", q.vibrant)
        assertNotEquals(q.dominantBucket, q.vibrantBucket)
    }

    @Test
    fun F13_tinyUrlAndFnvSeededCuratedFallbacks() {
        assertEquals(
            "https://cdn.test/50x50/cover.jpg",
            PaletteEngine.tinyArtworkUrl("http://cdn.test/500x500/cover.jpg"),
        )
        assertEquals(
            "https://cdn.test/50x50/cover.jpg",
            PaletteEngine.tinyArtworkUrl("https://cdn.test/150x150/cover.jpg"),
        )
        assertEquals(
            "https://cdn.test/60x60bb.jpg",
            PaletteEngine.tinyArtworkUrl("https://cdn.test/100x100bb.jpg"),
        )
        assertEquals(
            "https://cdn.test/320x320/cover.jpg",
            PaletteEngine.tinyArtworkUrl("https://cdn.test/320x320/cover.jpg"),
        )

        // FNV-1a 32-bit reference vector for "a".
        assertEquals(0xE40C292CL.toInt(), PaletteEngine.hashSeed("a"))
        assertEquals(8, PaletteEngine.FALLBACKS.size)
        assertEquals(8, PaletteEngine.FALLBACKS.toSet().size)

        val seed = "much-loved-track"
        val expectedIndex =
            ((PaletteEngine.hashSeed(seed).toLong() and 0xFFFFFFFFL) % PaletteEngine.FALLBACKS.size).toInt()
        val palette = PaletteEngine.fallbackPalette(seed)
        assertEquals(PaletteEngine.FALLBACKS[expectedIndex].first, palette.dominant)
        assertEquals(PaletteEngine.FALLBACKS[expectedIndex].second, palette.vibrant)
        assertEquals("fallback-$seed", palette.key)
        assertEquals(palette, PaletteEngine.fallbackPalette(seed))
        assertTrue(palette.deep.matches(Regex("#[0-9a-f]{6}")))
        assertTrue(palette.glow.matches(Regex("#[0-9a-f]{6}")))
        assertTrue(palette.wash.matches(Regex("#[0-9a-f]{6}")))
    }
}

class F14_LockTest {
    @Test
    fun F14_grayPaletteUsesSteelBlue215GlowSat032AndClamps() {
        val p = PaletteEngine.paletteFrom("#808080", "#777777", "gray-key")
        assertEquals("gray-key", p.key)
        assertEquals("#808080", p.dominant)
        assertEquals("#777777", p.vibrant)

        val glow = hsvHsl(p.glow)
        assertEquals(215.0, glow.h, 1.5)
        assertEquals(0.32, glow.s, 0.02)
        assertTrue(glow.l >= 0.57 && glow.l <= 0.73, "glow L must sit in [0.58,0.72] after rounding: ${glow.l}")

        val deep = hsvHsl(p.deep)
        assertEquals(215.0, deep.h, 3.0)
        assertEquals(0.26, deep.s, 0.03)
        assertEquals(0.085, deep.l, 0.015)

        val wash = hsvHsl(p.wash)
        assertEquals(215.0, wash.h, 2.0)
        assertEquals(0.38, wash.s, 0.03)
        assertEquals(0.50, wash.l, 0.03)
    }

    @Test
    fun F14_vividPaletteKeepsArtHueWithClampedLightnessAndSaturationFloors() {
        // Dark saturated purple artwork: HSL floors must lift it into a usable glow/wash.
        val p = PaletteEngine.paletteFrom("#1A0F2E", "#2B1B4A", "purple-key")

        val glow = hsvHsl(p.glow)
        assertEquals(260.4, glow.h, 3.0)
        assertTrue(glow.s >= 0.44, "glow sat floor max(vS,0.48): ${glow.s}")
        assertEquals(0.58, glow.l, 0.02)

        val deep = hsvHsl(p.deep)
        assertEquals(261.3, deep.h, 3.0)
        assertTrue(deep.s in 0.24..0.56, "deep sat clamp [0.24,0.55]: ${deep.s}")
        assertEquals(0.085, deep.l, 0.015)

        val wash = hsvHsl(p.wash)
        assertEquals(261.3, wash.h, 3.0)
        assertTrue(wash.s in 0.42..0.69, "wash sat clamp [0.42,0.68]: ${wash.s}")
        assertEquals(0.42, wash.l, 0.02)
    }

    @Test
    fun F14_boostForPlayerAndColorHelpers() {
        val boostedDark = hsvHsl(PaletteEngine.boostForPlayer("#403020"))
        assertEquals(0.55, boostedDark.s, 0.03)
        assertEquals(0.42, boostedDark.l, 0.015)
        assertEquals(30.0, boostedDark.h, 3.0)

        val boostedBright = hsvHsl(PaletteEngine.boostForPlayer("#F0E8D8"))
        assertTrue(boostedBright.s >= 0.52 && boostedBright.s <= 0.58, "boost sat floor 0.55: ${boostedBright.s}")
        assertEquals(0.60, boostedBright.l, 0.015)

        assertEquals("rgba(91,75,196,0.5)", PaletteEngine.withAlpha("#5B4BC4", 0.5))
        assertEquals("rgba(91,75,196,0)", PaletteEngine.withAlpha("#5B4BC4", -2.0))
        assertEquals("rgba(91,75,196,1)", PaletteEngine.withAlpha("#5B4BC4", 4.0))
        assertEquals("rgba(255,77,0,0.22)", PaletteEngine.withAlpha("#FF4D00", 0.22))
        assertEquals("#808080", PaletteEngine.mixHex("#000000", "#ffffff", 0.5))
        assertEquals("#000000", PaletteEngine.mixHex("#000000", "#ffffff", 0.0))
        assertEquals("#ffffff", PaletteEngine.mixHex("#000000", "#ffffff", 1.0))
        assertEquals(0.0, PaletteEngine.clamp(-1.0, 0.0, 1.0), 1e-9)
        assertEquals(1.0, PaletteEngine.clamp(2.0, 0.0, 1.0), 1e-9)
        assertEquals(0.5, PaletteEngine.clamp(0.5, 0.0, 1.0), 1e-9)
    }
}

class F15_LockTest {
    @Test
    fun F15_lruCacheIsBoundedAt64AndRefreshesRecencyOnGet() {
        assertEquals(64, PaletteEngine.CACHE_MAX)
        val cache = PaletteLruCache()
        for (i in 0 until 64) {
            cache.put("k$i", PaletteEngine.fallbackPalette("k$i"))
        }
        assertEquals(64, cache.size())
        assertNotNull(cache.get("k0"))
        cache.put("k64", PaletteEngine.fallbackPalette("k64"))
        assertEquals(64, cache.size())
        assertNotNull(cache.get("k0"), "get(k0) must refresh recency so k0 survives")
        assertNull(cache.get("k1"), "k1 is the least-recently-used entry after k0 refresh")
        assertNotNull(cache.get("k64"))
        cache.clear()
        assertEquals(0, cache.size())
    }

    @Test
    fun F15_inFlightDedupeSharesOneLoadForConcurrentSameArtwork() = runBlocking {
        val started = CompletableDeferred<String>()
        val gate = CompletableDeferred<Unit>()
        var loads = 0
        val pixelBytes = byteArrayOf(0xF0.toByte(), 0x40, 0, 0xFF.toByte())
        val source = object : ArtworkPixelSource {
            override suspend fun load(url: String): PixelImage? {
                loads += 1
                started.complete(url)
                gate.await()
                return PixelImage(1, 1, pixelBytes)
            }
        }
        val extractor = PaletteExtractor(source)
        val artworkUrl = "http://cdn.test/art-500x500.jpg"
        val first = async { extractor.extract(artworkUrl, "seed-a") }
        assertEquals("https://cdn.test/art-50x50.jpg", started.await())
        val second = async { extractor.extract(artworkUrl, "seed-b") }
        repeat(8) { yield() }
        gate.complete(Unit)
        val a = first.await()
        val b = second.await()
        assertEquals(1, loads, "concurrent callers share one source load")
        assertEquals(a, b)
        val q = PaletteEngine.quantize(pixelBytes, 1)!!
        assertEquals(PaletteEngine.paletteFrom(q.dominant, q.vibrant, artworkUrl), a)
        assertEquals(1, extractor.cache.size())
        assertNotNull(extractor.cache.get(artworkUrl))
        // Cached hit must not touch the source again.
        val third = extractor.extract(artworkUrl, "seed-c")
        assertEquals(a, third)
        assertEquals(1, loads)
    }

    @Test
    fun F15_fallbackFirstAndCancelGuardRejectStaleRefines() {
        val initial = PaletteLoadState("song-a")
        assertEquals(PaletteEngine.fallbackPalette("song-a"), initial.palette)
        assertFalse(initial.settled)

        val token1 = initial.begin("song-b")
        assertEquals(PaletteEngine.fallbackPalette("song-b"), initial.palette, "begin() plants the fallback first")
        assertFalse(initial.settled)

        val stale = PaletteEngine.fallbackPalette("stale-palette")
        assertFalse(initial.apply(token1 - 1, stale))
        assertEquals(PaletteEngine.fallbackPalette("song-b"), initial.palette)
        assertFalse(initial.settled)

        val token2 = initial.begin("song-c")
        assertFalse(initial.apply(token1, stale), "superseded generation cannot apply")
        assertTrue(initial.apply(token2, stale))
        assertEquals(stale, initial.palette)
        assertTrue(initial.settled)

        initial.reset("song-d")
        assertEquals(PaletteEngine.fallbackPalette("song-d"), initial.palette)
        assertFalse(initial.settled)
    }

    @Test
    fun F15_extractorNeverRejectsAndNoAmbientBackdropExists() = runBlocking {
        val nullSource = object : ArtworkPixelSource {
            override suspend fun load(url: String): PixelImage? = null
        }
        val nullExtractor = PaletteExtractor(nullSource)
        val nullResult = nullExtractor.extract("https://cdn.test/missing.jpg", "seed-null")
        assertEquals(PaletteEngine.fallbackPalette("seed-null"), nullResult)

        val throwingSource = object : ArtworkPixelSource {
            override suspend fun load(url: String): PixelImage? {
                throw IllegalStateException("network down")
            }
        }
        val throwingExtractor = PaletteExtractor(throwingSource)
        val throwResult = throwingExtractor.extract("https://cdn.test/throw.jpg", "seed-throw")
        assertEquals(PaletteEngine.fallbackPalette("seed-throw"), throwResult)

        // FIX-D4: AmbientBackdrop is intentionally absent; player wash is the
        // artwork 14% + gradient wash contract instead.
        val sources = allMainSourceText()
        assertFalse(sources.contains("AmbientBackdrop"), "AmbientBackdrop must not exist in main sources")
        val playerSource = mainSourceText("PlayerScreen.kt")
        assertTrue(playerSource.contains("PlayerSpec.WASH_ART_OPACITY"))
        assertTrue(playerSource.contains("PlayerSpec.playerWashStops"))
    }

    @Test
    fun F15_extractPropagatesCancellationAndDoesNotCacheFallback() {
        var loads = 0
        val goodPixel = byteArrayOf(0xF0.toByte(), 0x40, 0, 0xFF.toByte())
        val source = object : ArtworkPixelSource {
            override suspend fun load(url: String): PixelImage? {
                loads += 1
                if (loads == 1) throw CancellationException("cancelled mid-load")
                return PixelImage(1, 1, goodPixel)
            }
        }
        val extractor = PaletteExtractor(source)
        val url = "https://cdn.test/cancel.jpg"

        assertThrows(CancellationException::class.java) {
            runBlocking { extractor.extract(url, "seed-cancel") }
        }
        assertEquals(0, extractor.cache.size(), "a cancelled load must not poison the cache")
        assertEquals(1, loads)

        // A subsequent uncancelled caller performs a real load and caches the
        // real quantized palette — the in-flight entry was released on cancel.
        val result = runBlocking { extractor.extract(url, "seed-ok") }
        assertEquals(2, loads)
        val q = PaletteEngine.quantize(goodPixel, 1)!!
        assertEquals(PaletteEngine.paletteFrom(q.dominant, q.vibrant, url), result)
        assertEquals(1, extractor.cache.size())
    }
}
