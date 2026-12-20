package com.tsf.music.core.mindbeat

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.abs

/**
 * Wave 4 L4b lock tests — C33 (lyric mood reader + lazy IITB lexicon +
 * LRU-1000 lyric delta cache), ported from
 * `tests/ai/lyric_mood_locks.test.ts` and
 * `tests/wavec_c1_hindi_lexicon_locks.test.ts`.
 */
class MindbeatLyricMoodTest {
    @BeforeEach
    fun resetLexicons() {
        resetHindiLexiconForTests()
        setLyricDeltaProvider(null)
    }

    private fun resourceBytes(name: String): ByteArray {
        val stream = javaClass.classLoader.getResourceAsStream(name)
            ?: throw AssertionError("missing classpath resource $name")
        return stream.use { it.readBytes() }
    }

    private class MapLyricKV : LyricMoodKV {
        val store = mutableMapOf<String, Map<String, Double>>()
        var gets = 0
        var sets = 0
        var failGet = false
        var failSet = false

        override suspend fun get(key: String): Map<String, Double>? {
            gets += 1
            if (failGet) throw IllegalStateException("cold kv")
            return store[key]
        }

        override suspend fun set(key: String, value: Map<String, Double>) {
            sets += 1
            if (failSet) throw IllegalStateException("disk full")
            store[key] = value.toMap()
        }
    }

    // ── literal ±0.25 clamp + blend contract ─────────────────────────────

    @Test
    @DisplayName("C33: literal ±0.25 clamp on moodToValenceDelta; blend bounded and only valence moves")
    fun c33LiteralClampAndBlend() {
        val extreme = LyricMood(score = 1.0, hits = 500, words = 500, lines = 40)
        val delta = moodToValenceDelta(extreme)
        assertNotNull(delta)
        assertEquals(0.25, delta!!, 0.0)
        assertTrue(delta <= 0.25)

        val dark = LyricMood(score = -1.0, hits = 500, words = 500, lines = 40)
        assertEquals(-0.25, moodToValenceDelta(dark)!!, 0.0)
        assertEquals(0.25, LyricMoodConfig.MAX_DELTA, 0.0)

        val base = TrackFeatures(0.7, 0.4, TempoClass.MID, 0.5, FeatureSource.PRIOR)
        val out = blendLyricValence(base, 0.25)
        assertTrue(out.valence <= 0.65 + 1e-12)
        assertEquals(0.65, out.valence, 1e-12)
        val high = blendLyricValence(base.copy(valence = 0.9), 0.25)
        assertTrue(high.valence <= 1.0)
        assertEquals(1.0, high.valence, 1e-12)

        val moved = blendLyricValence(base, -0.2)
        assertEquals(base.energy, moved.energy, 0.0)
        assertEquals(base.tempoClass, moved.tempoClass)
        assertEquals(base.valence - 0.2, moved.valence, 1e-10)

        val heuristic = blendLyricValence(base, 0.1)
        assertEquals(FeatureSource.LYRIC, heuristic.source)
        assertTrue(heuristic.confidence >= LyricMoodConfig.CONFIDENCE)
        assertEquals(0.6, heuristic.confidence, 0.0)

        val dataset = base.copy(source = FeatureSource.DATASET, confidence = 0.8)
        val datasetOut = blendLyricValence(dataset, 0.15)
        assertEquals(FeatureSource.DATASET, datasetOut.source)
        assertEquals(dataset.valence + 0.15, datasetOut.valence, 1e-10)
        assertEquals(dataset.energy, datasetOut.energy, 0.0)

        assertSame(base, blendLyricValence(base, 0.0))
    }

    // ── markup stripping + chorus dedup + minHits floor ──────────────────

    @Test
    @DisplayName("C33: LRC/section/credit markup stripped; chorus dedup counts repeated lines once; <3 hits is null")
    fun c33MarkupDedupAndFloor() {
        val lines = stripLyricMarkup(
            "[00:12.34]Tum hi ho\n[00:18.90]Ab tum hi ho\n[Chorus]\n[00:25.01]Zindagi kuch toh bata",
        )
        assertEquals(listOf("Tum hi ho", "Ab tum hi ho", "Zindagi kuch toh bata"), lines)

        val credited = stripLyricMarkup(
            "[00:01.00]作词: Someone\n[00:02.00]Composer: Someone\n[00:03.00]Real lyric line",
        )
        assertEquals(listOf("Real lyric line"), credited)

        val chorus = "I love you, I need you, happy days"
        val verse = "walking down the lonely street at midnight"
        val sungThrice = listOf(verse, chorus, "$verse (reprise tail)", chorus, chorus).joinToString("\n")
        val mood = scoreLyrics(sungThrice)
        assertNotNull(mood)
        assertEquals(3, mood!!.lines)

        val neutral = scoreLyrics("the quick brown fox jumps over the lazy dog")
        assertNotNull(neutral)
        assertTrue(neutral!!.hits < LyricMoodConfig.MIN_HITS)
        assertNull(moodToValenceDelta(neutral))
        assertNull(scoreLyrics("   \n[Chorus]\n"))
    }

    // ── real lexicons + romanized/IITB/VADER tier order ──────────────────

    @Test
    @DisplayName("C33: VADER ÷4 + romanized weight 1.0 + IITB 1,816 lazy words ×0.6; hand table wins ties")
    fun c33LexiconTiersAndFixtures() {
        // Lazy IITB pre-load contract.
        assertEquals(0, hindiLexiconSize())
        assertNull(iitbScore("aadarsh"))
        assertTrue(loadHindiLexicon())
        assertEquals(1816, hindiLexiconSize())
        assertTrue(loadHindiLexicon())
        assertEquals(1816, hindiLexiconSize())
        assertTrue(hindiLexiconSize() >= 1800)

        // Literal fixtures from the baked HSWN strong band (weight 0.6).
        assertEquals(0.875 * 0.6, iitbScore("aadarsh")!!, 1e-10)
        assertEquals(-0.5 * 0.6, iitbScore("aadamkhor")!!, 1e-10)
        assertEquals(-0.75 * 0.6, iitbScore("sharminda")!!, 1e-10)
        assertEquals(0.875 * 0.6, tokenScore("aadarsh")!!, 1e-10)
        assertEquals(-0.5 * 0.6, tokenScore("aadamkhor")!!, 1e-10)
        assertEquals(0.6, IITB_WEIGHT, 0.0)
        for (w in listOf("aadarsh", "aadamkhor", "sharminda", "aananddaayak", "aart")) {
            assertNotNull(tokenScore(w), "expected IITB hit for $w")
        }
        assertNull(tokenScore("zzzznotaword"))
        assertNull(iitbScore("zzzznotaword"))

        // Hand-curated table keeps weight 1.0 and wins every tie.
        assertEquals(271, ROMANIZED_MOOD.size)
        assertTrue(ROMANIZED_MOOD["pyaar"]!! > 0.5)
        assertEquals(ROMANIZED_MOOD["pyaar"], tokenScore("pyaar"))
        assertEquals(0.9, tokenScore("pyaar")!!, 1e-12)
        assertTrue(ROMANIZED_MOOD["bewafa"]!! < -0.5)
        assertEquals(ROMANIZED_MOOD["khush"], tokenScore("khush"))
        assertEquals(ROMANIZED_MOOD["dukh"], tokenScore("dukh"))
        assertEquals(0.8, tokenScore("khush")!!, 1e-12)
        assertEquals(-0.8, tokenScore("dukh")!!, 1e-12)
        assertTrue(tokenScore("judai")!! < 0.0)
        assertEquals(ROMANIZED_MOOD["judai"], tokenScore("judai"))

        // VADER (English, ÷4) carries the fallback tier.
        assertEquals(0.8, tokenScore("love")!!, 1e-12)
        assertEquals(-0.775, tokenScore("disaster")!!, 1e-12)
        assertEquals(6082, VaderLexicon.size())
        assertTrue(tokenScore("love")!! <= 1.0)
        assertTrue(tokenScore("disaster")!! >= -1.0)
    }

    @Test
    @DisplayName("C33: strong Hindi/bright/sad lyric fixtures score, stay within ±0.25 and survive the 50KB IITB budget")
    fun c33LyricFixturesAndAssetBudget() {
        assertTrue(loadHindiLexicon())

        val lyric = "[00:12.00]aadarsh aananddaayak aadarneey\n[00:18.00]aadarsh aananddaayak"
        assertEquals(2, stripLyricMarkup(lyric).size)
        val positive = scoreLyrics(lyric)!!
        assertTrue(positive.hits >= 3)
        assertTrue(positive.score > 0.0)
        val positiveDelta = moodToValenceDelta(positive)!!
        assertTrue(positiveDelta > 0.0)
        assertTrue(positiveDelta <= 0.25)

        val dark = scoreLyrics("aadamkhor sharminda aart\naadamkhor sharminda")!!
        assertTrue(dark.hits >= 3)
        assertTrue(dark.score < 0.0)
        val darkDelta = moodToValenceDelta(dark)!!
        assertTrue(darkDelta < 0.0)
        assertTrue(darkDelta >= -0.25)

        val mixed = scoreLyrics("aadarsh aadamkhor sharminda aadarneey aart")!!
        val mixedDelta = moodToValenceDelta(mixed)!!
        assertTrue(mixedDelta >= -0.25 && mixedDelta <= 0.25)

        val sad = scoreLyrics("tanhai judai dard aansu bewafa dhoka akela andhera\njudai judai dard")
        assertNotNull(sad)
        assertTrue(sad!!.hits >= LyricMoodConfig.MIN_HITS)
        assertTrue(sad.score < 0.0)
        val bright = scoreLyrics("pyaar khushi balle balle nach masti yaari\npyaar khushi")!!
        assertTrue(bright.score > 0.0)

        // Asset budget + bake contract: every IITB score is |score| >= 0.3.
        val raw = resourceBytes("hindi_lexicon_iitb.json")
        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(raw) }
        assertTrue(gzOut.size() <= 50 * 1024, "IITB gzip is ${gzOut.size()} bytes")
        val root = Json.parseToJsonElement(raw.toString(Charsets.UTF_8)) as JsonObject
        assertTrue(root.size >= 1800)
        for ((word, element) in root) {
            val score = (element as JsonPrimitive).content.toDouble()
            if (abs(score) < 0.3 - 1e-9) {
                throw AssertionError("weak word leaked into the bake: $word = $score")
            }
        }
    }

    // ── LRU-1000 cache + kv rounding ─────────────────────────────────────

    @Test
    @DisplayName("C33: lyric delta cache is LRU-1000 with touch-on-write, plain reads, hydrate idempotence and 3dp persist")
    fun c33LruCacheAndPersistence() {
        assertEquals(1000, LyricMoodConfig.CACHE_CAP)

        // Reads do NOT refresh insertion order.
        val noReadTouch = LyricMoodCache(capacity = 2)
        assertTrue(noReadTouch.put("a", 0.1))
        assertTrue(noReadTouch.put("b", 0.2))
        assertEquals(0.1, noReadTouch.get("a")!!, 0.0)
        assertTrue(noReadTouch.put("c", 0.3))
        assertEquals(2, noReadTouch.size)
        assertNull(noReadTouch.get("a"))
        assertEquals(0.2, noReadTouch.get("b")!!, 0.0)
        assertEquals(0.3, noReadTouch.get("c")!!, 0.0)

        // Writes touch the key to the tail.
        val writeTouch = LyricMoodCache(capacity = 2)
        assertTrue(writeTouch.put("a", 0.1))
        assertTrue(writeTouch.put("b", 0.2))
        assertTrue(writeTouch.put("a", 0.15))
        assertTrue(writeTouch.put("c", 0.3))
        assertEquals(2, writeTouch.size)
        assertNull(writeTouch.get("b"))
        assertEquals(0.15, writeTouch.get("a")!!, 0.0)
        assertEquals(0.3, writeTouch.get("c")!!, 0.0)

        // Invalid writes are rejected and don't consume capacity.
        assertFalse(writeTouch.put("", 0.2))
        assertFalse(writeTouch.put("x", Double.NaN))
        assertFalse(writeTouch.put("y", Double.POSITIVE_INFINITY))
        assertEquals(2, writeTouch.size)

        // Default LRU-1000 cap: 1001st insert evicts the oldest.
        val full = LyricMoodCache()
        for (i in 0 until 1000) assertTrue(full.put("k$i", i / 10000.0))
        assertEquals(1000, full.size)
        assertTrue(full.put("k1000", 0.1000))
        assertEquals(1000, full.size)
        assertNull(full.get("k0"))
        assertNotNull(full.get("k1"))
        assertEquals(0.1000, full.get("k1000")!!, 0.0)

        // Hydrate is idempotent and persistence is a rounded full rewrite.
        val kv = MapLyricKV()
        kv.store["lyricMoodCache"] = mapOf("tum hi ho|arijit singh" to 0.125)
        val cache = LyricMoodCache(kv)
        runBlocking { cache.hydrate() }
        assertEquals(1, kv.gets)
        assertEquals(0.125, cache.get("tum hi ho|arijit singh")!!, 0.0)
        runBlocking { cache.hydrate() }
        assertEquals(1, kv.gets)

        assertTrue(loadHindiLexicon())
        assertTrue(cache.put("seed key", 0.12345))
        val expected = ((3.2 / 4.0) + (-3.1 / 4.0) + (0.875 * 0.6)) / 3.0 * 0.25
        val delta = runBlocking {
            cache.noteLyricsFetched("Tum Hi Ho!", "Arijit Singh, Mithoon", "love disaster aadarsh")
        }
        assertNotNull(delta)
        assertEquals(expected, delta!!, 1e-12)
        val key = recordingKeyOf("Tum Hi Ho!", "Arijit Singh")
        assertEquals("tum hi ho|arijit singh", key)
        assertEquals(expected, cache.get(key)!!, 1e-12)
        val persisted = kv.store["lyricMoodCache"]!!
        assertEquals(0.123, persisted["seed key"]!!, 0.0)
        assertEquals(0.046, persisted[key]!!, 0.0)
        assertEquals(1, kv.sets)

        // Invalid / below-floor lyric fetches answer null and never persist.
        assertNull(runBlocking { cache.noteLyricsFetched("", "A", "love love love") })
        assertNull(runBlocking { cache.noteLyricsFetched("Song", "", "love love love") })
        assertNull(runBlocking { cache.noteLyricsFetched("Song", "A", "") })
        assertNull(runBlocking { cache.noteLyricsFetched("Song", "A", "the quick brown fox") })
        assertEquals(1, kv.sets)
    }

    @Test
    @DisplayName("C33: lyric cache degrades gracefully when kv hydrate/load or persist throws")
    fun c33CacheFailureDegrades() {
        val kv = MapLyricKV().apply { failGet = true; failSet = true }
        val cache = LyricMoodCache(kv)
        runBlocking { cache.hydrate() }
        assertNotNull(cache.loadFailure())
        assertNotNull(loadHindiLexicon())
        val delta = runBlocking {
            cache.noteLyricsFetched("Tum Hi Ho", "Arijit Singh", "aadarsh aananddaayak aadarneey")
        }
        assertNotNull(delta)
        assertEquals(delta!!, cache.get("tum hi ho|arijit singh")!!, 1e-12)
        assertNotNull(cache.persistFailure())
        cache.resetForTests()
        assertEquals(0, cache.size)
        assertNull(cache.loadFailure())
        assertNull(cache.persistFailure())
    }
}
