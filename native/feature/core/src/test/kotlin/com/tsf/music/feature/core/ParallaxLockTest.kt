package com.tsf.music.feature.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * WAVE D · D1 — F27 ParallaxArtwork locks.
 *
 * Mirrors `tests/waved_d1_parallax_locks.test.ts`: the drift bar as
 * literals, the three live gates, the gap-free 2×cap oversize, and the
 * mount-isolation / no-JS-frame-loop source laws.
 */
class F27_LockTest {
    @Test
    fun F27_parallaxOffsetAtRestAndSlope() {
        assertEquals(0.0, ParallaxSpec.parallaxOffset(0.0), 1e-10)
        assertEquals(15.0, ParallaxSpec.parallaxOffset(100.0), 1e-10)
        assertEquals(1.5, ParallaxSpec.parallaxOffset(10.0) - ParallaxSpec.parallaxOffset(0.0), 1e-10)
        assertEquals(-15.0, ParallaxSpec.parallaxOffset(-100.0), 1e-10)
    }

    @Test
    fun F27_parallaxOffsetCapHoldsAt20Dp() {
        assertEquals(20.0, ParallaxSpec.parallaxOffset(1000.0), 1e-10)
        assertEquals(-20.0, ParallaxSpec.parallaxOffset(-1000.0), 1e-10)
        // Cap engages exactly at cap/factor ≈ 133.33 dp of scroll.
        assertEquals(20.0, ParallaxSpec.parallaxOffset(ParallaxSpec.CAP_DP / ParallaxSpec.FACTOR), 1e-10)
        assertEquals(-20.0, ParallaxSpec.parallaxOffset(-ParallaxSpec.CAP_DP / ParallaxSpec.FACTOR), 1e-10)
        assertEquals(20.0, ParallaxSpec.parallaxOffset(ParallaxSpec.EDGE_SCROLL_DP), 1e-10)
    }

    @Test
    fun F27_parallaxOffsetMonotoneInScroll() {
        assertTrue(ParallaxSpec.parallaxOffset(50.0) < ParallaxSpec.parallaxOffset(120.0))
        assertTrue(ParallaxSpec.parallaxOffset(120.0) < ParallaxSpec.parallaxOffset(500.0))
        assertTrue(ParallaxSpec.parallaxOffset(-50.0) > ParallaxSpec.parallaxOffset(-120.0))
    }

    @Test
    fun F27_parallaxModeGatesCompose() {
        assertTrue(ParallaxSpec.parallaxMode(reduceMotion = false, dataSaver = false, visible = true))
        // Each closed gate alone disables parallax.
        assertFalse(ParallaxSpec.parallaxMode(reduceMotion = true, dataSaver = false, visible = true))
        assertFalse(ParallaxSpec.parallaxMode(reduceMotion = false, dataSaver = true, visible = true))
        assertFalse(ParallaxSpec.parallaxMode(reduceMotion = false, dataSaver = false, visible = false))
        assertFalse(ParallaxSpec.parallaxMode(reduceMotion = true, dataSaver = true, visible = true))
        assertFalse(ParallaxSpec.parallaxMode(reduceMotion = true, dataSaver = false, visible = false))
        assertFalse(ParallaxSpec.parallaxMode(reduceMotion = false, dataSaver = true, visible = false))
        assertFalse(ParallaxSpec.parallaxMode(reduceMotion = true, dataSaver = true, visible = false))
    }

    @Test
    fun F27_parallaxConstantsMatchSourceLiterals() {
        assertEquals(0.15, ParallaxSpec.FACTOR, 0.0)
        assertEquals(20.0, ParallaxSpec.CAP_DP, 0.0)
        assertEquals(15, ParallaxSpec.ITEM_VISIBLE_PERCENT_THRESHOLD)
        // Shared screen thresholds must stay pinned to the same 15% gate.
        assertEquals(15, HomeSpec.VIEWABILITY_PERCENT_THRESHOLD)
        assertEquals(15, LibrarySpec.PARALLAX_THRESHOLD)
    }

    @Test
    fun F27_mountIsolationOnlyShelfAndLibraryScreensUseParallaxArtwork() {
        val root = File(moduleDir(), "src/main/kotlin/com/tsf/music/feature/core")
        val callers = root.listFiles()
            .orEmpty()
            .filter { it.isFile && it.extension == "kt" && it.name != "Parallax.kt" }
            .filter { Regex("""ParallaxArtwork\s*\(""").containsMatchIn(it.readText()) }
            .map { it.name }
            .sorted()
        assertEquals(listOf("HomeScreen.kt", "LibraryScreen.kt"), callers)
    }

    @Test
    fun F27_parallaxDriversAreUiThreadOnlyWithNoFrameLoops() {
        val parallax = mainSourceText("Parallax.kt")
        val home = mainSourceText("HomeScreen.kt")
        val library = mainSourceText("LibraryScreen.kt")
        // Native-driver equivalent: synchronous nested-scroll accumulation feeding graphicsLayer.
        assertTrue(parallax.contains("onPostScroll"))
        assertTrue(parallax.contains("graphicsLayer"))
        for (src in listOf(parallax, home, library)) {
            assertFalse(src.contains("LaunchedEffect") && src.contains("while (true)"))
            assertFalse(src.contains("while (true)"))
            assertFalse(src.contains("Thread.sleep"))
            assertFalse(src.contains("java.util.Timer"))
            assertFalse(src.contains("ScheduledExecutor"))
            assertFalse(Regex("""\bRandom\s*\(""").containsMatchIn(src))
        }
        // Both screens drive the shared scroll tracker and the 15% viewability gate.
        for (src in listOf(home, library)) {
            assertTrue(src.contains("nestedScroll(tracker.connection)"))
            assertTrue(src.contains("visibleParallaxKeys()"))
        }
    }
}
