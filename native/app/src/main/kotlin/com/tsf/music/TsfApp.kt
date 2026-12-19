package com.tsf.music

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.tsf.music.core.designsystem.BrutalSpec
import com.tsf.music.core.designsystem.Kicker
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.OutlineText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseTokens

enum class TsfTab(val route: String, val label: String, val testTag: String) {
    HOME("home", "Front", "tab-home"),
    SEARCH("search", "Index", "tab-search"),
    LIBRARY("library", "Crates", "tab-library"),
    WIRE("wire", "Wire", "tab-wire"),
}

@Composable
fun TsfApp() {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: TsfTab.HOME.route

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PulseColors.paper)
            .statusBarsPadding(),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            NavHost(
                navController = navController,
                startDestination = TsfTab.HOME.route,
            ) {
                composable(TsfTab.HOME.route) { ShellScreen("Front", "THE FRONT PAGE") }
                composable(TsfTab.SEARCH.route) { ShellScreen("Index", "THE INDEX") }
                composable(TsfTab.LIBRARY.route) { ShellScreen("Crates", "YOUR CRATES") }
                composable(TsfTab.WIRE.route) { ShellScreen("Wire", "THE WIRE") }
            }
        }
        TsfTabBar(
            currentRoute = currentRoute,
            onSelect = { tab ->
                if (tab.route != currentRoute) {
                    navController.navigate(tab.route) {
                        popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                }
            },
        )
    }
}

@Composable
private fun ShellScreen(title: String, eyebrow: String) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PulseColors.paper)
            .padding(horizontal = 18.dp, vertical = 16.dp),
    ) {
        Kicker(text = eyebrow, dot = true)
        Spacer(Modifier.height(10.dp))
        OutlineText(text = title, outline = 1.5.dp)
        Spacer(Modifier.height(10.dp))
        MonoText(
            text = "TSF MUSIC · v6.0.0",
            size = PulseTokens.TYPE_MONO_SM.sp,
            color = PulseColors.ink60,
        )
    }
}

@Composable
private fun TsfTabBar(
    currentRoute: String,
    onSelect: (TsfTab) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(PulseColors.paper)
            .drawBehind {
                val stroke = PulseTokens.BORDER_HARD.dp.toPx()
                drawRect(
                    color = PulseColors.ink,
                    topLeft = Offset.Zero,
                    size = Size(size.width, stroke),
                )
            }
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(66.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TsfTab.entries.forEach { tab ->
                val selected = tab.route == currentRoute
                val tint = if (selected) PulseColors.ink else PulseColors.ink40
                val interactionSource = remember { MutableInteractionSource() }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .testTag(tab.testTag)
                        .selectable(
                            selected = selected,
                            interactionSource = interactionSource,
                            indication = null,
                            role = Role.Tab,
                            onClick = { onSelect(tab) },
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                ) {
                    TabGlyph(
                        tab = tab,
                        tint = tint,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.height(3.dp))
                    MonoText(
                        text = tab.label,
                        size = PulseTokens.TYPE_MONO_SM.sp,
                        color = tint,
                        bold = true,
                        letterSpacing = BrutalSpec.TICKER_LETTER_SPACING.sp,
                    )
                    Spacer(Modifier.height(3.dp))
                    if (selected) {
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .background(PulseColors.orange),
                        )
                    } else {
                        Spacer(Modifier.size(5.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun TabGlyph(
    tab: TsfTab,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val unit = size.minDimension / 20f
        val stroke = Stroke(width = 1.9f * unit, cap = StrokeCap.Round)
        fun p(x: Float, y: Float) = Offset(x * unit, y * unit)
        when (tab) {
            TsfTab.HOME -> {
                val path = Path().apply {
                    moveTo(3f * unit, 10.5f * unit)
                    lineTo(10f * unit, 3.5f * unit)
                    lineTo(17f * unit, 10.5f * unit)
                    moveTo(5f * unit, 9f * unit)
                    lineTo(5f * unit, 17f * unit)
                    lineTo(15f * unit, 17f * unit)
                    lineTo(15f * unit, 9f * unit)
                }
                drawPath(path = path, color = tint, style = stroke)
            }
            TsfTab.SEARCH -> {
                drawCircle(
                    color = tint,
                    radius = 5.5f * unit,
                    center = p(8.5f, 8.5f),
                    style = stroke,
                )
                drawLine(
                    color = tint,
                    start = p(12.5f, 12.5f),
                    end = p(17f, 17f),
                    strokeWidth = stroke.width,
                    cap = StrokeCap.Round,
                )
            }
            TsfTab.LIBRARY -> {
                drawLine(tint, p(5f, 4f), p(5f, 17f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(10f, 4f), p(10f, 17f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, p(15f, 4f), p(15f, 17f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            TsfTab.WIRE -> {
                val star = Path().apply {
                    moveTo(10f * unit, 2.5f * unit)
                    lineTo(12.2f * unit, 7.8f * unit)
                    lineTo(17.5f * unit, 10f * unit)
                    lineTo(12.2f * unit, 12.2f * unit)
                    lineTo(10f * unit, 17.5f * unit)
                    lineTo(7.8f * unit, 12.2f * unit)
                    lineTo(2.5f * unit, 10f * unit)
                    lineTo(7.8f * unit, 7.8f * unit)
                    close()
                }
                drawPath(path = star, color = tint, style = stroke)
            }
        }
    }
}
