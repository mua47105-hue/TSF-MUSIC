package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.TopArtist
import com.tsf.music.core.model.Track
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #94 — PulseApp lazily loads album/chart/artist collections through the
 * host repository seam, paints loading, honest failure and retry, and
 * caches resolved rows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1600dp-mdpi")
class CollectionLazyLoadComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val track = testTrack("lazy-track-1", title = "Lazy Album Cut", artist = "Noor Ali")

    private class LazyRepo(
        private val delegate: DemoPulseAppRepository = DemoPulseAppRepository(),
    ) : PulseAppRepository by delegate {
        val loads = ArrayList<CompletableDeferred<List<Track>?>>()
        val cached = ArrayList<Pair<String, List<Track>>>()
        var calls = 0

        override fun snapshot(): PulseShellSnapshot {
            val base = delegate.snapshot()
            return base.copy(
                home = HomeData(
                    userName = "Reader",
                    popularArtists = listOf(TopArtist("Noor Ali", 12)),
                ),
                catalogTracks = emptyList(),
            )
        }

        override fun tracksForCollection(collection: Collection): List<Track> = emptyList()

        override suspend fun loadCollectionTracks(collection: Collection): List<Track>? {
            calls += 1
            val gate = CompletableDeferred<List<Track>?>()
            loads += gate
            return gate.await()
        }

        override fun cacheCollectionTracks(collection: Collection, tracks: List<Track>) {
            cached += collection.id to tracks
        }
    }

    private fun render(repo: PulseAppRepository) {
        composeRule.setContent {
            PulseTheme {
                Box(modifier = Modifier.requiredSize(400.dp, 1600.dp)) {
                    PulseApp(
                        modifier = Modifier.fillMaxSize(),
                        repository = repo,
                    )
                }
            }
        }
        composeRule.waitForIdle()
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

    private fun clickArtist() {
        composeRule.onNodeWithTag(PulseTestTags.HOME_ARTIST).performClick()
    }

    @Test
    fun artistOpenShowsLoadingThenResolvedTracksAndCaches() {
        val repo = LazyRepo()
        render(repo)
        clickArtist()
        awaitCondition { repo.calls == 1 }
        composeRule.onNode(hasText("PULLING THE RECORDS…")).assertExists()
        composeRule.onNodeWithTag("collection-retry").assertDoesNotExist()

        repo.loads.single().complete(listOf(track))
        awaitCondition {
            runCatching { composeRule.onNode(hasText("LAZY ALBUM CUT")).assertExists() }.isSuccess
        }
        awaitCondition { repo.cached.isNotEmpty() }
        val (collectionId, rows) = repo.cached.single()
        assertTrue(collectionId.startsWith("artist-"))
        assertEquals(listOf(track.id), rows.map { it.id })
    }

    @Test
    fun failedLoadShowsRetryAndRetryRecovers() {
        val repo = LazyRepo()
        render(repo)
        clickArtist()
        awaitCondition { repo.calls == 1 }
        repo.loads[0].complete(null)
        awaitCondition {
            runCatching { composeRule.onNodeWithTag("collection-retry").assertExists() }.isSuccess
        }
        composeRule.onNodeWithTag("collection-retry").performClick()
        awaitCondition { repo.calls == 2 }
        repo.loads[1].complete(listOf(track))
        awaitCondition {
            runCatching { composeRule.onNode(hasText("LAZY ALBUM CUT")).assertExists() }.isSuccess
        }
        composeRule.onNodeWithTag("collection-retry").assertDoesNotExist()
    }
}
