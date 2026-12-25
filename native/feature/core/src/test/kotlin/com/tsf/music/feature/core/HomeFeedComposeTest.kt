package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.FeedBatch
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class ComposeHomeFeed(
    private val script: ArrayDeque<suspend () -> FeedBatch?>,
) : PulseHomeFeed {
    var nextCalls = 0
    var resetCount = 0

    override suspend fun next(): FeedBatch? {
        nextCalls += 1
        val step = script.removeFirstOrNull() ?: return null
        return step()
    }

    override fun reset() {
        resetCount += 1
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1600dp-mdpi")
class HomeFeedComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val trackA = testTrack("home-feed-a", title = "Feed Alpha")
    private val trackB = testTrack("home-feed-b", title = "Feed Beta")
    private val album = Collection(
        id = "home-feed-album",
        title = "Feed Album",
        artwork = "",
        subtitle = "Album",
    )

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
    fun homeScreenRendersPagedBatchesAndHonestFooterStates() {
        var feedState by mutableStateOf(HomeFeedState.IDLE)
        var retries = 0
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 2000.dp)) {
                    HomeScreen(
                        data = HomeData(userName = "Meera"),
                        onPlay = { _, _ -> },
                        hourOfDay = 8,
                        feedBatches = listOf(
                            FeedBatch.Songs("FIRST DESK", listOf(trackA)),
                            FeedBatch.Albums("MORE ALBUMS", listOf(album)),
                        ),
                        feedState = feedState,
                        onRetryFeed = { retries += 1 },
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag(PulseTestTags.ENDLESS_FEED_SONGS))
        composeRule.onNodeWithTag(PulseTestTags.ENDLESS_FEED_SONGS).assertExists()
        composeRule.onNodeWithTag(PulseTestTags.ENDLESS_FEED_SONG).assertExists()
        composeRule.onNodeWithText("FEED ALPHA", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("FEED ALBUM", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag(PulseTestTags.ENDLESS_FEED_END).assertDoesNotExist()
        composeRule.onNodeWithTag("endless-feed-retry").assertDoesNotExist()

        composeRule.runOnIdle { feedState = HomeFeedState.LOADING }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("endless-feed-loading").assertExists()

        composeRule.runOnIdle { feedState = HomeFeedState.RETRY }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("endless-feed-retry").assertExists()
        composeRule.onNodeWithText(HomeSpec.FEED_RETRY_LABEL, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("endless-feed-retry").performClick()
        composeRule.waitForIdle()
        assertEquals(1, retries)

        composeRule.runOnIdle { feedState = HomeFeedState.EXHAUSTED }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.ENDLESS_FEED_END).assertExists()
        composeRule.onNodeWithText(HomeSpec.END_LINE, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("endless-feed-retry").assertDoesNotExist()
    }

    @Test
    fun pulseAppLoadsInjectedHomeFeedBatchOnEndReachedAndPlaysLoadedQueue() {
        val controller = InMemoryPlayerController()
        val feed = ComposeHomeFeed(
            ArrayDeque(
                listOf<suspend () -> FeedBatch?>(
                    { FeedBatch.Songs("THE ENDLESS DESK", listOf(trackA)) },
                    { FeedBatch.Songs("SECOND DESK", listOf(trackB)) },
                ),
            ),
        )
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1400.dp)) {
                    PulseApp(
                        modifier = Modifier.requiredSize(400.dp, 1400.dp),
                        controller = controller,
                        homeFeed = feed,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("endless-feed-footer"))
        awaitCondition { feed.nextCalls >= 1 }
        composeRule.waitForIdle()
        assertEquals("footer staying visible must not chain another batch", 1, feed.nextCalls)
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("home-refresh"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("endless-feed-footer"))
        awaitCondition { feed.nextCalls >= 2 }
        composeRule.waitForIdle()
        assertEquals("second batch landing must not chain a third", 2, feed.nextCalls)
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("endless-feed-footer"))
        composeRule.onNodeWithText("FEED BETA", useUnmergedTree = true)
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()
        val state = controller.state.value
        assertEquals(listOf(trackA.id, trackB.id), state.queue.map { it.id })
        assertEquals(trackB.id, state.active?.id)
        composeRule.onNodeWithTag(PulseTestTags.PLAYER_TOGGLE).assertExists()
    }

    @Test
    fun pulseAppInjectedFeedRetryRowRetriesAndRendersRecoveredBatch() {
        val feed = ComposeHomeFeed(
            ArrayDeque(
                listOf<suspend () -> FeedBatch?>(
                    { FeedBatch.Retry },
                    { FeedBatch.Songs("RECOVERED DESK", listOf(trackA)) },
                ),
            ),
        )
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1400.dp)) {
                    PulseApp(
                        modifier = Modifier.requiredSize(400.dp, 1400.dp),
                        homeFeed = feed,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("endless-feed-footer"))
        awaitCondition { feed.nextCalls >= 1 }
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag("endless-feed-retry").assertExists()
            }.isSuccess
        }
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("endless-feed-retry"))
        composeRule.onNodeWithTag("endless-feed-retry").assertExists().performClick()
        awaitCondition { feed.nextCalls >= 2 }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag(PulseTestTags.ENDLESS_FEED_SONGS))
        composeRule.onNodeWithTag(PulseTestTags.ENDLESS_FEED_SONG).assertExists()
        composeRule.onNodeWithText("FEED ALPHA", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("endless-feed-retry").assertDoesNotExist()
    }

    @Test
    fun pulseAppRefreshAfterExhaustionResetsPagerClearsBatchesAndRestartsLadder() {
        val freshGate = CompletableDeferred<FeedBatch?>()
        val feed = ComposeHomeFeed(
            ArrayDeque(
                listOf<suspend () -> FeedBatch?>(
                    { FeedBatch.Songs("FIRST DESK", listOf(trackA)) },
                    { null },
                    { freshGate.await() },
                ),
            ),
        )
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1400.dp)) {
                    PulseApp(
                        modifier = Modifier.requiredSize(400.dp, 1400.dp),
                        homeFeed = feed,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Exhaust the ladder: first batch lands, then next() returns null.
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("endless-feed-footer"))
        awaitCondition { feed.nextCalls >= 1 }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("home-refresh"))
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("endless-feed-footer"))
        awaitCondition { feed.nextCalls >= 2 }
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag(PulseTestTags.ENDLESS_FEED_END).assertExists()
            }.isSuccess
        }

        // Refresh must reset the machine/pager before hydration and restart
        // the ladder with the fresh pager.
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("home-refresh"))
        composeRule.onNodeWithTag("home-refresh").performClick()
        awaitCondition { feed.resetCount == 1 && feed.nextCalls >= 3 }
        composeRule.waitForIdle()
        assertEquals(1, feed.resetCount)
        composeRule.onNodeWithText("FEED ALPHA", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag(PulseTestTags.ENDLESS_FEED_END).assertDoesNotExist()

        freshGate.complete(FeedBatch.Songs("FRESH DESK", listOf(trackB)))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag(PulseTestTags.ENDLESS_FEED_SONGS))
        composeRule.onNodeWithText("FEED BETA", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("FEED ALPHA", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun pulseAppRefreshDropsLateBatchFromPreviousEpoch() {
        val staleStarted = CompletableDeferred<Unit>()
        val staleGate = CompletableDeferred<FeedBatch?>()
        val feed = ComposeHomeFeed(
            ArrayDeque(
                listOf<suspend () -> FeedBatch?>(
                    {
                        staleStarted.complete(Unit)
                        staleGate.await()
                    },
                    { FeedBatch.Songs("FRESH DESK", listOf(trackB)) },
                ),
            ),
        )
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1400.dp)) {
                    PulseApp(
                        modifier = Modifier.requiredSize(400.dp, 1400.dp),
                        homeFeed = feed,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("endless-feed-footer"))
        awaitCondition { staleStarted.isCompleted }
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag("home-refresh"))
        composeRule.onNodeWithTag("home-refresh").performClick()
        awaitCondition { feed.resetCount == 1 && feed.nextCalls >= 2 }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home-feed")
            .performScrollToNode(hasTestTag(PulseTestTags.ENDLESS_FEED_SONGS))
        composeRule.onNodeWithText("FEED BETA", useUnmergedTree = true).assertExists()

        // A late batch resolved by the pre-refresh pager must never append.
        staleGate.complete(FeedBatch.Songs("STALE DESK", listOf(trackA)))
        composeRule.waitForIdle()
        Thread.sleep(50L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("FEED ALPHA", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithText("FEED BETA", useUnmergedTree = true).assertExists()
    }
}
