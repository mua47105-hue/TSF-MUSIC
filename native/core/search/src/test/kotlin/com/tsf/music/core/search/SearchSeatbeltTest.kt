package com.tsf.music.core.search

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** B24 seatbelt final-paint law (`src/search/seatbelt.ts`). */
class SearchSeatbeltTest {
    private fun track(id: String) = Track(
        id = id,
        title = "Title $id",
        artist = "Artist",
        artwork = "",
        duration = 200.0,
        source = TrackSource.SAAVN,
    )

    @Test
    @DisplayName("B24: late empty + prev non-empty ⇒ keep prev; all other combinations ⇒ late wins")
    fun b24SeatbeltPaint() {
        val early = listOf(track("a"), track("b"))
        val late = listOf(track("c"))

        // late zero can't unsee rows already painted (same reference kept)
        val kept = seatbeltPaint(emptyList(), early)
        assertSame(early, kept)
        assertEquals(listOf("a", "b"), kept.map { it.id })

        // a real late result still replaces stale rows
        assertEquals(listOf("c"), seatbeltPaint(late, early).map { it.id })
        // late result into empty prev
        assertEquals(listOf("c"), seatbeltPaint(late, emptyList()).map { it.id })
        // both empty stays honest zero
        assertTrue(seatbeltPaint(emptyList(), emptyList()).isEmpty())
    }
}
