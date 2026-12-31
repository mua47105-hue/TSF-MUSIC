package com.tsf.music.feature.core

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.tsf.music.core.audio.HapticAction
import com.tsf.music.core.designsystem.PulseTheme
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.Track
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #34 host seam behavior through the shipped PULSE shell: injected snapshot
 * hydration, playlist CRUD persistence across shell recreation, playlist
 * detail pin/remove persistence, player memories/bookmarks/downloads, and
 * fallback-first palette resolution from the repository.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1400dp-mdpi")
class PulseRepositoryComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val trackA = testTrack(
        id = "host-a",
        title = "Host Signal",
        artist = "Host Band",
        genre = "Lo-Fi",
        album = "Host Album",
    )
    private val trackB = testTrack(
        id = "host-b",
        title = "Recovered Cut",
        artist = "Recovered Band",
        genre = "Sufi",
    )

    private fun hostSnapshot(
        playlists: List<Playlist> = listOf(
            Playlist(
                id = "host-pl",
                name = "Host Crate",
                createdAt = 10L,
                tracks = listOf(trackA, trackB),
            ),
        ),
        downloads: List<Track> = emptyList(),
    ): PulseShellSnapshot = PulseShellSnapshot(
        home = DemoCatalog.homeData.copy(userName = "Host Reader"),
        catalogTracks = listOf(trackA, trackB),
        playlists = playlists,
        favorites = listOf(trackA),
        recents = listOf(trackB),
        downloads = downloads,
        crates = listOf(LibraryCrate("host-smart", "Host Smart", listOf(trackA))),
        likedCollection = Collection(
            id = "liked",
            title = "Liked Songs",
            artwork = "",
            subtitle = "Your favourites",
            kind = null,
        ),
        artistAlbums = emptyList(),
    )

    private fun setApp(
        repository: PulseAppRepository,
        controller: PlayerController? = null,
        haptics: PulseHapticsHost? = null,
    ) {
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1400.dp)) {
                    PulseApp(
                        modifier = Modifier.fillMaxSize(),
                        controller = controller,
                        repository = repository,
                        haptics = haptics,
                    )
                }
            }
        }
    }

    private fun awaitCondition(timeoutMs: Long = 5000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            composeRule.mainClock.advanceTimeBy(100L)
            composeRule.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun pulseAppHydratesHostPlaylistsFavoritesRecentsAndDownloads() {
        val repository = DemoPulseAppRepository(
            hostSnapshot(downloads = listOf(trackB)),
        )
        val controller = InMemoryPlayerController(
            PlayerUiState(favorites = setOf(trackA.id)),
        )

        setApp(repository, controller)
        composeRule.waitForIdle()

        composeRule.onNodeWithText("HOST READER").assertExists()

        composeRule.onNodeWithTag("tab-library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("HOST CRATE").assertExists()
        composeRule.onNodeWithText("1 SONGS · ON DEVICE").assertExists()

        composeRule.onNodeWithTag("library-chip-downloaded").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("RECOVERED CUT").assertExists()

        composeRule.onNodeWithTag("library-chip-artists").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("RECOVERED BAND").assertExists()

        composeRule.onNodeWithTag("library-chip-albums").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("HOST ALBUM").assertExists()
    }

    @Test
    fun pulseAppPlaylistCrudPersistsAcrossShellRecreation() {
        val repository = DemoPulseAppRepository(
            hostSnapshot(playlists = emptyList()),
        )
        var epoch by mutableStateOf(0)
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1400.dp)) {
                    key(epoch) {
                        PulseApp(
                            modifier = Modifier.fillMaxSize(),
                            repository = repository,
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithTag("tab-library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library-create-btn").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library-dialog-input").performTextInput("Night Drive")
        composeRule.onNodeWithTag("library-dialog-confirm").performClick()
        composeRule.waitForIdle()

        val created = repository.snapshot().playlists.single()
        assertEquals("Night Drive", created.name)
        assertEquals("user-1", created.id)
        composeRule.onNodeWithText("NIGHT DRIVE").assertExists()

        composeRule.runOnIdle { epoch += 1 }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tab-library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("NIGHT DRIVE").assertExists()

        composeRule.onNodeWithTag("library-item-user-1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("✎ RENAME").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library-dialog-input").performTextClearance()
        composeRule.onNodeWithTag("library-dialog-input").performTextInput("Morning Drive")
        composeRule.onNodeWithTag("library-dialog-confirm").performClick()
        composeRule.waitForIdle()
        assertEquals("Morning Drive", repository.snapshot().playlists.single().name)
        composeRule.onNodeWithText("MORNING DRIVE").assertExists()

        composeRule.onNodeWithTag("library-item-user-1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("🗑 DELETE CRATE").performClick()
        composeRule.waitForIdle()
        assertTrue(repository.snapshot().playlists.isEmpty())
        composeRule.onNodeWithText("MORNING DRIVE").assertDoesNotExist()
    }

    @Test
    fun pulseAppPlaylistDetailPinAndRemovePersistThroughRepository() {
        val repository = DemoPulseAppRepository(hostSnapshot())
        setApp(repository)

        composeRule.onNodeWithTag("tab-library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("HOST CRATE").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.CRATE_PIN).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertTrue(repository.snapshot().playlists.single().pinnedAt != null)

        composeRule.onNodeWithTag("crate-remove-host-a").performClick()
        composeRule.waitForIdle()
        assertEquals(
            listOf("host-b"),
            repository.snapshot().playlists.single().tracks.map { it.id },
        )
    }

    @Test
    fun pulseAppPlayerPersistsMemoriesBookmarksAndOfflineSave() {
        val downloaded = mutableListOf<String>()
        val paletteCalls = mutableListOf<Pair<String, String?>>()
        val repository = DemoPulseAppRepository(
            hostSnapshot(),
            downloadHandler = {
                downloaded += it.id
                true
            },
            paletteLoader = { seed, artwork ->
                paletteCalls += seed to artwork
                PaletteEngine.fallbackPalette(seed)
            },
        )
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = listOf(trackA),
                active = trackA,
                isPlaying = true,
                durationMs = 180_000L,
            ),
        )
        setApp(repository, controller)
        composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("player-content").assertExists()
        awaitCondition { paletteCalls.any { it.first == trackA.id } }
        assertEquals(trackA.artwork, paletteCalls.first { it.first == trackA.id }.second)

        composeRule.onNodeWithTag("player-content")
            .performScrollToNode(hasTestTag(PulseTestTags.PROGRESS_BAR))
        composeRule.onNodeWithTag(PulseTestTags.PROGRESS_BAR).performTouchInput { longClick() }
        composeRule.waitForIdle()
        val bookmarks = repository.bookmarks(trackA.id)
        assertEquals(1, bookmarks.size)
        assertTrue("expected midpoint bookmark near 90s but was ${bookmarks.single()}", bookmarks.single() in 88.0..92.0)

        composeRule.onNodeWithTag("player-content")
            .performScrollToNode(hasTestTag(PulseTestTags.PROGRESS_BAR))
        composeRule.onNodeWithTag(PulseTestTags.PROGRESS_BAR).performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertTrue(repository.bookmarks(trackA.id).isEmpty())

        composeRule.onNodeWithTag("player-content")
            .performScrollToNode(hasTestTag(PulseTestTags.MEMORY_TAG_BTN))
        composeRule.onNodeWithTag(PulseTestTags.MEMORY_TAG_BTN).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.MEMORY_TAG_INPUT)
            .performTextInput("Rain on the window")
        composeRule.onNodeWithTag(PulseTestTags.MEMORY_TAG_SAVE).performClick()
        composeRule.waitForIdle()
        val memory = repository.memories(trackA.id).single()
        assertEquals("Rain on the window", memory.note)
        composeRule.onNodeWithTag(PulseTestTags.MEMORY_CHIP).assertExists().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Rain on the window").assertExists()
        composeRule.onNodeWithTag(PulseTestTags.memoryDel(memory.id)).performClick()
        composeRule.waitForIdle()
        assertTrue(repository.memories(trackA.id).isEmpty())
        composeRule.onNodeWithTag(PulseTestTags.MEMORY_CHIP).assertDoesNotExist()

        composeRule.onNodeWithTag("player-content")
            .performScrollToNode(hasText("SAVE"))
        composeRule.onNodeWithText("SAVE").performClick()
        awaitCondition { repository.snapshot().downloads.map { it.id } == listOf(trackA.id) }
        awaitCondition {
            composeRule.onAllNodesWithText("SAVED OFFLINE — HOST SIGNAL").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(trackA.id), downloaded)
    }

    @Test
    fun pulseAppFiresHeartAndBookmarkHapticsThroughHost() {
        val recorder = RecordingPulseHapticsHost()
        val repository = DemoPulseAppRepository(hostSnapshot())
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = listOf(trackA),
                active = trackA,
                isPlaying = false,
                durationMs = 180_000L,
            ),
        )
        setApp(repository, controller, recorder)
        composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("♡").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(HapticAction.HEART_TAP), recorder.fired.map { it.action })
        assertEquals(trackA.id, recorder.fired.last().track?.id)

        composeRule.onNodeWithTag("player-content")
            .performScrollToNode(hasTestTag(PulseTestTags.PROGRESS_BAR))
        composeRule.onNodeWithTag(PulseTestTags.PROGRESS_BAR).performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(1, repository.bookmarks(trackA.id).size)
        assertEquals(
            listOf(HapticAction.HEART_TAP, HapticAction.BOOKMARK_SAVE),
            recorder.fired.map { it.action },
        )
        assertEquals(trackA.id, recorder.fired.last().track?.id)
    }

    @Test
    fun pulseAppCollectionDownloadWritesThroughRepositoryAndUpdatesSavedChip() {
        val downloaded = mutableListOf<String>()
        val paletteCalls = mutableListOf<Pair<String, String?>>()
        val repository = DemoPulseAppRepository(
            hostSnapshot(),
            downloadHandler = {
                downloaded += it.id
                true
            },
            paletteLoader = { seed, artwork ->
                paletteCalls += seed to artwork
                PaletteEngine.fallbackPalette(seed)
            },
        )
        val controller = InMemoryPlayerController(
            PlayerUiState(favorites = setOf(trackA.id)),
        )
        setApp(repository, controller)

        composeRule.onNodeWithTag("tab-library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.LIKED_HERO).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_BACK).assertExists()
        composeRule.onNodeWithText("HOST SIGNAL").assertExists()
        awaitCondition { paletteCalls.any { it.first == "liked" } }
        assertTrue(paletteCalls.any { it.first == "liked" && it.second == trackA.artwork })

        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_DOWNLOAD_CRATE).performClick()
        awaitCondition { repository.snapshot().downloads.map { it.id } == listOf(trackA.id) }
        awaitCondition {
            composeRule.onAllNodesWithText("CRATE DOWNLOADED · 1 SONGS").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(trackA.id), downloaded)

        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_BACK).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library-chip-downloaded").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("HOST SIGNAL").assertExists()
    }

    @Test
    fun pulseAppPlayerSaveOfflineKeepsMainResponsiveAndShowsPendingThenCompletion() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val handlerThreads = CopyOnWriteArrayList<Thread>()
        val calls = AtomicInteger(0)
        val repository = DemoPulseAppRepository(
            hostSnapshot(),
            downloadHandler = {
                calls.incrementAndGet()
                handlerThreads += Thread.currentThread()
                entered.countDown()
                assertTrue("test never released download", release.await(10, TimeUnit.SECONDS))
                true
            },
        )
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = listOf(trackA),
                active = trackA,
                isPlaying = true,
                durationMs = 180_000L,
            ),
        )
        setApp(repository, controller)
        composeRule.onNodeWithTag(PulseTestTags.MINI_PLAYER).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("player-content").performScrollToNode(hasText("SAVE"))
        composeRule.onNodeWithText("SAVE").performClick()
        assertTrue("blocking download never started", entered.await(5, TimeUnit.SECONDS))
        composeRule.waitForIdle()
        assertEquals(1, calls.get())
        assertTrue("download ran on main", handlerThreads.none { it === Looper.getMainLooper().thread })
        composeRule.onNodeWithText("SAVING OFFLINE — HOST SIGNAL").assertExists()
        assertTrue(repository.snapshot().downloads.isEmpty())

        // Pending latch: tapping SAVE again must not start a second download.
        composeRule.onNodeWithText("SAVE").performClick()
        composeRule.waitForIdle()
        assertEquals(1, calls.get())

        release.countDown()
        awaitCondition { repository.snapshot().downloads.map { it.id } == listOf(trackA.id) }
        awaitCondition {
            composeRule.onAllNodesWithText("SAVED OFFLINE — HOST SIGNAL").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun pulseAppCrateDownloadIsAsyncKeepsMainResponsiveAndShowsPending() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val handlerThreads = CopyOnWriteArrayList<Thread>()
        val repository = DemoPulseAppRepository(
            hostSnapshot().copy(favorites = listOf(trackA, trackB)),
            downloadHandler = {
                val call = calls.incrementAndGet()
                handlerThreads += Thread.currentThread()
                if (call == 1) {
                    entered.countDown()
                    assertTrue("test never released crate download", release.await(10, TimeUnit.SECONDS))
                }
                true
            },
        )
        val controller = InMemoryPlayerController(
            PlayerUiState(favorites = setOf(trackA.id, trackB.id)),
        )
        setApp(repository, controller)
        composeRule.onNodeWithTag("tab-library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.LIKED_HERO).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_DOWNLOAD_CRATE).performClick()
        assertTrue("crate download never started", entered.await(5, TimeUnit.SECONDS))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("…").assertExists()
        assertTrue("crate download ran on main", handlerThreads.none { it === Looper.getMainLooper().thread })

        composeRule.onNodeWithTag(PulseTestTags.COLLECTION_DOWNLOAD_CRATE).performClick()
        composeRule.waitForIdle()
        assertEquals(1, calls.get())

        release.countDown()
        awaitCondition {
            repository.snapshot().downloads.map { it.id }.toSet() == setOf(trackA.id, trackB.id)
        }
        awaitCondition {
            composeRule.onAllNodesWithText("CRATE DOWNLOADED · 2 SONGS").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(2, calls.get())
    }

    @Test
    fun homeHidesLikedTileWhenLiveFavoritesEmptyAndLikedRouteStaysEmpty() {
        val repository = DemoPulseAppRepository(
            hostSnapshot().copy(
                home = DemoCatalog.homeData.copy(
                    userName = "Host Reader",
                    favorites = listOf(trackA, trackB),
                ),
                favorites = listOf(trackA, trackB),
            ),
        )
        val controller = InMemoryPlayerController(PlayerUiState(favorites = emptySet()))
        setApp(repository, controller)
        composeRule.waitForIdle()

        // Snapshot/home.favorites are non-empty, but live likes are empty.
        composeRule.onNodeWithText("LIKED SONGS").assertDoesNotExist()
        composeRule.onNodeWithText("2 FILED").assertDoesNotExist()

        composeRule.onNodeWithTag("tab-library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("0 SONGS · ON DEVICE").assertExists()
        composeRule.onNodeWithTag(PulseTestTags.LIKED_HERO).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("NOTHING FILED HERE YET").assertExists()
        composeRule.onNodeWithText("HOST SIGNAL").assertDoesNotExist()
        composeRule.onNodeWithText("RECOVERED CUT").assertDoesNotExist()
    }

    @Test
    fun homeLikedTileCountsLiveFavoritesAndRoutesToRealLikedList() {
        val repository = DemoPulseAppRepository(
            hostSnapshot().copy(
                home = DemoCatalog.homeData.copy(
                    userName = "Host Reader",
                    favorites = emptyList(),
                ),
            ),
        )
        val controller = InMemoryPlayerController(
            PlayerUiState(favorites = setOf(trackA.id, trackB.id)),
        )
        setApp(repository, controller)
        composeRule.waitForIdle()

        composeRule.onNodeWithText("LIKED SONGS").assertExists()
        composeRule.onNodeWithText("2 FILED").assertExists()
        composeRule.onNodeWithText("LIKED SONGS").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("HOST SIGNAL").assertExists()
        composeRule.onNodeWithText("RECOVERED CUT").assertExists()
    }

    @Test
    fun rememberPulsePalettePaintsFallbackFirstThenAppliesRepositoryResult() {
        val deferred = CompletableDeferred<DynamicPalette>()
        val loaderStarted = CompletableDeferred<Unit>()
        val repository = DemoPulseAppRepository(
            hostSnapshot(),
            paletteLoader = { _, _ ->
                loaderStarted.complete(Unit)
                deferred.await()
            },
        )
        val fallback = PaletteEngine.fallbackPalette("seed-1")
        var observed = ""
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 200.dp)) {
                    val palette = rememberPulsePalette(
                        seed = "seed-1",
                        artworkUrl = "https://cdn.test/art.jpg",
                        repository = repository,
                    )
                    SideEffect { observed = palette.key }
                    Text(text = palette.key, modifier = Modifier.testTag("palette-key"))
                }
            }
        }
        awaitCondition { loaderStarted.isCompleted }
        assertEquals(fallback.key, observed)

        val extracted = DynamicPalette(
            key = "extracted",
            dominant = "#101010",
            vibrant = "#202020",
            deep = "#303030",
            glow = "#404040",
            wash = "#505050",
        )
        deferred.complete(extracted)
        awaitCondition { observed == "extracted" }
        composeRule.onNodeWithTag("palette-key").assertExists()
    }

    @Test
    fun rememberPulsePaletteKeepsFallbackWhenRepositoryThrows() {
        var loaderCalled = false
        val repository = DemoPulseAppRepository(
            hostSnapshot(),
            paletteLoader = { _, _ ->
                loaderCalled = true
                throw IllegalStateException("palette source unavailable")
            },
        )
        val fallback = PaletteEngine.fallbackPalette("seed-fail")
        var observed = ""
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 200.dp)) {
                    val palette = rememberPulsePalette(
                        seed = "seed-fail",
                        artworkUrl = "https://cdn.test/broken.jpg",
                        repository = repository,
                    )
                    SideEffect { observed = palette.key }
                    Text(text = palette.key, modifier = Modifier.testTag("palette-key"))
                }
            }
        }
        awaitCondition { loaderCalled }
        composeRule.waitForIdle()
        assertEquals(fallback.key, observed)
        assertFalse(observed == "extracted")
    }
}
