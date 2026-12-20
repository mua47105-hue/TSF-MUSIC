package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.floor

/**
 * Wave 4 L5c lock tests — C44 Surprise Me, ported from
 * `tests/wavec_c3_surprise_me_locks.test.ts`.
 */
class MindbeatSurfacesSurpriseMeTest {
    private val now = 1_700_000_000_000L

    private fun affinity(w: Double, source: AffinitySource = AffinitySource.ORGANIC): AffinityEntry =
        AffinityEntry(w, now, 10, source)

    private fun fixtureProfile(): TasteProfile = emptyProfile(now).apply {
        sessionCount = 30
        artists["arijit singh"] = affinity(0.9, AffinitySource.HEART)
        artists["sonu nigam"] = affinity(0.85, AffinitySource.HEART)
        genres["bollywood"] = affinity(0.9)
        genres["pop"] = affinity(0.7)
        genres["punjabi"] = affinity(0.6)
        genres["rock"] = affinity(0.5)
        genres["classical"] = affinity(0.4)
        genres["jazz"] = affinity(0.15)
        genres["afrobeat"] = affinity(0.1)
    }

    private fun fixtureSession(): SessionState = SessionState(
        id = "session-42",
        startTs = now - 600_000L,
        daypart = BlockName.EVENING,
        dayKind = DayKind.WEEKDAY,
        window = mutableListOf(),
        sessionArtists = LinkedHashMap(),
        sessionGenres = LinkedHashMap(),
        energyTrajectory = mutableListOf(0.5, 0.5, 0.5, 0.5, 0.5, 0.5),
        instantRejects = mutableListOf(),
        completionRate = 0.8,
        dedupSet = LinkedHashMap(),
        vibe = VibeState.FLOW,
    )

    private fun track(
        id: String,
        artist: String,
        title: String,
        genre: String? = null,
        explicit: Boolean = false,
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 200.0,
        source = TrackSource.SAAVN,
        genre = genre,
        explicit = explicit,
    )

    @Test
    @DisplayName("C44: surprise meets all four constraints — energy ±0.1, affinity <0.1, genre outside top-5, clean")
    fun c44Constraints() {
        val profile = fixtureProfile()
        val session = fixtureSession()
        val catalog = listOf(
            track("s1", "mystery jazz trio", "midnight wanderings", "jazz"),
            track("s2", "afrobeat collective", "lagos nights", "afrobeat"),
            track("b1", "some hitmaker", "chart topper", "bollywood"),
            track("b2", "arijit singh", "the usual", "ghazal"),
            track("b3", "sukhwinder singh", "too loud", "jazz"),
        )
        val pick = pickSurprise(profile, session, catalog, SurpriseOpts(now = now, seed = "fixed-seed-1"))
        assertNotNull(pick)
        val energy = estimateFeatures(artist = pick!!.artist, title = pick.title, album = pick.album).energy
        val sEnergy = sessionEnergyOf(session)
        assertTrue(abs(energy - sEnergy) <= SURPRISE_ENERGY_BAND + 1e-9)
        assertTrue(artistAffinity(profile, pick.artist, now) < SURPRISE_AFFINITY_FLOOR)
        assertFalse(topGenres(profile, 5).contains((pick.genre ?: "").lowercase()))
        assertFalse(pick.explicit)
    }

    @Test
    @DisplayName("C44: explicit/queued/top-genre/familiar-only pools are honestly refused (null)")
    fun c44Refusals() {
        val profile = fixtureProfile()
        val session = fixtureSession()

        // filterClean: explicit-flagged track can never be the surprise.
        assertNull(
            pickSurprise(profile, session, listOf(track("dirty", "mystery jazz trio", "unclean anthem", "jazz", explicit = true)), SurpriseOpts(now = now, seed = "s")),
        )
        // queue exclusion
        assertNull(
            pickSurprise(profile, session, listOf(track("s1", "mystery jazz trio", "midnight wanderings", "jazz")), SurpriseOpts(now = now, seed = "s", excludeIds = listOf("s1"))),
        )
        // only top-genre tracks qualify → refuse
        assertNull(
            pickSurprise(
                profile, session,
                listOf(
                    track("b1", "some hitmaker", "chart topper", "bollywood"),
                    track("j1", "sukhwinder singh", "too loud", "jazz"),
                    track("j2", "prateek kuhad", "too quiet", "jazz"),
                ),
                SurpriseOpts(now = now, seed = "s"),
            ),
        )
        // only a familiar artist qualifies → refuse
        assertNull(
            pickSurprise(
                profile, session,
                listOf(
                    track("f1", "sonu nigam", "the usual", "ghazal"),
                    track("j1", "sukhwinder singh", "too loud", "jazz"),
                ),
                SurpriseOpts(now = now, seed = "s"),
            ),
        )
        // honest null: empty pool / out-of-band
        assertNull(pickSurprise(profile, session, emptyList(), SurpriseOpts(now = now, seed = "s")))
        assertNull(
            pickSurprise(profile, session, listOf(track("x", "sukhwinder singh", "loud", "jazz")), SurpriseOpts(now = now, seed = "s")),
        )
    }

    @Test
    @DisplayName("C44: deterministic seed session.id:now via xmur3 + mulberry32")
    fun c44Determinism() {
        val profile = fixtureProfile()
        val session = fixtureSession()
        val catalog = listOf(
            track("s1", "mystery jazz trio", "midnight wanderings", "jazz"),
            track("s2", "afrobeat collective", "lagos nights", "afrobeat"),
            track("s3", "unknown ska band", "skanking free", "ska"),
        )
        val a = pickSurprise(profile, session, catalog, SurpriseOpts(now = now, seed = "the-seed"))
        val b = pickSurprise(profile, session, catalog, SurpriseOpts(now = now, seed = "the-seed"))
        assertNotNull(a)
        assertEquals(a!!.id, b!!.id)

        // Default seed is `${session.id}:${now}`, locked to hashSeed + mulberry32.
        val c = pickSurprise(profile, session, catalog, SurpriseOpts(now = now))
        val d = pickSurprise(profile, session, catalog, SurpriseOpts(now = now))
        assertEquals(c!!.id, d!!.id)
        val idx = floor(seededRandom(hashSeed("session-42:$now"))() * 3).toInt()
        assertEquals(listOf("s1", "s2", "s3")[idx], c.id)

        // hashSeed avalanche sanity
        assertEquals(hashSeed("session-42:1700000000000"), hashSeed("session-42:1700000000000"))
        assertNotEquals(hashSeed("a"), hashSeed("b"))
        assertTrue(hashSeed("x") in 0..0xFFFFFFFFL)
    }

    @Test
    @DisplayName("C44: topGenres sorts by weight, normalizes lowercase, 6th genre outside bubble; genre-less vacuous pass")
    fun c44TopGenresBoundary() {
        val t = topGenres(fixtureProfile(), 5)
        assertEquals(listOf("bollywood", "pop", "punjabi", "rock", "classical"), t)
        assertTrue(topGenres(fixtureProfile(), 6).contains("jazz"))

        val noGenres = fixtureProfile().apply { genres.clear() }
        val session = fixtureSession()
        val catalog = listOf(track("s1", "mystery jazz trio", "midnight wanderings", null))
        assertNotNull(pickSurprise(noGenres, session, catalog, SurpriseOpts(now = now, seed = "s")))

        assertEquals(0.1, SURPRISE_ENERGY_BAND, 1e-12)
        assertEquals(0.1, SURPRISE_AFFINITY_FLOOR, 1e-12)
        assertEquals(5, SURPRISE_TOP_GENRE_COUNT)
    }
}
