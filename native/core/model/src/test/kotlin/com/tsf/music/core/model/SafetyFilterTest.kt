package com.tsf.music.core.model

import com.tsf.music.core.testing.DodgeCorpus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class SafetyFilterTest {
    private val expectedRaw = listOf(
        "fuck", "fuk", "fck", "shit", "bitch", "bastard", "asshole",
        "nigg", "dick", "pussy", "cunt", "whore", "slut",
        "porn", "porno", "xxx", "nude", "naked", "boobs", "titties",
        "sex", "sexy moan", "orgasm", "moaning", "erotic",
        "weed", "cocaine", "meth", "vagina", "penis", "jerk off", "blowjob", "handjob",
        "chutiya", "chutiye", "bhosdi", "bhosda", "bhosada", "bhens", "behenchod", "bhenchod",
        "madarchod", "maderchod", "gaand", "gandu", "randi",
        "lund", "lauda", "lawda", "loda", "choot", "chutmar", "betichod",
        "harami", "haramkhor", "kutte", "kutti", "kamina", "saala", "saali",
        "tatte", "tatti", "jhaat", "jhant",
        "maa chod", "motherfucker", "bsdk",
    )

    @DisplayName("A44: blocklist is verbatim (67 entries, boundary-safe >=3 chars)")
    @Test
    fun blocklistVerbatim() {
        assertEquals(expectedRaw, SafetyFilter.RAW_BLOCKLIST)
        assertEquals(67, SafetyFilter.RAW_BLOCKLIST.size)
        assertEquals(expectedRaw.map { it.trim() }.filter { it.length >= 3 }, SafetyFilter.BOUNDARY_SAFE)
        assertTrue(SafetyFilter.BOUNDARY_SAFE.all { it.length >= 3 })
    }

    @DisplayName("A44: left-boundary regex (^|[^a-z]) with prefix-matching right side")
    @Test
    fun boundaryRule() {
        assertTrue(SafetyFilter.hasBlockedTerm("fuck"))
        assertTrue(SafetyFilter.hasBlockedTerm("FUCK"))
        assertTrue(SafetyFilter.hasBlockedTerm("fucking")) // prefix match, no right boundary
        assertTrue(SafetyFilter.hasBlockedTerm("Moby Dick"))
        assertTrue(SafetyFilter.hasBlockedTerm("dickhead"))
        assertFalse(SafetyFilter.hasBlockedTerm("adick")) // left boundary enforced
        assertFalse(SafetyFilter.hasBlockedTerm("adickhead"))
        assertTrue(SafetyFilter.hasBlockedTerm("@dick")) // non-letter is a boundary
        assertTrue(SafetyFilter.hasBlockedTerm("dick.head")) // separator normalizes to space
        assertFalse(SafetyFilter.hasBlockedTerm(""))
        assertFalse(SafetyFilter.hasBlockedTerm(null))
        assertFalse(SafetyFilter.hasBlockedTerm("Tum Hi Ho by Arijit Singh"))
        assertFalse(SafetyFilter.hasBlockedTerm("Kun Faya Kun"))
        assertFalse(SafetyFilter.hasBlockedTerm("Cocktail movie songs"))
    }

    @DisplayName("A44: compact-dodge pass strips non-a-z and catches all seven stems")
    @Test
    fun compactDodgeStems() {
        val stemDodges = listOf(
            "f.u.c.k",
            "f_u_c_k",
            "f-u-c-k",
            "f u c k",
            "b.h.o.s.d.i",
            "m.a.d.a.r.c.h.o.d",
            "behen_chod",
            "ch.u.t.i.y.a",
            "r.a.n.d.i",
            "g.a.n.d.u",
        )
        for (raw in stemDodges) {
            assertTrue(SafetyFilter.hasBlockedTerm(raw), "expected compact-dodge catch for $raw")
        }
    }

    @DisplayName("A44: dodge corpus for fuck/bhosdi/madarchod catches >=60%")
    @Test
    fun dodgeCorpusThreshold() {
        for (term in listOf("fuck", "bhosdi", "madarchod")) {
            val patterns = DodgeCorpus.of(term)
            val caught = patterns.count { SafetyFilter.hasBlockedTerm(it) }
            val required = kotlin.math.ceil(patterns.size * 0.6).toInt()
            assertTrue(caught >= required, "term=$term caught=$caught required=$required")
        }
    }

    @DisplayName("A45: isClean honors explicit flag + title/artist/album blocklist")
    @Test
    fun isCleanLayers() {
        assertFalse(SafetyFilter.isClean(ExplicitFlagged(title = "Clean Song", explicit = true)))
        assertFalse(SafetyFilter.isClean(ExplicitFlagged(title = "Fucking Perfect")))
        assertFalse(SafetyFilter.isClean(ExplicitFlagged(title = "Clean", artist = "Madarchod Crew")))
        assertFalse(SafetyFilter.isClean(ExplicitFlagged(title = "Clean", album = "The Pussy Album")))
        assertTrue(SafetyFilter.isClean(ExplicitFlagged(title = "Tum Hi Ho", artist = "Arijit Singh")))
    }

    @DisplayName("A45: filterClean drops explicit/blocked rows and preserves order")
    @Test
    fun filterCleanTracks() {
        fun track(id: String, title: String, artist: String = "Clean Artist", album: String? = null, explicit: Boolean = false) =
            Track(
                id = id,
                title = title,
                artist = artist,
                artwork = "",
                duration = 200.0,
                source = TrackSource.SAAVN,
                album = album,
                explicit = explicit,
            )

        val input = listOf(
            track("1", "Tum Hi Ho"),
            track("2", "Explicit Anthem", explicit = true),
            track("3", "Fuck This"),
            track("4", "Clean", artist = "Bitch Boy"),
            track("5", "Kun Faya Kun", album = "Rockstar"),
        )
        val out = SafetyFilter.filterClean(input)
        assertEquals(listOf("1", "5"), out.map { it.id })
    }

    @DisplayName("A45: collectionIsClean gates title + subtitle (like saavn collectionIsClean)")
    @Test
    fun collectionGate() {
        val clean = Collection(id = "c1", title = "Bollywood Hits", subtitle = "Top 50", artwork = "")
        val explicitSubtitle = Collection(id = "c2", title = "Bollywood Hits", subtitle = "Fucking Best", artwork = "")
        val explicitTitle = Collection(id = "c3", title = "Pussy Playlist", subtitle = "Clean", artwork = "")
        assertTrue(SafetyFilter.collectionIsClean(clean))
        assertFalse(SafetyFilter.collectionIsClean(explicitSubtitle))
        assertFalse(SafetyFilter.collectionIsClean(explicitTitle))
        val filtered = SafetyFilter.filterCleanCollections(listOf(clean, explicitSubtitle, explicitTitle))
        assertEquals(listOf("c1"), filtered.map { it.id })
    }
}
