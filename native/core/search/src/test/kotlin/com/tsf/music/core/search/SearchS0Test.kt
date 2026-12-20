package com.tsf.music.core.search

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Wave 3 S0 lock tests — B1–B8 against the shipped TS fixtures
 * (`tests/ai/search_plan.test.ts`, `tests/ai/search_lexicon.test.ts`).
 */
class SearchS0Test {
    private val artists = listOf(
        "arijit singh", "shreya ghoshal", "sonu nigam", "kishore kumar",
        "atif aslam", "pritam", "ar rahman", "jubin nautiyal", "badshah",
        "diljit dosanjh", "ap dhillon", "karan aujla",
    )
    private val vibes = listOf(
        "happy", "euphoric", "sad", "melancholic", "romantic", "chill", "party",
        "workout", "focus", "sleep", "angry", "devotional", "hopeful",
        "bollywood", "punjabi", "pop", "rap", "hip-hop", "lofi", "edm",
        "electronic", "rock", "metal", "sufi", "qawwali", "ghazal", "classical",
        "instrumental", "retro", "indie", "kpop", "bhajan", "romantic", "workout",
    )

    @BeforeEach
    fun setUp() {
        registerArtistLexicon(artists)
        registerVibeVocab(vibes)
        buildLexicon(
            listOf(artists, vibes, listOf("kun faya kun", "tum hi ho bandhu")),
            listOf("arijit singh tum hi ho", "hum tere bin ab reh nahi sakte"),
        )
    }

    @Test
    @DisplayName("B1: normalize folds NFC/lower/diacritics/punctuation/whitespace; Devanagari untouched")
    fun b1Normalize() {
        assertEquals("tum hi-ho", normalizeQuery("  Tum   Hi--Ho!  "))
        assertEquals("kun faya kun", normalizeQuery("Kun Faya Kun…"))
        assertEquals("apna bana le from bhediya", normalizeQuery("Apna Bana Le (From \"Bhediya\")"))
        assertEquals("cafe", normalizeQuery("Café"))
        assertEquals("don't stop", normalizeQuery("  Don't   stop  "))
        // Devanagari code points pass through untouched
        val p = planSearch("तुम ही हो")
        assertEquals("तुम ही हो", p.normalized)
        assertEquals(3, p.tokens.size)
    }

    @Test
    @DisplayName("B2: Hinglish folds kyun nahi/gaane/pyar and bounded map")
    fun b2HinglishFolds() {
        assertEquals(listOf("kyu", "nahi"), normalizeTokens("kyun nahi"))
        assertEquals(listOf("gaana"), normalizeTokens("gaane"))
        assertEquals(listOf("pyaar"), normalizeTokens("pyar"))
        assertEquals(listOf("nahi"), normalizeTokens("naheen"))
        assertEquals(listOf("hu"), normalizeTokens("hoon"))
        assertEquals(listOf("tum"), normalizeTokens("thum"))
        assertEquals(listOf("faya"), normalizeTokens("faaya"))
        assertEquals(listOf("song"), normalizeTokens("songs"))
    }

    @Test
    @DisplayName("B3: TYPE_WORDS and CONNECTOR_WORDS exact sets; connectors stripped from title side")
    fun b3TypeAndConnectorWords() {
        assertEquals(
            setOf("song", "songs", "gaana", "gaane", "track", "video", "mp3", "mp4", "download", "audio", "lyrics", "lyric"),
            TYPE_WORDS,
        )
        assertEquals(
            setOf("of", "by", "from", "ka", "ki", "ke", "se", "and", "with", "feat", "ft", "saath", "the", "a", "an"),
            CONNECTOR_WORDS,
        )
        val p = planSearch("tu chaiye of atif aslam")
        assertEquals("artist_title", p.kind)
        assertEquals(listOf("tu", "chaiye"), p.titleTokens)
        assertEquals(listOf("of"), p.connectorTokens)
        assertEquals(listOf("atif aslam"), p.artistTokens)
        // kept in raw/normalized
        assertTrue(p.normalized.contains("of"))
    }

    @Test
    @DisplayName("B4: classifier ordered rules; single real word entity_title; artist boundary")
    fun b4Classifier() {
        assertEquals("entity_title", planSearch("tum hi ho").kind)
        assertEquals("entity_artist", planSearch("arijit singh").kind)
        assertEquals("entity_artist", planSearch("pritam").kind)
        // single real word not in artist lexicon is entity_title (never browse)
        assertEquals("entity_title", planSearch("arijit").kind)
        val p = planSearch("apna bana le arijit singh")
        assertEquals("artist_title", p.kind)
        assertTrue(p.artistTokens.joinToString(" ").contains("arijit singh"))
        assertTrue(p.titleTokens.joinToString(" ").contains("apna"))

        val lyric = planSearch("hum tere bin ab reh nahi sakte")
        assertEquals("lyric_fragment", lyric.kind)
        assertTrue(lyric.windows.size in 1..2)
        assertEquals("lyric_fragment", planSearch("\"meri aashiqui ab tum hi ho\"").kind)
        assertEquals("vibe", planSearch("sad songs").kind)
        assertEquals("vibe", planSearch("chill punjabi").kind)
        assertEquals("browse", planSearch("").kind)
        assertEquals("browse", planSearch("a").kind)
        assertEquals("entity_title", planSearch("mashooqa").kind)
        assertEquals("entity_title", planSearch("kesariya").kind)
        // word-boundary guarded: badshah != badshaholic
        assertEquals("entity_artist", planSearch("badshah").kind)
        assertEquals("entity_title", planSearch("badshaholic").kind)
    }

    @Test
    @DisplayName("B5: orthographic variants ≤2, title kinds ≤4 tokens, symmetric, known titles none")
    fun b5OrthoVariants() {
        val p = planSearch("tu chaiye")
        assertEquals("entity_title", p.kind)
        assertTrue(p.variants.contains("tu chahiye"))
        assertTrue(p.variants.size <= 2)
        assertTrue(planSearch("tu chahiye").variants.contains("tu chaiye"))
        assertEquals(emptyList<String>(), planSearch("kesariya").variants)
        // >4 title tokens => none
        assertEquals(emptyList<String>(), planSearch("one two three four chaiye").variants)
        // non-title kinds => none
        assertEquals(emptyList<String>(), planSearch("sad songs").variants)
        assertEquals(emptyList<String>(), planSearch("arijit singh").variants)
    }

    @Test
    @DisplayName("B6: lyric windows ≤2 non-overlap, idf scoring and mid-phrase bias")
    fun b6LyricWindows() {
        val p = planSearch("hum tere bin ab reh nahi sakte")
        assertEquals("lyric_fragment", p.kind)
        assertTrue(p.windows.isNotEmpty())
        assertTrue(p.windows.size <= 2)
        assertTrue(p.windows.joinToString(" | ").contains("bin"))
        // Non-overlapping 3-gram start positions cannot overlap
        val starts = p.windows.map { w ->
            val parts = w.split(" ")
            var at = -1
            for (i in 0..(p.tokens.size - parts.size)) {
                if (p.tokens.subList(i, i + parts.size) == parts) { at = i; break }
            }
            at
        }
        assertTrue(starts.all { it >= 0 })
        if (starts.size == 2) assertTrue(kotlin.math.abs(starts[0] - starts[1]) >= 3)
        // idfish rarity ordering: long distinctive token outranks type word / short
        assertEquals(0.1, idfish("song"))
        assertEquals(0.4, idfish("ab"))
        assertEquals(1.0, idfish("bin"))
        assertEquals(1.6, idfish("nahi"))
        assertTrue(idfish("kesariya") > 1.6)
    }

    @Test
    @DisplayName("B7: SymSpell deletes ≤2 edits, cap 5000, phrase+words ≥3, curated 2/recent 5")
    fun b7LexiconBuild() {
        assertEquals(2, MAX_EDIT)
        assertEquals(5000, MAX_TERMS)
        assertEquals("searchLexicon", SNAPSHOT_KEY)
        val vocab = listOf(
            "arijit singh", "shreya ghoshal", "pritam", "ap dhillon", "diljit dosanjh",
            "badshah", "karan aujla", "sonu nigam", "jubin nautiyal", "ar rahman",
            "kun faya kun", "tum hi ho", "apna bana le", "rockstar", "sadda haq",
            "nadaan parindey", "kun", "faya", "agar tum saath ho", "channa mereya",
        )
        buildLexicon(listOf(vocab), listOf("arijit singh songs", "kun faya kun lyrics"))
        assertTrue(lexiconReady())
        assertTrue(lexiconSize() > 0)
        // whole phrase + words ≥3 indexed: "arjit"→"arijit", "fya"→"faya"
        assertEquals("arijit", correctToken("arjit"))
        assertEquals("faya", correctToken("fya"))
        assertEquals("faya", correctToken("faaya"))
        // <=2-char strings are not shrunk: "ab" never corrects, short skipped
        assertNull(correctToken("ab"))
        // cap: 5000 unique terms max; extra additions beyond cap are rejected
        val many = (0 until 5005).map { "w${it.toString().padStart(4, '0')}" }
        buildLexicon(listOf(many))
        assertEquals(5000, lexiconSize())
    }

    @Test
    @DisplayName("B8: corrections, known/unknown guards, recents outrank curated, tie-break, snapshot <40ms, feed + <1ms lookup")
    fun b8LexiconCorrections() {
        val vocab = listOf(
            "arijit singh", "shreya ghoshal", "pritam", "ap dhillon", "diljit dosanjh",
            "badshah", "karan aujla", "sonu nigam", "jubin nautiyal", "ar rahman",
            "kun", "faya", "cat",
        )
        buildLexicon(listOf(vocab), listOf("arijit singh songs", "bat"))
        assertEquals("arijit", correctToken("arjit"))
        assertEquals("faya", correctToken("fya"))
        assertEquals("faya", correctToken("faaya"))
        assertEquals("dosanjh", correctToken("dosanjaa"))
        assertNull(correctToken("xqzzkqm"))
        assertNull(correctToken("pritam"))
        assertNull(correctToken("arijit"))
        assertNull(correctToken("ab"))
        assertNull(correctToken("qzk"))
        assertEquals("kun", correctToken("kann"))
        // recents (freq 5) outrank curated (freq 2): "kat" distance 1 to both cat and bat
        assertEquals("bat", correctToken("kat"))

        // plan corrections integration (never auto-applied)
        val p = planSearch("arjit sing tum hi ho")
        assertTrue(p.corrections.any { it.from == "arjit" && it.to == "arijit" })
        assertEquals("arjit sing tum hi ho", p.raw)
        assertNotNull(correctedQuery(p))
        assertTrue(correctedQuery(p)!!.contains("arijit"))
        assertTrue(planSearch("kun fya kun").corrections.any { it.to == "faya" })

        // snapshot roundtrip <40ms + corrupt rejected
        val snap = snapshotLexicon()
        val probe = correctToken("arjit")
        val t0 = System.nanoTime()
        assertTrue(restoreLexicon(snap))
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertTrue(elapsedMs < 40.0, "restore took $elapsedMs ms")
        assertEquals(probe, correctToken("arjit"))
        assertFalse(restoreLexicon("{not json"))
        assertFalse(restoreLexicon("{\"v\":99}"))

        // LRU feeder learns
        buildLexicon(listOf(vocab), listOf("arijit singh songs", "kun faya kun lyrics"))
        val before = lexiconSize()
        feedLexicon(listOf("Kesariya", "Kesariya", "Brahmastra"))
        assertTrue(lexiconSize() > before)
        assertNull(correctToken("kesariya"))
        assertEquals("kesariya", correctToken("kesariyaa"))

        // lookup budget: 100 corrections average <1ms each
        val misses = listOf("arjitt", "arijitt", "pritamm", "shreyaa", "kunnn", "qzkkm")
        repeat(50) { correctToken(misses[it % misses.size]) } // warm up JIT
        val s0 = System.nanoTime()
        repeat(100) { i -> correctToken(misses[i % misses.size]) }
        val avgMs = (System.nanoTime() - s0) / 1_000_000.0 / 100.0
        assertTrue(avgMs < 1.0, "avg lookup took $avgMs ms")
    }
}
