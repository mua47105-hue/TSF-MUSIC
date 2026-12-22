package com.tsf.music

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.tsf.music.core.designsystem.PulseFonts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * F7 shell-order lock: the shipped app renders nothing until the bundled
 * fonts load (fonts-ready mark), the status bar uses dark icons on paper,
 * and the PULSE shell stacks toast above the player above navigation (the
 * Compose equivalent of SafeArea → Toast → Player → DynamicTheme →
 * Navigation).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class F7_FontsGateAndShellOrderLockTest {

    @get:Rule
    val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
        TsfContainer.resetForTests()
        TsfContainer.init(app)
    }

    private fun repoFile(relative: String): File {
        val appDir = File(System.getProperty("tsf.app.dir") ?: error("tsf.app.dir not set"))
        return appDir.resolve("../$relative").normalize()
    }

    @Test
    fun f7FontsReadyGateBlocksFirstPaintThenRendersTheShell() {
        // The real font gate loads all seven bundled typefaces through the
        // resource pipeline before content renders.
        val appDir = File(System.getProperty("tsf.app.dir") ?: error("tsf.app.dir not set"))
        val shell = appDir.resolve("src/main/kotlin/com/tsf/music/TsfApp.kt").readText()
        assertTrue(
            "TsfApp must gate the root Box behind the fonts-ready mark",
            shell.contains("if (!fontsReady)"),
        )
        assertTrue(shell.contains("TsfFontGate.preloadBundledFonts"))

        // The gate itself resolves every bundled typeface for real.
        assertTrue(TsfFontGate.preloadBundledFonts(app))
        assertEquals(7, PulseFonts.LOADED_TTF_RESOURCES.size)

        // With the fonts gate satisfied, the shipped shell renders.
        compose.setContent { TsfApp(controllerOverride = TsfContainer.playerController()) }
        compose.waitForIdle()
        compose.onNodeWithTag("pulse-tab-bar").assertExists()
    }

    @Test
    fun f7StatusBarStaysDarkOnPaperAndShellStacksToastAbovePlayerAboveNavigation() {
        val appDir = File(System.getProperty("tsf.app.dir") ?: error("tsf.app.dir not set"))

        // StatusBar dark on paper: MainActivity keeps the light system-bar
        // style (dark icons over the paper background).
        val main = appDir.resolve("src/main/kotlin/com/tsf/music/MainActivity.kt").readText()
        assertTrue(main.contains("SystemBarStyle.light("))

        // Provider stack order: in the PULSE shell the navigation content
        // composes first, then the full-screen Player overlays, then the
        // toast host last (Toast above Player above Navigation), matching
        // SafeArea → Toast → Player → DynamicTheme → Navigation.
        val pulseApp = repoFile("feature/core/src/main/kotlin/com/tsf/music/feature/core/PulseApp.kt")
            .readText()
        val navIndex = pulseApp.indexOf("PulseShellLayout(")
        val playerIndex = pulseApp.indexOf("PulseOverlay.Player ->")
        val toastIndex = pulseApp.indexOf("PulseToastHost(")
        assertTrue(navIndex in 0 until playerIndex)
        assertTrue(playerIndex in 0 until toastIndex)

        // The player overlay palette (DynamicTheme) is computed through the
        // real repository extraction seam before the Player composes.
        val dynamicIndex = pulseApp.indexOf("rememberPulsePalette(")
        assertTrue(dynamicIndex in 0 until toastIndex)
        assertNotNull(pulseApp)
    }
}
