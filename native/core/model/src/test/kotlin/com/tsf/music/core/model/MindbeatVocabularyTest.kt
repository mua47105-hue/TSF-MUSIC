package com.tsf.music.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class MindbeatVocabularyTest {
    @DisplayName("C1: 20 event types match the locked ledger enum")
    @Test
    fun eventTypes() {
        val expected = listOf(
            "SESSION_START", "APP_BACKGROUND", "TRACK_START", "TRACK_HEARTBEAT",
            "TRACK_SKIP", "TRACK_END", "TRACK_SEEK", "TRACK_LIKE", "TRACK_UNLIKE",
            "TRACK_DOWNLOAD", "QUEUE_ADD_MANUAL", "QUEUE_REMOVE", "REC_EXPOSURE",
            "SEARCH_QUERY", "SEARCH_CLICK", "PLAYLIST_SAVE_AI", "AI_REGENERATE",
            "NOT_FOR_ME", "STATION_ENDED", "SINGALONG_DWELL",
        )
        assertEquals(20, expected.size)
        assertEquals(expected, EventType.entries.map { it.wire })
        assertEquals(expected, EventType.entries.map { it.name })
    }

    @DisplayName("C1: 15 source surfaces match the closed enum")
    @Test
    fun sourceSurfaces() {
        val expected = listOf(
            "user_playlist", "user_queue", "search", "chart", "daily_mix",
            "weekly_crate", "smart_shuffle", "radio", "daylist", "on_the_rise",
            "ai_playlist", "liked", "album", "artist_page", "home_feed",
        )
        assertEquals(15, expected.size)
        assertEquals(expected, SourceSurface.entries.map { it.wire })
    }

    @DisplayName("C1: grade weights are exact (REPLAY effective = 3.0)")
    @Test
    fun gradeWeights() {
        assertEquals(-3.0, GradeWeights.INSTANT_REJECT)
        assertEquals(-1.5, GradeWeights.EARLY_SKIP)
        assertEquals(-0.5, GradeWeights.MID_SKIP)
        assertEquals(0.5, GradeWeights.LATE_SKIP)
        assertEquals(2.0, GradeWeights.COMPLETED)
        assertEquals(1.0, GradeWeights.REPLAY_BONUS)
        assertEquals(4.0, GradeWeights.HEART)
        assertEquals(1.0, GradeWeights.HEART_CONTRADICT)
        assertEquals(2.5, GradeWeights.DOWNLOAD)
        assertEquals(-4.0, GradeWeights.NOT_FOR_ME_TRACK)
        assertEquals(-1.0, GradeWeights.NOT_FOR_ME_ARTIST)
        assertEquals(3.0, GradeWeights.REPLAY_EFFECTIVE)
    }

    @DisplayName("C1: 10 listen grades and 9 decision reason codes are closed")
    @Test
    fun listenGradesAndReasonCodes() {
        assertEquals(
            listOf(
                "INSTANT_REJECT", "EARLY_SKIP", "MID_SKIP", "LATE_SKIP", "COMPLETED",
                "REPLAY", "HEART", "HEART_CONTRADICT", "DOWNLOAD", "NOT_FOR_ME",
            ),
            ListenGrade.entries.map { it.wire },
        )
        assertEquals(
            listOf(
                "BECAUSE_PLAYED", "BECAUSE_HEARTED", "NEIGHBOR", "FLOW_NEXT",
                "SOUND_ALIKE", "FITS_BLOCK", "SESSION_CONTINUITY", "FRESH_FIND",
                "BACK_FOR_MORE",
            ),
            ReasonCode.entries.map { it.wire },
        )
    }

    @DisplayName("B17 vocabulary: 5 search reason codes + fixed lines verbatim")
    @Test
    fun searchReasonLines() {
        assertEquals(
            listOf("MATCHES_SEARCH", "LYRIC_MATCH", "YOU_LISTEN", "YOUR_PAST_CLICK", "PROVIDER_TOP"),
            SearchReasonCode.entries.map { it.wire },
        )
        assertEquals("Best match for your search", ReasonLines.forSearchCode(SearchReasonCode.MATCHES_SEARCH))
        assertEquals("Matches the lyric you typed", ReasonLines.forSearchCode(SearchReasonCode.LYRIC_MATCH))
        assertEquals("You listen to this artist a lot", ReasonLines.forSearchCode(SearchReasonCode.YOU_LISTEN))
        assertEquals("You chose this for this search before", ReasonLines.forSearchCode(SearchReasonCode.YOUR_PAST_CLICK))
        assertEquals("Top result from the catalog", ReasonLines.forSearchCode(SearchReasonCode.PROVIDER_TOP))
    }

    @DisplayName("C3/C1 support: reasonLine() fixed lines for all 9 decision codes")
    @Test
    fun decisionReasonLines() {
        assertEquals("Because you play Arijit Singh a lot", ReasonLines.forCode(ReasonCode.BECAUSE_PLAYED, "Arijit Singh"))
        assertEquals("Because you play this artist a lot", ReasonLines.forCode(ReasonCode.BECAUSE_PLAYED))
        assertEquals("You loved Arijit Singh songs", ReasonLines.forCode(ReasonCode.BECAUSE_HEARTED, "Arijit Singh"))
        assertEquals("You loved this artist's songs", ReasonLines.forCode(ReasonCode.BECAUSE_HEARTED))
        assertEquals("You keep playing this next to Pritam", ReasonLines.forCode(ReasonCode.NEIGHBOR, "Pritam"))
        assertEquals("You keep playing this next to similar songs", ReasonLines.forCode(ReasonCode.NEIGHBOR))
        assertEquals("Keeps your flow going", ReasonLines.forCode(ReasonCode.FLOW_NEXT))
        assertEquals("Sounds like what you picked", ReasonLines.forCode(ReasonCode.SOUND_ALIKE))
        assertEquals("Fits your right-now sound", ReasonLines.forCode(ReasonCode.FITS_BLOCK))
        assertEquals("Keeps tonight's mood going", ReasonLines.forCode(ReasonCode.SESSION_CONTINUITY))
        assertEquals("A fresh find — see if it sticks", ReasonLines.forCode(ReasonCode.FRESH_FIND))
        assertEquals("You replayed this last week", ReasonLines.forCode(ReasonCode.BACK_FOR_MORE))
    }

    @DisplayName("model: domain types carry expected defaults and collections")
    @Test
    fun domainTypesDefaults() {
        val track = Track(
            id = "t1",
            title = "Tum Hi Ho",
            artist = "Arijit Singh",
            artwork = "https://example.test/art.jpg",
            duration = 261.0,
            source = TrackSource.SAAVN,
        )
        assertEquals(false, track.previewOnly)
        assertEquals(false, track.explicit)
        assertEquals(false, track.rescued)
        assertEquals(false, track.lyricMatch)
        assertEquals(false, track.isRecommended)
        assertEquals(false, track.exploration)
        assertEquals(YtKind.SONG.wire, "song")
        assertEquals(RescueRung.YOUTUBE.wire, "youtube")
        assertEquals(SigState.PARTIAL.wire, "partial")
        assertEquals(CollectionKind.CHART.wire, "chart")
        val crate = WeeklyCrate("w", "The Crate", "sub", "art", listOf(track), "2026-W40")
        assertEquals(1, crate.tracks.size)
        val playlist = Playlist("p", "My List", 1L, listOf(track))
        assertEquals(null, playlist.pinnedAt)
        assertEquals(false, playlist.aiGenerated)
        val search = SearchResult(listOf(track), degraded = false)
        assertEquals(1, search.tracks.size)
    }
}
