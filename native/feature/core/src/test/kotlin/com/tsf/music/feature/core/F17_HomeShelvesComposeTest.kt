package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import com.tsf.music.core.model.DailyMix
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.WeeklyCrate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h2600dp-mdpi")
class F17_HomeShelvesComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val crateTrack = testTrack("shelf-crate", title = "Crate Cut", artist = "Crate Artist")
    private val mixTrack = testTrack("shelf-mix", title = "Mix Cut", artist = "Mix Artist")
    private val riseTrack1 = testTrack("shelf-rise-1", title = "Rise Cut One", artist = "Rise Artist One")
    private val riseTrack2 = testTrack("shelf-rise-2", title = "Rise Cut Two", artist = "Rise Artist Two")
    private val riseTrack3 = testTrack("shelf-rise-3", title = "Rise Cut Three", artist = "Rise Artist Three")
    private val seedTrack = testTrack("shelf-seed", title = "Seed Cut", artist = "Seed Artist")

    private val fullData = HomeData(
        userName = "Meera",
        weeklyCrate = WeeklyCrate(
            id = "crate-1",
            title = "Crate One",
            subtitle = "Weekly five",
            artwork = "",
            tracks = listOf(crateTrack),
            weekKey = "2026-W51",
        ),
        dailyMixes = listOf(
            DailyMix(
                id = "mix-1",
                title = "Mix One",
                subtitle = "One mix",
                artwork = "",
                tracks = listOf(mixTrack),
            ),
        ),
        onTheRise = listOf(riseTrack1, riseTrack2, riseTrack3),
        because = listOf(HomeBecause(artist = "Because Artist", seedTrack = seedTrack)),
    )

    private fun renderHome(
        data: HomeData = fullData,
        shelfOrder: List<String>? = null,
        onEngageShelf: (String) -> Unit = {},
        onPlay: (List<Track>, Int) -> Unit = { _, _ -> },
        onOpenArtist: (String) -> Unit = {},
    ) {
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 2600.dp)) {
                    HomeScreen(
                        data = data,
                        onPlay = onPlay,
                        onOpenArtist = onOpenArtist,
                        hourOfDay = 8,
                        shelfOrder = shelfOrder,
                        onEngageShelf = onEngageShelf,
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun topOf(shelfId: String): Float =
        composeRule.onNodeWithTag("ai-shelf-$shelfId")
            .assertExists()
            .fetchSemanticsNode()
            .boundsInRoot
            .top

    private fun clickCard(shelfId: String, text: String) {
        composeRule.onNode(
            hasText(text) and hasClickAction() and hasAnyAncestor(hasTestTag("ai-shelf-$shelfId")),
        ).assertIsDisplayed().performClick()
    }

    @Test
    fun legacyFallbackKeepsCrateMixesRiseBecauseAnchorOrderAndEngagesEachShelf() {
        val engagements = mutableListOf<String>()
        val played = mutableListOf<Pair<List<Track>, Int>>()
        val openedArtists = mutableListOf<String>()
        renderHome(
            onEngageShelf = { engagements += it },
            onPlay = { tracks, index -> played += tracks to index },
            onOpenArtist = { openedArtists += it },
        )

        val crateTop = topOf("crate")
        val mixesTop = topOf("mixes")
        val riseTop = topOf("onTheRise")
        val becauseTop = topOf("because")
        assertTrue("crate before mixes", crateTop < mixesTop)
        assertTrue("mixes before onTheRise", mixesTop < riseTop)
        assertTrue("onTheRise before because", riseTop < becauseTop)

        clickCard("crate", "CRATE CUT")
        clickCard("mixes", "MIX ONE")
        clickCard("onTheRise", "RISE ARTIST ONE")
        clickCard("because", "BECAUSE ARTIST")
        composeRule.waitForIdle()

        assertEquals(listOf("crate", "mixes", "onTheRise", "because"), engagements)
        assertEquals(
            listOf(
                listOf(crateTrack),
                listOf(mixTrack),
                listOf(riseTrack1, riseTrack2, riseTrack3),
            ),
            played.map { it.first },
        )
        assertEquals(listOf("Because Artist"), openedArtists)
    }

    @Test
    fun warmShelfOrderMovesPresentShelvesAcrossAnchors() {
        val engagements = mutableListOf<String>()
        renderHome(
            shelfOrder = listOf("because", "onTheRise", "mixes", "crate"),
            onEngageShelf = { engagements += it },
        )

        val becauseTop = topOf("because")
        val riseTop = topOf("onTheRise")
        val mixesTop = topOf("mixes")
        val crateTop = topOf("crate")
        assertTrue("because first", becauseTop < riseTop)
        assertTrue("onTheRise second", riseTop < mixesTop)
        assertTrue("mixes third", mixesTop < crateTop)
        assertEquals(0, engagements.size)

        clickCard("mixes", "MIX ONE")
        composeRule.waitForIdle()
        assertEquals(listOf("mixes"), engagements)
    }

    @Test
    fun onTheRiseNeedsMoreThanTwoEntriesAndWarmOrderSkipsAbsentShelves() {
        renderHome(
            data = fullData.copy(
                onTheRise = listOf(riseTrack1, riseTrack2),
                because = emptyList(),
            ),
            shelfOrder = listOf("onTheRise", "because", "mixes", "crate"),
        )

        composeRule.onNodeWithTag("ai-shelf-onTheRise").assertDoesNotExist()
        composeRule.onNodeWithTag("ai-shelf-because").assertDoesNotExist()
        val mixesTop = topOf("mixes")
        val crateTop = topOf("crate")
        assertTrue("ranked present shelves fill top anchors in order", mixesTop < crateTop)
    }

    /**
     * F11/#86 — the `shelf-card` testID must be APPLIED to real rendered
     * shelf cards, not merely declared as a `PulseTestTags` constant. The
     * legacy anchor layout renders the crate/mixes/rise/because shelves
     * through the same `HomeShelf` composable the shipped home uses, and
     * every card it emits must carry the tag with a click action.
     */
    @Test
    fun F11_shelfCardTestTagIsAppliedToRealRenderedShelfCards() {
        val engagements = mutableListOf<String>()
        renderHome(onEngageShelf = { engagements += it })
        val cards = composeRule.onAllNodes(hasTestTag(PulseTestTags.SHELF_CARD))
            .fetchSemanticsNodes()
        assertTrue(
            "expected clickable shelf-card tagged nodes on the rendered home, found 0",
            cards.isNotEmpty(),
        )
        // A tagged card is a real, clickable shelf card (not a passive
        // wrapper): clicking the first one routes through the shelf
        // engagement seam.
        composeRule.onAllNodes(hasTestTag(PulseTestTags.SHELF_CARD) and hasClickAction())[0]
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()
        assertTrue(
            "clicking a shelf-card node must engage its shelf",
            engagements.isNotEmpty(),
        )
    }

    @Test
    fun pulseAppPassesWarmShelfOrderAndEngagementSeamToHome() {
        val engagements = mutableListOf<String>()
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 2400.dp)) {
                    PulseApp(
                        modifier = Modifier.requiredSize(400.dp, 2400.dp),
                        homeShelfOrder = listOf("mixes", "crate"),
                        onShelfEngagement = { engagements += it },
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val mixesTop = topOf("mixes")
        val crateTop = topOf("crate")
        assertTrue("warm order puts mixes before crate", mixesTop < crateTop)

        clickCard("mixes", "DAILY MIX 1")
        composeRule.waitForIdle()
        assertEquals(listOf("mixes"), engagements)
    }
}
