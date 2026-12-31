package com.tsf.music.feature.core

import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.DailyMix
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.WeeklyCrate
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private fun testPlaylist(
    id: String,
    name: String = id,
    createdAt: Long = 0L,
    pinnedAt: Long? = null,
    aiGenerated: Boolean = false,
    prompt: String? = null,
    tracks: List<Track> = emptyList(),
): Playlist = Playlist(
    id = id,
    name = name,
    createdAt = createdAt,
    tracks = tracks,
    aiGenerated = aiGenerated,
    prompt = prompt,
    pinnedAt = pinnedAt,
)

class F17_LockTest {
    @Test
    fun F17_homeSpecConstantsAndDaypartBoundaries() {
        assertEquals(16, HomeSpec.SCROLL_THROTTLE_MS)
        assertEquals(15, HomeSpec.VIEWABILITY_PERCENT_THRESHOLD)
        assertEquals(12, HomeSpec.INITIAL_NUM_TO_RENDER)
        assertEquals(9, HomeSpec.WINDOW_SIZE)
        assertEquals(1.0, HomeSpec.ON_END_REACHED_THRESHOLD, 1e-9)
        assertEquals(9, HomeSpec.QUICK_TILE_GAP_DP)
        assertEquals(36, HomeSpec.QUICK_TILE_HORIZONTAL_MARGIN_DP)
        assertEquals("VOL. 34", HomeSpec.EDITION_VOLUME)
        assertEquals("— END OF THE EDITION —", HomeSpec.END_LINE)
        assertEquals("TSF MUSIC · PULSE EDITION · 320 KBPS ALWAYS", HomeSpec.COLOPHON)

        assertEquals("Late Night Frequencies", HomeSpec.daypartForHour(23).title)
        assertEquals("Late Night Frequencies", HomeSpec.daypartForHour(0).title)
        assertEquals("Late Night Frequencies", HomeSpec.daypartForHour(4).title)
        assertEquals("Morning Momentum", HomeSpec.daypartForHour(5).title)
        assertEquals("Morning Momentum", HomeSpec.daypartForHour(11).title)
        assertEquals("Afternoon Drift", HomeSpec.daypartForHour(12).title)
        assertEquals("Afternoon Drift", HomeSpec.daypartForHour(16).title)
        assertEquals("Evening Glow", HomeSpec.daypartForHour(17).title)
        assertEquals("Evening Glow", HomeSpec.daypartForHour(22).title)
        listOf(0, 5, 12, 17, 23).forEach { hour ->
            val daypart = HomeSpec.daypartForHour(hour)
            assertTrue(daypart.title.isNotBlank())
            assertTrue(daypart.subtitle.isNotBlank())
        }
    }

    @Test
    fun F17_quickTileWidthUsesExactFormulaAndCountCapsCategories() {
        assertEquals(177, HomeSpec.quickTileWidth(400.0))
        assertEquals(337, HomeSpec.quickTileWidth(720.0))
        assertEquals(0, HomeSpec.quickTileWidth(0.0))
        assertEquals(0, HomeSpec.quickTileWidth(-20.0))
        assertEquals(0, HomeSpec.quickTileWidth(Double.NaN))
        assertEquals(0, HomeSpec.quickTileWidth(Double.POSITIVE_INFINITY))
        assertEquals(0, HomeSpec.quickTileWidth(Double.NEGATIVE_INFINITY))

        assertEquals("R", HomeSpec.userInitial("Reader"))
        assertEquals("A", HomeSpec.userInitial("aarav"))
        assertEquals("R", HomeSpec.userInitial(""))
        assertEquals("R", HomeSpec.userInitial("   "))

        assertEquals(0, HomeSpec.quickTileCount(HomeData()))
        val track = testTrack("quick")
        val crate = WeeklyCrate(
            id = "weekly",
            title = "Weekly",
            subtitle = "Five",
            artwork = "",
            tracks = listOf(track),
            weekKey = "2026-W01",
        )
        val mix = DailyMix(id = "mix", title = "Mix", subtitle = "Sub", artwork = "", tracks = listOf(track))
        assertEquals(1, HomeSpec.quickTileCount(HomeData(weeklyCrate = crate)))
        assertEquals(1, HomeSpec.quickTileCount(HomeData(dailyMixes = listOf(mix))))
        assertEquals(1, HomeSpec.quickTileCount(HomeData(trending = listOf(track))))
        assertEquals(1, HomeSpec.quickTileCount(HomeData(recents = listOf(track))))
        assertEquals(1, HomeSpec.quickTileCount(HomeData(favorites = listOf(track))))
        assertEquals(
            5,
            HomeSpec.quickTileCount(
                HomeData(
                    dailyMixes = listOf(mix),
                    weeklyCrate = crate,
                    trending = listOf(track),
                    recents = listOf(track),
                    favorites = listOf(track),
                ),
            ),
        )
    }

    @Test
    fun F17_homeScreenWiresMastheadSkeletonShelvesAndWindowedEndlessFeed() {
        val source = mainSourceText("HomeScreen.kt")
        listOf(
            "HomeSpec.daypartForHour",
            "HomeSpec.EDITION_VOLUME",
            "HomeSpec.COLOPHON",
            "HomeSpec.quickTileWidth",
            "HomeSpec.END_LINE",
            "Ticker(",
            "OutlineText(",
            "ScreenSkeleton",
            "PulseTestTags.HOME_AVATAR",
            "PulseTestTags.HOME_ARTIST",
            "PulseTestTags.ENDLESS_FEED_SONGS",
            "PulseTestTags.ENDLESS_FEED_SONG",
            "PulseTestTags.ENDLESS_FEED_END",
            "LazyColumn",
        ).forEach { needle ->
            assertTrue(source.contains(needle), "HomeScreen.kt must contain $needle")
        }
        val tags = PulseTestTags
        assertEquals("home-avatar", tags.HOME_AVATAR)
        assertEquals("home-artist", tags.HOME_ARTIST)
        assertEquals("endless-feed-songs", tags.ENDLESS_FEED_SONGS)
        assertEquals("endless-feed-song", tags.ENDLESS_FEED_SONG)
        assertEquals("endless-feed-end", tags.ENDLESS_FEED_END)
        assertTrue(tags.timeline(1990) == "timeline-1990")
        assertTrue(tags.memoryDel("m1") == "memory-del-m1")
        assertTrue(tags.genre("Lo-Fi") == "genre-lo-fi")
        assertTrue(tags.sourceToggle("youtube") == "source-toggle-youtube")
    }
}

class F18_LockTest {
    @Test
    fun F18_searchSpecExposesDebounceProbeAndEighteenGenres() {
        assertEquals(700L, SearchSpec.DEBOUNCE_MS)
        assertEquals(120L, SearchSpec.SUGGEST_DEBOUNCE_MS)
        assertEquals(480, SearchSpec.BOTTOM_PROBE_PX)
        assertEquals(1.45f, SearchSpec.BROWSE_TILE_ASPECT)
        assertEquals(3, SearchSpec.BROWSE_COLUMN_CAP)
        assertEquals("END OF RESULTS", SearchSpec.END_OF_RESULTS)
        assertEquals("VERIFIED", SearchSpec.VERIFIED_SUFFIX)
        assertEquals("TRY YOUTUBE", SearchSpec.TRY_YOUTUBE)
        assertEquals("FILE THE VIBE", SearchSpec.FILE_THE_VIBE)

        assertEquals(18, SearchSpec.GENRES.size)
        assertEquals(18, SearchSpec.GENRES.map { it.label }.distinct().size)
        assertEquals(18, SearchSpec.GENRES.map { it.query }.distinct().size)
        assertTrue(SearchSpec.GENRES.all { it.label.isNotBlank() && it.query.isNotBlank() })
        assertEquals(GenreCategory("Bollywood", "bollywood hits"), SearchSpec.GENRES.first())
        assertEquals(GenreCategory("Lo-Fi", "lofi songs"), SearchSpec.GENRES.first { it.label == "Lo-Fi" })
        assertEquals(GenreCategory("Instrumental", "instrumental"), SearchSpec.GENRES.last())
        assertEquals(
            listOf("CATALOG", "YOUTUBE"),
            SearchSource.entries.map { it.label },
        )
        assertEquals(listOf("catalog", "youtube"), SearchSource.entries.map { it.key })
    }

    @Test
    fun F18_browseColumnsAreAdaptiveAndCappedAtThree() {
        assertEquals(2, SearchSpec.browseColumns(0.0))
        assertEquals(2, SearchSpec.browseColumns(-1.0))
        assertEquals(2, SearchSpec.browseColumns(Double.NaN))
        assertEquals(2, SearchSpec.browseColumns(360.0))
        assertEquals(2, SearchSpec.browseColumns(719.0))
        assertEquals(3, SearchSpec.browseColumns(720.0))
        assertEquals(3, SearchSpec.browseColumns(1024.0))
        assertEquals(3, SearchSpec.browseColumns(2000.0))
        assertTrue(SearchSpec.shouldShowBrowse(""))
        assertTrue(SearchSpec.shouldShowBrowse("   "))
        assertFalse(SearchSpec.shouldShowBrowse("lofi"))
        assertEquals("0 VERIFIED", SearchSpec.verifiedLabel(0))
        assertEquals("7 VERIFIED", SearchSpec.verifiedLabel(7))
    }

    @Test
    fun F18_suggestionsAndDidYouMeanAreDeterministic() {
        val recents = listOf("lofi songs", "bollywood hits", "Lo-Fi", "lofi songs", "  ")
        assertEquals(
            listOf("lofi songs", "Lo-Fi"),
            SearchSpec.suggestionRows(" LO ", recents),
        )
        assertTrue(SearchSpec.suggestionRows("", recents).isEmpty())
        assertTrue(SearchSpec.suggestionRows("   ", recents).isEmpty())
        assertTrue(SearchSpec.suggestionRows("zzz", recents).isEmpty())
        val many = (1..9).map { "mix $it" }
        assertEquals(many.take(6), SearchSpec.suggestionRows("mix", many))

        assertTrue(SearchSpec.didYouMean("ab", listOf("abc")).isEmpty())
        assertTrue(SearchSpec.didYouMean("lofi", listOf("lofi")).isEmpty())
        assertEquals(
            listOf("lo-fi", "lofy"),
            SearchSpec.didYouMean("lofi", listOf("lofi", "lo-fi", "lofy", "bollywood", "laughing")),
        )
        assertEquals(
            listOf("rihanna"),
            SearchSpec.didYouMean("  rihana  ", listOf("rihanna", "rihanna", "arijit")),
        )
        assertEquals(listOf("lofy"), SearchSpec.didYouMean("LOFI", listOf("rihanna", "lofy", "lofy")).take(1))
        assertEquals(2, SearchSpec.didYouMean("cat", listOf("bat", "hat", "mat")).size)
    }

    @Test
    fun F18_searchScreenWiresDebounceSourcesGridAndZeroState() {
        val source = mainSourceText("SearchScreen.kt")
        listOf(
            "SearchSpec.DEBOUNCE_MS",
            "SearchSpec.SUGGEST_DEBOUNCE_MS",
            "SearchSpec.didYouMean",
            "SearchSpec.suggestionRows",
            "SearchSpec.browseColumns",
            "SearchSpec.GENRES",
            "sourceToggle",
            "PulseTestTags.SEARCH_INPUT",
            "PulseTestTags.SEARCH_CLEAR",
            "PulseTestTags.SEARCH_SUGGEST_RAIL",
            "PulseTestTags.SEARCH_TOP_RESULT",
            "PulseTestTags.SEARCH_ZERO_ACTIONS",
            "PulseTestTags.NOTE_HIT_ROW",
            "PulseTestTags.STACK_CHIP",
            "PulseTestTags.CHART_CHIP",
            "PulseTestTags.SEARCH_LOADING_MORE",
            "PulseTestTags.SEARCH_END_NOTE",
            "BasicTextField",
        ).forEach { needle ->
            assertTrue(source.contains(needle), "SearchScreen.kt must contain $needle")
        }
        assertTrue(source.contains("delay(SearchSpec.SUGGEST_DEBOUNCE_MS)"))
        assertTrue(source.contains("SearchSpec.DEBOUNCE_MS - SearchSpec.SUGGEST_DEBOUNCE_MS"))
        val tags = PulseTestTags
        assertEquals("source-toggle-catalog", tags.sourceToggle("catalog"))
        assertEquals("search-top-result", tags.SEARCH_TOP_RESULT)
        assertEquals("search-end-note", tags.SEARCH_END_NOTE)
        assertEquals("zero-actions", tags.SEARCH_ZERO_ACTIONS)
        assertEquals("note-hit-row", tags.NOTE_HIT_ROW)
    }
}

class F19_LockTest {
    @Test
    fun F19_librarySpecConstantsGridWidthAndEmptyCopy() {
        assertEquals(18, LibrarySpec.GRID_HORIZONTAL_PADDING_DP)
        assertEquals(10, LibrarySpec.GRID_GAP_DP)
        assertEquals(15, LibrarySpec.PARALLAX_THRESHOLD)
        assertEquals("Liked Songs", LibrarySpec.LIKED_PLAY_TITLE)
        assertEquals("Open your first crate", LibrarySpec.EMPTY_PLAYLISTS_TITLE)
        assertEquals("It's easy — we'll help you", LibrarySpec.EMPTY_PLAYLISTS_SUB)
        assertEquals("No downloads", LibrarySpec.EMPTY_DOWNLOADED_TITLE)
        assertEquals("Save from the player for offline listening", LibrarySpec.EMPTY_DOWNLOADED_SUB)
        assertEquals(
            "320 kbps stays free forever. Premium adds lossless AAC+ transport, waveform seek and offline artwork caching.",
            LibrarySpec.PREMIUM_BANNER_COPY,
        )
        assertEquals("PULSE EDITION · VERSION", LibrarySpec.VERSION_LINE_PREFIX)
        assertEquals(LibraryChip.entries.toList(), LibrarySpec.CHIPS)
        assertEquals(
            listOf("playlists", "artists", "albums", "crates", "downloaded"),
            LibrarySpec.CHIPS.map { it.key },
        )
        assertEquals(
            listOf("Playlists", "Artists", "Albums", "Crates", "Saved"),
            LibrarySpec.CHIPS.map { it.label },
        )

        assertEquals(177, LibrarySpec.gridCellWidth(400.0))
        assertEquals(337, LibrarySpec.gridCellWidth(720.0))
        assertEquals(0, LibrarySpec.gridCellWidth(0.0))
        assertEquals(0, LibrarySpec.gridCellWidth(-10.0))
        assertEquals(0, LibrarySpec.gridCellWidth(Double.NaN))
        assertEquals(0, LibrarySpec.gridCellWidth(Double.POSITIVE_INFINITY))

        assertEquals("Open your first crate" to "It's easy — we'll help you", LibrarySpec.emptyCopy(LibraryChip.PLAYLISTS))
        assertEquals("No downloads" to "Save from the player for offline listening", LibrarySpec.emptyCopy(LibraryChip.DOWNLOADED))
        listOf(LibraryChip.ARTISTS, LibraryChip.ALBUMS, LibraryChip.CRATES).forEach { chip ->
            val copy = LibrarySpec.emptyCopy(chip)
            assertTrue(copy.first.startsWith("No "))
            assertTrue(copy.second.isNotBlank())
        }
    }

    @Test
    fun F19_sortPlaylistsPinnedFirstDescendingThenStable() {
        val a = testPlaylist("a", name = "Alpha", pinnedAt = 100L)
        val b = testPlaylist("b", name = "Beta")
        val c = testPlaylist("c", name = "Gamma", pinnedAt = 300L)
        val d = testPlaylist("d", name = "Delta")
        val e = testPlaylist("e", name = "Echo", pinnedAt = 200L)
        val sorted = LibrarySpec.sortPlaylistsPinnedFirst(listOf(a, b, c, d, e))
        assertEquals(listOf("c", "e", "a", "b", "d"), sorted.map { it.id })
        val unpinned = listOf(b, d, a.copy(pinnedAt = null))
        assertEquals(listOf("b", "d", "a"), LibrarySpec.sortPlaylistsPinnedFirst(unpinned).map { it.id })
        assertTrue(LibrarySpec.sortPlaylistsPinnedFirst(emptyList()).isEmpty())
    }

    @Test
    fun F19_buildItemsHandlesCratesErrorEmptyAndPopulated() {
        val track = testTrack("c1", title = "Crate Track")
        val unavailable = LibrarySpec.buildItems(LibraryChip.CRATES, LibraryData(crates = null), sortRecent = true)
        assertEquals(1, unavailable.size)
        val error = unavailable.single()
        assertEquals("crates-unavailable", error.key)
        assertEquals("Crates unavailable right now", error.title)
        assertEquals("The ledger did not open · select Crates again to retry", error.subtitle)
        assertEquals("crate", error.kind)
        assertTrue(error.tracks.isEmpty())

        assertTrue(LibrarySpec.buildItems(LibraryChip.CRATES, LibraryData(crates = emptyList()), true).isEmpty())

        val crates = listOf(
            LibraryCrate("filled", "Deep Focus", listOf(track)),
            LibraryCrate("empty", "Empty Crate", emptyList()),
        )
        val rows = LibrarySpec.buildItems(LibraryChip.CRATES, LibraryData(crates = crates), true)
        assertEquals(listOf("filled", "empty"), rows.map { it.key })
        assertEquals("Smart crate · 1 songs", rows[0].subtitle)
        assertEquals(track.artwork, rows[0].artwork)
        assertEquals(listOf(track), rows[0].tracks)
        assertEquals("Smart crate · empty right now", rows[1].subtitle)
        assertTrue(rows[1].tracks.isEmpty())
    }

    @Test
    fun F19_buildItemsOrdersPlaylistsByPinnedThenRecentOrAlphabetical() {
        val favTrack = testTrack("fav", title = "Fav", album = "Alpha Album", artist = "Alpha")
        val p1 = testPlaylist(
            id = "p1",
            name = "Alpha",
            createdAt = 30L,
            pinnedAt = 100L,
            aiGenerated = true,
            prompt = "quiet",
            tracks = listOf(favTrack),
        )
        val p2 = testPlaylist("p2", name = "Zed", createdAt = 10L, pinnedAt = 300L, tracks = listOf(favTrack))
        val p3 = testPlaylist("p3", name = "Mid", createdAt = 20L)
        val p4 = testPlaylist("p4", name = "Beta", createdAt = 40L)
        val p5 = testPlaylist("p5", name = "Gamma", createdAt = 5L)
        val data = LibraryData(
            playlists = listOf(p1, p2, p3, p4, p5),
            favorites = listOf(favTrack, testTrack("fav2")),
        )

        val recent = LibrarySpec.buildItems(LibraryChip.PLAYLISTS, data, sortRecent = true)
        assertEquals(listOf("liked", "stats", "p2", "p1", "p4", "p3", "p5"), recent.map { it.key })
        val liked = recent[0]
        assertEquals("Liked Songs", liked.title)
        assertEquals("Playlist · 2 songs", liked.subtitle)
        assertEquals("liked", liked.kind)
        assertEquals(2, liked.tracks.size)
        val stats = recent[1]
        assertEquals("Your Sound", stats.title)
        assertEquals("Your listening stats", stats.subtitle)
        assertEquals("stats", stats.kind)
        assertEquals("Zed", recent[2].title)
        assertEquals("PINNED · Playlist · 1 songs", recent[2].subtitle)
        assertEquals("p2", recent[2].playlistId)
        assertEquals("Alpha", recent[3].title)
        assertEquals("PINNED · MINDBEAT · 1 songs", recent[3].subtitle)
        assertEquals("ai", recent[3].kind)
        assertEquals("p1", recent[3].playlistId)

        val alpha = LibrarySpec.buildItems(LibraryChip.PLAYLISTS, data, sortRecent = false)
        assertEquals(listOf("liked", "stats", "p2", "p1", "p4", "p5", "p3"), alpha.map { it.key })
    }

    @Test
    fun F19_buildItemsDedupesArtistsAlbumsAndListsDownloads() {
        val a1 = testTrack("a1", title = "A1", artist = "Beta", album = "Beta Album")
        val a2 = testTrack("a2", title = "A2", artist = "Beta", album = "Beta Album")
        val b1 = testTrack("b1", title = "B1", artist = "Alpha", album = "Alpha Album")
        val noAlbum = testTrack("n1", title = "N1", artist = "Gamma", album = null)
        val blankAlbum = testTrack("n2", title = "N2", artist = "Gamma", album = "  ")
        val data = LibraryData(
            recents = listOf(a1, b1, noAlbum),
            favorites = listOf(a2, b1, blankAlbum),
            downloads = listOf(a1),
        )

        val artists = LibrarySpec.buildItems(LibraryChip.ARTISTS, data, true)
        assertEquals(listOf("Alpha", "Beta", "Gamma"), artists.map { it.title })
        assertEquals(listOf("artist-Alpha", "artist-Beta", "artist-Gamma"), artists.map { it.key })
        assertTrue(artists.all { it.circle && it.kind == "artist" })
        assertEquals("https://cdn.test/b1-500x500.jpg", artists.first().artwork)

        val albums = LibrarySpec.buildItems(LibraryChip.ALBUMS, data, true)
        assertEquals(listOf("Alpha Album", "Beta Album"), albums.map { it.title })
        assertEquals("album-Alpha Album", albums[0].key)
        assertEquals("Album · Alpha", albums[0].subtitle)
        assertEquals(listOf("b1"), albums[0].tracks.map { it.id })
        assertEquals(listOf("a1", "a2"), albums[1].tracks.map { it.id })

        val downloads = LibrarySpec.buildItems(LibraryChip.DOWNLOADED, data, true)
        assertEquals(1, downloads.size)
        assertEquals("a1", downloads[0].key)
        assertEquals("A1", downloads[0].title)
        assertEquals("Song · Beta", downloads[0].subtitle)
        assertEquals("track", downloads[0].kind)
        assertEquals(listOf(a1), downloads[0].tracks)
    }

    @Test
    fun F19_libraryScreenWiresChipsGridDialogsLikedHeroAndPremiumBanner() {
        val source = mainSourceText("LibraryScreen.kt")
        listOf(
            "LibrarySpec.gridCellWidth",
            "LibrarySpec.buildItems",
            "LibrarySpec.emptyCopy",
            "PulseTestTags.LIKED_HERO",
            "PulseTestTags.PREMIUM_BANNER",
            "PulseTestTags.GENRE_MAP_BTN",
        ).forEach { needle ->
            assertTrue(source.contains(needle), "LibraryScreen.kt must contain $needle")
        }
        assertTrue(source.contains("library-chip-"))
        assertTrue(source.contains("Dialog("))
        assertTrue(source.contains("onCreatePlaylist"))
        assertTrue(source.contains("onRenamePlaylist"))
        assertTrue(source.contains("onDeletePlaylist"))
        assertTrue(source.contains("LibrarySpec.PREMIUM_BANNER_COPY"))
        assertTrue(source.contains("LibrarySpec.VERSION_LINE_PREFIX"))
        assertTrue(source.contains("BoxWithConstraints"))
        val tags = PulseTestTags
        assertEquals("liked-hero", tags.LIKED_HERO)
        assertEquals("premium-banner", tags.PREMIUM_BANNER)
        assertEquals("genre-map-btn", tags.GENRE_MAP_BTN)
    }
}

class F20_LockTest {
    @Test
    fun F20_collectionWashConstantsAndExactStops() {
        assertEquals(180, CollectionSpec.ART_SIZE_DP)
        assertEquals(6, CollectionSpec.ART_SHADOW_DP)
        assertEquals(56, CollectionSpec.PLAY_FAB_DP)
        assertEquals(48, CollectionSpec.SHUFFLE_BUTTON_DP)
        assertEquals(60, CollectionSpec.ARTIST_TIMELINE_MAX_TRACKS)
        assertEquals(3, CollectionSpec.THIN_DECADE)
        assertEquals(0.22, CollectionSpec.LIKED_WASH_ALPHA, 1e-9)
        assertEquals(0.35, CollectionSpec.AI_WASH_ALPHA, 1e-9)
        assertEquals(0.5, CollectionSpec.WASH_ALPHA, 1e-9)
        assertEquals(0.8f, CollectionSpec.WASH_END_LOCATION)
        assertEquals(180, CollectionSpec.PLAYLIST_ART_SIZE_DP)
        assertEquals(56, CollectionSpec.PLAYLIST_PLAY_FAB_DP)

        val palette = PaletteEngine.fallbackPalette("collection")
        val plain = PaletteEngine.collectionWash(palette)
        assertEquals(listOf(0f to PaletteEngine.withAlpha(palette.wash, 0.5), 0.8f to "#F4F1EA"), plain)
        val liked = PaletteEngine.collectionWash(palette, liked = true)
        assertEquals(listOf(0f to "rgba(255,77,0,0.22)", 0.8f to "#F4F1EA"), liked)
        val ai = PaletteEngine.collectionWash(palette, aiGenerated = true)
        assertEquals(listOf(0f to "rgba(217,255,61,0.35)", 0.8f to "#F4F1EA"), ai)
        val likedBeatsAi = PaletteEngine.collectionWash(palette, liked = true, aiGenerated = true)
        assertEquals(liked, likedBeatsAi)
        val custom = PaletteEngine.collectionWash(
            palette,
            aiGenerated = true,
            acid = "#112233",
            orange = "#445566",
        )
        assertEquals("rgba(17,34,51,0.35)", custom[0].second)

        assertEquals(
            listOf(0f to PaletteEngine.withAlpha(palette.wash, 0.5), 0.8f to "#F4F1EA"),
            PaletteEngine.playlistWash(palette, aiGenerated = false),
        )
        assertEquals(
            listOf(0f to "rgba(217,255,61,0.35)", 0.8f to "#F4F1EA"),
            PaletteEngine.playlistWash(palette, aiGenerated = true),
        )
        assertEquals(
            "rgba(18,52,86,0.35)",
            PaletteEngine.playlistWash(palette, aiGenerated = true, acid = "#123456")[0].second,
        )
    }

    @Test
    fun F20_metaPickUnfavoritedAndLikeAllBatch() {
        assertEquals("3 SONGS · 320 KBPS", CollectionSpec.metaLine(3))
        assertEquals("0 SONGS · 320 KBPS", CollectionSpec.metaLine(0))

        val a = testTrack("a")
        val b = testTrack("b")
        val c = testTrack("c")
        val duplicate = testTrack("a")
        val blankId = testTrack("")
        val fresh = CollectionSpec.pickUnfavorited(
            listOf(a, b, a, duplicate, c, blankId),
            setOf("b"),
        )
        assertEquals(listOf("a", "c"), fresh.map { it.id })

        val favorites = mutableSetOf("b")
        val liked = mutableListOf<String>()
        val result = CollectionSpec.likeAll(
            listOf(a, b, a, c),
            favorites,
            toggleLike = { track ->
                liked += track.id
                favorites += track.id
            },
        )
        assertEquals(BatchLikeResult(2, "ADDED 2 TO YOUR CRATES"), result)
        assertEquals(listOf("a", "c"), liked)
        assertEquals(setOf("b", "a", "c"), favorites)

        val callsOnAlreadyLiked = mutableListOf<String>()
        val already = CollectionSpec.likeAll(
            listOf(a, b),
            setOf("a", "b"),
            toggleLike = { callsOnAlreadyLiked += it.id },
        )
        assertEquals(BatchLikeResult(0, "ALREADY IN YOUR CRATES"), already)
        assertTrue(callsOnAlreadyLiked.isEmpty())
    }

    @Test
    fun F20_downloadCrateReportsHonestPartialAndFullResults() = runBlocking {
        val a = testTrack("a")
        val b = testTrack("b")
        val c = testTrack("c")
        assertTrue(CollectionSpec.downloadCrate(emptyList<Track>(), { false }, { false }) == DownloadCrateResult(0, 0, "THIS CRATE IS EMPTY"))

        val attempted = mutableListOf<String>()
        val partial = CollectionSpec.downloadCrate(
            tracks = listOf(a, b, c),
            isDownloaded = { it.id == "a" },
            downloadTrack = { track ->
                attempted += track.id
                track.id == "b"
            },
        )
        assertEquals(DownloadCrateResult(2, 3, "CRATE PARTIAL · 2/3 SAVED"), partial)
        assertEquals(listOf("b", "c"), attempted, "already downloaded tracks are not re-downloaded")

        attempted.clear()
        val full = CollectionSpec.downloadCrate(
            tracks = listOf(a, b),
            isDownloaded = { true },
            downloadTrack = { attempted += it.id; true },
        )
        assertEquals(DownloadCrateResult(2, 2, "CRATE DOWNLOADED · 2 SONGS"), full)
        assertTrue(attempted.isEmpty())

        val none = CollectionSpec.downloadCrate(listOf(a, b), { false }, { false })
        assertEquals(DownloadCrateResult(0, 2, "CRATE PARTIAL · 0/2 SAVED"), none)
    }

    @Test
    fun F20_timelineGroupingUndatedGenresAndPlaylistMeta() {
        val t2024 = testTrack("t2024", year = 2024)
        val t2021 = testTrack("t2021", year = 2021)
        val t2002 = testTrack("t2002", year = 2002)
        val t1999 = testTrack("t1999", year = 1999)
        val tUndated = testTrack("tUndated", year = null)
        val t1900 = testTrack("t1900", year = 1900)
        val t1901 = testTrack("t1901", year = 1901)

        val grouped = CollectionSpec.groupTracksByDecade(
            listOf(t2024, t1999, t2002, t2021, tUndated, t1900, t1901),
        )
        assertEquals(listOf(2020, 2000, 1990, 1900), grouped.map { it.first })
        assertEquals(listOf("t2024", "t2021"), grouped[0].second.map { it.id })
        assertEquals(listOf("t1901"), grouped.last().second.map { it.id })
        assertEquals(2, CollectionSpec.undatedCount(listOf(t2024, tUndated, t1900, t1901)))

        val capped = CollectionSpec.groupTracksByDecade(listOf(t2024, t1999, t2002), maxTracks = 2)
        assertEquals(listOf(2020, 1990), capped.map { it.first })
        assertEquals(2002, t2002.year)
        assertTrue(CollectionSpec.groupTracksByDecade(emptyList()).isEmpty())

        assertEquals("3 SONGS", CollectionSpec.timelineChipLabel(3))
        assertEquals("5 SONGS", CollectionSpec.timelineChipLabel(5))
        assertEquals("2 — THIN ERA", CollectionSpec.timelineChipLabel(2))
        assertEquals("0 — THIN ERA", CollectionSpec.timelineChipLabel(0))
        assertEquals(
            "2 TRACKS CARRY NO YEAR — THEY SIT OFF THE AXIS (HONESTLY)",
            CollectionSpec.undatedNote(2),
        )

        val rock = testTrack("r", genre = "Rock")
        val sufi = testTrack("s", genre = "  Sufi  ")
        val empty = testTrack("e", genre = "   ")
        val none = testTrack("n", genre = null)
        val pop = testTrack("p", genre = "Pop")
        val rock2 = testTrack("r2", genre = "Rock")
        assertEquals(
            listOf("Rock", "Sufi", "Pop"),
            CollectionSpec.genreList(listOf(rock, sufi, empty, none, pop, rock2)),
        )

        assertEquals("CRATE · 0 SONGS", CollectionSpec.playlistMeta(0, null))
        assertEquals("CRATE · 4 SONGS", CollectionSpec.playlistMeta(4, "   "))
        assertEquals(
            "CRATE · 4 SONGS · FROM \"QUIET LOFI\"",
            CollectionSpec.playlistMeta(4, "quiet lofi"),
        )
        val a = testTrack("a")
        val b = testTrack("b")
        val c = testTrack("c")
        assertEquals(listOf("a", "c"), CollectionSpec.removeTrack(listOf(a, b, c), "b").map { it.id })
        assertEquals(listOf("a", "b", "c"), CollectionSpec.removeTrack(listOf(a, b, c), "missing").map { it.id })
    }

    @Test
    fun F20_togglePlaylistPinPersistsBeforeToastAndPropagatesFailures() {
        val events = mutableListOf<String>()
        val pinned = CollectionSpec.togglePlaylistPin(
            currentlyPinned = false,
            persist = { next -> events += "persist:$next" },
            notify = { message -> events += "notify:$message" },
        )
        assertEquals(PinToggleResult(true, "PINNED TO YOUR CRATES"), pinned)
        assertEquals(listOf("persist:true", "notify:PINNED TO YOUR CRATES"), events)

        val unpinEvents = mutableListOf<String>()
        val unpinned = CollectionSpec.togglePlaylistPin(
            currentlyPinned = true,
            persist = { next -> unpinEvents += "persist:$next" },
            notify = { message -> unpinEvents += "notify:$message" },
        )
        assertEquals(PinToggleResult(false, "REMOVED FROM YOUR CRATES"), unpinned)
        assertEquals(listOf("persist:false", "notify:REMOVED FROM YOUR CRATES"), unpinEvents)

        val notifies = mutableListOf<String>()
        var threw = false
        try {
            CollectionSpec.togglePlaylistPin(
                currentlyPinned = false,
                persist = { throw IllegalStateException("disk full") },
                notify = { notifies += it },
            )
        } catch (error: IllegalStateException) {
            threw = true
            assertEquals("disk full", error.message)
        }
        assertTrue(threw, "persist failures must propagate")
        assertTrue(notifies.isEmpty(), "notification must not fire when persistence throws")
    }

    @Test
    fun F20_collectionAndPlaylistScreensExposePaletteWashBatchesAndRealPin() {
        val collection = mainSourceText("CollectionScreen.kt")
        listOf(
            "PaletteEngine.collectionWash",
            "PulseTestTags.COLLECTION_BACK",
            "PulseTestTags.COLLECTION_LIKE_ALL",
            "PulseTestTags.COLLECTION_DOWNLOAD_CRATE",
            "PulseTestTags.ARTIST_TIMELINE",
            "PulseTestTags.timeline(decade)",
            "CollectionSpec.metaLine",
            "CollectionSpec.likeAll",
            "CollectionSpec.downloadCrate",
            "CollectionSpec.groupTracksByDecade",
            "CollectionSpec.undatedCount",
            "CollectionSpec.timelineChipLabel",
            "CollectionSpec.ART_SIZE_DP",
            "CollectionSpec.ART_SHADOW_DP",
            "CollectionSpec.SHUFFLE_BUTTON_DP",
            "CollectionSpec.PLAY_FAB_DP",
        ).forEach { needle ->
            assertTrue(collection.contains(needle), "CollectionScreen.kt must contain $needle")
        }
        assertTrue(collection.contains("onToggleLike(track)"))
        assertTrue(collection.contains("onDownloadTrack"))

        val playlist = mainSourceText("PlaylistScreen.kt")
        listOf(
            "MINDBEAT DISPATCH",
            "YOUR CRATE",
            "CollectionSpec.togglePlaylistPin",
            "PulseTestTags.CRATE_PIN",
            "crate-remove-",
            "CollectionSpec.playlistMeta",
            "CollectionSpec.removeTrack",
            "PaletteEngine.playlistWash",
            "THIS CRATE IS EMPTY",
            "SEARCH FOR SONGS AND USE",
            "ADD TO PLAYLIST",
            "STRUCK FROM THE CRATE",
            "CollectionSpec.PLAYLIST_ART_SIZE_DP",
            "PulseColors.acid",
        ).forEach { needle ->
            assertTrue(playlist.contains(needle), "PlaylistScreen.kt must contain $needle")
        }
        assertTrue(playlist.contains("persist = { next ->"))
        assertTrue(playlist.contains("notify = { message -> toast = message }"))
        val tags = PulseTestTags
        assertEquals("collection-like-all", tags.COLLECTION_LIKE_ALL)
        assertEquals("collection-download-crate", tags.COLLECTION_DOWNLOAD_CRATE)
        assertEquals("crate-pin", tags.CRATE_PIN)
        assertEquals("artist-timeline", tags.ARTIST_TIMELINE)
    }
}

class F28_LockTest {
    @Test
    fun F28_premiumSpecCopyIsHonestAndExact() {
        assertEquals("THE SUBSCRIPTION DESK", PremiumSpec.KICKER)
        assertEquals("Premium", PremiumSpec.TITLE)
        assertEquals("EVERYTHING UNLOCKED. NOTHING TO PAY — TSF MUSIC IS FREE.", PremiumSpec.HEADLINE)
        assertEquals("GET PREMIUM ▸", PremiumSpec.CTA)
        assertEquals("SEE YOUR SOUND — THE AUDIT", PremiumSpec.AUDIT)
        assertEquals(
            "TERMS APPLY. TSF MUSIC STREAMS VIA PUBLIC CATALOGS AND PERSONALIZES ENTIRELY ON YOUR DEVICE.",
            PremiumSpec.FINE_PRINT,
        )
        assertEquals("PREMIUM — 1 MONTH FREE UNLOCKED", PremiumSpec.CTA_NOTICE)
        assertEquals(5, PremiumSpec.FEATURES.size)
        assertEquals(
            listOf(
                "Ad-free music, forever",
                "Unlimited skips and replays",
                "Offline downloads for any song",
                "AI playlists, radios and Daily Mixes",
                "Full 320 kbps audio on every track",
            ),
            PremiumSpec.FEATURES,
        )
        assertTrue(PremiumSpec.FEATURES.all { it.isNotBlank() })
    }

    @Test
    fun F28_premiumScreenShowsOutlineFeaturesCtaToastAndAudit() {
        val source = mainSourceText("PremiumScreen.kt")
        listOf(
            "OutlineText(",
            "PremiumSpec.KICKER",
            "PremiumSpec.TITLE",
            "PremiumSpec.HEADLINE",
            "PremiumSpec.FEATURES",
            "PremiumSpec.CTA_NOTICE",
            "PremiumSpec.CTA",
            "PremiumSpec.FINE_PRINT",
            "PremiumSpec.AUDIT",
            "PulseToastHost(",
            "\"premium-back\"",
            "\"premium-cta\"",
            "\"premium-audit\"",
            "background(PulseColors.acid)",
            "\"✓\"",
            "INCLUDED IN TSF MUSIC",
        ).forEach { needle ->
            assertTrue(source.contains(needle), "PremiumScreen.kt must contain $needle")
        }
        val app = mainSourceText("PulseApp.kt")
        assertTrue(app.contains("PulseOverlay.Premium -> PremiumScreen("))
        assertTrue(app.contains("onAudit ="))
        assertTrue(app.contains("PremiumScreen"))
        assertFalse(allMainSourceText().contains("FeatureCoreScaffold"))
    }
}

class F29_LockTest {
    @Test
    fun F29_screenSkeletonSpecPinsHeadRowsAndShimmerTiming() {
        assertEquals("lazy-screen-skeleton", ScreenSkeletonSpec.TAG)
        assertEquals(PulseTestTags.LAZY_SCREEN_SKELETON, ScreenSkeletonSpec.TAG)
        assertEquals(44, ScreenSkeletonSpec.HEAD_HEIGHT_DP)
        assertEquals(0.72f, ScreenSkeletonSpec.HEAD_WIDTH_FRACTION)
        assertEquals(4, ScreenSkeletonSpec.ROW_COUNT)
        assertEquals(18, ScreenSkeletonSpec.ROW_HEIGHT_DP)
        assertEquals(20, ScreenSkeletonSpec.HORIZONTAL_PADDING_DP)
        assertEquals(24, ScreenSkeletonSpec.TOP_PADDING_DP)
        assertEquals(14, ScreenSkeletonSpec.GAP_DP)
        assertEquals(2, ScreenSkeletonSpec.CORNER_RADIUS_DP)
        assertEquals(850, ScreenSkeletonSpec.HALF_PERIOD_MS)
        assertEquals(0.3f, ScreenSkeletonSpec.MIN_ALPHA)
        assertEquals(0.75f, ScreenSkeletonSpec.MAX_ALPHA)
    }

    @Test
    fun F29_shelfSkeletonSpecPinsTwoByThreeBorderedBlocks() {
        assertEquals(2, ShelfSkeletonSpec.ROWS)
        assertEquals(3, ShelfSkeletonSpec.COLUMNS)
        assertEquals(150, ShelfSkeletonSpec.BLOCK_SIZE_DP)
        assertEquals(1.5f, ShelfSkeletonSpec.BORDER_DP)
        assertEquals(18, ShelfSkeletonSpec.HORIZONTAL_PADDING_DP)
        assertEquals(13, ShelfSkeletonSpec.GAP_DP)
        assertEquals(700, ShelfSkeletonSpec.HALF_PERIOD_MS)
        assertEquals(0.35f, ShelfSkeletonSpec.MIN_ALPHA)
        assertEquals(0.7f, ShelfSkeletonSpec.MAX_ALPHA)
        assertEquals("shelf-card", PulseTestTags.SHELF_CARD)
    }

    @Test
    fun F29_skeletonsAreWiredAndNoScaffoldPlaceholdersRemain() {
        val components = mainSourceText("PulseComponents.kt")
        listOf(
            "fun ScreenSkeleton(",
            "fun ShelfSkeleton(",
            "PulseTestTags.LAZY_SCREEN_SKELETON",
            "ScreenSkeletonSpec.HEAD_HEIGHT_DP",
            "ScreenSkeletonSpec.ROW_COUNT",
            "ScreenSkeletonSpec.HALF_PERIOD_MS",
            "ScreenSkeletonSpec.MIN_ALPHA",
            "ScreenSkeletonSpec.MAX_ALPHA",
            "ShelfSkeletonSpec.ROWS",
            "ShelfSkeletonSpec.COLUMNS",
            "ShelfSkeletonSpec.BORDER_DP",
            "ShelfSkeletonSpec.HALF_PERIOD_MS",
            "RepeatMode.Reverse",
            "graphicsLayer { this.alpha = alpha }",
        ).forEach { needle ->
            assertTrue(components.contains(needle), "PulseComponents.kt must contain $needle")
        }
        val home = mainSourceText("HomeScreen.kt")
        assertTrue(home.contains("ScreenSkeleton(modifier = Modifier.fillMaxSize())"))
        assertTrue(home.contains("if (data.loading)"))
        assertTrue(components.contains("ShelfSkeletonSpec.BLOCK_SIZE_DP.dp"))

        val all = allMainSourceText()
        assertFalse(all.contains("FeatureCoreScaffold"), "old scaffold must be deleted")
        assertFalse(all.contains("NotImplementedError"))
        assertFalse(all.contains("FIXME"))
        assertFalse(Regex("\\bTODO\\s*[(:]").containsMatchIn(all))
        assertFalse(all.contains("AmbientBackdrop"))
        assertTrue(all.contains("fun PulseApp("))
        assertFalse(all.contains("kotlin.random.Random"))
    }
}
