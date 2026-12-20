package com.tsf.music.feature.core

import androidx.compose.material3.windowsizeclass.WindowHeightSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AdaptiveSpecTest {
    @Test
    fun pulseWindowSizeClassClassifiesRealWindowWidths() {
        val compact = pulseWindowSizeClass(360.dp, 640.dp)
        assertTrue(compact.isCompactWidth())
        assertFalse(compact.isWideLayout())
        assertEquals(WindowWidthSizeClass.Compact, compact.widthSizeClass)

        val medium = pulseWindowSizeClass(700.dp, 800.dp)
        assertFalse(medium.isCompactWidth())
        assertTrue(medium.isWideLayout())
        assertEquals(WindowWidthSizeClass.Medium, medium.widthSizeClass)

        val expanded = pulseWindowSizeClass(1000f, 900f)
        assertFalse(expanded.isCompactWidth())
        assertTrue(expanded.isWideLayout())
        assertEquals(WindowWidthSizeClass.Expanded, expanded.widthSizeClass)
    }

    @Test
    fun pulseWindowSizeClassFallsBackOnDegenerateSizes() {
        val fallback = pulseWindowSizeClass(
            PulseAdaptiveSpec.DEFAULT_WIDTH_DP.dp,
            PulseAdaptiveSpec.DEFAULT_HEIGHT_DP.dp,
        )
        val zero = pulseWindowSizeClass(0.dp, 0.dp)
        val negative = pulseWindowSizeClass(-12f, -40f)
        val unspecified = pulseWindowSizeClass(Dp.Unspecified, Dp.Unspecified)

        listOf(zero, negative, unspecified).forEach { size ->
            assertEquals(fallback.widthSizeClass, size.widthSizeClass)
            assertEquals(fallback.heightSizeClass, size.heightSizeClass)
            assertEquals(WindowWidthSizeClass.Compact, size.widthSizeClass)
            assertEquals(WindowHeightSizeClass.Medium, size.heightSizeClass)
            assertTrue(size.isCompactWidth())
            assertFalse(size.isWideLayout())
        }
    }

    @Test
    fun adaptiveConstantsStayInSyncWithWideLayoutThreshold() {
        assertTrue(pulseWindowSizeClass(599.dp, 640.dp).isCompactWidth())
        assertTrue(pulseWindowSizeClass(600.dp, 640.dp).isWideLayout())
        assertTrue(PulseAdaptiveSpec.NAV_RAIL_WIDTH_DP < 600)
        assertTrue(PulseAdaptiveSpec.WIDE_PLAYER_MAX_WIDTH_DP <= 720)
    }
}
