package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tsf.music.core.audio.HapticAction
import com.tsf.music.core.audio.HapticGenreMode
import com.tsf.music.core.designsystem.PulseTheme
import com.tsf.music.core.designsystem.Windowing
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.Playlist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w1200dp-h2000dp-mdpi")
class PulseComposeScreensTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun setScreen(
        width: Dp = 400.dp,
        height: Dp = 1500.dp,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(width, height)) {
                    content()
                }
            }
        }
    }

    @Test
    fun homeScreenRendersFeedAvatarAndEndlessEdition() {
        var stats = 0
        val feed = listOf(testTrack("h1", title = "Feed One"))
        setScreen {
            HomeScreen(
                data = HomeData(
                    userName = "Meera",
                    endlessFeed = feed,
                    heroTitle = "Morning Momentum",
                ),
                onPlay = { _, _ -> },
                onOpenStats = { stats += 1 },
                hourOfDay = 8,
            )
        }

        composeRule.onNodeWithTag("home-feed").assertExists()
        composeRule.onNodeWithTag(PulseTestTags.HOME_AVATAR).assertIsDisplayed().performClick()
        assertEquals(1, stats)

        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag(PulseTestTags.ENDLESS_FEED_SONGS))
        composeRule.onNodeWithTag(PulseTestTags.ENDLESS_FEED_SONGS).assertExists()
        composeRule.onAllNodesWithTag(PulseTestTags.ENDLESS_FEED_SONG).assertCountEquals(1)
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag(PulseTestTags.ENDLESS_FEED_END))
        composeRule.onNodeWithTag(PulseTestTags.ENDLESS_FEED_END).assertExists()
    }

    @Test
    fun homeLoadingRendersHonestSkeleton() {
        setScreen(width = 400.dp, height = 700.dp) {
            HomeScreen(
                data = HomeData(loading = true),
                onPlay = { _, _ -> },
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.LAZY_SCREEN_SKELETON).assertExists()
        composeRule.onNodeWithTag("home-feed").assertDoesNotExist()
    }

    @Test
    fun searchScreenTypesTogglesSourceShowsResultAndClears() {
        val submissions = mutableListOf<Triple<String, SearchSource, Int>>()
        val track = testTrack("s1", title = "Midnight Local", artist = "Aarav")
        setScreen(width = 400.dp, height = 1000.dp) {
            SearchScreen(
                initialQuery = "",
                results = listOf(track),
                meta = SearchMeta(verifiedCount = 1),
                initialSource = SearchSource.CATALOG,
                onQuerySubmit = { query, source, page, _ -> submissions += Triple(query, source, page) },
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).assertIsDisplayed()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).performTextInput("midnight")
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_CLEAR).assertExists().performClick()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_SUGGEST_RAIL).assertDoesNotExist()
        composeRule.waitForIdle()
        assertTrue(submissions.any { it.first == "" && it.third == 1 })
    }

    @Test
    fun searchScreenSwitchesSourcesAndHandlesResultsAndClear() {
        val submissions = mutableListOf<Triple<String, SearchSource, Int>>()
        setScreen(width = 400.dp, height = 1200.dp) {
            SearchScreen(
                initialQuery = "midnight",
                results = listOf(testTrack("s1", title = "Midnight Local")),
                meta = SearchMeta(verifiedCount = 1),
                initialSource = SearchSource.CATALOG,
                onQuerySubmit = { query, source, page, _ -> submissions += Triple(query, source, page) },
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.sourceToggle("youtube")).assertIsDisplayed().performClick()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_TOP_RESULT).assertExists()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_TOP_RESULT).performClick()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_CLEAR).performClick()
        composeRule.waitForIdle()

        assertTrue(submissions.contains(Triple("midnight", SearchSource.YOUTUBE, 1)))
        assertTrue(submissions.any { it.first == "" && it.second == SearchSource.YOUTUBE && it.third == 1 })
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_TOP_RESULT).assertDoesNotExist()
    }

    @Test
    fun searchZeroStateOffersYoutubeAndVibeActions() {
        val submissions = mutableListOf<Triple<String, SearchSource, Int>>()
        var wireOpened = 0
        setScreen(width = 400.dp, height = 1200.dp) {
            SearchScreen(
                initialQuery = "zzzz",
                results = emptyList(),
                meta = SearchMeta(),
                initialSource = SearchSource.CATALOG,
                onQuerySubmit = { query, source, page, _ -> submissions += Triple(query, source, page) },
                onOpenWire = { wireOpened += 1 },
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.SEARCH_ZERO_ACTIONS).assertExists()
        composeRule.onNodeWithText(SearchSpec.TRY_YOUTUBE).performClick()
        composeRule.onNodeWithText(SearchSpec.FILE_THE_VIBE).performClick()
        composeRule.waitForIdle()

        assertTrue(submissions.contains(Triple("zzzz", SearchSource.YOUTUBE, 1)))
        assertEquals(1, wireOpened)
    }

    @Test
    fun libraryScreenSwitchesChipsAndWiresHeroBannerGenreMap() {
        val playlist = Playlist(
            id = "pl1",
            name = "Night Desk",
            createdAt = 1L,
            tracks = listOf(testTrack("l1", title = "Crate Cut")),
        )
        val favorites = listOf(testTrack("f1", title = "Liked Cut"))
        var liked = 0
        var premium = 0
        var genreMap = 0
        var refreshCrates = 0
        var openedItem: LibraryItem? = null
        setScreen(width = 400.dp, height = 1600.dp) {
            LibraryScreen(
                data = LibraryData(
                    playlists = listOf(playlist),
                    favorites = favorites,
                    crates = emptyList(),
                ),
                onOpenPlaylist = {},
                onOpenItem = { openedItem = it },
                onOpenLiked = { liked += 1 },
                onOpenPremium = { premium += 1 },
                onOpenGenreMap = { genreMap += 1 },
                onRefreshCrates = { refreshCrates += 1 },
            )
        }

        composeRule.onNodeWithTag("library-chip-playlists").assertIsDisplayed()
        composeRule.onNodeWithTag(PulseTestTags.LIKED_HERO).performClick()
        composeRule.onNodeWithTag(PulseTestTags.GENRE_MAP_BTN).performClick()
        composeRule.onNodeWithTag(PulseTestTags.PREMIUM_BANNER).performClick()
        assertEquals(1, liked)
        assertEquals(1, genreMap)
        assertEquals(1, premium)

        composeRule.onNodeWithTag("library-chip-crates").performClick()
        composeRule.waitForIdle()
        assertNull(openedItem)
        assertEquals(1, refreshCrates)
        // F19 — re-selecting Crates re-queries live crates, never Premium.
        composeRule.onNodeWithTag("library-chip-crates").performClick()
        composeRule.waitForIdle()
        assertNull(openedItem)
        assertEquals(2, refreshCrates)

        composeRule.onNodeWithTag("library-chip-downloaded").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("NO DOWNLOADS").assertExists()
    }

    @Test
    fun collectionScreenWiresBackLikeAllAndDownloadCrate() {
        val track = testTrack("c1t1", title = "Album Cut")
        var backs = 0
        val liked = mutableListOf<String>()
        var downloads = 0
        setScreen(width = 400.dp, height = 1400.dp) {
            CollectionScreen(
                collection = Collection(
                    id = "col1",
                    title = "Night Desk",
                    artwork = "",
                    subtitle = "Album",
                    kind = CollectionKind.ALBUM,
                ),
                tracks = listOf(track),
                onBack = { backs += 1 },
                onToggleLike = { liked += it.id },
                onDownloadTrack = {
                    downloads += 1
                    true
                },
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_BACK).assertIsDisplayed().performClick()
        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_LIKE_ALL).performClick()
        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_DOWNLOAD_CRATE).performClick()
        composeRule.waitUntil(3_000L) { downloads == 1 }
        composeRule.waitForIdle()

        assertEquals(1, backs)
        assertEquals(listOf("c1t1"), liked)
        assertEquals(1, downloads)
    }

    @Test
    fun collectionScreenCrateDownloadIsAsyncShowsPendingAndGuardsDoubleTaps() {
        val track = testTrack("c1t1", title = "Album Cut")
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var calls = 0
        var completed = false
        setScreen(width = 400.dp, height = 1400.dp) {
            CollectionScreen(
                collection = Collection(
                    id = "col1",
                    title = "Night Desk",
                    artwork = "",
                    subtitle = "Album",
                    kind = CollectionKind.ALBUM,
                ),
                tracks = listOf(track),
                onDownloadTrack = {
                    calls += 1
                    entered.complete(Unit)
                    release.await()
                    completed = true
                    true
                },
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_DOWNLOAD_CRATE).performClick()
        composeRule.waitUntil(3_000L) { entered.isCompleted }
        composeRule.onNodeWithText("…").assertExists()
        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_DOWNLOAD_CRATE).performClick()
        composeRule.waitForIdle()
        assertEquals("double tap must not start a second crate download", 1, calls)
        assertTrue(composeRule.onAllNodesWithText("CRATE DOWNLOADED · 1 SONGS").fetchSemanticsNodes().isEmpty())

        release.complete(Unit)
        composeRule.waitUntil(3_000L) { completed }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("CRATE DOWNLOADED · 1 SONGS").assertExists()
        composeRule.onNodeWithText("↓").assertExists()
        assertEquals(1, calls)
    }

    @Test
    fun playlistScreenPinsRemovesTrackAndReturns() {
        val track = testTrack("p1t1", title = "Crate Cut")
        var backs = 0
        var persistedPin: Boolean? = null
        var removedId: String? = null
        setScreen(width = 400.dp, height = 1400.dp) {
            PlaylistScreen(
                playlist = Playlist(
                    id = "pl1",
                    name = "Road Crate",
                    createdAt = 1L,
                    tracks = listOf(track),
                ),
                onBack = { backs += 1 },
                onPersistPin = { persistedPin = it },
                onRemoveTrack = { removedId = it },
            )
        }

        composeRule.onNodeWithText("‹").performClick()
        composeRule.onNodeWithTag(PulseTestTags.CRATE_PIN).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, backs)
        assertEquals(true, persistedPin)

        composeRule.onNodeWithTag("crate-remove-p1t1").performClick()
        composeRule.waitForIdle()
        assertEquals("p1t1", removedId)
        composeRule.onNodeWithTag("crate-remove-p1t1").assertDoesNotExist()
    }

    @Test
    fun premiumScreenWiresBackCtaAndAudit() {
        var backs = 0
        var audits = 0
        setScreen(width = 400.dp, height = 1500.dp) {
            PremiumScreen(
                onBack = { backs += 1 },
                onAudit = { audits += 1 },
            )
        }

        composeRule.onNodeWithTag("premium-back").performClick()
        composeRule.onNodeWithTag("premium-cta").performClick()
        composeRule.onNodeWithTag("premium-audit").performClick()
        composeRule.waitForIdle()

        assertEquals(1, backs)
        assertEquals(1, audits)
    }

    @Test
    fun miniPlayerRendersTrackAndWiresOpenLikeToggleNext() {
        val track = testTrack("m1", title = "Mini Cut", artist = "Mini Artist")
        var opened = 0
        var toggled = 0
        var nexted = 0
        val liked = mutableListOf<String>()
        setScreen(width = 400.dp, height = 220.dp) {
            MiniPlayer(
                active = track,
                optimistic = null,
                isPlaying = false,
                loading = false,
                favoriteIds = emptySet(),
                positionMs = 30_000L,
                durationMs = 180_000L,
                onOpen = { opened += 1 },
                onToggleLike = { liked += it.id },
                onTogglePlay = { toggled += 1 },
                onNext = { nexted += 1 },
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).assertIsDisplayed()
        composeRule.onNodeWithTag(PulseTestTags.MINI_LIKE).performClick()
        composeRule.onNodeWithTag(PulseTestTags.MINI_TOGGLE).performClick()
        composeRule.onNodeWithTag(PulseTestTags.MINI_NEXT).performClick()
        composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).performClick()

        assertEquals(listOf("m1"), liked)
        assertEquals(1, toggled)
        assertEquals(1, nexted)
        assertEquals(1, opened)
    }

    @Test
    fun playerScreenCompactMatchesWindowingArtworkAndQueueSheet() {
        val tracks = (1..5).map { testTrack("p$it", title = "Song $it") }
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = tracks,
                active = tracks.first(),
                isPlaying = true,
                durationMs = 180_000L,
                favorites = setOf("p1"),
            ),
        )
        setScreen(width = 360.dp, height = 500.dp) {
            val state by controller.state.collectAsState()
            PlayerScreen(controller = controller, state = state, reduceMotion = true, shareArtworkLoader = testArtworkLoader)
        }

        val expectedEdge = Windowing.playerArtSize(360.0, 500.0).dp
        composeRule.onNodeWithTag("player-content").assertWidthIsEqualTo(360.dp)
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_ARTWORK)
            .assertWidthIsEqualTo(expectedEdge)
            .assertHeightIsEqualTo(expectedEdge)
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_DISMISS).assertExists()
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_QUEUE_BTN).performClick()
        composeRule.onNodeWithTag(PulseTestTags.QUEUE_SHEET).assertExists()
        composeRule.onNodeWithTag(PulseTestTags.VIBE_SORT_BTN).assertExists()
        composeRule.onNodeWithTag(PulseTestTags.SURPRISE_ME_BTN).assertExists()
        composeRule.onNodeWithTag(PulseTestTags.CONCERT_SHARE_BTN).assertExists()
        // Cold vibe strip is honest (never hardcoded CALM / E 50%).
        composeRule.onNodeWithText("VIBE · WARMING UP · E 0%").assertExists()
    }

    @Test
    fun pulseAppPlayerVibeStripReadsLiveSessionReadoutAndRefreshesOnTrackChange() {
        val first = testTrack("v1", title = "Vibe One")
        val second = testTrack("v2", title = "Vibe Two")
        val controller = InMemoryPlayerController(
            initial = PlayerUiState(
                queue = listOf(first, second),
                active = first,
                isPlaying = true,
                durationMs = 180_000L,
            ),
            initialVibe = PlayerVibe("SKIP_STORM", 0.42, 3),
        )
        setScreen(width = 400.dp, height = 1500.dp) {
            PulseApp(controller = controller)
        }
        composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("VIBE · NOT FEELING IT · E 42%").assertExists()

        controller.vibeReadout = PlayerVibe("PEAK", 0.9, 5)
        composeRule.runOnIdle { controller.next() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("VIBE · PEAK · E 90%").assertExists()
    }

    @Test
    fun playerScreenControlsQueueAndFocusModeWork() {
        val tracks = (1..5).map { testTrack("p$it", title = "Song $it") }
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = tracks,
                active = tracks.first(),
                isPlaying = true,
                durationMs = 180_000L,
                favorites = setOf("p1"),
            ),
        )
        setScreen(width = 360.dp, height = 1300.dp) {
            val state by controller.state.collectAsState()
            PlayerScreen(
                controller = controller,
                state = state,
                reduceMotion = true,
                shareArtworkLoader = testArtworkLoader,
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.PLAYER_TOGGLE).performClick()
        composeRule.waitForIdle()
        assertFalse(controller.state.value.isPlaying)

        composeRule.onNodeWithTag(PulseTestTags.PLAYER_NEXT).performClick()
        composeRule.waitForIdle()
        assertEquals("p2", controller.state.value.active?.id)

        composeRule.onNodeWithTag(PulseTestTags.PLAYER_QUEUE_BTN).performClick()
        composeRule.onNodeWithTag(PulseTestTags.QUEUE_SHEET).assertExists()
        composeRule.onNodeWithText("SMART VOL").performClick()
        composeRule.waitForIdle()
        assertTrue(controller.state.value.smartVolume)
        composeRule.onNodeWithTag("sheet-close").performClick()
        composeRule.onNodeWithTag(PulseTestTags.QUEUE_SHEET).assertDoesNotExist()

        composeRule.onNodeWithTag("player-content").performScrollToNode(hasText("FOCUS"))
        composeRule.onNodeWithText("FOCUS").performClick()
        composeRule.onNodeWithTag("focus-sheet").assertExists()
        composeRule.onNodeWithText("15 MIN").performClick()
        composeRule.waitForIdle()
        assertEquals(15, controller.state.value.focusMinutes)
        assertEquals(PlayerFocusPhase.FOCUS, controller.state.value.focusPhase)
        assertTrue(controller.state.value.focusEndAtMs != null)
        composeRule.onNodeWithTag("focus-kicker").assertExists()

        composeRule.onNodeWithText("CANCEL").performClick()
        composeRule.waitForIdle()
        assertEquals(null, controller.state.value.focusPhase)
        assertEquals(null, controller.state.value.focusEndAtMs)
        composeRule.onNodeWithTag("player-content").assertExists()
    }

    @Test
    fun playerRepeatControlCyclesThreeStatesAndShowsDotOnlyForTrack() {
        val tracks = listOf(testTrack("r1", title = "Repeat One"))
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = tracks,
                active = tracks.first(),
                isPlaying = true,
                durationMs = 180_000L,
            ),
        )
        setScreen(width = 360.dp, height = 1300.dp) {
            val state by controller.state.collectAsState()
            PlayerScreen(
                controller = controller,
                state = state,
                reduceMotion = true,
                shareArtworkLoader = testArtworkLoader,
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.PLAYER_REPEAT).assertIsNotSelected()
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_REPEAT_DOT).assertDoesNotExist()

        composeRule.onNodeWithTag(PulseTestTags.PLAYER_REPEAT).performClick()
        composeRule.waitForIdle()
        assertEquals(PlayerRepeatMode.QUEUE, controller.state.value.repeatMode)
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_REPEAT).assertIsSelected()
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_REPEAT_DOT).assertDoesNotExist()

        composeRule.onNodeWithTag(PulseTestTags.PLAYER_REPEAT).performClick()
        composeRule.waitForIdle()
        assertEquals(PlayerRepeatMode.TRACK, controller.state.value.repeatMode)
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_REPEAT).assertIsSelected()
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_REPEAT_DOT).assertExists()

        composeRule.onNodeWithTag(PulseTestTags.PLAYER_REPEAT).performClick()
        composeRule.waitForIdle()
        assertEquals(PlayerRepeatMode.OFF, controller.state.value.repeatMode)
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_REPEAT).assertIsNotSelected()
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_REPEAT_DOT).assertDoesNotExist()
    }

    @Test
    fun playerQueueHapticsPillsPersistAcrossSheetReopenAndCycleGenre() {
        val host = RecordingPulseHapticsHost()
        val tracks = listOf(testTrack("hap-1", title = "Haptic Song"))
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = tracks,
                active = tracks.first(),
                isPlaying = false,
                durationMs = 180_000L,
            ),
        )
        setScreen(width = 360.dp, height = 1100.dp) {
            val state by controller.state.collectAsState()
            PlayerScreen(
                controller = controller,
                state = state,
                reduceMotion = true,
                shareArtworkLoader = testArtworkLoader,
                haptics = host,
            )
        }

        composeRule.onNodeWithTag(PulseTestTags.PLAYER_QUEUE_BTN).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("GENRE AUTO").assertExists()
        composeRule.onNodeWithText("HAPTICS").performClick()
        composeRule.waitForIdle()
        composeRule.waitUntil(2_000L) { host.reducedHaptics.value }
        assertTrue(host.reducedHaptics.value)

        composeRule.onNodeWithText("GENRE AUTO").performClick()
        composeRule.waitForIdle()
        assertEquals(HapticGenreMode.UNIFORM, host.genreMode.value)
        composeRule.onNodeWithText("GENRE UNIFORM").assertExists()
        composeRule.onNodeWithText("GENRE HAPTICS · UNIFORM").assertExists()

        // Close + reopen the sheet: state lives on the host, not local remember.
        composeRule.onNodeWithTag("sheet-close").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_QUEUE_BTN).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("GENRE UNIFORM").performClick()
        composeRule.waitForIdle()
        assertEquals(HapticGenreMode.OFF, host.genreMode.value)
        composeRule.onNodeWithText("GENRE OFF").assertExists()
        composeRule.onNodeWithText("GENRE HAPTICS · OFF").assertExists()
        composeRule.waitUntil(2_000L) { host.reducedHaptics.value }
        assertTrue(host.reducedHaptics.value)

        composeRule.onNodeWithText("GENRE OFF").performClick()
        composeRule.waitForIdle()
        assertEquals(HapticGenreMode.AUTO, host.genreMode.value)
        composeRule.onNodeWithText("GENRE AUTO").assertExists()
        assertTrue(host.resetTracks.contains("hap-1"))
    }

    @Test
    fun playerHeartAndBeatHapticCallSitesFireThroughHost() {
        val host = RecordingPulseHapticsHost()
        val tracks = listOf(testTrack("beat-1", title = "Beat Song"))
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = tracks,
                active = tracks.first(),
                isPlaying = true,
                positionMs = 700L,
                durationMs = 180_000L,
                favorites = emptySet(),
            ),
        )
        setScreen(width = 360.dp, height = 1200.dp) {
            val state by controller.state.collectAsState()
            PlayerScreen(
                controller = controller,
                state = state,
                reduceMotion = true,
                shareArtworkLoader = testArtworkLoader,
                haptics = host,
            )
        }
        composeRule.waitForIdle()
        assertTrue(
            host.fired.any {
                it.action == HapticAction.BEAT_TICK && it.track?.id == "beat-1" && it.elapsedMs == 700.0
            },
        )

        composeRule.onNodeWithText("♡").performClick()
        composeRule.waitForIdle()
        assertTrue(host.fired.any { it.action == HapticAction.HEART_TAP && it.track?.id == "beat-1" })

        val beatsBeforePause = host.fired.count { it.action == HapticAction.BEAT_TICK }
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_TOGGLE).performClick()
        composeRule.waitForIdle()
        assertEquals(beatsBeforePause, host.fired.count { it.action == HapticAction.BEAT_TICK })
    }
}
