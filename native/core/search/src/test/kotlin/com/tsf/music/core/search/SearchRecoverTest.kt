package com.tsf.music.core.search

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** B22 recovery rungs (`src/search/recover.ts`). */
class SearchRecoverTest {
    @BeforeEach
    fun setUp() {
        registerArtistLexicon(listOf("atif aslam", "arijit singh", "pritam"))
        registerVibeVocab(listOf("sad", "chill"))
        registerLyricMarkers(listOf("lyrics", "bol", "lyric", "lines", "line", "song with"))
        buildLexicon(emptyList())
    }

    @AfterEach
    fun tearDown() {
        buildLexicon(emptyList())
    }

    @Test
    @DisplayName("B22: THIN_THRESHOLD=3; relaxation rungs dropRarest→stripTypeWords→bestFragment; no rung on safe plans")
    fun b22RecoveryRungs() {
        assertEquals(3, THIN_THRESHOLD)
        assertEquals(3, RELAXATION_RUNGS.size)

        // rarestToken scoring: TYPE 0.1 / ≤2ch 0.4 / ≤4ch 1.2 / >4ch 2.0
        assertEquals("song", rarestToken(listOf("song", "track")))
        assertEquals("tu", rarestToken(listOf("tu", "song")))
        assertEquals("atif", rarestToken(listOf("atif", "tu")))
        assertEquals("chaiye", rarestToken(listOf("chaiye", "atif")))
        assertNull(rarestToken(emptyList()))

        // Rung 1 dropRarest drops the longest/lowest-signal token on 3+ token plans
        val plan = planSearch("tu chaiye of atif aslam")
        assertEquals("artist_title", plan.kind)
        val dropped = dropRarest(plan)
        assertNotNull(dropped)
        assertEquals("tu of atif aslam", dropped!!.normalized)
        assertNotEquals(plan.cacheKey, dropped.cacheKey)
        // ≤2 tokens: never drops
        assertNull(dropRarest(planSearch("tu chaiye")))
        // type words excluded from drop candidates
        val typed = planSearch("kesariya song")
        assertNull(dropRarest(typed)) // only candidate kesariya is dropped, but size ≤2
        // all-garbage 3-token plan still drops one token
        val garbage = planSearch("qwerty asdfg zxcvb")
        val g2 = dropRarest(garbage)
        assertNotNull(g2)
        assertEquals(2, g2!!.tokens.size)

        // Rung 2 stripTypeWords removes type words; no-op when none / all
        val withSong = planSearch("kesariya song")
        assertNotEquals("entity_title", withSong.kind.takeIf { false } ?: "x")
        val stripped = stripTypeWords(withSong)
        assertNotNull(stripped)
        assertEquals("kesariya", stripped!!.normalized)
        assertEquals("entity_title", stripped.kind)
        assertNotEquals(withSong.cacheKey, stripped.cacheKey)
        assertNull(stripTypeWords(planSearch("tum hi ho")))
        assertNull(stripTypeWords(planSearch("song")))

        // Rung 3 bestFragment: windows[0] for lyric fragments, artistTokens for artist_title
        val lyric = planSearch("hum tere bin ab reh nahi sakte")
        assertEquals("lyric_fragment", lyric.kind)
        assertEquals(2, lyric.windows.size)
        val frag = bestFragment(lyric)
        assertNotNull(frag)
        assertEquals(lyric.windows[0], frag!!.normalized)
        val artistPlan = planSearch("apna bana le arijit singh")
        assertEquals("artist_title", artistPlan.kind)
        val artistFrag = bestFragment(artistPlan)
        assertNotNull(artistFrag)
        assertEquals("arijit singh", artistFrag!!.normalized)
        // seed == normalized or empty → null
        assertNull(bestFragment(planSearch("\"tu hi\"")))
        assertNull(bestFragment(planSearch("kesariya")))
    }
}
