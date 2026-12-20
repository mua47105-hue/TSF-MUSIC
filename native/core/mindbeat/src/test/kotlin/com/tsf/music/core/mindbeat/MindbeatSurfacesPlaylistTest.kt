package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * Wave 4 L5c lock tests — C42 AI Playlist v2 (ported from
 * `tests/ai/surfaces.test.ts` + `tests/ai/corpus.ts`) and C43 Vibe Search.
 */
class MindbeatSurfacesPlaylistTest {
    private val fixtureArtists = listOf(
        "arijit singh", "shreya ghoshal", "pritam", "jubin nautiyal",
        "diljit dosanjh", "ap dhillon", "guru randhawa", "karan aujla",
        "eminem", "linkin park", "imagine dragons", "drake",
        "nusrat fateh ali khan", "kailash kher", "the weeknd", "kishore kumar",
    )

    private fun fixtureTrack(artist: String, i: Int, extraTitle: String? = null): Track {
        val english = artist in setOf("the weeknd", "eminem", "linkin park", "imagine dragons", "drake")
        return Track(
            id = "fx-${artist.replace(Regex("\\s+"), "-")}-$i",
            title = "${artist.split(" ")[0]} Track $i${if (extraTitle != null) " $extraTitle" else ""}",
            artist = artist,
            album = "$artist Album",
            artwork = "",
            duration = (200 + (i % 5) * 10).toDouble(),
            source = TrackSource.SAAVN,
            language = if (english) "english" else "hindi",
            year = if (artist == "kishore kumar") 1985 else 2024,
        )
    }

    private val fixtures: List<Track> = fixtureArtists.flatMap { a ->
        (0 until 10).map { i -> fixtureTrack(a, i) }
    }

    private inner class FixtureCatalog : CatalogApi {
        val queries = mutableListOf<String>()
        override suspend fun search(query: String, limit: Int): List<Track> {
            queries.add(query)
            val lower = query.lowercase()
            val tokens = lower.split(Regex("\\s+")).filter { it.length > 2 }
            val scored = fixtures.map { t ->
                val hay = "${t.artist} ${t.title} ${t.album} ${t.language ?: ""} ${t.year}".lowercase()
                var s = 0
                for (w in tokens) if (hay.contains(w)) s += 2
                t to s
            }
            val hits = scored.filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
            if (hits.isNotEmpty()) {
                val byArtist = LinkedHashMap<String, MutableList<Track>>()
                for (t in hits) byArtist.getOrPut(t.artist) { mutableListOf() }.add(t)
                val out = mutableListOf<Track>()
                var i = 0
                while (out.size < limit) {
                    var added = false
                    for (arr in byArtist.values) {
                        if (i < arr.size) {
                            out.add(arr[i])
                            added = true
                            if (out.size >= limit) break
                        }
                    }
                    if (!added) break
                    i += 1
                }
                return out
            }
            val start = abs(query.length * 7) % fixtures.size
            return (fixtures.drop(start) + fixtures.take(start)).take(limit)
        }

        override suspend fun artistTracks(artist: String, limit: Int): List<Track> = emptyList()

        override suspend fun trending(limit: Int): List<Track> = emptyList()
    }

    private data class CorpusPrompt(
        val prompt: String,
        val mustNotInclude: List<String> = emptyList(),
        val mustIncludeArtists: List<String> = emptyList(),
    )

    private val promptCorpus = listOf(
        CorpusPrompt("sad but hopeful 90s Hindi for a long drive, no remixes", mustNotInclude = listOf("remix")),
        CorpusPrompt("Punjabi gym bangers", mustIncludeArtists = listOf("diljit dosanjh", "ap dhillon", "guru randhawa", "karan aujla", "sidhu moose wala")),
        CorpusPrompt("chill gaane for late night drive"),
        CorpusPrompt("Arijit Singh heartbreak hits", mustIncludeArtists = listOf("arijit singh")),
        CorpusPrompt("90s Bollywood romantic classics"),
        CorpusPrompt("Eminem angry motivation", mustIncludeArtists = listOf("eminem")),
        CorpusPrompt("wedding dance party hindi"),
        CorpusPrompt("A R Rahman soulful classics"),
        CorpusPrompt("lofi beats for padhai"),
        CorpusPrompt("sufi calm meditation"),
        CorpusPrompt("English songs like Blinding Lights"),
        CorpusPrompt("happy punjabi morning playlist"),
        CorpusPrompt("devotional morning mantras"),
        CorpusPrompt("The Weeknd late night drive"),
        CorpusPrompt("old Kishore Kumar golden era", mustIncludeArtists = listOf("kishore kumar")),
        CorpusPrompt("workout mix without sad songs", mustNotInclude = listOf("sad")),
        CorpusPrompt("romantic dinner date hindi"),
        CorpusPrompt("focus coding instrumental"),
        CorpusPrompt("bina remix party hindi", mustNotInclude = listOf("remix")),
        CorpusPrompt("sad songs for rainy day"),
    )

    // ── C42 AI Playlist v2 ─────────────────────────────────────────────

    @Test
    @DisplayName("C42: UNDERSTAND — negations first-class, Hinglish, multi-mood, languages, eras, activities")
    fun c42Understand() {
        val intent = parseIntent("sad but hopeful 90s Hindi for a long drive, no remixes")
        assertTrue(intent.negations.isNotEmpty())
        assertTrue(intent.negations.joinToString(" ").contains("remix"))
        assertTrue(intent.moods.contains("sad"))
        assertTrue(intent.moods.contains("hopeful"))
        assertTrue(intent.languages.contains("hindi"))
        assertTrue(intent.eras.contains("90s"))
        assertTrue(intent.activities.contains("commute"))
        assertNotNull(intent.energyTarget)
        assertTrue(intent.energyTarget!! in 0.05..0.95)

        val i1 = parseIntent("chill gaane for late night drive")
        assertTrue(i1.moods.contains("chill"))
        val i2 = parseIntent("gym ke liye punjabi bangers")
        assertTrue(i2.activities.contains("workout"))
        assertTrue(i2.languages.contains("punjabi"))
        val i3 = parseIntent("padhai ke liye focus gaane")
        assertTrue(i3.activities.contains("focus"))

        val two = parseIntent("sad but hopeful songs")
        assertEquals(2, two.moods.size)
        assertTrue(two.moods.containsAll(listOf("sad", "hopeful")))

        // Caps per contract: artists ≤4, moods ≤3, genres ≤3, languages ≤2, eras ≤1, activities ≤2.
        val wide = parseIntent("arijit singh shreya ghoshal pritam jubin nautiyal diljit dosanjh happy sad romantic chill punjabi hindi english tamil 90s current gym party sleep; no remixes, no cover")
        assertTrue(wide.artists.size <= 4)
        assertTrue(wide.moods.size <= 3)
        assertTrue(wide.genres.size <= 3)
        assertTrue(wide.languages.size <= 2)
        assertTrue(wide.eras.size <= 1)
        assertTrue(wide.activities.size <= 2)
        assertTrue(wide.negations.contains("remix") || wide.negations.contains("remixes"))
        assertTrue(wide.negations.contains("cover") || wide.negations.contains("covers"))
    }

    @Test
    @DisplayName("C42: HUNT bounded ≤8, CURATE negation morphology + P0 gate, ID-in/ID-out deterministic")
    fun c42HuntCurate() = runBlocking {
        val hunts = planHunts(parseIntent("Arijit Singh heartbreak hits, no remixes"))
        assertTrue(hunts.size in 2..8)
        assertTrue(hunts[0].lowercase().contains("arijit singh"))

        // P0: "no remixes" blocks singular "Remix" too (morphology-aware).
        assertTrue(negMatches("remixes", "song remix version"))
        assertTrue(negMatches("remix", "song remixes"))
        assertFalse(negMatches("remix", "song reprise"))

        // Pool scoring: negated token never survives to output.
        val remixBait = fixtures.mapIndexed { i, t ->
            if (i % 3 == 0) t.copy(id = "fx-remix-$i", title = "${t.title} Remix") else t
        }
        val catalog = object : CatalogApi {
            override suspend fun search(query: String, limit: Int): List<Track> {
                val lower = query.lowercase()
                return remixBait.filter { lower.contains(it.artist.lowercase()) }.take(limit)
            }
            override suspend fun artistTracks(artist: String, limit: Int): List<Track> = emptyList()
            override suspend fun trending(limit: Int): List<Track> = emptyList()
        }
        val result = generatePlaylistV2(catalog, "Arijit Singh sad songs, no remixes")
        assertTrue(result.tracks.isNotEmpty())
        for (t in result.tracks) {
            assertFalse(Regex("remix", RegexOption.IGNORE_CASE).containsMatchIn(t.title), "negated token survived: ${t.title}")
            assertTrue(remixBait.any { it.id == t.id }, "ID-in/ID-out violated: ${t.id}")
        }
        assertTrue(result.hunts.size <= 8)

        // Score determinism + pool output ordering
        val intent = parseIntent("arijit singh hits")
        val idx = mapOf("a" to 0, "b" to 3)
        val pool = listOf(fixtureTrack("arijit singh", 1).copy(id = "a"), fixtureTrack("diljit dosanjh", 2).copy(id = "b"))
        val s1 = scorePool(pool, intent, idx)
        val s2 = scorePool(pool, intent, idx)
        assertEquals(s1, s2)
        assertTrue(s1[0].score >= s1[1].score)
    }

    @Test
    @DisplayName("C42: POLISH safety→dedupe→artist cap 5→no 3 consecutive→energy arc; 25/18 output; variants")
    fun c42PolishAndVariants() = runBlocking {
        val catalog = FixtureCatalog()
        val result = generatePlaylistV2(catalog, "arijit singh diljit dosanjh eminem hits")
        val perArtist = HashMap<String, Int>()
        result.tracks.forEach { perArtist[it.artist] = (perArtist[it.artist] ?: 0) + 1 }
        for ((_, n) in perArtist) assertTrue(n <= 5, "artist cap 5 violated: $n")
        for (i in 2 until result.tracks.size) {
            val a = result.tracks[i - 2].artist
            val b = result.tracks[i - 1].artist
            val c = result.tracks[i].artist
            assertFalse(a == b && b == c, "3 consecutive same artist at index $i")
        }
        assertTrue(result.tracks.size <= 25)

        // Synthetic polish: cap, no triple, output 25 max, energy arc steps stay bounded.
        val items = (0 until 30).map { i ->
            PoolItem(fixtureTrack(fixtureArtists[i % fixtureArtists.size], i), 30.0 - i)
        }
        val out = polish(items, parseIntent("workout gym mix"))
        assertTrue(out.size <= 25)
        val counts = HashMap<String, Int>()
        out.forEach { counts[it.artist] = (counts[it.artist] ?: 0) + 1 }
        for ((_, n) in counts) assertTrue(n <= 5)
        for (i in 2 until out.size) {
            assertFalse(out[i].artist == out[i - 1].artist && out[i].artist == out[i - 2].artist)
        }

        // Activity arc table exact.
        assertEquals(ActivityArc(0.6, 0.85, false, false), activityArc("workout"))
        assertEquals(ActivityArc(0.4, 0.45, false, true), activityArc("focus"))
        assertEquals(ActivityArc(0.4, 0.6, true, false), activityArc(null))

        // Variants differ on regenerate (pool head rotated 3·variant).
        val a = generatePlaylistV2(FixtureCatalog(), "arijit singh hits")
        val b = generatePlaylistV2(FixtureCatalog(), "arijit singh hits", variant = 1)
        val ids = { r: GeneratedPlaylistV2 -> r.tracks.take(5).map { it.id }.joinToString(",") }
        assertFalse(ids(a) == ids(b))

        // Stage callbacks fire in order.
        val phases = mutableListOf<String>()
        generatePlaylistV2(FixtureCatalog(), "sad hindi heartbreak", onStage = { phases.add(it.phase) })
        assertEquals(listOf("understanding", "hunting", "curating", "polishing", "narrating", "done"), phases)

        // Sound-alike seed appends its artist/genre hunts.
        val seed = fixtureTrack("emiway bantai", 9).copy(artist = "Emiway Bantai", genre = "rap", language = "hindi")
        val withSeed = generatePlaylistV2(FixtureCatalog(), "sad songs", opts = GenerateOptions(soundAlikeSeed = seed))
        assertTrue(withSeed.hunts.any { it.equals("Emiway Bantai", true) })
        assertTrue(withSeed.hunts.contains("rap songs"))
    }

    @Test
    @DisplayName("C42: NARRATE name bank + 20-prompt corpus reaches ≥16 floor (TS bar ≥18)")
    fun c42Corpus() = runBlocking {
        val catalog = FixtureCatalog()
        val sad = generatePlaylistV2(catalog, "sad hindi heartbreak")
        assertTrue(Regex("(dard|aansu|heartbreak|nostalgia|bittersweet|broken strings)", RegexOption.IGNORE_CASE).containsMatchIn(sad.name), sad.name)
        assertTrue(sad.description.contains("TSF AI"))
        val gym = generatePlaylistV2(FixtureCatalog(), "punjabi gym bangers")
        assertTrue(Regex("(beast|pump|hustle|balle|nachle)", RegexOption.IGNORE_CASE).containsMatchIn(gym.name), gym.name)

        var nonEmpty = 0
        for (item in promptCorpus) {
            val result = generatePlaylistV2(FixtureCatalog(), item.prompt)
            if (result.tracks.isNotEmpty()) nonEmpty += 1
            for (banned in item.mustNotInclude) {
                for (t in result.tracks) {
                    assertFalse("${t.title} ${t.album}".lowercase().contains(banned.lowercase()), "banned '$banned' in ${item.prompt}")
                }
            }
            if (item.mustIncludeArtists.isNotEmpty() && result.tracks.isNotEmpty()) {
                val artists = result.tracks.map { it.artist.lowercase() }.toSet()
                val hit = item.mustIncludeArtists.any { artists.contains(it) }
                assertTrue(hit || result.tracks.size < 5, "expected artist for ${item.prompt}")
            }
        }
        assertTrue(nonEmpty >= 16, "corpus only yielded $nonEmpty / 20")
        assertTrue(nonEmpty >= 18, "TS bar requires ≥18 / 20, got $nonEmpty")
    }

    // ── C43 Vibe Search ────────────────────────────────────────────────

    @Test
    @DisplayName("C43: vibe search fuzzy mood ≤1 edit ≥3 chars, songs like shortcut, negation synonym")
    fun c43VibeSearchBasics() = runBlocking {
        assertEquals("sad", fuzzyMood("sahd"))
        assertNull(fuzzyMood("ah"))
        assertTrue(editDistance("sahd", "sad") <= 1)
        assertEquals("sad", fuzzyMood("saad"))

        val catalog = FixtureCatalog()
        val typo = vibeSearch(catalog, "sahd songs")
        assertTrue(typo.intent.moods.contains("sad"))
        assertTrue(typo.tracks.isNotEmpty())

        val like = vibeSearch(FixtureCatalog(), "songs like kun faya kun")
        assertNotNull(like.shortcut)
        assertTrue(like.shortcut!!.query.contains("kun faya kun"))
        assertTrue(like.shortcut.label.startsWith("More like"))

        val likeAlt = vibeSearch(FixtureCatalog(), "kun faya kun jaise gaane")
        assertNotNull(likeAlt.shortcut)
        assertTrue(likeAlt.shortcut!!.query.contains("kun faya kun"))

        // "no bollywood" blocks hindi via synonym expansion even when another language is requested.
        val noBolly = parseIntent("english songs, no bollywood")
        assertTrue(noBolly.languages.contains("english"))
        assertFalse(noBolly.languages.contains("hindi"))
        assertTrue(noBolly.negations.contains("hindi"))
        val onlyBlocked = parseIntent("no bollywood songs")
        assertFalse(onlyBlocked.languages.contains("hindi"))

        val two = parseIntent("sad but hopeful")
        assertEquals(2, two.moods.size)
        assertTrue(two.moods.size <= 4)
    }

    @Test
    @DisplayName("C43: vibe search ≤4 queries, ranked by intent fit, dedup by id")
    fun c43VibeQueriesAndRanking() = runBlocking {
        val observed = mutableListOf<Pair<String, Int>>()
        val catalog = object : CatalogApi {
            override suspend fun search(query: String, limit: Int): List<Track> {
                observed.add(query to limit)
                return listOf(
                    fixtureTrack("arijit singh", 0).copy(id = "shared"),
                    fixtureTrack("eminem", 1).copy(id = "energetic-${observed.size}"),
                ).take(limit)
            }
            override suspend fun artistTracks(artist: String, limit: Int): List<Track> = emptyList()
            override suspend fun trending(limit: Int): List<Track> = emptyList()
        }
        val res = vibeSearch(catalog, "arijit singh happy hindi songs", limit = 10)
        assertTrue(observed.size <= 4, "issued ${observed.size} queries")
        assertTrue(observed.isNotEmpty())
        // 80% limit per query (ceil(10 * 0.8) = 8)
        assertTrue(observed.all { it.second == 8 })
        // Dedup by id across query results.
        assertEquals(res.tracks.size, res.tracks.map { it.id }.distinct().size)
        // Artist match gets +6 — the arijit row outranks the unknown energetic row.
        if (res.tracks.size > 1) {
            assertEquals("shared", res.tracks[0].id)
        }
        // max 4 queries even with artist list + moods + shortcut
        observed.clear()
        vibeSearch(catalog, "\"Arijit Singh\" \"Diljit Dosanjh\" happy sad songs like something")
        assertTrue(observed.size <= 4)
    }
}
