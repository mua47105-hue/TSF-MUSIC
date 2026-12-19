package com.tsf.music.core.designsystem

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/**
 * Locked PULSE motion/primitive specs — ports of `src/components/Brutal.tsx`
 * and `theme.ts` helper literals. Kept as pure constants so F5/F6 lock tests
 * can pin exact source values without a device.
 */
object BrutalSpec {
    const val PRESS_OFFSET_DP = 2
    const val PRESS_IN_MS = 100
    const val PRESS_OUT_MS = 120
    const val DEFAULT_SHADOW_DP = 4

    const val OUTLINE_DEFAULT = 1.5f
    const val OUTLINE_DIAGONAL = 0.71f
    const val OUTLINE_LAYERS = 8

    /** The eight zero-radius stroke offsets: ±outline on 4 axes + ±0.71·outline diagonals. */
    fun outlineOffsets(outline: Float): List<Pair<Float, Float>> {
        val diagonal = outline * OUTLINE_DIAGONAL
        return listOf(
            outline to 0f,
            -outline to 0f,
            0f to outline,
            0f to -outline,
            diagonal to diagonal,
            -diagonal to -diagonal,
            diagonal to -diagonal,
            -diagonal to diagonal,
        )
    }

    const val KICKER_FONT_SIZE = 9.5f
    const val KICKER_LETTER_SPACING = 2.2f
    const val KICKER_DOT_SIZE = 7
    const val KICKER_ROW_GAP = 8

    const val MONO_DEFAULT_SIZE = 9.5f
    const val MONO_LETTER_SPACING = 0.6f

    const val PULSE_DOT_SIZE = 8
    const val PULSE_DOT_HALF_PERIOD_MS = 600

    const val TICKER_DURATION_MS = 26_000
    const val TICKER_BORDER = 2
    const val TICKER_PADDING_V = 6
    const val TICKER_ITEM_PADDING_START = 14
    const val TICKER_FONT_SIZE = 10.5f
    const val TICKER_LETTER_SPACING = 1.2f
    const val TICKER_SEPARATOR = "  \u2726  "
}

/** Easing.out(Easing.quad) reference curve for press motion. */
private val QuadOutEasing = CubicBezierEasing(0.25f, 0.46f, 0.45f, 0.94f)

/**
 * The Brutal pressable: content presses INTO the paper (translate 2,2 over a
 * static hard offset shadow), 100ms in / 120ms out, optional light haptic.
 * Press-in never scales.
 */
@Composable
fun Brutal(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shadow: Dp = BrutalSpec.DEFAULT_SHADOW_DP.dp,
    onInk: Boolean = false,
    pressOffset: Dp = BrutalSpec.PRESS_OFFSET_DP.dp,
    haptic: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val active = pressed && enabled
    val offset by animateDpAsState(
        targetValue = if (active) pressOffset else 0.dp,
        animationSpec = tween(
            durationMillis = if (active) BrutalSpec.PRESS_IN_MS else BrutalSpec.PRESS_OUT_MS,
            easing = QuadOutEasing,
        ),
        label = "brutalPressOffset",
    )
    val view = LocalView.current
    LaunchedEffect(active, haptic, enabled) {
        if (active && haptic && enabled) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }
    Box(
        modifier = modifier
            .hardShadow(
                offset = shadow,
                color = if (onInk) PulseColors.orange else PulseColors.ink78,
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier.graphicsLayer {
                translationX = offset.toPx()
                translationY = offset.toPx()
            },
            content = content,
        )
    }
}

/**
 * Archivo Black display text with a hard stroke built from the 8-direction
 * zero-radius text-shadow stack (±outline on 4 axes + ±0.71·outline on the
 * diagonals). Outline layers are hidden from accessibility.
 */
@Composable
fun OutlineText(
    text: String,
    modifier: Modifier = Modifier,
    outline: Dp = BrutalSpec.OUTLINE_DEFAULT.dp,
    strokeColor: Color = PulseColors.ink,
    style: TextStyle = PulseTypeStyles.heroDisplay,
    maxLines: Int = Int.MAX_VALUE,
) {
    val baseStyle = style.copy(fontFamily = PulseFonts.display)
    val offsets: List<Pair<Dp, Dp>> = remember(outline) {
        BrutalSpec.outlineOffsets(outline.value).map { (dx, dy) -> dx.dp to dy.dp }
    }
    Box(modifier = modifier) {
        // Eight outline layers (accessibility-hidden).
        offsets.forEach { (dx, dy) ->
            Text(
                text = text,
                modifier = Modifier
                    .offset(x = dx, y = dy)
                    .clearAndSetSemantics { },
                color = strokeColor,
                style = baseStyle,
                maxLines = maxLines,
            )
        }
        // Solid center layer + semantics (the transparent top copy in RN).
        Text(
            text = text,
            color = strokeColor,
            style = baseStyle,
            maxLines = maxLines,
        )
    }
}

/** Orange-deep mono eyebrow label with optional 7×7 orange dot. */
@Composable
fun Kicker(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = PulseColors.orangeDeep,
    dot: Boolean = false,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(BrutalSpec.KICKER_ROW_GAP.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dot) {
            val dotColor = if (color == PulseColors.orangeDeep) PulseColors.orange else color
            Box(
                modifier = Modifier
                    .size(BrutalSpec.KICKER_DOT_SIZE.dp)
                    .background(dotColor),
            )
        }
        Text(
            text = text.uppercase(Locale.ROOT),
            color = color,
            style = TextStyle(
                fontFamily = PulseFonts.spaceMono,
                fontWeight = FontWeight.Bold,
                fontSize = BrutalSpec.KICKER_FONT_SIZE.sp,
                letterSpacing = BrutalSpec.KICKER_LETTER_SPACING.sp,
            ),
        )
    }
}

/** Space Mono uppercase meta text. */
@Composable
fun MonoText(
    text: String,
    modifier: Modifier = Modifier,
    size: TextUnit = BrutalSpec.MONO_DEFAULT_SIZE.sp,
    color: Color = PulseColors.ink40,
    bold: Boolean = false,
    letterSpacing: TextUnit = BrutalSpec.MONO_LETTER_SPACING.sp,
    maxLines: Int = Int.MAX_VALUE,
) {
    Text(
        text = text.uppercase(Locale.ROOT),
        modifier = modifier,
        color = color,
        style = TextStyle(
            fontFamily = PulseFonts.spaceMono,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.W400,
            fontSize = size,
            letterSpacing = letterSpacing,
        ),
        maxLines = maxLines,
    )
}

/** Blinking square live-wire indicator: 600ms fade-out, 600ms fade-in. */
@Composable
fun PulseDot(
    modifier: Modifier = Modifier,
    size: Dp = BrutalSpec.PULSE_DOT_SIZE.dp,
    color: Color = PulseColors.orange,
) {
    val transition = rememberInfiniteTransition(label = "pulseDot")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = BrutalSpec.PULSE_DOT_HALF_PERIOD_MS),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseDotAlpha",
    )
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer { this.alpha = alpha }
            .background(color),
    )
}

private val TickerTextStyle = TextStyle(
    fontFamily = PulseFonts.spaceMono,
    fontWeight = FontWeight.Bold,
    fontSize = BrutalSpec.TICKER_FONT_SIZE.sp,
    letterSpacing = BrutalSpec.TICKER_LETTER_SPACING.sp,
)

/** The broadsheet ticker — ink strip, mono uppercase, acid ✦ separators, 26s linear loop. */
@Composable
fun Ticker(
    items: List<String>,
    modifier: Modifier = Modifier,
    durationMs: Int = BrutalSpec.TICKER_DURATION_MS,
) {
    key(items) {
        val transition = rememberInfiniteTransition(label = "ticker")
        val progress by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = durationMs, easing = androidx.compose.animation.core.LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "tickerProgress",
        )
        var halfWidthPx by remember { mutableFloatStateOf(0f) }
        Box(
            modifier = modifier
                .fillMaxWidth()
                .background(PulseColors.ink)
                .clipToBounds()
                .drawBehind {
                    val stroke = BrutalSpec.TICKER_BORDER.dp.toPx()
                    drawRect(
                        color = PulseColors.ink,
                        topLeft = Offset.Zero,
                        size = Size(size.width, stroke),
                    )
                    drawRect(
                        color = PulseColors.ink,
                        topLeft = Offset(0f, size.height - stroke),
                        size = Size(size.width, stroke),
                    )
                },
        ) {
            Layout(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { translationX = -progress * halfWidthPx },
                content = {
                    Row(
                        modifier = Modifier
                            .onSizeChanged { halfWidthPx = it.width.toFloat() }
                            .padding(vertical = BrutalSpec.TICKER_PADDING_V.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TickerItems(items)
                    }
                    Row(
                        modifier = Modifier.padding(vertical = BrutalSpec.TICKER_PADDING_V.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TickerItems(items)
                    }
                },
            ) { measurables, constraints ->
                val unbounded = Constraints(
                    minWidth = 0,
                    maxWidth = Constraints.Infinity,
                    minHeight = 0,
                    maxHeight = Constraints.Infinity,
                )
                val placeables = measurables.map { it.measure(unbounded) }
                val height = placeables.maxOfOrNull { it.height } ?: 0
                layout(constraints.maxWidth, height) {
                    var x = 0
                    placeables.forEach { placeable ->
                        placeable.placeRelative(x, 0)
                        x += placeable.width
                    }
                }
            }
        }
    }
}

@Composable
private fun TickerItems(items: List<String>) {
    items.forEach { item ->
        val annotated = buildAnnotatedString {
            append(item.uppercase(Locale.ROOT))
            withStyle(androidx.compose.ui.text.SpanStyle(color = PulseColors.acid)) {
                append(BrutalSpec.TICKER_SEPARATOR)
            }
        }
        Text(
            text = annotated,
            modifier = Modifier.padding(start = BrutalSpec.TICKER_ITEM_PADDING_START.dp),
            style = TickerTextStyle,
            color = PulseColors.onInk,
            maxLines = 1,
        )
    }
}
