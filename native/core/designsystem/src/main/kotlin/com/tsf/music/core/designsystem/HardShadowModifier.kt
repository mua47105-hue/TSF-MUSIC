package com.tsf.music.core.designsystem

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * PULSE hard offset shadow: draw the same bounds shifted by (dx, dy) with
 * ZERO blur. Never uses elevation/blur APIs.
 */
fun Modifier.hardShadow(
    offset: Dp = 4.dp,
    color: Color = PulseColors.ink78,
): Modifier = drawBehind {
    val d = offset.toPx()
    translate(left = d, top = d) {
        drawRect(color = color)
    }
}

fun Modifier.hardShadow(spec: HardShadowSpec): Modifier =
    hardShadow(offset = spec.dx.dp, color = CssColor.parse(spec.colorCss))

/** Orange hard shadow for elements sitting on ink panels. */
fun Modifier.orangeShadow(offset: Dp = 4.dp): Modifier =
    hardShadow(offset = offset, color = PulseColors.orange)
