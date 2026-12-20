package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * P1 #22 — suspend paths in `:core:mindbeat` must rethrow coroutine
 * cancellation instead of degrading into stale/empty fallbacks.
 */
class MindbeatCancellationTest {
    private val now = localTime(2025, 5, 16, 14, 0)

    private fun track(
        id: String,
        artist: String = "arijit singh",
        title: String = "Song $id",
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 210.0,
        source = TrackSource.SAAVN,
        album = "$artist Album",
        language = "hindi",
        year = 2024,
    )

    private fun profile(): TasteProfile {
        val p = emptyProfile(now)
        p.clusters = Clusters(
            artistClusters = mutableListOf(
                ArtistCluster("c1", "Cluster 1", listOf("arijit singh", "shreya ghoshal")),
            ),
            moodCells = mutableListOf(
                MoodCell("m1", "Evening Glow", 0.6, 0.5, emptyList()),
            ),
        )
        return p
    }

    private fun ctx(api: CatalogApi): SurfaceCtx = SurfaceCtx(
        api = api,
        profile = profile(),
        session = SessionBrain(now).state,
        now = now,
    )

    private fun cancellingCatalog(): CatalogApi = object : CatalogApi {
        override suspend fun search(query: String, limit: Int): List<Track> =
            throw CancellationException("cancelled search")
        override suspend fun artistTracks(artist: String, limit: Int): List<Track> =
            throw CancellationException("cancelled artistTracks")
        override suspend fun trending(limit: Int): List<Track> =
            throw CancellationException("cancelled trending")
    }

    @Test
    @DisplayName("#22: buildDailyMixesV2 rethrows CancellationException from CatalogApi")
    fun dailyMixesRethrowCancellation() {
        assertThrows(CancellationException::class.java) {
            runBlocking { buildDailyMixesV2(ctx(cancellingCatalog()), emptySet()) }
        }
    }

    @Test
    @DisplayName("#22: legacyRadio rethrows CancellationException through runCatchingCancellable")
    fun legacyRadioRethrowsCancellation() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                legacyRadio(
                    cancellingCatalog(),
                    track("seed", "arijit singh", "Kesariya Song"),
                )
            }
        }
    }

    @Test
    @DisplayName("#22: buildWeeklyCrate rethrows CancellationException through runCatchingCancellable")
    fun weeklyCrateRethrowsCancellation() {
        assertThrows(CancellationException::class.java) {
            runBlocking { buildWeeklyCrate(ctx(cancellingCatalog()), emptySet()) }
        }
    }

    @Test
    @DisplayName("#22: candidate helpers rethrow cancellation and keep non-cancel fallbacks")
    fun candidatesRethrowCancellationAndDegradeNonCancel() {
        assertThrows(CancellationException::class.java) {
            runBlocking { searchCandidates(cancellingCatalog(), "arijit", CandidatePool.DISCOVERY) }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { artistCandidates(cancellingCatalog(), "arijit", CandidatePool.AFFINITY) }
        }
        val failing = object : CatalogApi {
            override suspend fun search(query: String, limit: Int): List<Track> =
                throw IllegalStateException("search down")
            override suspend fun artistTracks(artist: String, limit: Int): List<Track> =
                throw IllegalStateException("artist down")
            override suspend fun trending(limit: Int): List<Track> = emptyList()
        }
        runBlocking {
            assertTrue(searchCandidates(failing, "arijit", CandidatePool.DISCOVERY).isEmpty())
            assertTrue(artistCandidates(failing, "arijit", CandidatePool.AFFINITY).isEmpty())
        }
    }

    @Test
    @DisplayName("#22: surface caches rethrow cancellation and keep non-cancel fallbacks")
    fun surfaceCachesRethrowCancellation() {
        val mixesCache = DailyMixesCache { now }
        val nowCache = NowSoundCache { now }
        val riseCache = OnTheRiseCache { now }

        assertThrows(CancellationException::class.java) {
            runBlocking {
                mixesCache.getOrBuild(5, force = true) { throw CancellationException("cancelled mix") }
            }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                nowCache.getOrBuild(force = true) { throw CancellationException("cancelled now") }
            }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                riseCache.getOrBuild(force = true) { throw CancellationException("cancelled rise") }
            }
        }

        runBlocking {
            assertTrue(
                mixesCache.getOrBuild(5, force = true) { throw IllegalStateException("mix down") }.isEmpty(),
            )
            assertNull(nowCache.getOrBuild(force = true) { throw IllegalStateException("now down") })
            assertNull(riseCache.getOrBuild(force = true) { throw IllegalStateException("rise down") })
        }
    }
}
