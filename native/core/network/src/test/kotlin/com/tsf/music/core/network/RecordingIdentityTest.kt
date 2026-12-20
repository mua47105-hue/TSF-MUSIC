package com.tsf.music.core.network

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.countTwins
import com.tsf.music.core.model.nestedCredits
import com.tsf.music.core.model.recordingKey
import com.tsf.music.core.model.reconcileRecordings
import com.tsf.music.core.model.sameCredits
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Recording-identity locks ported from `src/api/recording.ts` (A40–A43).
 */
class RecordingIdentityTest {

    private fun track(id: String, title: String, artist: String, plays: Long? = null) = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 0.0,
        source = TrackSource.SAAVN,
        playCount = plays,
    )

    @Test
    @DisplayName("A40: recordingKey = normTitle|primaryArtist, attribution stripped, versions kept, 80-char cap")
    fun a40RecordingKey() {
        assertEquals("zalima|pritam", recordingKey("Zalima", "Pritam"))
        assertEquals("zalima|pritam", recordingKey("Zalima (From \"Dhoom 3\")", "Pritam"))
        assertEquals("zalima|pritam", recordingKey("Zalima (feat. Arijit)", "Pritam"))
        // Lofi / Remix etc. are meaning-bearing and MUST stay distinct.
        assertEquals("zalimalofi|pritam", recordingKey("Zalima Lofi", "Pritam"))
        // Diacritics fold, non-alnum collapse.
        assertEquals("zalima|pritam", recordingKey("Zālimā!", "Pritam"))
        assertEquals(80, "a".repeat(200).let { recordingKey(it, "Pritam").split("|")[0].length })
    }

    @Test
    @DisplayName("A41: sameCredits nested-set both directions with singleton primary guard")
    fun a41SameCredits() {
        assertTrue(nestedCredits(setOf("a", "b"), setOf("a", "b", "c")))
        assertTrue(nestedCredits(setOf("a", "b", "c"), setOf("a", "b")))
        assertFalse(nestedCredits(emptySet(), setOf("a")))

        // Equal sets always match.
        assertTrue(sameCredits(setOf("pritam", "arijit"), setOf("pritam", "arijit")))
        // Smaller {X} must equal the LARGER row's PRIMARY credit.
        assertTrue(
            sameCredits(
                setOf("pritam"),
                setOf("pritam", "arijit"),
                primaryA = "Pritam",
                primaryB = "Pritam", // already-extracted PRIMARY credit
            ),
        )
        assertFalse(
            sameCredits(
                setOf("pritam"),
                setOf("pritam", "arijit"),
                primaryA = "Pritam",
                primaryB = "Arijit Singh", // featured re-list stays separate
            ),
        )
        // Non-singleton nested sets are fine without the guard.
        assertTrue(sameCredits(setOf("pritam", "arijit"), setOf("pritam", "arijit", "other")))
    }

    @Test
    @DisplayName("A42: countTwins requires both >=100,000 and |delta| <=1000")
    fun a42CountTwins() {
        assertTrue(countTwins(200_000L, 200_500L))
        assertTrue(countTwins(100_000L, 101_000L))
        assertFalse(countTwins(99_999L, 100_000L))
        assertFalse(countTwins(200_000L, 201_001L))
        assertFalse(countTwins(null, 200_000L))
        assertFalse(countTwins(200_000L, null))
    }

    @Test
    @DisplayName("A43: reconcileRecordings is order-preserving, idempotent, collapses nested credits")
    fun a43ReconcileRecordings() {
        val first = track("1", "Zalima", "Pritam", 200_000L)
        val relist = track("2", "Zalima", "Pritam feat. Arijit", 205_000L)
        val distinct = track("3", "Zalima Lofi", "Pritam", 500L)

        val out = reconcileRecordings(listOf(first, relist, distinct))
        assertEquals(listOf("1", "3"), out.map { it.id })
        // Idempotent at every merge point.
        assertEquals(out.map { it.id }, reconcileRecordings(out).map { it.id })

        // Play-count twins collapse even when the singleton-guard blocks
        // sameCredits (nested credits, but the featured re-list is primary).
        val a = track("4", "Song", "Pritam", 500_000L)
        val b = track("5", "Song", "Arijit feat. Pritam", 500_400L)
        assertEquals(listOf("4"), reconcileRecordings(listOf(a, b)).map { it.id })
    }
}
