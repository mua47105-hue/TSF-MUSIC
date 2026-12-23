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

/**
 * Wave 4 L5c/L6 closure — C35 facade kill-switch matrix. Ported from
 * `tests/fix_v521_waveB_locks.test.ts` FIX-B6 plus the factual-surface
 * non-gating contract.
 */
class MindbeatFacadeC35Test {
    private val now = 1_767_268_800_000L // 2026-01-01T12:00:00Z (fixed)

    private class FakeCatalog(
        private val byArtist: Map<String, List<Track>> = emptyMap(),
        private val searchRows: List<Track> = emptyList(),
    ) : CatalogApi {
        override suspend fun search(query: String, limit: Int): List<Track> =
            if (query.contains("1990", ignoreCase = true) || query.contains("90s", ignoreCase = false)) {
                searchRows.take(limit)
            } else {
                searchRows.take(limit)
            }

        override suspend fun artistTracks(artist: String, limit: Int): List<Track> =
            byArtist[artist.lowercase()]?.take(limit) ?: emptyList()

        override suspend fun trending(limit: Int): List<Track> = emptyList()
    }

    private fun track(
        id: String,
        artist: String,
        title: String = "Song $id",
        year: Int? = null,
        genre: String? = null,
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "https://art/$id.jpg",
        duration = 200.0,
        source = TrackSource.SAAVN,
        album = "Album",
        year = year,
        genre = genre,
        language = "hindi",
    )

    private fun listen(
        track: Track,
        ts: Long,
        listenedMs: Double = 120_000.0,
        grade: ListenGrade = ListenGrade.COMPLETED,
        energy: Double = 0.6,
        valence: Double = 0.7,
        sessionId: String = "s-facade",
    ): ListenRecord = ListenRecord(
        trackId = track.id,
        artist = track.artist,
        title = track.title,
        language = track.language,
        year = track.year,
        energy = energy,
        valence = valence,
        sessionId = sessionId,
        surface = SourceSurface.USER_QUEUE,
        startedTs = ts,
        listenedMs = listenedMs,
        durationMs = 200_000.0,
        completionRatio = 0.6,
        grade = grade,
        wasRecommended = false,
        explorationSlot = false,
    )

    private fun seedStore(): MemoryLedgerStore {
        val store = MemoryLedgerStore()
        runBlocking {
            val tracks = listOf(
                track("t1", "Arijit Singh", "Tum Hi Ho", year = 2013, genre = "bollywood"),
                track("t2", "Shreya Ghoshal", "Sun Raha Hai", year = 2013, genre = "bollywood"),
                track("t3", "Diljit Dosanjh", "GOAT", year = 2024, genre = "punjabi"),
            )
            // 10 counted streams (30-second rule) spread across two artists
            for (i in 0 until 10) {
                store.appendListen(
                    listen(
                        track = tracks[0],
                        ts = now - i * 600_000L,
                        energy = 0.5 + (i % 3) * 0.1,
                        valence = 0.4 + (i % 2) * 0.2,
                    ),
                )
            }
            // one short <30s listen (must not count as stream)
            store.appendListen(listen(tracks[0], now - 60_000L, listenedMs = 2_000.0))
            store.upsertSession(
                SessionRecord(
                    id = "s-facade",
                    startTs = now - 3_600_000L,
                    endTs = now,
                    daypart = BlockName.EVENING,
                    dayKind = DayKind.WEEKDAY,
                    trackCount = 10,
                    totalListenMs = 1_200_000.0,
                ),
            )
        }
        return store
    }

    @Test
    fun sessionReadoutIsHonestColdAndReportsLiveSession() {
        val facade = Mindbeat(
            catalog = FakeCatalog(),
            ledgerStore = seedStore(),
            kv = MemoryTrustKV(),
            localLibrary = MemoryLocalLibrary(),
            clock = { now },
        )
        val cold = facade.sessionReadout()
        assertEquals("WARMUP", cold.vibe)
        assertEquals(0.0, cold.energy, 1e-9)
        assertEquals(0, cold.listens)

        runBlocking { facade.init() }
        facade.brain.push(listen(track("t-live", "Arijit Singh"), now, energy = 0.8))
        val live = facade.sessionReadout()
        assertEquals(1, live.listens)
        assertEquals(0.8, live.energy, 1e-9)
        assertEquals(facade.brain.state.vibe.wire, live.vibe)
    }

    @Test
    @DisplayName("C35: all 15 audited recommendation surfaces return empty/null without throwing while disabled")
    fun c35AllFifteenSurfacesGated() = runBlocking {
        val facade = Mindbeat(
            catalog = FakeCatalog(
                byArtist = mapOf("arijit singh" to listOf(track("a1", "Arijit Singh"))),
                searchRows = listOf(track("a1", "Arijit Singh", year = 1994)),
            ),
            ledgerStore = seedStore(),
            kv = MemoryTrustKV(),
            localLibrary = MemoryLocalLibrary(),
            clock = { now },
        )
        facade.init()
        facade.setDisabled(true)
        assertTrue(facade.isDisabled())
        assertTrue(facade.recsDisabled())

        val anyTrack = track("seed", "Arijit Singh", "Seed")
        val results = mutableListOf<Pair<String, Boolean>>()
        results.add("radio" to facade.radio(anyTrack, 12).isEmpty())
        results.add("shuffleRecs" to facade.shuffleRecs(listOf(anyTrack), null).isEmpty())
        results.add("surprisePick" to (facade.surprisePick(emptyList()) == null))
        results.add("vibeShift" to facade.vibeShift(null, emptySet()).isEmpty())
        results.add("focusPicks" to facade.focusPicks(null).isEmpty())
        val journey = facade.moodJourney(MoodPoint(0.4, 0.4), MoodPoint(0.8, 0.8), 4)
        results.add(
            "moodJourney" to (journey.tracks.isEmpty() && journey.plan.isEmpty() && journey.skippedSlots.isEmpty()),
        )
        results.add("resumeSession" to (facade.resumeSession("sess-1") == null))
        val decade = facade.decadeRadio(1990, 10)
        results.add("decadeRadio" to (decade.tracks.isEmpty() && decade.thin))
        results.add("feedSongQueries" to facade.feedSongQueries().isEmpty())
        results.add("soundAlike" to facade.soundAlike(anyTrack, 8).isEmpty())
        results.add("searchVibeContext" to (facade.searchVibeContext() == null))
        results.add("dailyMixes" to facade.dailyMixes().isEmpty())
        results.add("weeklyCrate" to (facade.weeklyCrate() == null))
        results.add("nowSound" to (facade.nowSound() == null))
        results.add("onTheRise" to (facade.onTheRise() == null))

        assertEquals(15, results.size)
        for ((name, empty) in results) {
            assertTrue(empty, "surface $name must degrade honestly while disabled")
        }
    }

    @Test
    @DisplayName("C35: factual surfaces (stats, wrapped, radar, smartFolders, thisDayLastYear, session snapshots) are never gated")
    fun c35FactualSurfacesNotGated() = runBlocking {
        val store = seedStore()
        val past = Calendar.getInstance().apply {
            timeInMillis = now
            add(Calendar.YEAR, -1)
            set(Calendar.HOUR_OF_DAY, 12)
        }.timeInMillis
        store.upsertHistoricalDay(
            HistoricalDay(
                dayKey = "2025-01-01",
                dayStartTs = past,
                minutes = 42.0,
                streams = 7,
                topTracks = listOf(HistoricalTrack("t1", "Tum Hi Ho", "Arijit Singh", 7)),
                topArtists = listOf(HistoricalArtist("Arijit Singh", 7)),
            ),
        )
        val favorite = track("fav1", "Arijit Singh", "Liked Song")
        val recent = track("rec1", "Shreya Ghoshal", "Recent Song").copy(rescued = true)
        val library = MemoryLocalLibrary(
            favorites = listOf(favorite),
            playCounts = mapOf(
                favorite.id to PlayCountEntry(favorite, 12, now - 100L * 86_400_000L),
            ),
            recents = listOf(recent),
        )
        val facade = Mindbeat(
            catalog = FakeCatalog(),
            ledgerStore = store,
            kv = MemoryTrustKV(),
            localLibrary = library,
            clock = { now },
        )
        facade.init()
        facade.saveSessionSnapshot(
            vibeLabel = "FLOW",
            seedTrackIds = listOf("t1", "t2", "t3"),
            startedAt = now - 1000L,
            endedAt = now,
        )
        facade.setDisabled(true)
        assertTrue(facade.isDisabled())

        val stats = facade.stats()
        assertNotNull(stats)
        assertEquals(10, stats!!.streams)
        assertEquals(20, stats.minutes)
        assertEquals(24, stats.byHour.size)
        assertEquals(1, stats.sessions)
        assertTrue(stats.topArtists.isNotEmpty())
        assertTrue(stats.topTracks.isNotEmpty())

        val wrapped = facade.wrapped(30)
        assertNotNull(wrapped)
        assertEquals(10, wrapped!!.streams)
        assertNotNull(wrapped.aura)

        val radar = facade.radarAxes()
        assertNotNull(radar)
        assertTrue(radar!!.energy > 0.0)

        val folders = facade.smartFolders()
        assertNotNull(folders)
        assertTrue(folders!!.heavyRotation.isNotEmpty())
        assertTrue(folders.forgottenGems.any { it.id == favorite.id })
        assertTrue(folders.recentlyRescued.any { it.id == recent.id })

        val today = facade.thisDayLastYear(now)
        assertNotNull(today)
        assertEquals("2025-01-01", today!!.dayKey)

        val snapshots = facade.sessionSnapshots()
        assertEquals(1, snapshots.size)
        assertEquals("FLOW", snapshots[0].vibeLabel)
    }

    @Test
    @DisplayName("C35: re-enabling the kill switch restores recommendation outputs with real catalog data")
    fun c35ReenableRestoresSurfaces() = runBlocking {
        val catalog = FakeCatalog(
            byArtist = mapOf(
                "arijit singh" to listOf(
                    track("a1", "Arijit Singh", "Tum Hi Ho", year = 1994, genre = "bollywood"),
                    track("a2", "Arijit Singh", "Kesariya", year = 1994, genre = "bollywood"),
                ),
            ),
            searchRows = listOf(
                track("d1", "Arijit Singh", "Decade One", year = 1994),
                track("d2", "Arijit Singh", "Decade Two", year = 1995),
            ),
        )
        val kv = MemoryTrustKV()
        kv.put("onboardingSeeds", listOf("Arijit Singh"))
        kv.put("onboardingGenres", listOf("punjabi"))
        val facade = Mindbeat(
            catalog = catalog,
            ledgerStore = seedStore(),
            kv = kv,
            localLibrary = MemoryLocalLibrary(),
            clock = { now },
        )
        facade.init()
        facade.rebuildProfile()
        facade.setDisabled(true)
        assertTrue(facade.feedSongQueries().isEmpty())
        facade.setDisabled(false)
        assertFalse(facade.isDisabled())

        assertTrue(facade.feedSongQueries().isNotEmpty())
        val decade = facade.decadeRadio(1994, 10)
        assertTrue(decade.tracks.isNotEmpty())
        assertTrue(decade.tracks.all { it.year == null || (it.year!! / 10) * 10 == 1990 })
        val f = facade.featuresForTrack("Arijit Singh", "Tum Hi Ho")
        val journey = facade.moodJourney(MoodPoint(f.energy, f.valence), MoodPoint(f.energy, f.valence), 2)
        assertEquals(2, journey.plan.size)
        assertTrue(journey.tracks.isNotEmpty())
        // radio uses catalog artist pool and returns rows when enabled
        assertTrue(facade.radio(track("seed", "Arijit Singh", "Seed"), 4).isNotEmpty())
    }
}
