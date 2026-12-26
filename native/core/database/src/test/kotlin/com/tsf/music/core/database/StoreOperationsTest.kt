package com.tsf.music.core.database

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** E4/E12 — real store.ts operations over a portable in-memory KV seam. */
class StoreOperationsTest {

    /** Test-only backend; production Android uses SharedPreferences/DataStore. */
    private class MemoryKv : KeyValueStore {
        private val map = LinkedHashMap<String, String>()
        @Synchronized override fun get(key: String) = map[key]
        @Synchronized override fun set(key: String, value: String) { map[key] = value }
        @Synchronized override fun remove(key: String) { map.remove(key) }
        fun raw(key: String) = map[key]
    }

    private lateinit var kv: MemoryKv
    private var clock = 1_000_000L
    private lateinit var store: TsfStore

    private fun setUp() {
        kv = MemoryKv()
        clock = 1_000_000L
        store = TsfStore(kv, now = { clock })
    }

    private fun track(id: String, stream: String? = null, genre: String? = null) = Track(
        id = id, title = "Title $id", artist = "Artist ${id.toIntOrNull()?.rem(3) ?: 0}",
        artwork = "art/$id", duration = 200.0, source = TrackSource.SAAVN,
        streamUrl = stream, genre = genre,
    )

    @AfterEach
    fun tearDown() { DatabaseRuntime.resetForTests() }

    @Test
    @DisplayName("E4: favorites cap 500, stale streamUrl stripped, toggle removes by id")
    fun e4Favorites() {
        setUp()
        for (i in 0 until 501) store.toggleFavorite(track("t$i", stream = "https://expired/$i.m4a"))
        val favs = store.getFavorites()
        assertEquals(500, favs.size)
        assertEquals("t500", favs.first().id) // newest first
        assertTrue(favs.all { it.streamUrl == null }, "no IP-bound streamUrl is persisted")
        assertFalse(favs.any { it.id == "t0" }, "oldest row evicted at cap")

        assertTrue(store.isFavorite(track("t500")))
        assertFalse(store.toggleFavorite(track("t500"))) // second toggle removes
        assertFalse(store.isFavorite(track("t500")))
    }

    @Test
    @DisplayName("E4: genre backfill fills a missing tag once and never overwrites an existing one")
    fun e4GenreBackfill() {
        setUp()
        store.toggleFavorite(track("g1"))
        assertTrue(store.backfillFavoriteGenre("g1", "indo-pop"))
        assertFalse(store.backfillFavoriteGenre("g1", "ghazal"))
        assertEquals("indo-pop", store.getFavorites().first().genre)
        assertFalse(store.backfillFavoriteGenre("missing", "x"))
        assertFalse(store.backfillFavoriteGenre("g1", ""))
    }

    @Test
    @DisplayName("E4: recents cap 50 with id dedupe; searches cap 12, trimmed, case-insensitive dedupe")
    fun e4RecentsAndSearches() {
        setUp()
        for (i in 0 until 60) store.pushRecent(track("r$i"))
        store.pushRecent(track("r59"))
        val recent = store.getRecents()
        assertEquals(50, recent.size)
        assertEquals("r59", recent.first().id)
        assertEquals(1, recent.count { it.id == "r59" })

        for (q in listOf("  Goa  ", "goa", "Heartbreak", "  ", "x")) store.pushRecentSearch(q)
        // Case-insensitive dedupe: the newest spelling wins (TS unshift semantics).
        assertEquals(listOf("x", "Heartbreak", "goa"), store.getRecentSearches())
        for (i in 0 until 20) store.pushRecentSearch("q$i")
        assertEquals(12, store.getRecentSearches().size)
        store.clearRecentSearches()
        assertTrue(store.getRecentSearches().isEmpty())
    }

    @Test
    @DisplayName("E4: play counts cap 300 by oldest lastAt; stats are honest aggregates")
    fun e4PlayCounts() {
        setUp()
        for (i in 0 until 305) {
            clock = 1_000L + i
            store.incrementPlayCount(track("p$i"))
        }
        val counts = store.getPlayCounts()
        assertEquals(300, counts.size)
        assertFalse(counts.containsKey("p0")) // oldest lastAt evicted
        assertTrue(counts.containsKey("p304"))
        clock = 9_999L
        store.incrementPlayCount(track("p304"))
        assertEquals(2, store.getPlayCounts()["p304"]!!.count)

        val stats = store.getStats()
        assertEquals(301, stats.totalPlays)
        assertEquals(300, stats.distinctTracks)
        assertTrue(stats.topTracks.size <= 10)
        assertTrue(stats.topArtists.size <= 8)
    }

    @Test
    @DisplayName("E4: playlists persist pinnedAt; track add dedupes by id; rename/delete round-trip")
    fun e4Playlists() {
        setUp()
        val a = store.createPlaylist("  Mixtape  ", listOf(track("s1")))
        assertEquals("Mixtape", a.name)
        val b = store.createPlaylist("")
        assertEquals("New Playlist", b.name)
        assertFalse(store.addTrackToPlaylist("absent", track("s9")))
        assertTrue(store.addTrackToPlaylist(a.id, track("s1"))) // already present
        assertEquals(1, store.getPlaylists().first { it.id == a.id }.tracks.size)
        assertTrue(store.addTrackToPlaylist(a.id, track("s2")))
        assertEquals(2, store.getPlaylists().first { it.id == a.id }.tracks.size)
        store.removeTrackFromPlaylist(a.id, "s1")
        assertEquals(1, store.getPlaylists().first { it.id == a.id }.tracks.size)

        store.setPlaylistPinned(b.id, true)
        val pinned = store.getPlaylists().first { it.id == b.id }.pinnedAt
        assertEquals(1_000_000L, pinned)
        store.setPlaylistPinned(b.id, false)
        assertNull(store.getPlaylists().first { it.id == b.id }.pinnedAt)
        store.renamePlaylist(a.id, "  Renamed ")
        assertEquals("Renamed", store.getPlaylists().first { it.id == a.id }.name)
        store.deletePlaylist(a.id)
        assertFalse(store.getPlaylists().any { it.id == a.id })
    }

    @Test
    @DisplayName("E4: download index get/set/remove round-trip")
    fun e4DownloadIndex() {
        setUp()
        store.setDownloadIndex(listOf(track("d1").copy(localUri = "a"), track("d2").copy(localUri = "b")))
        assertEquals(listOf("d1", "d2"), store.getDownloadIndex().map { it.id })
        assertEquals(listOf("d2"), store.removeFromDownloadIndex("d1").map { it.id })
        assertEquals(listOf("d2"), store.getDownloadIndex().map { it.id })
    }

    @Test
    @DisplayName("E4: 6h cache TTL, allowStale, daily-mix date key and weekly-crate cache")
    fun e4Caches() {
        setUp()
        val collection = com.tsf.music.core.model.Collection("c", "Chart", "art")
        store.setChartsCache(listOf(ChartShelf(collection, listOf(track("c1")))))
        assertEquals(1, store.getChartsCache()!!.shelves.size)
        clock += StoreKeys.CACHE_TTL_MS + 1
        assertNull(store.getChartsCache())
        assertEquals(1, store.getChartsCache(allowStale = true)!!.shelves.size)

        store.setHomeFeedCache(HomeFeed(listOf(collection), emptyList()))
        assertEquals(1, store.getHomeFeedCache()!!.featured.size + store.getHomeFeedCache()!!.newAlbums.size)
        clock += StoreKeys.CACHE_TTL_MS + 1
        assertNull(store.getHomeFeedCache())

        val mix = com.tsf.music.core.model.DailyMix("m", "Daily", "sub", "art", listOf(track("m1")))
        store.setDailyMixCache(listOf(mix))
        assertEquals(1, store.getDailyMixCache()!!.size)
        clock += 86_400_000L
        assertNull(store.getDailyMixCache(), "stale day key must not be served")

        val crate = com.tsf.music.core.model.WeeklyCrate(
            "w", "Crate", "sub", "art", listOf(track("w1")), "2026-W40",
        )
        store.setWeeklyCrateCache(WeeklyCrateCache("2026-W40", crate, listOf("w0")))
        assertEquals("2026-W40", store.getWeeklyCrateCache()!!.weekKey)
    }

    @Test
    @DisplayName("E4: daily-mix cache day key follows local midnight, not UTC midnight")
    fun e4DailyMixLocalDayKey() {
        val previous = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Kolkata"))
            kv = MemoryKv()
            store = TsfStore(kv, now = { clock })
            val mix = com.tsf.music.core.model.DailyMix("m", "Daily", "sub", "art", listOf(track("m1")))
            // 18:00 UTC is 23:30 IST on Dec 25.
            clock = java.time.Instant.parse("2026-12-25T18:00:00Z").toEpochMilli()
            store.setDailyMixCache(listOf(mix))
            // 19:00 UTC is 00:30 IST on Dec 26: UTC day unchanged, local day changed.
            clock = java.time.Instant.parse("2026-12-25T19:00:00Z").toEpochMilli()
            assertNull(store.getDailyMixCache(), "local midnight must invalidate the daily mix cache")

            // Store after local midnight, then read after UTC midnight while
            // still on the same local calendar day.
            store.setDailyMixCache(listOf(mix))
            clock = java.time.Instant.parse("2026-12-26T00:00:00Z").toEpochMilli()
            assertEquals(
                listOf(mix),
                store.getDailyMixCache(),
                "UTC midnight must not invalidate a same-local-day cache",
            )
        } finally {
            java.util.TimeZone.setDefault(previous)
        }
    }

    @Test
    @DisplayName("E4: weekly-crate cache treats an empty persisted edition as a miss")
    fun e4WeeklyCrateEmptyIsMiss() {
        setUp()
        val crate = com.tsf.music.core.model.WeeklyCrate(
            "w", "Crate", "sub", "art", emptyList(), "2026-W40",
        )
        store.setWeeklyCrateCache(WeeklyCrateCache("2026-W40", crate, listOf("w0")))
        assertNull(store.getWeeklyCrateCache(), "empty persisted crate is not a valid current edition")
    }

    @Test
    @DisplayName("E4: settings defaults + haptic uniform/off round-trip (no 'on')")
    fun e4Settings() {
        setUp()
        assertTrue(store.getAutoplay())
        store.setAutoplay(false)
        assertFalse(store.getAutoplay())
        assertFalse(store.getSmartShuffle())
        assertFalse(store.getDataSaver())
        assertFalse(store.getReducedHaptics())
        assertTrue(store.getSmartVolume())
        assertEquals(0, store.getCrossfadeSeconds())
        assertEquals(1.0, store.getPlaybackRate())

        assertEquals("auto", store.getHapticGenreMode())
        store.setHapticGenreMode("uniform")
        assertEquals("uniform", store.getHapticGenreMode())
        store.setHapticGenreMode("off")
        assertEquals("off", store.getHapticGenreMode())
        store.setHapticGenreMode("on") // corrupt value degrades, never disables haptics
        assertEquals("auto", store.getHapticGenreMode())
        store.setSmartVolume(false)
        assertFalse(store.getSmartVolume())
        store.setCrossfadeSeconds(6)
        assertEquals(6, store.getCrossfadeSeconds())
        store.setPlaybackRate(1.5)
        assertEquals(1.5, store.getPlaybackRate())
    }

    @Test
    @DisplayName("E4: corrupt JSON payloads degrade to honest defaults and are observable (G8)")
    fun e4CorruptPayloads() {
        setUp()
        val stages = ArrayList<String>()
        DatabaseRuntime.onDegraded = { stage, _ -> stages.add(stage) }
        kv.set(StoreKeys.FAVORITES, "{not json")
        kv.set(StoreKeys.RECENT_SEARCHES, "\"not a list\"")
        assertTrue(store.getFavorites().isEmpty())
        assertTrue(store.getRecentSearches().isEmpty())
        assertTrue(stages.contains("store.read.${StoreKeys.FAVORITES}"))
        assertTrue(stages.contains("store.read.${StoreKeys.RECENT_SEARCHES}"))
    }

    @Test
    @DisplayName("E4: @Synchronized mutations serialize under concurrent rapid taps")
    fun e4ConcurrentMutations() {
        setUp()
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val tasks = (0 until 600).map { i ->
            pool.submit { start.await(); store.toggleFavorite(track("c$i")) }
        }
        start.countDown()
        tasks.forEach { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
        assertEquals(500, store.getFavorites().size) // cap held, no clobber
    }

    @Test
    @DisplayName("E12: SEEN_KEY v5_3_0 and What's New dismissed settle read/write as '1'")
    fun e12SeenKey() {
        setUp()
        assertEquals("tsf.whatsNew.v5_3_0", StoreKeys.WHATS_NEW_SEEN)
        assertEquals("tsf.whatsNewDismissed", StoreKeys.WHATS_NEW_DISMISSED)
        assertFalse(store.hasSeenWhatsNew())
        store.markWhatsNewSeen()
        assertTrue(store.hasSeenWhatsNew())
        assertEquals("1", kv.raw(StoreKeys.WHATS_NEW_SEEN))
        assertFalse(store.hasDismissedWhatsNew())
        store.markWhatsNewDismissed()
        assertTrue(store.hasDismissedWhatsNew())
    }
}
