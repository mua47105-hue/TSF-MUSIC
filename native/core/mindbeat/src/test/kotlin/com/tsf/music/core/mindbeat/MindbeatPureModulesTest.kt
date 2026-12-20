package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.PlayCountEntry
import com.tsf.music.core.model.SourceSurface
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
import java.util.Calendar
import kotlin.math.abs

/**
 * Wave 4 L5c/L6 pure factual-surface modules found by C35:
 * MoodJourney, DecadeRadio, SessionMemory, Wrapped, Radar, SmartFolders,
 * and recording identity (exact TS ports).
 */
class MindbeatPureModulesTest {
    private val now = 1_767_268_800_000L

    private fun localTs(y: Int, m: Int, d: Int, h: Int = 12): Long =
        Calendar.getInstance().apply {
            clear()
            set(y, m - 1, d, h, 0, 0)
        }.timeInMillis

    private fun track(
        id: String,
        artist: String,
        title: String = "Song $id",
        year: Int? = null,
        genre: String? = null,
        rescued: Boolean = false,
        explicit: Boolean = false,
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "art-$id",
        duration = 200.0,
        source = TrackSource.SAAVN,
        album = "$artist Album",
        year = year,
        genre = genre,
        rescued = rescued,
        explicit = explicit,
    )

    private fun listen(
        track: Track,
        ts: Long,
        listenedMs: Double = 120_000.0,
        grade: ListenGrade = ListenGrade.COMPLETED,
        energy: Double = 0.5,
        valence: Double = 0.5,
        title: String? = track.title,
    ): ListenRecord = ListenRecord(
        trackId = track.id,
        artist = track.artist,
        title = title,
        year = track.year,
        energy = energy,
        valence = valence,
        sessionId = "s-test",
        surface = SourceSurface.USER_QUEUE,
        startedTs = ts,
        listenedMs = listenedMs,
        durationMs = 200_000.0,
        completionRatio = 0.6,
        grade = grade,
        wasRecommended = false,
        explorationSlot = false,
    )

    // ── MoodJourney ─────────────────────────────────────────────────────

    @Test
    @DisplayName("MoodJourney: plan walks linearly with 0.15 bound, zero count empty, assign skips far slots")
    fun moodJourneyPlanAndAssign() {
        val plan = planMoodPath(MoodPoint(0.85, 0.25), MoodPoint(0.2, 0.75), 12)
        assertEquals(12, plan.size)
        var prev = MoodPoint(0.85, 0.25)
        for (slot in plan) {
            assertTrue(abs(slot.energy - prev.energy) <= MoodJourney.MAX_STEP + 1e-9)
            assertTrue(abs(slot.valence - prev.valence) <= MoodJourney.MAX_STEP + 1e-9)
            assertTrue(slot.energy in 0.0..1.0 && slot.valence in 0.0..1.0)
            prev = MoodPoint(slot.energy, slot.valence)
        }
        assertEquals(1, plan[0].slot)
        // Lands exactly on target when within bound
        val landed = planMoodPath(MoodPoint(0.5, 0.5), MoodPoint(0.55, 0.45), 1)
        assertEquals(MoodSlot(0.55, 0.45, 1), landed[0])
        assertTrue(planMoodPath(MoodPoint(0.5, 0.5), MoodPoint(0.9, 0.9), 0).isEmpty())
        val clamp = planMoodPath(MoodPoint(-2.0, 5.0), MoodPoint(2.0, -3.0), 1)
        assertEquals(0.15, clamp[0].energy, 1e-12)
        assertEquals(0.85, clamp[0].valence, 1e-12)

        val a = track("a", "A")
        val b = track("b", "B")
        val c = track("c", "C")
        val features = mapOf(
            "a" to MoodPoint(0.10, 0.10),
            "b" to MoodPoint(0.11, 0.11),
            "c" to MoodPoint(0.90, 0.90),
        )
        val slots = listOf(MoodSlot(0.1, 0.1, 1), MoodSlot(0.9, 0.9, 2), MoodSlot(0.95, 0.0, 3))
        val assignment = assignSlots(slots, listOf(a, b, c), { it.id }, { features.getValue(it.id) })
        assertEquals(listOf("a", "c"), assignment.picks.map { it.track.id })
        assertEquals(listOf(3), assignment.skippedSlots)
        assertEquals(2, assignment.picks[1].slot.slot)
    }

    // ── DecadeRadio ─────────────────────────────────────────────────────

    @Test
    @DisplayName("DecadeRadio: deterministic ladder clamps years and inDecade keeps rows without year")
    fun decadeRadioLadder() {
        val q94 = decadeQuery(1994)
        assertEquals("1994 hits", q94.exact)
        assertEquals("90s hits", q94.decade)
        assertEquals("90s bollywood", q94.genre)
        assertEquals(1990, q94.decadeStart)
        assertEquals("00s hits", decadeQuery(2003).decade)
        assertEquals("10s hits", decadeQuery(2015).decade)
        assertEquals("20s hits", decadeQuery(2022).decade)
        assertEquals("1950 hits", decadeQuery(1940).exact)
        assertEquals("2077 hits", decadeQuery(2200).exact)
        assertEquals(1990, decadeQuery(1999).decadeStart)

        assertTrue(inDecade(1994, 1990))
        assertTrue(inDecade(1990, 1990))
        assertFalse(inDecade(1989, 1990))
        assertTrue(inDecade(null, 1990))
        assertTrue(inDecade(0, 1990))
        assertTrue(inDecade(track("x", "A", year = null), 1990))
        assertFalse(inDecade(track("y", "A", year = 2001), 1990))
    }

    // ── SessionMemory ───────────────────────────────────────────────────

    @Test
    @DisplayName("SessionMemory: snapshot cap/FIFO/seed cap and resume fresh-share three-way bound")
    fun sessionMemoryServiceAndMix() = runBlocking {
        assertFalse(shouldSnapshot(2))
        assertTrue(shouldSnapshot(3))

        val service = createSessionSnapshots(MemorySessionSnapshotsStore())
        val saved = service.save(
            SessionSnapshot(
                id = "s1",
                vibeLabel = "FLOW",
                seedTrackIds = (1..30).map { "t$it" },
                startedAt = 100L,
                endedAt = 200L,
            ),
        )
        assertEquals(25, saved.seedTrackIds.size)
        assertEquals("t25", saved.seedTrackIds.last())

        service.save(SessionSnapshot("s2", "PEAK", listOf("a", "b", "c"), 1, 300))
        service.save(SessionSnapshot("s3", "WIND_DOWN", listOf("a", "b", "c"), 1, 400))
        service.save(SessionSnapshot("s4", "WARMUP", listOf("a", "b", "c"), 1, 500))
        assertEquals(3, service.count())
        assertNull(service.get("s1"))
        assertEquals(listOf("s4", "s3", "s2"), service.list().map { it.id })
        assertTrue(service.remove("s4"))
        assertFalse(service.remove("missing"))
        assertEquals(2, service.count())

        val seeds4 = listOf("a", "b", "c", "d").map { track(it, "A") }
        val fresh = (1..10).map { track("f$it", "B") }
        val mix4 = mixResumeSession(seeds4, fresh, { it.id })
        assertEquals(1, mix4.freshUsed) // floor(4 * 3/7) = 1
        assertEquals(listOf("a", "b", "c", "d", "f1"), mix4.mix.map { it.id })
        // Fresh candidate that IS a seed is not counted fresh
        val duplicateFresh = listOf(track("a", "A")) + fresh
        val mixDup = mixResumeSession(seeds4, duplicateFresh, { it.id })
        assertEquals(1, mixDup.freshUsed)
        assertEquals("f1", mixDup.mix.last().id)

        val seeds10 = (1..10).map { track("s$it", "A") }
        val mix10 = mixResumeSession(seeds10, fresh, { it.id }, 12)
        assertEquals(2, mix10.freshUsed) // min(floor(12*.3)=3, 2 room, floor(10*3/7)=4)
        assertEquals(12, mix10.mix.size)
        assertEquals("s1", mix10.mix.first().id)
        // Dedup seeds preserving first occurrence
        val dupSeeds = listOf("a", "a", "b", "c").map { track(it, "A") }
        val mixShort = mixResumeSession(dupSeeds, fresh, { it.id }, 12)
        assertEquals(listOf("a", "b", "c"), mixShort.mix.take(3).map { it.id })
        assertEquals(1, mixShort.freshUsed)
    }

    // ── Wrapped ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("Wrapped: 30-second rule, min-stream floor, midnight window, aura finite-only, streak end")
    fun wrappedSummary() {
        val day1 = localTs(2026, 1, 1, 12)
        val day2 = localTs(2026, 1, 2, 12)
        val midnight = localTs(2026, 1, 2, 2)
        val t1 = track("t1", "Artist A", "Midnight")
        val t2 = track("t2", "Artist B", "Daylight")

        val nine = (0 until 9).map { listen(t2, day1 + it * 1000L, energy = 0.8, valence = 0.8) }
        assertNull(buildWrapped(nine, 30, now))

        val rows = nine + listen(t1, midnight, energy = 0.8, valence = 0.8) +
            listen(t2, day2, energy = 0.8, valence = 0.8, listenedMs = 10_000.0)
        // 10 counted streams (10th short row excluded), 10 counted rows = 9*120s + 120s = 20 min
        val w = buildWrapped(rows, 30, day2 + 86_400_000L)
        assertNotNull(w)
        assertEquals(10, w!!.streams)
        assertEquals(20, w.minutes)
        assertEquals("Midnight", w.midnight?.title)
        assertEquals("Daylight", w.topTrack?.title)
        assertEquals("Artist B", w.topArtist?.artist)
        assertEquals(AuraLabel.GOLDEN_HOUR, w.aura?.label)
        // Active days Jan 1 + Jan 2 -> streak 2 ending Jan 2 noon (walk anchor)
        assertEquals(2, w.streakDays)
        assertEquals(day2, w.streakEndTs)

        val nanAura = buildWrapped(
            rows.map { it.copy(energy = Double.NaN, valence = Double.NaN) },
            30,
            day2 + 86_400_000L,
        )!!
        assertEquals(AuraLabel.DEEP_FOG, nanAura.aura?.label)
        assertEquals(0.0, nanAura.aura?.energy ?: -1.0, 1e-12)

        assertEquals(AuraLabel.GOLDEN_HOUR, auraFor(0.5, 0.5))
        assertEquals(AuraLabel.RED_LINE, auraFor(0.8, 0.2))
        assertEquals(AuraLabel.SOFT_LANDING, auraFor(0.2, 0.8))
        assertEquals(AuraLabel.DEEP_FOG, auraFor(0.2, 0.2))
        assertEquals(AuraLabel.GOLDEN_HOUR, auraFor(Double.NaN, Double.NaN))
    }

    // ── Radar ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("Radar: 30-second rule, six axis formulas, key/share text, hexagon geometry")
    fun radarAxesAndGeometry() {
        val cold = computeRadarAxes(
            emptyProfile(now),
            listOf(listen(track("t", "A"), now, listenedMs = 29_999.0)),
            now,
        )
        assertEquals(RadarAxes(0.0, 0.0, 0.0, 0.0, 0.0, 0.0), cold)

        val rows = listOf(
            listen(track("t1", "Artist A", year = 1990), now, energy = 0.8, valence = 0.6),
            listen(track("t1", "Artist A", year = 1990), now, energy = 0.6, valence = 0.4),
            listen(track("t2", "Artist B", year = 2000), now, energy = 0.4, valence = 0.2),
            listen(track("t3", "Artist C", year = null), now, energy = 0.2, valence = 0.0),
        )
        val axes = computeRadarAxes(emptyProfile(now), rows, now)
        assertEquals(0.5, axes.energy, 1e-9)
        assertEquals(0.3, axes.valence, 1e-9)
        assertEquals(3.0 / 25.0, axes.diversity, 1e-9)
        assertEquals(2.0 / 3.0, axes.discovery, 1e-9)
        assertEquals(1.0, axes.loyalty, 1e-9)
        assertEquals(2.0 / 6.0, axes.eraSpread, 1e-9)
        assertEquals(
            "0.49999999999999994|0.3|0.12|${2.0 / 3.0}|1.0|${2.0 / 6.0}",
            computeRadarAxesKey(axes),
        )
        val share = radarShareText(axes)
        assertTrue(share.startsWith("MY TASTE RADAR — TSF MUSIC"))
        assertTrue(share.contains("Energy 50% · Vibe 30% · Range 12%"))
        assertTrue(share.contains("Finds 67% · Loyalty 100% · Eras 33%"))

        val geom = radarGeometry(axes.orderedValues(), 240.0)
        assertEquals(6, geom.frame.size)
        assertEquals(6, geom.data.size)
        assertEquals(6, geom.frameEdges.size)
        assertEquals(6, geom.spokes.size)
        assertEquals(120.0, geom.center.x, 1e-9)
        assertEquals(120.0, geom.center.y, 1e-9)
        assertEquals(120.0, geom.frame[0].x, 1e-9)
        assertEquals(2.0, geom.frame[0].y, 1e-9)
        assertTrue(geom.spokeLengths.all { abs(it - 118.0) < 1e-9 })
        val zeroGeom = radarGeometry(listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0), 240.0)
        assertEquals(120.0 - 118.0 * 0.04, zeroGeom.data[0].y, 1e-9)
    }

    // ── Recording identity ──────────────────────────────────────────────

    @Test
    @DisplayName("Recording identity: attribution noise, credit nesting guard, play-count twins, reconcile")
    fun recordingIdentity() {
        assertEquals("tuhiho", recordingNormTitle("tu hi ho"))
        assertEquals("tumhiho", recordingNormTitle("Tum Hi Ho (From \"Aashiqui 2\")"))
        assertEquals("tumhiho", recordingNormTitle("  TuM   Hi Ho! "))
        assertEquals("arijitsingh", recordingNormSeg("Arijit Singh"))
        assertEquals("Arijit Singh", recordingPrimaryArtistOf("Arijit Singh, Mithoon", null))
        assertEquals("Arijit Singh", recordingPrimaryArtistOf("Arijit Singh feat. Badshah", null))
        val keyset = recordingCreditSetOf("Arijit Singh, Mithoon", null)
        assertEquals(setOf("arijitsingh", "mithoon"), keyset)
        assertTrue(recordingNestedCredits(setOf("a"), setOf("a", "b")))
        assertFalse(recordingNestedCredits(emptySet(), setOf("a")))
        // Singleton guard: lone secondary credit is a different recording
        assertFalse(
            recordingSameCredits(setOf("badshah"), setOf("fazilpuria", "badshah"), "Badshah", "Fazilpuria"),
        )
        assertTrue(
            recordingSameCredits(setOf("arijitsingh"), setOf("arijitsingh", "mithoon"), "Arijit Singh", "Arijit Singh"),
        )
        assertTrue(recordingSameCredits(setOf("a", "b"), setOf("b", "a")))
        assertTrue(recordingCountTwins(137_044_726L, 137_044_723L))
        assertFalse(recordingCountTwins(50_000L, 50_001L))
        assertFalse(recordingCountTwins(null, null))

        val original = track("1", "Arijit Singh, Mithoon", "Tum Hi Ho", year = 2013).copy(playCount = 120_000L)
        val reordered = track("2", "Mithoon, Arijit Singh", "Tum Hi Ho").copy(playCount = 120_001L)
        val different = track("3", "Badshah", "Tum Hi Ho")
        val diffTitle = track("4", "Arijit Singh", "Tum Hi Ho Lofi Mix")
        val reconciled = reconcileRecordings(listOf(original, reordered, different, diffTitle))
        assertEquals(listOf("1", "3", "4"), reconciled.map { it.id })
    }

    // ── SmartFolders ────────────────────────────────────────────────────

    @Test
    @DisplayName("SmartFolders: heavy rotation clean plays, graveyard ratio, forgotten evidence, rescued")
    fun smartFoldersFacts() {
        val recentTs = now - 2 * 86_400_000L
        val t1 = track("h1", "Arijit Singh, Mithoon", "Tum Hi Ho", year = 2013)
        val clean = (0 until 5).map { listen(t1, recentTs + it * 1000L) }
        val reordered = (0 until 5).map {
            listen(track("h1b", "Mithoon, Arijit Singh", "Tum Hi Ho"), recentTs + (it + 10) * 1000L)
        }
        // Credit-reordered re-listing folds: 5+5 clean plays = 10.
        val fullTracks = listOf(
            track(
                "h1",
                "Arijit Singh, Mithoon",
                "Tum Hi Ho",
                year = 2013,
            ).copy(artwork = "local-art", album = "Local Album", saavnId = "sv1", explicit = false),
        )
        val heavy = heavyRotation(clean + reordered, fullTracks, now)
        assertEquals(1, heavy.size)
        assertEquals(10L, heavy[0].playCount)
        assertEquals("local-art", heavy[0].artwork)
        assertEquals("Local Album", heavy[0].album)
        // Explicit row filtered out by safety
        val explicitTrack = track("exp", "Artist", "Song", explicit = true)
        val explicitListen = (0 until 10).map { listen(explicitTrack, recentTs + it * 1000L) }
        assertTrue(heavyRotation(explicitListen, listOf(explicitTrack), now).isEmpty())

        // Rejections are not clean plays
        val rejected = (0 until 10).map {
            listen(t1, recentTs + it * 1000L, grade = if (it < 5) ListenGrade.INSTANT_REJECT else ListenGrade.COMPLETED)
        }
        assertTrue(heavyRotation(rejected, emptyList(), now).isEmpty())

        // Graveyard: >0.6 skip ratio and >=3 attempts
        val graveyardTrack = track("g1", "Artist G", "Skipped Song")
        val skips = listOf(
            listen(graveyardTrack, recentTs, grade = ListenGrade.INSTANT_REJECT),
            listen(graveyardTrack, recentTs + 1000, grade = ListenGrade.EARLY_SKIP),
            listen(graveyardTrack, recentTs + 2000, grade = ListenGrade.COMPLETED),
        )
        val grave = theGraveyard(skips, listOf(graveyardTrack.copy(year = 2020, album = "G Album")), now)
        assertEquals(1, grave.size)
        assertEquals(3L, grave[0].playCount)
        assertEquals("G Album", grave[0].album)
        // Ratio exactly 0.6 is not > 0.6
        val five = (0 until 5).map { i ->
            listen(graveyardTrack, recentTs + i * 1000L, grade = if (i < 3) ListenGrade.EARLY_SKIP else ListenGrade.COMPLETED)
        }
        assertTrue(theGraveyard(five, emptyList(), now).isEmpty())

        // Forgotten gems: needs honest old play evidence, newest of playCounts/ledger
        val oldFav = track("fav-old", "Old Artist", "Old Song")
        val noEvidence = track("fav-none", "New Artist", "New Song")
        val recentFav = track("fav-recent", "Recent Artist", "Recent Song")
        val folders = buildSmartFolders(
            SmartFoldersInput(
                listens = clean + reordered + listOf(
                    listen(recentFav, now - 86_400_000L),
                ),
                favorites = listOf(oldFav, noEvidence, recentFav),
                playCounts = mapOf(
                    oldFav.id to PlayCountEntry(oldFav, 5, now - 100L * 86_400_000L),
                    recentFav.id to PlayCountEntry(recentFav, 2, now - 100L * 86_400_000L),
                ),
                recents = listOf(
                    track("r1", "A", "Rescued").copy(rescued = true),
                    track("r2", "A", "Normal"),
                    track("r3", "A", "Explicit Rescued").copy(rescued = true, explicit = true),
                ),
                now = now,
            ),
        )
        assertEquals(listOf("fav-old"), folders.forgottenGems.map { it.id })
        assertEquals(listOf("r1"), folders.recentlyRescued.map { it.id })
        assertEquals(1, folders.heavyRotation.size)
    }
}
