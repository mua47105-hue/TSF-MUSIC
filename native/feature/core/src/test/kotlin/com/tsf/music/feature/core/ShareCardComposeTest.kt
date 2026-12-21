package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class FakeShareHost(
    var available: Boolean = true,
    var captureUri: String? = "content://tsf/card",
) : PlayerShareHost {
    val events = mutableListOf<String>()

    override suspend fun isSharingAvailable(): Boolean {
        events += "available"
        return available
    }

    override suspend fun captureCard(layer: GraphicsLayer): String? {
        events += "capture"
        return captureUri
    }

    override suspend fun shareImage(uri: String, mimeType: String, dialogTitle: String) {
        events += "image:$uri|$mimeType|$dialogTitle"
    }

    override suspend fun shareText(message: String) {
        events += "text:$message"
    }
}

private class ControlledArtworkLoader : ShareArtworkLoader {
    val requested = mutableListOf<String>()
    val response = CompletableDeferred<ImageBitmap?>()

    override suspend fun load(url: String): ImageBitmap? {
        requested += url
        return response.await()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w1200dp-h2400dp-mdpi")
class ShareCardComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun setScreen(
        width: Dp = 360.dp,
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
    fun shareCardRendersFixed540CanvasTitleArtistAndSanitizedLyric() {
        val track = testTrack("sc-1", title = "  Song One  ", artist = "  Artist One  ")
        setScreen(width = 560.dp, height = 560.dp) {
            ShareCard(
                active = track,
                lyricLine = "[ar:Artist] [00:01.00]  Hello   world ",
                artworkLoader = testArtworkLoader,
            )
        }

        composeRule.onNodeWithTag(ShareSpec.CARD_TAG)
            .assertWidthIsEqualTo(540.dp)
            .assertHeightIsEqualTo(540.dp)
        composeRule.onNodeWithText("Song One").assertExists()
        composeRule.onNodeWithText("Artist One").assertExists()
        composeRule.onNodeWithText("Hello world").assertExists()
        composeRule.onNodeWithText("THE LINE RIGHT NOW").assertExists()
        composeRule.onNodeWithText("SHARED FROM TSF MUSIC").assertExists()
    }

    @Test
    fun shareCardHidesNonLetterLyricAndEmptyArtworkUsesGlyphFallback() {
        val noArt = testTrack("sc-2").copy(artwork = "")
        val settled = mutableListOf<Boolean>()
        setScreen(width = 560.dp, height = 560.dp) {
            ShareCard(
                active = noArt,
                lyricLine = "[00:01.00] 12345 !!!",
                onArtworkSettled = { settled += it },
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("THE LINE RIGHT NOW").assertDoesNotExist()
        composeRule.onNodeWithText("♪").assertExists()
        assertTrue("no artwork must never report a settle", settled.isEmpty())
    }

    @Test
    fun shareCardSettlesAndRendersArtworkOnlyAfterLoadCompletes() {
        val withArt = testTrack("sc-3", title = "Art Song")
        val settledArt = mutableListOf<Boolean>()
        val loader = ControlledArtworkLoader()
        setScreen(width = 560.dp, height = 560.dp) {
            ShareCard(
                active = withArt,
                lyricLine = null,
                onArtworkSettled = { settledArt += it },
                artworkLoader = loader,
            )
        }
        composeRule.waitUntil(2_000) { loader.requested.isNotEmpty() }
        composeRule.waitForIdle()
        assertTrue("must not settle before the image load completes", settledArt.isEmpty())
        composeRule.onNodeWithTag(ShareSpec.ART_TAG).assertDoesNotExist()
        composeRule.onNodeWithText("♪").assertDoesNotExist()

        loader.response.complete(testArtworkBitmap())
        composeRule.waitUntil(2_000) { settledArt.isNotEmpty() }
        assertEquals(listOf(true), settledArt)
        composeRule.onNodeWithTag(ShareSpec.ART_TAG).assertExists()
        composeRule.onNodeWithText("THE LINE RIGHT NOW").assertDoesNotExist()
    }

    @Test
    fun shareCardReportsArtworkSettledFalseWhenLoadFails() {
        val withArt = testTrack("sc-4", title = "Broken Art")
        val settledArt = mutableListOf<Boolean>()
        setScreen(width = 560.dp, height = 560.dp) {
            ShareCard(
                active = withArt,
                lyricLine = null,
                onArtworkSettled = { settledArt += it },
                artworkLoader = ShareArtworkLoader { error("artwork unavailable") },
            )
        }
        composeRule.waitUntil(2_000) { settledArt.isNotEmpty() }
        assertEquals(listOf(false), settledArt)
        composeRule.onNodeWithTag(ShareSpec.ART_TAG).assertDoesNotExist()
        composeRule.onNodeWithText("♪").assertDoesNotExist()
    }

    @Test
    fun playerShareButtonCapturesCardAndHandsItToHost() {
        val track = testTrack("p1", title = "Song 1", artist = "Artist 1")
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                durationMs = 180_000L,
            ),
        )
        val host = FakeShareHost()
        setScreen {
            val state by controller.state.collectAsState()
            PlayerScreen(
                controller = controller,
                state = state,
                reduceMotion = true,
                shareHost = host,
                shareArtworkLoader = testArtworkLoader,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("player-content").performScrollToNode(hasText("SHARE"))
        composeRule.onNodeWithText("SHARE").performClick()
        composeRule.waitUntil(3_000) {
            host.events.any { it.startsWith("image:") || it.startsWith("text:") }
        }

        assertTrue(host.events.toString(), host.events.contains("capture"))
        assertTrue(host.events.toString(), host.events.contains("available"))
        assertTrue(host.events.toString(), host.events.contains("image:content://tsf/card|image/png|TSF MUSIC"))
        assertFalse(host.events.any { it.startsWith("text:") })
    }

    @Test
    fun playerShareFallsBackToExactTextWhenCaptureFails() {
        val track = testTrack("p2", title = "Song 2", artist = "Artist 2")
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                durationMs = 180_000L,
            ),
        )
        val host = FakeShareHost(captureUri = null)
        setScreen {
            val state by controller.state.collectAsState()
            PlayerScreen(
                controller = controller,
                state = state,
                reduceMotion = true,
                shareHost = host,
                shareArtworkLoader = testArtworkLoader,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("player-content").performScrollToNode(hasText("SHARE"))
        composeRule.onNodeWithText("SHARE").performClick()
        composeRule.waitUntil(3_000) {
            host.events.any { it.startsWith("text:") }
        }

        assertEquals(
            "text:Song 2 — Artist 2\nPlaying on TSF Music",
            host.events.last { it.startsWith("text:") },
        )
        assertFalse(host.events.any { it.startsWith("image:") })
    }

    @Test
    fun playerShareFallsBackToTextWhenArtworkLoadFails() {
        val track = testTrack("p3", title = "Song 3", artist = "Artist 3")
        val controller = InMemoryPlayerController(
            PlayerUiState(
                queue = listOf(track),
                active = track,
                isPlaying = true,
                durationMs = 180_000L,
            ),
        )
        val host = FakeShareHost()
        setScreen {
            val state by controller.state.collectAsState()
            PlayerScreen(
                controller = controller,
                state = state,
                reduceMotion = true,
                shareHost = host,
                shareArtworkLoader = ShareArtworkLoader { null },
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("player-content").performScrollToNode(hasText("SHARE"))
        composeRule.onNodeWithText("SHARE").performClick()
        composeRule.waitUntil(5_000) {
            host.events.any { it.startsWith("text:") }
        }

        assertEquals(
            "text:Song 3 — Artist 3\nPlaying on TSF Music",
            host.events.last { it.startsWith("text:") },
        )
        assertFalse(host.events.toString(), host.events.contains("capture"))
        assertFalse(host.events.any { it.startsWith("image:") })
    }
}
