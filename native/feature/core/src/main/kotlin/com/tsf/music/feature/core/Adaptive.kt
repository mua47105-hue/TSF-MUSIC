@file:OptIn(ExperimentalMaterial3WindowSizeClassApi::class)

package com.tsf.music.feature.core

import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp

/**
 * WindowSizeClass bridge for the PULSE adaptive layouts (F12 window policy).
 *
 * Screens measure the real window box through `BoxWithConstraints` and turn
 * it into the official Material3 `WindowSizeClass`; degenerate/unbounded
 * boxes fall back to a sane phone window so layout never crashes.
 */
object PulseAdaptiveSpec {
    const val NAV_RAIL_WIDTH_DP = 84
    const val WIDE_PLAYER_MAX_WIDTH_DP = 720
    const val DEFAULT_WIDTH_DP = 360
    const val DEFAULT_HEIGHT_DP = 640
    const val WIDE_BOTTOM_OFFSET_DP = 18
}

@OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
fun pulseWindowSizeClass(width: Dp, height: Dp): WindowSizeClass {
    val safeWidth = if (width.value.isFinite() && width > 0.dp) {
        width
    } else {
        PulseAdaptiveSpec.DEFAULT_WIDTH_DP.dp
    }
    val safeHeight = if (height.value.isFinite() && height > 0.dp) {
        height
    } else {
        PulseAdaptiveSpec.DEFAULT_HEIGHT_DP.dp
    }
    return WindowSizeClass.calculateFromSize(DpSize(safeWidth, safeHeight))
}

fun pulseWindowSizeClass(widthDp: Float, heightDp: Float): WindowSizeClass =
    pulseWindowSizeClass(widthDp.dp, heightDp.dp)

@OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
@Composable
fun rememberPulseWindowSizeClass(): WindowSizeClass {
    val configuration = LocalConfiguration.current
    val width = configuration.screenWidthDp
    val height = configuration.screenHeightDp
    return remember(width, height) {
        pulseWindowSizeClass(width.dp, height.dp)
    }
}

fun WindowSizeClass.isCompactWidth(): Boolean =
    widthSizeClass == WindowWidthSizeClass.Compact

fun WindowSizeClass.isWideLayout(): Boolean = !isCompactWidth()
