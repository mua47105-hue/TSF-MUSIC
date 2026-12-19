package com.tsf.music.core.database

import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.recordingKey
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** E4/E10/E11 — verbatim store keys, honest defaults, display-lens and library order. */
class StoreKeysTest {

    private fun track(id: String, title: String = "Zalima", artist: String = "Pritam") = Track(
        id = id, title = title, artist = artist, artwork = "old", duration = 100.0,
        source = TrackSource.SAAVN, album = "old-album",
    )

    @AfterEach
    fun tearDown() {
        MetaOverrides.resetForTests()
        DatabaseRuntime.resetForTests()
    }

    @Test
    @DisplayName("E4: every tsf.* store key literal and cap is verbatim from store.ts")
    fun e4StoreKeys() {
        assertEquals("tsf.favorites.v1", StoreKeys.FAVORITES)
        assertEquals("tsf.recents.v1", StoreKeys.RECENTS)
        assertEquals("tsf.recentSearches.v1", StoreKeys.RECENT_SEARCHES)
        assertEquals("tsf.downloads.v1", StoreKeys.DOWNLOADS)
        assertEquals("tsf.chartsCache.v1", StoreKeys.CHARTS_CACHE)
        assertEquals("tsf.homeFeedCache.v1", StoreKeys.HOME_FEED_CACHE)
        assertEquals("tsf.playlists.v1", StoreKeys.PLAYLISTS)
        assertEquals("tsf.playCounts.v1", StoreKeys.PLAY_COUNTS)
        assertEquals("tsf.dailyMixes.v1", StoreKeys.DAILY_MIXES)
        assertEquals("tsf.weeklyCrate.v1", StoreKeys.WEEKLY_CRATE)
        assertEquals("tsf.autoplay.v1", StoreKeys.AUTOPLAY)
        assertEquals("tsf.smartShuffle.v1", StoreKeys.SMART_SHUFFLE)
        assertEquals("tsf.dataSaver.v1", StoreKeys.DATA_SAVER)
        assertEquals("tsf.reducedHaptics.v1", StoreKeys.REDUCED_HAPTICS)
        assertEquals("tsf.hapticGenreMode.v1", StoreKeys.HAPTIC_GENRE_MODE)
        assertEquals("tsf.smartVolume.v1", StoreKeys.SMART_VOLUME)
        assertEquals("tsf.crossfade.v1", StoreKeys.CROSSFADE)
        assertEquals("tsf.playbackRate.v1", StoreKeys.PLAYBACK_RATE)
        assertEquals("tsf.metaOverrides.v1", StoreKeys.META_OVERRIDES)
        assertEquals(500, StoreKeys.FAVORITES_CAP)
        assertEquals(50, StoreKeys.RECENTS_CAP)
        assertEquals(12, StoreKeys.RECENT_SEARCHES_CAP)
        assertEquals(300, StoreKeys.PLAY_COUNTS_CAP)
        assertEquals(6L * 60L * 60L * 1000L, StoreKeys.CACHE_TTL_MS)
    }

    @Test
    @DisplayName("E4: default semantics — autoplay ON, null playback knobs, corrupt haptic mode -> auto")
    fun e4Defaults() {
        assertTrue(StoreDefaults.autoplay(null))
        assertFalse(StoreDefaults.autoplay(false))
        assertFalse(StoreDefaults.smartShuffle(null))
        assertFalse(StoreDefaults.dataSaver(null))
        assertEquals("auto", StoreDefaults.hapticGenreMode(null))
        assertEquals("auto", StoreDefaults.hapticGenreMode(""))
        assertEquals("auto", StoreDefaults.hapticGenreMode("random"))
        // TS truth (store.ts:433-436): only 'uniform'/'off' are valid; the
        // legacy 'on' literal is corrupt data and must degrade to 'auto'.
        assertEquals("auto", StoreDefaults.hapticGenreMode("on"))
        assertEquals("uniform", StoreDefaults.hapticGenreMode("uniform"))
        assertEquals("off", StoreDefaults.hapticGenreMode("off"))
        assertTrue(StoreDefaults.smartVolume(null))
        assertEquals(0, StoreDefaults.crossfade(null))
        assertEquals(1.0, StoreDefaults.playbackRate(null))
    }

    @Test
    @DisplayName("E10: meta overrides whitelist four fields; no override => identity passthrough")
    fun e10MetaOverrides() {
        val t = track("1")
        MetaOverrides.init { emptyMap() }
        assertTrue(MetaOverrides.apply(t, MetaOverrides.getSync()) === t)

        val clean = MetaOverrides.sanitizeFields("  New  ", "Artist", null, "https://art")
        assertEquals("New", clean?.title)
        assertEquals("Artist", clean?.artist)
        assertEquals(null, clean?.album)
        assertEquals("https://art", clean?.artwork)
        assertEquals(null, MetaOverrides.sanitizeFields(null, " ", null, null))

        val persisted = ArrayList<Map<String, MetaOverride>>()
        val map = MetaOverrides.save(recordingKey(t), clean!!, 5_000L) { persisted.add(it) }
        assertEquals(1, persisted.size)
        val applied = MetaOverrides.apply(t, map)
        assertNotEquals(t.title, applied.title)
        assertEquals("New", applied.title)
        assertEquals("old-album", applied.album) // untouched field passes through
        assertEquals(t.id, applied.id)
        assertEquals(t.duration, applied.duration)
    }

    @Test
    @DisplayName("E11: pinned crates first (newest pin top); unpinned keep caller order")
    fun e11LibraryOrder() {
        fun pl(id: String, pinnedAt: Long?) = Playlist(
            id = id, name = id.uppercase(), createdAt = 0L, tracks = emptyList(), pinnedAt = pinnedAt,
        )
        val a = pl("a", null)
        val b = pl("b", 100L)
        val c = pl("c", 300L)
        val d = pl("d", null)
        assertEquals(listOf("c", "b", "a", "d"), sortPlaylistsPinnedFirst(listOf(a, b, c, d)).map { it.id })
        assertEquals(listOf("a", "d"), sortPlaylistsPinnedFirst(listOf(a, d)).map { it.id })
    }
}
