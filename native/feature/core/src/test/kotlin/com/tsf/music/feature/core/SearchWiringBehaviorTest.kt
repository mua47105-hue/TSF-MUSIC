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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import com.tsf.music.core.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Behavioral F18 wiring lock for [PulseApp]'s Index tab over [PulseSearchBackend].
 *
 * Every assertion drives the shipped PULSE shell with a fake backend seam —
 * no DemoCatalog substring filtering is involved:
 *  - debounced typing enters the backend once, paints provider rows + honest
 *    `N VERIFIED`, notes hits, and persists recents;
 *  - early paint + late zero keeps early rows via seatbelt and post-paint
 *    verification reorders/marks the matched row;
 *  - page-2 load-more appends deduped rows and ends via the stop rule;
 *  - post-early failure keeps early rows + degraded note;
 *  - recents clear, prefetch cancellation on tab leave, and unmount cleanup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1400dp-mdpi")
class SearchWiringBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()

    private class FakeBackend(
        var searchHandler: suspend (
            query: String,
            source: SearchSource,
            page: Int,
            onEarly: (PulseSearchPage) -> Unit,
        ) -> PulseSearchResponse,
    ) : PulseSearchBackend {
        val calls = mutableListOf<Triple<String, SearchSource, Int>>()
        val vibeCalls = mutableListOf<Pair<String, Int>>()
        var vibeResult: (String, Int) -> PulseVibePage = { _, _ -> PulseVibePage() }
        val prefetched = mutableListOf<String>()
        val recorded = mutableListOf<String>()
        val notesQueries = mutableListOf<String>()
        val recent = mutableListOf<String>()
        val clicked = mutableListOf<Pair<String, Int>>()
        var cancelPrefetchCount = 0
        var cancelActiveCount = 0
        var clearClickContextCount = 0
        var clearRecentsCount = 0
        var noteHits: List<NoteHit> = emptyList()

        override suspend fun search(
            query: String,
            source: SearchSource,
            page: Int,
            onEarly: (PulseSearchPage) -> Unit,
        ): PulseSearchResponse {
            synchronized(calls) { calls += Triple(query, source, page) }
            return searchHandler(query, source, page, onEarly)
        }

        override suspend fun vibeSearch(query: String, limit: Int): PulseVibePage {
            synchronized(vibeCalls) { vibeCalls += query to limit }
            return vibeResult(query, limit)
        }

        override fun prefetch(query: String) {
            synchronized(prefetched) { prefetched += query }
        }

        override fun cancelPrefetch() {
            cancelPrefetchCount += 1
        }

        override fun cancelActive() {
            cancelActiveCount += 1
        }

        override suspend fun recentSearches(): List<String> = synchronized(recent) { recent.toList() }

        override suspend fun recordRecent(query: String) {
            synchronized(recent) {
                recorded += query
                recent.removeAll { it.equals(query, ignoreCase = true) }
                recent.add(0, query)
            }
        }

        override suspend fun clearRecents() {
            clearRecentsCount += 1
            synchronized(recent) { recent.clear() }
        }

        override suspend fun noteHits(query: String): List<NoteHit> {
            synchronized(notesQueries) { notesQueries += query }
            return noteHits
        }

        override fun noteResultClick(track: Track, rankInResults: Int) {
            synchronized(clicked) { clicked += track.id to rankInResults }
        }

        override fun clearClickContext() {
            clearClickContextCount += 1
        }

        fun callCount(): Int = synchronized(calls) { calls.size }
    }

    private fun setApp(backend: PulseSearchBackend?) {
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1400.dp)) {
                    PulseApp(
                        modifier = Modifier.requiredSize(400.dp, 1400.dp),
                        searchBackend = backend,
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

    private fun openSearch() {
        composeRule.onNodeWithTag("tab-search").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).assertIsDisplayed()
    }

    @Test
    fun pulseAppSearchRendersBackendRowsMetadataNotesAndRecents() {
        val first = testTrack("saavn-p1", title = "Provider Anthem", artist = "Real Band")
        val second = testTrack("saavn-p2", title = "Second Signal", artist = "Real Band")
        val backend = FakeBackend { _, _, _, _ ->
            PulseSearchResponse(
                page = PulseSearchPage(
                    tracks = listOf(first, second),
                    verifiedCount = 2,
                    sigState = "hit",
                    probes = listOf("provider anthem"),
                    topReason = "MATCHES SEARCH",
                    hasMore = false,
                    endNote = "END OF RESULTS",
                    receivedCount = 2,
                ),
            )
        }.apply {
            noteHits = listOf(NoteHit(id = "n1", text = "remember the provider anthem line", trackId = "saavn-p1"))
        }

        setApp(backend)
        openSearch()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).performTextInput("provider anthem")
        awaitCondition { backend.callCount() >= 1 }
        awaitCondition {
            composeRule.onAllNodesWithTagSafe(PulseTestTags.SEARCH_TOP_RESULT)
        }

        assertEquals(
            listOf(Triple("provider anthem", SearchSource.CATALOG, 1)),
            synchronized(backend.calls) { backend.calls.toList() },
        )
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_TOP_RESULT).assertExists()
        composeRule.onNodeWithText("2 VERIFIED").assertExists()
        composeRule.onNodeWithText("PROVIDER ANTHEM").assertExists()
        composeRule.onNodeWithText("SECOND SIGNAL").assertExists()
        composeRule.onNodeWithText("MATCHES SEARCH").assertExists()
        awaitCondition { synchronized(backend.recent) { "provider anthem" in backend.recent } }
        awaitCondition { synchronized(backend.notesQueries) { "provider anthem" in backend.notesQueries } }
        awaitCondition { composeRule.onAllNodesWithTagSafe(PulseTestTags.NOTE_HIT_ROW) }
        composeRule.onNodeWithTag(PulseTestTags.NOTE_HIT_ROW).assertExists()
        composeRule.onNodeWithText("REMEMBER THE PROVIDER ANTHEM LINE", useUnmergedTree = true).assertExists()
        assertTrue("prefetch must fire from the 3rd character", backend.prefetched.any { it.length >= 3 })
    }

    @Test
    fun pulseAppSeatbeltKeepsEarlyRowsAndPostPaintVerificationUpdatesTopRow() {
        val early = testTrack("saavn-early", title = "Early Painted Row", artist = "Early Band")
        val verifyCalled = java.util.concurrent.atomic.AtomicBoolean(false)
        val verifyInput = java.util.concurrent.atomic.AtomicReference<List<String>>(emptyList())
        val backend = FakeBackend { _, _, _, onEarly ->
            onEarly(
                PulseSearchPage(
                    tracks = listOf(early),
                    verifiedCount = 1,
                    sigState = "hit",
                    hasMore = false,
                ),
            )
            PulseSearchResponse(
                page = PulseSearchPage(
                    tracks = emptyList(),
                    verifiedCount = 0,
                    sigState = "zero",
                    hasMore = false,
                ),
                verifyLyrics = PulseLyricsVerifier { tracks ->
                    verifyCalled.set(true)
                    verifyInput.set(tracks.map { it.id })
                    mapOf("saavn-early" to "the early painted line")
                },
            )
        }

        setApp(backend)
        openSearch()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).performTextInput("early painted row")
        awaitCondition { backend.callCount() >= 1 }
        awaitCondition {
            runCatching { composeRule.onNodeWithTag(PulseTestTags.SEARCH_TOP_RESULT).assertExists() }.isSuccess
        }
        awaitCondition { verifyCalled.get() }
        assertEquals(listOf("saavn-early"), verifyInput.get())
        awaitCondition {
            runCatching { composeRule.onNodeWithTag("top-lyric-chip", useUnmergedTree = true).assertExists() }.isSuccess
        }

        // A late zero must never erase the early paint (seatbelt law).
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_TOP_RESULT).assertExists()
        composeRule.onNodeWithText("EARLY PAINTED ROW").assertExists()
        // Verification re-ordered/marked the track after paint.
        composeRule.onNodeWithTag("top-lyric-chip", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("LYRIC MATCH · “THE EARLY PAINTED LINE”", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("1 VERIFIED").assertExists()
    }

    @Test
    fun pulseAppLoadMoreAppendsDedupedPageTwoAndHonestStopRuleEnds() {
        val pageOne = (1..15).map { i ->
            testTrack("saavn-m$i", title = "Page One $i", artist = "Band $i")
        }
        val fresh = testTrack("saavn-m16", title = "Page Two Fresh", artist = "Band E")
        val backend = FakeBackend { _, _, page, _ ->
            if (page == 1) {
                PulseSearchResponse(
                    page = PulseSearchPage(
                        tracks = pageOne,
                        verifiedCount = pageOne.size,
                        sigState = "hit",
                        hasMore = true,
                        receivedCount = pageOne.size,
                    ),
                )
            } else {
                PulseSearchResponse(
                    page = PulseSearchPage(
                        tracks = listOf(pageOne[1], fresh),
                        verifiedCount = pageOne.size + 1,
                        hasMore = true,
                        receivedCount = 10,
                    ),
                )
            }
        }

        setApp(backend)
        openSearch()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).performTextInput("page one")
        awaitCondition { backend.callCount() >= 1 }
        awaitCondition {
            runCatching { composeRule.onNodeWithText("15 VERIFIED").assertExists() }.isSuccess
        }
        composeRule.onNodeWithText("15 VERIFIED").assertExists()
        // 15 rows meets the TS eager-top-up threshold, so page 2 waits for the tap.
        assertEquals(1, backend.callCount())

        composeRule.onNodeWithTag("search-list")
            .performScrollToNode(hasTestTag(PulseTestTags.SEARCH_LOAD_MORE))
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_LOAD_MORE).performClick()
        awaitCondition { backend.callCount() >= 2 }
        awaitCondition {
            runCatching { composeRule.onNodeWithTag(PulseTestTags.SEARCH_END_NOTE).assertExists() }.isSuccess
        }

        assertEquals(2, synchronized(backend.calls) { backend.calls.last() }.third)
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_END_NOTE).assertExists()
        composeRule.onNodeWithTag("search-list")
            .performScrollToNode(hasText("PAGE TWO FRESH"))
        composeRule.onNodeWithText("PAGE TWO FRESH").assertExists()
        composeRule.onNodeWithTag("search-list")
            .performScrollToNode(hasTestTag(PulseTestTags.SEARCH_END_NOTE))
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_LOAD_MORE).assertDoesNotExist()
        // 10 received rows with only 1 fresh row fails searchHasMore (ceil(10/4)=3).
        composeRule.onNodeWithText(SearchSpec.END_OF_RESULTS).assertExists()
        composeRule.onNodeWithTag("search-list").performScrollToIndex(0)
        composeRule.onNodeWithText("16 VERIFIED").assertExists()
    }

    @Test
    fun pulseAppThinFirstPageAutoTopsUpComposedTail() {
        val first = testTrack("saavn-t1", title = "Thin Page Alpha", artist = "Band T")
        val second = testTrack("saavn-t2", title = "Thin Page Beta", artist = "Band T")
        val third = testTrack("saavn-t3", title = "Thin Page Tail", artist = "Band T")
        val backend = FakeBackend { _, _, page, _ ->
            if (page == 1) {
                PulseSearchResponse(
                    page = PulseSearchPage(
                        tracks = listOf(first, second),
                        verifiedCount = 2,
                        sigState = "hit",
                        hasMore = true,
                        receivedCount = 2,
                    ),
                )
            } else {
                PulseSearchResponse(
                    page = PulseSearchPage(
                        tracks = listOf(second, third),
                        verifiedCount = 3,
                        hasMore = true,
                        receivedCount = 8,
                    ),
                )
            }
        }

        setApp(backend)
        openSearch()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).performTextInput("thin page")
        // A 2-row first page (<15) must compose page 2 without a manual tap.
        awaitCondition { backend.callCount() >= 2 }
        awaitCondition {
            runCatching { composeRule.onNodeWithText("3 VERIFIED").assertExists() }.isSuccess
        }

        assertEquals(
            listOf(
                Triple("thin page", SearchSource.CATALOG, 1),
                Triple("thin page", SearchSource.CATALOG, 2),
            ),
            synchronized(backend.calls) { backend.calls.toList() },
        )
        composeRule.onNodeWithText("THIN PAGE ALPHA").assertExists()
        composeRule.onNodeWithText("THIN PAGE TAIL").assertExists()
        composeRule.onNodeWithTag("search-list")
            .performScrollToNode(hasTestTag(PulseTestTags.SEARCH_END_NOTE))
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_LOAD_MORE).assertDoesNotExist()
        // 8 received rows with 1 fresh row ends honestly (ceil(8/4)=2 > 1).
        composeRule.onNodeWithText(SearchSpec.END_OF_RESULTS).assertExists()
    }

    @Test
    fun pulseAppPostEarlyFailureKeepsRowsAndMarksDegradedHonestly() {
        val early = testTrack("saavn-fail", title = "Survives Failure", artist = "Band F")
        val backend = FakeBackend { _, _, _, onEarly ->
            onEarly(PulseSearchPage(tracks = listOf(early), verifiedCount = 1, sigState = "hit"))
            throw IllegalStateException("provider blew up after early paint")
        }

        setApp(backend)
        openSearch()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).performTextInput("survives failure")
        awaitCondition { backend.callCount() >= 1 }
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag(PulseTestTags.SEARCH_TOP_RESULT).assertExists()
                composeRule.onNodeWithText("FULL STREAMS UNAVAILABLE — SOME RESULTS ARE 30S PREVIEWS")
                    .assertExists()
            }.isSuccess
        }

        composeRule.onNodeWithText("SURVIVES FAILURE").assertExists()
        composeRule.onNodeWithTag("search-list")
            .performScrollToNode(hasTestTag(PulseTestTags.SEARCH_END_NOTE))
        composeRule.onNodeWithText("SEARCH FAILED — CHECK YOUR CONNECTION").assertExists()
        assertFalse("failed search must not be reported as a hit", backend.calls.isEmpty())
    }

    @Test
    fun pulseAppRecentsClearPrefetchCancelAndUnmountCleanup() {
        var show by mutableStateOf(true)
        val backend = FakeBackend { _, _, _, _ ->
            PulseSearchResponse(PulseSearchPage(hasMore = false))
        }.apply { recent += "old stored query" }

        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1400.dp)) {
                    if (show) {
                        PulseApp(
                            modifier = Modifier.requiredSize(400.dp, 1400.dp),
                            searchBackend = backend,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        openSearch()
        awaitCondition {
            runCatching {
                composeRule.onNodeWithText("OLD STORED QUERY", useUnmergedTree = true).assertExists()
            }.isSuccess
        }
        composeRule.onNodeWithText("CLEAR", useUnmergedTree = true).performClick()
        awaitCondition { backend.clearRecentsCount == 1 }
        awaitCondition {
            runCatching {
                composeRule.onNodeWithText("OLD STORED QUERY", useUnmergedTree = true).assertDoesNotExist()
            }.isSuccess
        }

        // Typing ≥3 chars triggers prefetch; leaving the Index tab cancels it.
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).performTextInput("can")
        awaitCondition { backend.prefetched.any { it == "can" } }
        composeRule.onNodeWithTag("tab-home").performClick()
        composeRule.waitForIdle()
        assertTrue("tab leave must cancel prefetch", backend.cancelPrefetchCount > 0)
        assertTrue("tab leave must clear the search click correlation", backend.clearClickContextCount > 0)

        // Unmount cancels the active search generation + prefetch.
        composeRule.runOnIdle { show = false }
        composeRule.waitForIdle()
        assertTrue("unmount must cancel active search", backend.cancelActiveCount > 0)
    }

    @Test
    fun pulseAppVibeModeRoutesThroughVibeSearchRendersIntentChipsAndSkipsKeywordPrefetch() {
        val row = testTrack("vibe-row-1", title = "Vibe Anthem", artist = "Arijit Singh")
        val backend = FakeBackend { _, _, _, _ ->
            PulseSearchResponse(PulseSearchPage(sigState = "hit"))
        }.apply {
            vibeResult = { _, _ ->
                PulseVibePage(
                    tracks = listOf(row),
                    chips = listOf("happy", "hindi", "More like kun faya kun"),
                )
            }
        }
        setApp(backend)
        openSearch()
        composeRule.onNodeWithText("VIBE").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT)
            .performTextInput("arijit singh happy hindi songs")
        // Past the 120ms keyword typeahead window but before the 700ms search
        // debounce: VIBE must not fire prefetch or render the suggestion rail.
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.waitForIdle()
        assertTrue(
            "VIBE must suppress keyword catalog prefetch",
            synchronized(backend.prefetched) { backend.prefetched }.isEmpty(),
        )
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_SUGGEST_RAIL).assertDoesNotExist()

        awaitCondition {
            synchronized(backend.vibeCalls) { backend.vibeCalls }.isNotEmpty()
        }
        awaitCondition {
            runCatching {
                composeRule.onNodeWithText("VIBE ANTHEM").assertExists()
                composeRule.onNodeWithText("HAPPY").assertExists()
            }.isSuccess
        }
        assertEquals(
            listOf("arijit singh happy hindi songs" to 25),
            synchronized(backend.vibeCalls) { backend.vibeCalls.toList() },
        )
        assertEquals(
            "VIBE must never invoke the keyword search pipeline",
            emptyList<Triple<String, SearchSource, Int>>(),
            synchronized(backend.calls) { backend.calls.toList() },
        )
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_VIBE_CHIPS).assertExists()
        composeRule.onNodeWithText("HAPPY").assertExists()
        composeRule.onNodeWithText("HINDI").assertExists()
        composeRule.onNodeWithText("MORE LIKE KUN FAYA KUN").assertExists()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_TOP_RESULT).assertExists()
        assertTrue(
            "VIBE must keep keyword prefetch cold",
            synchronized(backend.prefetched) { backend.prefetched }.isEmpty(),
        )
    }

    @Test
    fun pulseAppFileTheVibeOpensWireGeneratorWithoutReissuingSearch() {
        val backend = FakeBackend { _, _, _, _ ->
            PulseSearchResponse(PulseSearchPage(sigState = "zero", hasMore = false))
        }
        setApp(backend)
        openSearch()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).performTextInput("zzzz")
        awaitCondition { backend.callCount() >= 1 }
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag(PulseTestTags.SEARCH_ZERO_ACTIONS).assertExists()
            }.isSuccess
        }
        val callsBefore = backend.callCount()
        composeRule.onNodeWithText(SearchSpec.FILE_THE_VIBE).performClick()
        composeRule.waitForIdle()
        awaitCondition {
            runCatching {
                composeRule.onNodeWithTag("wire-unavailable").assertExists()
            }.isSuccess
        }
        assertEquals(
            "FILE THE VIBE must navigate to Wire, never reissue keyword search",
            callsBefore,
            backend.callCount(),
        )
        assertEquals(
            listOf(Triple("zzzz", SearchSource.CATALOG, 1)),
            synchronized(backend.calls) { backend.calls.toList() },
        )
    }

    @Test
    fun pulseAppSearchResultTapReportsZeroBasedRankToBackend() {
        val first = testTrack("saavn-click0", title = "Clickable Zero", artist = "Band Z")
        val second = testTrack("saavn-click1", title = "Clickable One", artist = "Band Z")
        val backend = FakeBackend { _, _, _, _ ->
            PulseSearchResponse(
                page = PulseSearchPage(
                    tracks = listOf(first, second),
                    verifiedCount = 2,
                    sigState = "hit",
                    hasMore = false,
                ),
            )
        }

        setApp(backend)
        openSearch()
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_INPUT).performTextInput("clickable zero")
        awaitCondition { backend.callCount() >= 1 }
        awaitCondition {
            runCatching { composeRule.onNodeWithTag(PulseTestTags.SEARCH_TOP_RESULT).assertExists() }.isSuccess
        }
        composeRule.onNodeWithTag(PulseTestTags.SEARCH_TOP_RESULT).performClick()
        awaitCondition { synchronized(backend.clicked) { backend.clicked.isNotEmpty() } }
        val click = synchronized(backend.clicked) { backend.clicked.single() }
        assertEquals("saavn-click0", click.first)
        assertEquals("top result is rank 0 (TS index, not index + 1)", 0, click.second)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagSafe(tag: String): Boolean =
        runCatching { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
}
