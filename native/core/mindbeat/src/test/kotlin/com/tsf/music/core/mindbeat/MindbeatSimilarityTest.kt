package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.pow

/**
 * Wave 4 L4b lock tests — C34 (tag-overlap sound-alike + bounded pool +
 * reconcile-before-rank + 7-day cache + v5.3 E4M3 quantized cosine),
 * ported from `tests/ai/similarity_locks.test.ts`,
 * `tests/wave_v530_spotify_re_locks.test.ts` (BAR 5), and the facade
 * pool/cache behavior in `src/ai/mindbeat.ts`.
 */
class MindbeatSimilarityTest {
    private val dayMs = 86_400_000L

    @BeforeEach
    fun resetFeatureTable() {
        resetFeatureTableForTests()
        setLyricDeltaProvider(null)
    }

    private fun track(
        id: String,
        title: String = "Song $id",
        artist: String = "Artist A",
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 30.0,
        source = TrackSource.SAAVN,
    )

    private fun tags(
        artist: String = "artist a",
        mood: String = "upbeat",
        genre: String? = null,
        language: String? = null,
        era: String? = null,
    ): TagVector = TagVector(
        artist = artist,
        genre = genre,
        language = language,
        era = era,
        mood = mood,
    )

    // ── tag vectors + shared dims ────────────────────────────────────────

    @Test
    @DisplayName("C34: primary artist normalization, tag vector reads five dims, sharedDims reports exact intersection")
    fun c34TagVectorsAndSharedDims() {
        assertEquals("arijit singh", primaryArtistOf("Arijit Singh, Tulsi Kumar"))
        assertEquals("diljit dosanjh", primaryArtistOf("  Diljit   Dosanjh "))
        assertEquals("a", primaryArtistOf("A & B"))
        assertEquals("", primaryArtistOf(null))

        val v = tagVectorOf(
            track("x").copy(genre = "Bollywood", language = "hindi", year = 2019),
        )
        assertEquals("artist a", v.artist)
        assertEquals("bollywood", v.genre)
        assertEquals("hindi", v.language)
        assertEquals("2010s", v.era)
        assertEquals("balanced", v.mood)

        val empties = tagVectorOf(track("y").copy(genre = "  ", language = "", year = 0))
        assertNull(empties.genre)
        assertNull(empties.language)
        assertNull(empties.era)

        assertEquals("pre80s", eraOf(1975))
        assertEquals("80s", eraOf(1985))
        assertEquals("90s", eraOf(1995))
        assertEquals("2000s", eraOf(2005))
        assertEquals("2010s", eraOf(2019))
        assertEquals("current", eraOf(2020))

        val dims = sharedDims(
            tags(artist = "a", genre = "g", language = "hindi", era = "current", mood = "m"),
            tags(artist = "a", genre = "g", language = "punjabi", era = "90s", mood = "m"),
        )
        assertEquals(listOf(TagDim.ARTIST, TagDim.GENRE, TagDim.MOOD), dims)
        assertEquals(listOf("artist", "genre", "mood"), dims.map { it.wire })
    }

    // ── ranker truth condition + weights + caps ──────────────────────────

    @Test
    @DisplayName("C34: rankSoundAlike requires ≥2 shared dims, down-weights artist 0.3, caps per artist 2, deterministic")
    fun c34RankingTruthConditionWeightAndCap() {
        val seed = tags(
            artist = "arijit singh",
            genre = "bollywood",
            language = "hindi",
            era = "current",
            mood = "melancholy",
        )

        val pool = listOf(
            SoundAlikeCandidate(
                track = track("1", artist = "someone else"),
                tags = tags(artist = "someone else", genre = "sufi", language = "hindi", era = "current", mood = "brooding"),
            ),
            SoundAlikeCandidate(
                track = track("15", artist = "someone else"),
                tags = tags(artist = "someone else", genre = "sufi", language = "punjabi", era = "90s", mood = "melancholy"),
            ),
            SoundAlikeCandidate(
                track = track("2", artist = "someone else"),
                tags = tags(artist = "someone else", genre = "sufi", language = "punjabi", era = "90s", mood = "euphoric"),
            ),
        )
        val picks = rankSoundAlike(seed, pool, 5)
        assertEquals(listOf("1"), picks.map { it.track.id })
        assertTrue(picks[0].dims.size >= SimilarityConfig.MIN_SHARED_TAGS)
        assertEquals(2.0, picks[0].score, 1e-12)
        assertEquals(listOf(TagDim.LANGUAGE, TagDim.ERA), picks[0].dims)

        // Same-artist-only clone is ineligible (artist weight 0.3 < 2-dim gate).
        val clone = SoundAlikeCandidate(
            track = track("clone", artist = "Arijit Singh, someone"),
            tags = tags(
                artist = "arijit singh",
                genre = "sufi",
                language = "punjabi",
                era = "90s",
                mood = "euphoric",
            ),
        )
        val real = SoundAlikeCandidate(
            track = track("real", artist = "Other Artist"),
            tags = tags(
                artist = "other",
                genre = "bollywood",
                language = "hindi",
                era = "2050s",
                mood = "melancholy",
            ),
        )
        assertEquals("real", rankSoundAlike(seed, listOf(clone, real), 5)[0].track.id)

        // Explicit 0.3 artist weight: artist+genre (1.3) loses to genre+language (2.0).
        val sameArtist = SoundAlikeCandidate(
            track = track("same", artist = "Arijit Singh"),
            tags = tags(
                artist = "arijit singh",
                genre = "bollywood",
                language = "punjabi",
                era = "90s",
                mood = "euphoric",
            ),
        )
        val otherArtist = SoundAlikeCandidate(
            track = track("other", artist = "Other Artist"),
            tags = tags(
                artist = "other",
                genre = "bollywood",
                language = "hindi",
                era = "90s",
                mood = "euphoric",
            ),
        )
        val weighted = rankSoundAlike(seed, listOf(sameArtist, otherArtist), 5)
        assertEquals(listOf("other", "same"), weighted.map { it.track.id })
        assertEquals(2.0, weighted.first { it.track.id == "other" }.score, 1e-12)
        assertEquals(1.3, weighted.first { it.track.id == "same" }.score, 1e-12)

        // Per-artist cap 2.
        val capPool = (1..4).map { i ->
            SoundAlikeCandidate(
                track = track("same-$i", artist = "Arijit Singh"),
                tags = tags(artist = "arijit singh", genre = "bollywood", language = "hindi"),
            )
        }
        assertEquals(2, SimilarityConfig.PER_ARTIST_CAP)
        val capped = rankSoundAlike(seed, capPool, 10)
        assertEquals(2, capped.size)
        assertEquals(listOf("same-1", "same-2"), capped.map { it.track.id })

        // Determinism: same pool + seed → same order, twice.
        val repeatPool = (1..6).map { i ->
            SoundAlikeCandidate(
                track = track("t-$i", artist = "Artist ${i % 3}"),
                tags = tags(
                    artist = "artist ${i % 3}",
                    genre = "bollywood",
                    language = "hindi",
                    mood = "melancholy",
                ),
            )
        }
        val a = rankSoundAlike(seed, repeatPool, 6).map { it.track.id }
        val b = rankSoundAlike(seed, repeatPool, 6).map { it.track.id }
        assertEquals(a, b)
        assertEquals(listOf("t-1", "t-2", "t-3", "t-4", "t-5", "t-6"), a)

        assertTrue(rankSoundAlike(seed, emptyList(), 5).isEmpty())
        assertTrue(rankSoundAlike(seed, pool, 0).isEmpty())
    }

    // ── E4M3 quantization law ────────────────────────────────────────────

    @Test
    @DisplayName("C34: E4M3 literal codes, dequantize grid, all-256 grid law, nearest off-grid 0.8→0x35→0.8125 and 0.72→0x34→0.75")
    fun c34E4M3CodesAndGridLaw() {
        assertEquals(0x00, quantizeE4M3(0.0))
        assertEquals(0x38, quantizeE4M3(1.0))
        assertEquals(0x30, quantizeE4M3(0.5))
        assertEquals(0x28, quantizeE4M3(0.25))
        assertEquals(0xb8, quantizeE4M3(-1.0))
        assertEquals(0x7e, quantizeE4M3(448.0))
        assertEquals(0x7f, quantizeE4M3(1000.0))
        assertEquals(0x80, quantizeE4M3(-0.0))
        assertEquals(0xff, quantizeE4M3(-1000.0))

        assertEquals(0.0, dequantizeE4M3(0), 0.0)
        assertEquals(1.0, dequantizeE4M3(0x38), 0.0)
        assertEquals(0.5, dequantizeE4M3(0x30), 0.0)
        assertEquals(448.0, dequantizeE4M3(0x7e), 0.0)
        assertEquals(480.0, dequantizeE4M3(0x7f), 0.0)
        assertEquals(2.0.pow(-9.0), dequantizeE4M3(0x01), 1e-15)
        assertEquals(-1.0, dequantizeE4M3(0xb8), 0.0)
        assertEquals(-480.0, dequantizeE4M3(0xff), 0.0)

        for (code in 0 until 256) {
            assertEquals(code, quantizeE4M3(dequantizeE4M3(code)), "grid law failed at code $code")
        }
        for (v in listOf(0.0, 0.125, 0.25, 0.375, 0.5, 0.625, 0.75, 0.875, 1.0)) {
            assertEquals(v, dequantizeE4M3(quantizeE4M3(v)), 1e-12)
        }

        assertEquals(0x35, quantizeE4M3(0.8))
        assertEquals(0.8125, dequantizeE4M3(0x35), 0.0)
        assertEquals(0x34, quantizeE4M3(0.72))
        assertEquals(0.75, dequantizeE4M3(0x34), 0.0)
    }

    // ── quantized vector + cosine + tie-break ────────────────────────────

    @Test
    @DisplayName("C34: six-dim vector [e,v,d,a,s,i], missing/non-finite null, cosine exact values and cosine tie-break toward seed")
    fun c34QuantizedVectorCosineAndTieBreak() {
        assertNull(quantizedFeatureVector(e = 0.5, v = 0.5, d = 0.5))
        assertNull(quantizedFeatureVector(e = 0.5, v = 0.5, d = 0.5, a = 0.5, s = 0.5))
        assertNull(quantizedFeatureVector())
        assertNull(
            quantizedFeatureVector(
                e = Double.NaN,
                v = 0.5,
                d = 0.5,
                a = 0.5,
                s = 0.5,
                i = 0.5,
            ),
        )
        assertNull(
            quantizedFeatureVector(
                e = 0.5,
                v = Double.POSITIVE_INFINITY,
                d = 0.5,
                a = 0.5,
                s = 0.5,
                i = 0.5,
            ),
        )
        assertNull(quantizedFeatureVector(baked = null))
        assertNull(quantizedFeatureVector(baked = BakedFeatures(e = 0.5, v = 0.5, d = 0.5)))
        assertEquals(
            listOf(0x38, 0x30, 0x28, 0x00, 0x38, 0x30),
            quantizedFeatureVector(
                baked = BakedFeatures(
                    e = 1.0,
                    v = 0.5,
                    d = 0.25,
                    a = 0.0,
                    s = 1.0,
                    i = 0.5,
                ),
            ),
        )
        assertEquals(
            listOf(0x38, 0x30, 0x28, 0x00, 0x38, 0x30),
            quantizedFeatureVector(
                e = 1.0,
                v = 0.5,
                d = 0.25,
                a = 0.0,
                s = 1.0,
                i = 0.5,
            ),
        )

        val v = quantizedFeatureVector(
            e = 0.8,
            v = 0.4,
            d = 0.6,
            a = 0.2,
            s = 0.1,
            i = 0.05,
        )!!
        assertEquals(1.0, quantizedCosine(v, v), 1e-12)
        val x = listOf(quantizeE4M3(1.0), quantizeE4M3(0.0), 0, 0, 0, 0)
        val y = listOf(quantizeE4M3(0.0), quantizeE4M3(1.0), 0, 0, 0, 0)
        assertEquals(0.0, quantizedCosine(x, y), 0.0)
        assertEquals(
            -1.0,
            quantizedCosine(
                listOf(0x38, 0, 0, 0, 0, 0),
                listOf(0xb8, 0, 0, 0, 0, 0),
            ),
            1e-12,
        )
        val zeros = List(6) { 0 }
        assertEquals(0.0, quantizedCosine(zeros, v), 0.0)
        assertEquals(0.0, quantizedCosine(emptyList(), emptyList()), 0.0)
        assertEquals(0.0, quantizedCosine(listOf(0x38), v), 0.0)

        val seed = quantizedFeatureVector(e = 0.8, v = 0.6, d = 0.7, a = 0.1, s = 0.05, i = 0.02)!!
        val near = quantizedFeatureVector(e = 0.78, v = 0.62, d = 0.68, a = 0.12, s = 0.06, i = 0.03)!!
        val far = quantizedFeatureVector(e = 0.1, v = 0.1, d = 0.1, a = 0.9, s = 0.8, i = 0.95)!!
        assertTrue(quantizedCosine(seed, near) > quantizedCosine(seed, far))

        // v5.3 BAR 5 — equal tag-score tie flips toward the seed's feature space.
        val baseGenre = "indie"
        val seedTags = tags(
            artist = "seedartist",
            genre = baseGenre,
            language = "hindi",
            era = "current",
            mood = "calm",
        )
        fun candidate(id: String, artist: String, qvec: List<Int>?): SoundAlikeCandidate =
            SoundAlikeCandidate(
                track = track(id, title = "T $id", artist = artist).copy(album = "x"),
                tags = tags(
                    artist = artist,
                    genre = baseGenre,
                    language = "hindi",
                    era = "current",
                    mood = "calm",
                ),
                qvec = qvec,
            )
        val seedQ = quantizedFeatureVector(e = 0.8, v = 0.6, d = 0.7, a = 0.1, s = 0.05, i = 0.02)!!
        val nearQ = quantizedFeatureVector(e = 0.78, v = 0.62, d = 0.68, a = 0.12, s = 0.06, i = 0.03)!!
        val farQ = quantizedFeatureVector(e = 0.1, v = 0.1, d = 0.1, a = 0.9, s = 0.8, i = 0.95)!!
        val nearCand = candidate("zz-near", "nearartist", nearQ)
        val farCand = candidate("aa-far", "farartist", farQ)

        val picks = rankSoundAlike(seedTags, listOf(farCand, nearCand), 2, seedQ)
        assertEquals(2, picks.size)
        assertEquals(listOf("zz-near", "aa-far"), picks.map { it.track.id })

        // WITHOUT qvecs the v5.2.1 id order stands byte-identically.
        val legacy = rankSoundAlike(seedTags, listOf(farCand, nearCand), 2)
        assertEquals(listOf("aa-far", "zz-near"), legacy.map { it.track.id })
        val missingQ = rankSoundAlike(
            seedTags,
            listOf(candidate("zz-near", "nearartist", null), candidate("aa-far", "farartist", null)),
            2,
            seedQ,
        )
        assertEquals(listOf("aa-far", "zz-near"), missingQ.map { it.track.id })
        val partialQ = rankSoundAlike(
            seedTags,
            listOf(candidate("zz-near", "nearartist", null), farCand),
            2,
            seedQ,
        )
        assertEquals(listOf("aa-far", "zz-near"), partialQ.map { it.track.id })
    }

    // ── pool assembly 30 + 4×16 + 40, cap 120 ────────────────────────────

    @Test
    @DisplayName("C34: pool sources seed artist 30 → up to 4×16 neighborhood until 60 → genre 40, dedupe and cap 120")
    fun c34PoolAssemblyAndCap() {
        val seed = track("seed-1", title = "Seed Song", artist = "Seed Artist, Other")
            .copy(genre = "Bollywood", saavnId = "42")

        val artistCalls = mutableListOf<Pair<String, Int>>()
        val searchCalls = mutableListOf<Pair<String, Int>>()
        val seedRows = listOf(
            seed,
            track("saavn-42"),
            track("s-0"),
            track("s-0"), // duplicate id
        ) + (0 until 30).map { track("s-$it") }
        val neighbor1 = listOf(track("s-0")) + (0 until 16).map { track("n1-$it") }
        val neighbor2 = (0 until 16).map { track("n2-$it") }
        val genreRows = listOf(track("n1-0")) + (0 until 40).map { track("g-$it") }
        val rowsByArtist = mapOf(
            "Seed Artist" to seedRows,
            "Neighbor 1" to neighbor1,
            "Neighbor 2" to neighbor2,
        )
        val topNames = listOf("Neighbor 1", "Neighbor 2", "Neighbor 3", "Neighbor 4", "Neighbor 5", "Neighbor 6")
        val catalog = SoundAlikeCatalog(
            artistTracks = { artist, limit ->
                artistCalls.add(artist to limit)
                rowsByArtist[artist] ?: emptyList()
            },
            search = { query, limit ->
                searchCalls.add(query to limit)
                genreRows
            },
        )
        val pool = runBlocking { buildSoundAlikePool(seed, catalog, topNames) }
        assertEquals(102, pool.size)
        assertEquals(pool.size, pool.map { it.id }.toSet().size)
        assertFalse(pool.any { it.id == "seed-1" })
        assertFalse(pool.any { it.id == "saavn-42" })
        assertEquals(1, pool.count { it.id == "s-0" })
        assertEquals(1, pool.count { it.id == "n1-0" })
        assertEquals(
            listOf("Seed Artist" to 30, "Neighbor 1" to 16, "Neighbor 2" to 16),
            artistCalls,
        )
        assertEquals(listOf("Bollywood songs" to 40), searchCalls)

        // Neighborhood is capped at four artists even when still below poolMin.
        val fourCalls = mutableListOf<Pair<String, Int>>()
        val smallCatalog = SoundAlikeCatalog(
            artistTracks = { artist, limit ->
                fourCalls.add(artist to limit)
                if (artist == "Seed Artist") {
                    (0 until 30).map { track("s-$it") }
                } else {
                    (0 until 4).map { track("$artist-$it") }
                }
            },
            search = { query, limit ->
                searchCalls.add(query to limit)
                (0 until 40).map { track("g-$it") }
            },
        )
        val fourPool = runBlocking {
            buildSoundAlikePool(seed, smallCatalog, listOf("A", "B", "C", "D", "E", "F"))
        }
        assertEquals(86, fourPool.size)
        assertEquals(
            listOf(
                "Seed Artist" to 30,
                "A" to 16,
                "B" to 16,
                "C" to 16,
                "D" to 16,
            ),
            fourCalls,
        )

        // HARD poolMax 120 backstop: excess seed rows are truncated and later stages skip.
        val capCalls = mutableListOf<Pair<String, Int>>()
        val capSearch = mutableListOf<Pair<String, Int>>()
        val capCatalog = SoundAlikeCatalog(
            artistTracks = { artist, limit ->
                capCalls.add(artist to limit)
                (0 until 200).map { track("bulk-$it") }
            },
            search = { query, limit ->
                capSearch.add(query to limit)
                emptyList()
            },
        )
        val cappedPool = runBlocking {
            buildSoundAlikePool(seed, capCatalog, listOf("Neighbor 1", "Neighbor 2"))
        }
        assertEquals(120, cappedPool.size)
        assertEquals(listOf("Seed Artist" to 30), capCalls)
        assertTrue(capSearch.isEmpty())

        assertEquals("tum hi ho|arijit singh", soundAlikeSeedKey(track("id-1", title = "Tum Hi Ho!", artist = "Arijit Singh, Mithoon")))
        assertEquals("id-empty-title", soundAlikeSeedKey(track("id-empty-title", title = "", artist = "Arijit Singh")))
        assertEquals("id-empty-artist", soundAlikeSeedKey(track("id-empty-artist", title = "Tum Hi Ho", artist = "")))
    }

    // ── recording reconciliation guards ──────────────────────────────────

    @Test
    @DisplayName("C34: reconcile preserves order, collapses attribution/nested-credit variants, guards singletons and twin play counts")
    fun c34ReconcileGuards() {
        val rows = listOf(
            track("r1", title = "Tum Hi Ho", artist = "Arijit Singh"),
            track("r2", title = "Tum Hi Ho (From \"Aashiqui 2\")", artist = "Arijit Singh, Mithoon"),
            track("r3", title = "Tu Chahiye (Lofi Mix)", artist = "Arijit Singh"),
            track("r4", title = "Tu Chahiye", artist = "Arijit Singh"),
            track("r5", title = "Tum Hi Ho", artist = "Other Singer"),
        )
        assertEquals(listOf("r1", "r3", "r4", "r5"), reconcileSoundAlikeRecordings(rows).map { it.id })

        val singletonFirst = listOf(
            track("g1", title = "Kar Gayi Chull", artist = "Badshah"),
            track("g2", title = "Kar Gayi Chull (feat. Badshah)", artist = "Fazilpuria feat. Badshah"),
        )
        assertEquals(listOf("g1", "g2"), reconcileSoundAlikeRecordings(singletonFirst).map { it.id })
        assertEquals(listOf("g2", "g1"), reconcileSoundAlikeRecordings(singletonFirst.reversed()).map { it.id })

        val fullerFirst = track(
            "h1",
            title = "Humnava Mere",
            artist = "Manoj Muntashir, Rocky-Shiv, Jubin Nautiyal",
        ).copy(playCount = 137_044_726L)
        val loneSecond = track("h2", title = "Humnava Mere", artist = "Jubin Nautiyal")
            .copy(playCount = 137_044_723L)
        assertEquals(listOf("h1"), reconcileSoundAlikeRecordings(listOf(fullerFirst, loneSecond)).map { it.id })
        assertEquals(
            listOf("h1", "h2"),
            reconcileSoundAlikeRecordings(
                listOf(fullerFirst, loneSecond.copy(playCount = 1000L)),
            ).map { it.id },
        )

        val untitled = track("n1", title = "", artist = "A")
        val realRow = track("r", title = "Same", artist = "A")
        val untitled2 = track("n2", title = "", artist = "A")
        assertEquals(
            listOf("n1", "r", "n2"),
            reconcileSoundAlikeRecordings(listOf(untitled, realRow, untitled2)).map { it.id },
        )
    }

    // ── buildSoundAlike: reconcile BEFORE ranking + filterClean + reason ──

    @Test
    @DisplayName("C34: buildSoundAlike runs reconcile then filterClean before rank, drops seed/clones, and decorates SOUND_ALIKE reason")
    fun c34BuildSoundAlikeReconcileBeforeRank() {
        val seed = track("seed", title = "zzx seed qv7", artist = "Seed Artist")
            .copy(genre = "bollywood", language = "hindi", year = 2019)
        val seedClone = track("seed-clone", title = "Zzx Seed QV7!", artist = "Seed Artist")
            .copy(genre = "bollywood", language = "hindi", year = 2019)
        val clean1 = track("c1", title = "zzx cand qv8", artist = "Other Artist")
            .copy(genre = "bollywood", language = "hindi", year = 2019)
        val duplicate = track("c2", title = "ZZX CAND, QV8!", artist = "Other Artist")
            .copy(genre = "bollywood", language = "hindi", year = 2019)
        val explicit = track("exp", title = "zzx explicit qv9", artist = "Other Artist")
            .copy(genre = "bollywood", language = "hindi", year = 2019, explicit = true)
        val clean2 = track("c3", title = "zzx cand qv10", artist = "Other Artist")
            .copy(genre = "bollywood", language = "hindi", year = 2019)
        val poolRows = listOf(seed, seedClone, clean1, duplicate, explicit, clean2)

        val catalog = SoundAlikeCatalog(
            artistTracks = { _, _ -> poolRows },
            search = { _, _ -> emptyList() },
        )
        val order = mutableListOf<String>()
        val picks = runBlocking {
            buildSoundAlike(
                seed = seed,
                count = 5,
                catalog = catalog,
                reconcile = {
                    order.add("reconcile")
                    reconcileSoundAlikeRecordings(it)
                },
                filterClean = {
                    order.add("filterClean")
                    SafetyFilter.filterClean(it)
                },
            )
        }
        assertEquals(listOf("reconcile", "filterClean"), order)
        assertEquals(listOf("c1", "c3"), picks.map { it.id })
        assertFalse(picks.any { it.id == "seed" || it.id == "seed-clone" || it.id == "c2" || it.id == "exp" })
        for (pick in picks) {
            assertTrue(pick.isRecommended)
            assertEquals(ReasonCode.SOUND_ALIKE.wire, pick.reasonCode)
            assertEquals("Sounds like Seed Artist", pick.reason)
        }

        val one = runBlocking {
            buildSoundAlike(
                seed = seed,
                count = 1,
                catalog = catalog,
                reconcile = { reconcileSoundAlikeRecordings(it) },
                filterClean = { SafetyFilter.filterClean(it) },
            )
        }
        assertEquals(listOf("c1"), one.map { it.id })

        val emptyOrder = mutableListOf<String>()
        val emptyCatalog = SoundAlikeCatalog(
            artistTracks = { _, _ -> emptyList() },
            search = { _, _ -> emptyList() },
        )
        val none = runBlocking {
            buildSoundAlike(
                seed = seed.copy(genre = null),
                catalog = emptyCatalog,
                reconcile = { emptyOrder.add("reconcile"); reconcileSoundAlikeRecordings(it) },
                filterClean = { emptyOrder.add("filterClean"); SafetyFilter.filterClean(it) },
            )
        }
        assertTrue(none.isEmpty())
        assertTrue(emptyOrder.isEmpty())
    }

    // ── 7-day cache + engine kill switch / honest empty ──────────────────

    @Test
    @DisplayName("C34: SoundAlikeCache is single-seed 7-day TTL; engine caches, honors kill switch and never caches empty")
    fun c34CacheAndEngine() {
        var now = 1_000_000L
        val cache = SoundAlikeCache { now }
        val a = track("a")
        val b = track("b")
        assertNull(cache.peek())
        cache.put("k1", listOf(a, b))
        assertEquals(now, cache.peek()!!.at)
        assertEquals(listOf(a), cache.get("k1", 1))
        assertEquals(listOf(a, b), cache.get("k1", 10))
        assertTrue(cache.get("k1", 0)!!.isEmpty())
        assertNull(cache.get("k2", 2))
        now += 7 * dayMs
        assertNotNull(cache.get("k1", 2)) // exactly 7 days is still fresh
        now += 1
        assertNull(cache.get("k1", 2))
        cache.clear()
        assertNull(cache.peek())
        cache.put("k1", emptyList())
        assertNull(cache.peek())

        var clock = 1_000_000L
        var catalogCalls = 0
        var enabled = true
        val c1 = track("c1", title = "zzx c1 qv8", artist = "Other Artist")
            .copy(genre = "bollywood", language = "hindi", year = 2019)
        val c2 = track("c2", title = "zzx c2 qv8", artist = "Other Artist")
            .copy(genre = "bollywood", language = "hindi", year = 2019)
        val catalog = SoundAlikeCatalog(
            artistTracks = { _, _ ->
                catalogCalls += 1
                listOf(c1, c2)
            },
            search = { _, _ -> emptyList() },
        )
        val seed = track("seed", title = "zzx seed qv7", artist = "Seed Artist")
            .copy(genre = "bollywood", language = "hindi", year = 2019)
        val engine = SoundAlikeEngine(
            catalog = catalog,
            topArtists = { emptyList() },
            clock = { clock },
            enabled = { enabled },
        )

        val first = runBlocking { engine.soundAlike(seed, 2) }
        assertEquals(listOf("c1", "c2"), first.map { it.id })
        assertEquals(1, catalogCalls)
        assertEquals(clock, engine.cacheEntry()!!.at)
        assertEquals(soundAlikeSeedKey(seed), engine.cacheEntry()!!.seedKey)

        val cached = runBlocking { engine.soundAlike(seed, 2) }
        assertEquals(first.map { it.id }, cached.map { it.id })
        assertEquals(1, catalogCalls)
        assertEquals(listOf("c1"), runBlocking { engine.soundAlike(seed, 1) }.map { it.id })
        assertEquals(1, catalogCalls)

        clock += 7 * dayMs
        assertEquals(2, runBlocking { engine.soundAlike(seed, 2) }.size)
        assertEquals(1, catalogCalls)
        clock += 1
        assertEquals(2, runBlocking { engine.soundAlike(seed, 2) }.size)
        assertEquals(2, catalogCalls)

        val otherSeed = seed.copy(title = "zzx other qv9")
        assertEquals(2, runBlocking { engine.soundAlike(otherSeed, 2) }.size)
        assertEquals(3, catalogCalls)

        enabled = false
        assertTrue(runBlocking { engine.soundAlike(otherSeed, 2) }.isEmpty())
        assertEquals(3, catalogCalls)

        var emptyCalls = 0
        val emptyEngine = SoundAlikeEngine(
            catalog = SoundAlikeCatalog(
                artistTracks = { _, _ -> emptyCalls += 1; emptyList() },
                search = { _, _ -> emptyList() },
            ),
        )
        assertTrue(runBlocking { emptyEngine.soundAlike(seed.copy(genre = null), 2) }.isEmpty())
        assertNull(emptyEngine.cacheEntry())
        assertTrue(runBlocking { emptyEngine.soundAlike(seed.copy(genre = null), 2) }.isEmpty())
        assertEquals(2, emptyCalls)
        assertEquals("tum hi ho|arijit singh", soundAlikeSeedKey(track("x", title = "Tum Hi Ho", artist = "Arijit Singh")))
    }
}
