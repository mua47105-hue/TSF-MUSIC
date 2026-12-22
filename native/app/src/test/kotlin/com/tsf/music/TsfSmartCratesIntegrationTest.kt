package com.tsf.music

import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.tsf.music.core.mindbeat.ListenRecord
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.core.InMemoryPlayerController
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.WhatsNewSpec
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #97/#98 — F19 live smart crates: the app repository calls the real
 * MINDBEAT `smartFolders()` ledger query, maps the four TS-identical folders,
 * returns null on failure, and the shipped Library Crates chip renders the
 * resolved rows without navigating to Premium.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1800dp-mdpi")
class TsfSmartCratesIntegrationTest {

    @get:Rule
    val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
        TsfContainer.resetForTests()
        clearAppState()
    }

    @After
    fun tearDown() {
        NetworkRuntime.resetForTests()
        TsfContainer.resetForTests()
        clearAppState()
    }

    private fun clearAppState() {
        app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "mindbeat.db").delete()
        File(app.filesDir, "mindbeat.db-wal").delete()
        File(app.filesDir, "mindbeat.db-shm").delete()
    }

    private fun markOverlaysDone(runtime: TsfContainer.Runtime) {
        runtime.store.putRaw(OnboardingSpec.DONE_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.SEEN_KEY, "1")
        runtime.store.putRaw(WhatsNewSpec.DISMISSED_KEY, "1")
        runtime.store.putRaw("${StoreTrustKV.PREFIX}onboardingDone", "true")
    }

    private fun seedHeavyRotation(runtime: TsfContainer.Runtime) {
        val now = System.currentTimeMillis()
        runBlocking {
            runtime.mindbeat.init()
            repeat(10) { i ->
                runtime.mindbeat.ledgerStore.appendListen(
                    ListenRecord(
                        trackId = "heavy-1",
                        artist = "Noor Ali",
                        title = "Heavy Song",
                        language = "hindi",
                        genre = "bollywood",
                        energy = 0.5,
                        valence = 0.5,
                        sessionId = "heavy-session",
                        surface = SourceSurface.USER_QUEUE,
                        startedTs = now - 60_000L - i * 1_000L,
                        listenedMs = 180_000.0,
                        durationMs = 210_000.0,
                        completionRatio = 0.9,
                        grade = ListenGrade.COMPLETED,
                        wasRecommended = false,
                        explorationSlot = false,
                    ),
                )
            }
        }
    }

    private fun awaitCondition(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun repositoryMapsTheFourLedgerBackedSmartCratesAndCachesThem() {
        val runtime = TsfContainer.init(app)
        seedHeavyRotation(runtime)
        val repo = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = runtime.downloads,
            shelves = MindbeatShelves(
                smartFolders = { runtime.mindbeat.mindbeat.smartFolders() },
            ),
        )

        val crates = runBlocking { repo.refreshCrates() }
        assertEquals(listOf("heavy", "forgotten", "graveyard", "rescued"), crates?.map { it.key })
        assertEquals(
            listOf("Heavy Rotation", "Forgotten Gems", "The Graveyard", "Recently Rescued"),
            crates?.map { it.title },
        )
        val heavy = crates!!.first { it.key == "heavy" }
        assertTrue(heavy.tracks.any { it.id == "heavy-1" })
        assertEquals(crates, repo.snapshot().crates)
    }

    @Test
    fun failedLedgerReadReturnsNullForHonestUnavailableState() {
        val runtime = TsfContainer.init(app)
        val failing = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = runtime.downloads,
            shelves = MindbeatShelves(
                smartFolders = { throw IllegalStateException("ledger closed") },
            ),
        )
        assertNull(runBlocking { failing.refreshCrates() })
        assertNull(failing.snapshot().crates)

        val missing = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = runtime.downloads,
            shelves = MindbeatShelves(smartFolders = { null }),
        )
        assertNull(runBlocking { missing.refreshCrates() })
    }

    @Test
    fun shippedLibraryCratesChipRendersLiveLedgerRowsAndNeverOpensPremium() {
        val runtime = TsfContainer.init(app)
        markOverlaysDone(runtime)
        seedHeavyRotation(runtime)
        compose.setContent { TsfApp(controllerOverride = InMemoryPlayerController()) }
        compose.waitForIdle()

        compose.onNodeWithTag("tab-library").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("library-chip-crates").performClick()
        awaitCondition {
            compose.onAllNodesWithText("HEAVY ROTATION").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("HEAVY ROTATION").assertExists()
        compose.onNodeWithText("FORGOTTEN GEMS").assertExists()
        compose.onNodeWithText("THE GRAVEYARD").assertExists()
        compose.onNodeWithText("RECENTLY RESCUED").assertExists()

        // #97 — re-selecting Crates stays on the live crate view.
        compose.onNodeWithTag("library-chip-crates").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("HEAVY ROTATION").assertExists()
    }
}
