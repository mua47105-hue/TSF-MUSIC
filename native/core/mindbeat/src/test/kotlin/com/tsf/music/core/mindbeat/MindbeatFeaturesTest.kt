package com.tsf.music.core.mindbeat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * Wave 4 L4b lock tests — C31 (baked feature table) + C32 (priority
 * chain + behavioral calibration), ported from
 * `tests/ai/baked_features_locks.test.ts`.
 */
class MindbeatFeaturesTest {
    @BeforeEach
    fun resetGlobals() {
        resetFeatureTableForTests()
        setLyricDeltaProvider(null)
    }

    private fun resourceBytes(name: String): ByteArray {
        val stream = javaClass.classLoader.getResourceAsStream(name)
            ?: throw AssertionError("missing classpath resource $name")
        return stream.use { it.readBytes() }
    }

    // ── C31 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C31: baked table lazy-loads real asset meta 1.1.0 >50k rows, every row e/v/d/l/t/a/s/i")
    fun c31RealAssetShape() {
        assertNull(featureTable())
        val table = loadFeatureTable()
        assertNotNull(table)
        val loaded = table!!
        assertEquals("1.1.0", loaded.version)
        assertEquals("2026-10-29", loaded.bakedAt)
        assertTrue(loaded.size > 50_000, "expected >50,000 rows, got ${loaded.size}")
        val mapTable = loaded as MapFeatureTable
        assertEquals(loaded.size, mapTable.entries().size)
        for ((key, row) in mapTable.entries()) {
            if (row.l == null || row.t == null || row.a == null || row.s == null || row.i == null) {
                throw AssertionError("row $key is missing one of l/t/a/s/i")
            }
            val values = listOf(row.e, row.v, row.d, row.l, row.t, row.a, row.s, row.i)
            if (values.any { !it.isFinite() }) {
                throw AssertionError("row $key carries a non-finite column")
            }
        }
        val hit = lookupBakedFeatures("Shape of You", "Ed Sheeran")
        assertNotNull(hit)
        assertEquals(0.65, hit!!.e, 1e-12)
        assertEquals(0.93, hit.v, 1e-12)
        assertEquals(0.82, hit.d, 1e-12)
        assertEquals(-3.2, hit.l!!, 1e-12)
        assertEquals(96.0, hit.t!!, 1e-12)
        assertEquals(0.58, hit.a!!, 1e-12)
        assertEquals(0.08, hit.s!!, 1e-12)
        assertEquals(0.0, hit.i!!, 1e-12)

        val features = bakedToTrackFeatures(hit)
        assertEquals(0.65, features.energy, 1e-12)
        assertEquals(0.93, features.valence, 1e-12)
        assertEquals(TempoClass.FAST, features.tempoClass)
        assertEquals(Dataset.CONFIDENCE, features.confidence, 1e-12)
        assertEquals(FeatureSource.DATASET, features.source)
    }

    @Test
    @DisplayName("C31: baked asset gzip size is <= 2,621,440 bytes")
    fun c31GzipBudget() {
        val raw = resourceBytes("baked_features.json")
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(raw) }
        val gz = out.size()
        assertTrue(gz > 0)
        assertTrue(gz <= 2_621_440, "baked_features.json gzip is $gz bytes (> 2,621,440)")
    }

    @Test
    @DisplayName("C31: table load is lazy (null before call) and memoized reload is <5ms")
    fun c31LazyAndMemoized() {
        assertNull(featureTable())
        val first = loadFeatureTable()
        assertNotNull(first)
        assertSame(first, featureTable())
        val t0 = System.nanoTime()
        val second = loadFeatureTable()
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertSame(first, second)
        assertTrue(elapsedMs < 5.0, "memoized reload took ${elapsedMs}ms")
    }

    @Test
    @DisplayName("C31: normalizer/key parity + recording→title→cluster lookup rungs hit real and synthetic rows")
    fun c31KeysAndLookupRungs() {
        assertEquals("tum hi ho|arijit singh", recordingKeyOf("Tum Hi Ho!", "Arijit Singh"))
        assertEquals(
            recordingKeyOf("Tum Hi Ho!", "Arijit Singh"),
            recordingKeyOf("Tum Hī Hō", "ARIJIT  SINGH"),
        )
        assertEquals("ca plane pour moi", titleKeyOf("Ça plane pour moi"))
        assertEquals("tum hi ho", clusterTitleKeyOf("Tum Hi Ho (From \"Aashiqui 2\")"))
        assertEquals("tum hi ho bandhu", clusterTitleKeyOf("Tum Hi Ho Bandhu"))
        assertEquals("song", clusterTitleKeyOf("Song (Remix)"))
        assertEquals("song", clusterTitleKeyOf("Song - Live"))
        assertEquals("don't stop", normalizeQuery("Don't Stop!!!"))
        assertEquals("a-b", normalizeQuery("a--b"))
        assertEquals("", recordingKeyOf("", "Artist"))

        val rec = recordingKeyOf("Tum Hi Ho", "Artist One")
        setFeatureTableForTests(
            MapFeatureTable(
                version = "t",
                bakedAt = "t",
                rows = mapOf(
                    rec to BakedFeatures(e = 0.1, v = 0.2, d = 0.3),
                    titleKeyOf("Tum Hi Ho") to BakedFeatures(e = 0.2, v = 0.3, d = 0.4),
                ),
            ),
        )
        assertEquals(0.2, lookupBakedFeatures("Tum Hi Ho", "Artist One")!!.v, 1e-12)
        assertEquals(0.3, lookupBakedFeatures("Tum Hi Ho", "Another Artist")!!.v, 1e-12)

        val decorated = "Tum Hi Ho (From \"Aashiqui 2\")"
        assertEquals("tum hi ho", clusterTitleKeyOf(decorated))
        setFeatureTableForTests(
            MapFeatureTable(
                version = "t",
                bakedAt = "t",
                rows = mapOf(
                    recordingKeyOf(decorated, "Some Guy") to BakedFeatures(e = 0.3, v = 0.2, d = 0.4),
                    "tum hi ho" to BakedFeatures(e = 0.31, v = 0.21, d = 0.41),
                ),
            ),
        )
        val clusterHit = lookupBakedFeatures(decorated, "Cover Artist")
        assertNotNull(clusterHit)
        assertEquals(0.21, clusterHit!!.v, 1e-12)
        assertNull(lookupBakedFeatures("zzx no such song qv7", "nobody real 42"))
        assertNull(lookupBakedFeatures("", "Artist"))

        resetFeatureTableForTests()
        val real = loadFeatureTable()
        assertNotNull(real)
        assertNotNull(real!!.get(recordingKeyOf("Shape of You", "Ed Sheeran")))
    }

    @Test
    @DisplayName("C31: total baked miss returns null and estimateFeatures equals the prior tier byte-identically")
    fun c31MissFallsBackToPrior() {
        assertNotNull(loadFeatureTable())
        val title = "zzx no such song qv7"
        val artist = "nobody real 42"
        assertNull(lookupBakedFeatures(title, artist))
        val est = estimateFeatures(artist = artist, title = title)
        val prior = priorEstimate(artist = artist, genres = null)
        assertEquals(prior.energy, est.energy, 0.0)
        assertEquals(prior.valence, est.valence, 0.0)
        assertEquals(prior.tempoClass, est.tempoClass)
        assertEquals(prior.confidence, est.confidence, 0.0)
        assertEquals(prior.source, est.source)
    }

    // ── C32 ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("C32: priority chain dataset 0.8 → artist 0.7 → genre 0.5 → default 0.25; baked hit skips title rules")
    fun c32PriorityChain() {
        val artist = priorEstimate(" Arijit   Singh ", null)
        assertEquals(0.35, artist.energy, 1e-12)
        assertEquals(0.35, artist.valence, 1e-12)
        assertEquals(TempoClass.SLOW, artist.tempoClass)
        assertEquals(0.7, artist.confidence, 1e-12)
        assertEquals(FeatureSource.PRIOR, artist.source)

        val genre = priorEstimate("Unknown Artist", listOf("nope", "Bollywood"))
        assertEquals(0.55, genre.energy, 1e-12)
        assertEquals(0.55, genre.valence, 1e-12)
        assertEquals(TempoClass.MID, genre.tempoClass)
        assertEquals(0.5, genre.confidence, 1e-12)
        assertEquals(FeatureSource.PRIOR, genre.source)

        val fallback = priorEstimate("Unknown Artist", listOf("nope"))
        assertEquals(0.5, fallback.energy, 1e-12)
        assertEquals(0.5, fallback.valence, 1e-12)
        assertEquals(TempoClass.MID, fallback.tempoClass)
        assertEquals(0.25, fallback.confidence, 1e-12)
        assertEquals(FeatureSource.PRIOR, fallback.source)

        val title = "Party Remix Baked"
        val artistName = "Baked Artist"
        setFeatureTableForTests(
            MapFeatureTable(
                version = "t",
                bakedAt = "t",
                rows = mapOf(
                    recordingKeyOf(title, artistName) to BakedFeatures(
                        e = 0.4,
                        v = 0.7,
                        d = 0.5,
                        l = -5.0,
                        t = 120.0,
                        a = 0.1,
                        s = 0.05,
                        i = 0.0,
                    ),
                ),
            ),
        )
        val baked = estimateFeatures(artist = artistName, title = title, album = "Sad Acoustic")
        assertEquals(0.4, baked.energy, 1e-12)
        assertEquals(0.7, baked.valence, 1e-12)
        assertEquals(TempoClass.MID, baked.tempoClass)
        assertEquals(0.8, baked.confidence, 1e-12)
        assertEquals(FeatureSource.DATASET, baked.source)
    }

    @Test
    @DisplayName("C32: title/album TITLE_RULES accumulate case-insensitively, nudge confidence ≤0.95, tempo thresholds exact")
    fun c32TitleRulesAndTempoThresholds() {
        val remix = estimateFeatures(artist = "Ghost Artist", title = "CLUB MIX")
        assertEquals(0.68, remix.energy, 1e-12)
        assertEquals(0.5, remix.valence, 1e-12)
        assertEquals(TempoClass.FAST, remix.tempoClass)
        assertEquals(0.35, remix.confidence, 1e-12)
        assertEquals(FeatureSource.METADATA, remix.source)

        val multi = estimateFeatures(artist = "Ghost Artist", title = "Sad Love", album = "Party")
        assertEquals(0.57, multi.energy, 1e-12)
        assertEquals(0.55, multi.valence, 1e-12)
        assertEquals(TempoClass.MID, multi.tempoClass)
        assertEquals(0.35, multi.confidence, 1e-12)
        assertEquals(FeatureSource.METADATA, multi.source)

        val artistAdjusted = estimateFeatures(artist = "Arijit Singh", title = "Acoustic Sad")
        assertEquals(0.12, artistAdjusted.energy, 1e-12)
        assertEquals(0.11, artistAdjusted.valence, 1e-12)
        assertEquals(TempoClass.SLOW, artistAdjusted.tempoClass)
        assertEquals(0.8, artistAdjusted.confidence, 1e-12)
        assertEquals(FeatureSource.METADATA, artistAdjusted.source)
        assertTrue(artistAdjusted.confidence <= 0.95)

        val plain = estimateFeatures(artist = "Ghost Artist", title = "Plain Song")
        assertEquals(0.5, plain.energy, 1e-12)
        assertEquals(0.5, plain.valence, 1e-12)
        assertEquals(0.25, plain.confidence, 1e-12)
        assertEquals(FeatureSource.PRIOR, plain.source)

        assertEquals(TempoClass.SLOW, tempoFromClass(0.0))
        assertEquals(TempoClass.SLOW, tempoFromClass(0.3499))
        assertEquals(TempoClass.MID, tempoFromClass(0.35))
        assertEquals(TempoClass.MID, tempoFromClass(0.6499))
        assertEquals(TempoClass.FAST, tempoFromClass(0.65))
    }

    @Test
    @DisplayName("C32: calibrate caps dataset+lyric drift ±0.05, full-pulls priors, relabels only evidence >0.3")
    fun c32CalibrationCapAndRelabel() {
        val heavy = List(8) { FeatureObservation(energy = 0.95, completion = 1.0) }

        val dataset = TrackFeatures(0.2, 0.2, TempoClass.SLOW, 0.8, FeatureSource.DATASET)
        val datasetOut = calibrate(dataset, heavy)
        assertEquals(0.25, datasetOut.energy, 1e-12)
        assertEquals(0.25, datasetOut.valence, 1e-12)
        assertEquals(TempoClass.SLOW, datasetOut.tempoClass)
        assertEquals(0.85, datasetOut.confidence, 1e-12)
        assertEquals(FeatureSource.DATASET, datasetOut.source)

        val lyric = TrackFeatures(0.1, 0.9, TempoClass.SLOW, 0.6, FeatureSource.LYRIC)
        val lyricOut = calibrate(lyric, heavy)
        assertEquals(0.15, lyricOut.energy, 1e-12)
        assertTrue(lyricOut.valence >= 0.8499999 && lyricOut.valence <= 0.9500001)
        assertEquals(FeatureSource.LYRIC, lyricOut.source)

        val prior = TrackFeatures(0.2, 0.2, TempoClass.SLOW, 0.7, FeatureSource.PRIOR)
        val priorOut = calibrate(prior, heavy)
        assertEquals(0.95, priorOut.energy, 1e-12)
        assertTrue(priorOut.energy > prior.energy)
        assertEquals(0.85, priorOut.confidence, 1e-12)
        assertEquals(FeatureSource.CALIBRATED, priorOut.source)

        val one = calibrate(prior, listOf(FeatureObservation(0.95, 1.0)))
        assertEquals(FeatureSource.PRIOR, one.source)
        val two = calibrate(prior, listOf(FeatureObservation(0.95, 1.0), FeatureObservation(0.95, 1.0)))
        assertEquals(FeatureSource.CALIBRATED, two.source)
        val meta = TrackFeatures(0.5, 0.5, TempoClass.MID, 0.35, FeatureSource.METADATA)
        assertEquals(
            FeatureSource.CALIBRATED,
            calibrate(meta, listOf(FeatureObservation(0.95, 1.0), FeatureObservation(0.95, 1.0))).source,
        )

        assertSame(prior, calibrate(prior, emptyList()))
        assertSame(prior, calibrate(prior, listOf(FeatureObservation(0.95, 0.0))))

        val partial = calibrate(
            TrackFeatures(0.5, 0.5, TempoClass.MID, 0.5, FeatureSource.PRIOR),
            listOf(FeatureObservation(0.8, 1.0)),
        )
        val evidence = 1.0 / 6.0
        assertEquals(0.5 * (1.0 - evidence) + 0.8 * evidence, partial.energy, 1e-12)
        val expectedValence = 0.5 * (1.0 - evidence * 0.4) + (0.5 * 0.6 + 0.4) * evidence * 0.4
        assertEquals(expectedValence, partial.valence, 1e-12)
        assertEquals(FeatureSource.PRIOR, partial.source)
    }

    @Test
    @DisplayName("C32: asset priors table carries the real artist/genre counts and values")
    fun c32PriorTables() {
        assertEquals(108, ARTIST_PRIORS.size)
        assertEquals(26, GENRE_PRIORS.size)
        assertEquals(7, TITLE_RULES.size)
        assertEquals(ArtistPrior(0.35, 0.35, TempoClass.SLOW), ARTIST_PRIORS["arijit singh"])
        assertEquals(ArtistPrior(0.9, 0.3, TempoClass.FAST), GENRE_PRIORS["metal"])
    }
}
