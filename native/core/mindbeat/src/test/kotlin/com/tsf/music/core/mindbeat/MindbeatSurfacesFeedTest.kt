package com.tsf.music.core.mindbeat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Wave 4 L5c lock tests — C45 dynamic feed song queries + search vibe
 * context, ported from `tests/ai/feed_query_locks.test.ts`.
 */
class MindbeatSurfacesFeedTest {
    private val now = 1_750_000_000_000L

    private fun session(vibe: VibeState): SessionState = SessionState(
        id = "s-feed",
        startTs = now,
        daypart = BlockName.EVENING,
        dayKind = DayKind.WEEKDAY,
        window = mutableListOf(),
        sessionArtists = LinkedHashMap(),
        sessionGenres = LinkedHashMap(),
        energyTrajectory = mutableListOf(),
        instantRejects = mutableListOf(),
        completionRate = 0.0,
        dedupSet = LinkedHashMap(),
        vibe = vibe,
    )

    private fun profile(): TasteProfile = emptyProfile(now).apply {
        genres["__high_energy"] = AffinityEntry(9.0, now, 3)
        genres["punjabi"] = AffinityEntry(4.0, now, 3)
        genres["indie"] = AffinityEntry(2.0, now, 2)
        genres["low_weight"] = AffinityEntry(0.4, now, 1)
        languages["hindi"] = AffinityEntry(5.0, now, 5)
        languages["english"] = AffinityEntry(1.0, now, 2)
        languages["tamil"] = AffinityEntry(0.2, now, 1)
    }

    @Test
    @DisplayName("C45: feed ladder excludes __mood buckets, dedups, reads real genre/language weights")
    fun c45Ladder() {
        val queries = feedSongQueries(profile(), session(VibeState.WARMUP))
        assertTrue(queries.isNotEmpty())
        assertTrue(queries.all { !it.contains("__") })
        assertEquals(queries.size, queries.toSet().size)
        assertTrue(queries.any { it.contains("punjabi") })
        assertTrue(queries.contains("punjabi songs"))
        assertTrue(queries.contains("indie songs"))
        assertTrue(queries.contains("hindi hits"))
        assertTrue(queries.contains("english hits"))
        // low-weight genre/language excluded
        assertFalse(queries.any { it.contains("low_weight") })
        assertFalse(queries.any { it.contains("tamil") })
        assertTrue(queries.size <= 12)
    }

    @Test
    @DisplayName("C45: vibe×genre×language combos for WIND_DOWN/PEAK/FLOW/SKIP_STORM, whitespace-normalized, cap 12")
    fun c45VibeCombos() {
        val wind = feedSongQueries(profile(), session(VibeState.WIND_DOWN))
        assertTrue(wind.contains("lofi punjabi"))
        assertTrue(wind.contains("soft hindi songs"))
        assertTrue(wind.contains("offline".let { "hindi hits" }))

        val peak = feedSongQueries(profile(), session(VibeState.PEAK))
        assertTrue(peak.contains("party punjabi"))
        assertTrue(peak.contains("workout hindi songs"))
        assertTrue(peak.contains("hindi party"))
        assertTrue(peak.contains("english party"))

        val flow = feedSongQueries(profile(), session(VibeState.FLOW))
        assertTrue(flow.contains("hits punjabi"))
        assertTrue(flow.contains("vibes hindi songs"))
        assertTrue(flow.contains("hindi hits"))

        val storm = feedSongQueries(profile(), session(VibeState.SKIP_STORM))
        assertTrue(storm.contains("calm punjabi"))
        assertTrue(storm.contains("smooth hindi songs"))

        // Whitespace normalization of keys yields deduped clean queries.
        val messy = emptyProfile(now).apply {
            genres["  indie   pop "] = AffinityEntry(3.0, now, 2)
            genres["indie pop"] = AffinityEntry(2.0, now, 2)
        }
        val deduped = feedSongQueries(messy, session(VibeState.WARMUP))
        assertEquals(listOf("indie pop songs"), deduped)
        assertTrue(deduped.size <= 12)
    }

    @Test
    @DisplayName("C45: kill switch silences generator (legacy first query 'top songs') + null vibe context")
    fun c45KillSwitchAndLegacy() {
        assertEquals("top songs", LEGACY_FEED_FIRST_QUERY)
        val disabledQueries = feedSongQueries(profile(), session(VibeState.PEAK), disabled = true)
        assertTrue(disabledQueries.isEmpty())
        // The pager's fallback ladder: empty yield ⇒ byte-identical legacy "top songs".
        assertEquals(listOf("top songs"), disabledQueries.ifEmpty { listOf(LEGACY_FEED_FIRST_QUERY) })

        assertNull(searchVibeContext(session(VibeState.PEAK), disabled = true))
        assertNull(searchVibeContext(session(VibeState.WARMUP)))
        assertNull(searchVibeContext(session(VibeState.EXPLORING)))
    }

    @Test
    @DisplayName("C45: session-aware search vibe context maps PEAK/FLOW/WIND_DOWN to target energy + 0.5 bonus")
    fun c45SearchVibeContext() {
        val peak = searchVibeContext(session(VibeState.PEAK))
        assertNotNull(peak)
        assertEquals(0.85, peak!!.targetEnergy, 1e-12)
        assertEquals(0.5, peak.maxBonus, 1e-12)
        assertEquals(0.7, searchVibeContext(session(VibeState.FLOW))!!.targetEnergy, 1e-12)
        assertEquals(0.2, searchVibeContext(session(VibeState.WIND_DOWN))!!.targetEnergy, 1e-12)
        assertEquals(SearchVibe.MAX_BONUS, peak.maxBonus, 1e-12)
    }
}
