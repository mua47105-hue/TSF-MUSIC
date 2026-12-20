package com.tsf.music.feature.ai

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseTheme
import com.tsf.music.core.designsystem.PulseTypeStyles

/** Semantics read-out for the PressableScale compression (test lock). */
internal val PressScaleSemanticsKey = SemanticsPropertyKey<Float>("PressScale")
private var SemanticsPropertyReceiver.pressScale by PressScaleSemanticsKey

/**
 * PressableScale surface ported from `src/components/PressableScale.tsx`:
 * press compresses to 0.965 over 110ms, release springs back, optional
 * light haptic on press-in. Unlike Brutal, this one scales (never offsets).
 */
@Composable
internal fun AiPressableScale(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    haptic: Boolean = false,
    scaleTo: Float = PressScaleSpec.SCALE_TO,
    content: @Composable BoxScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val active = pressed && enabled
    val scale by animateFloatAsState(
        targetValue = PressScaleSpec.target(pressed, enabled, scaleTo),
        animationSpec = if (active) {
            tween(durationMillis = PressScaleSpec.PRESS_IN_MS)
        } else {
            spring(
                dampingRatio = Spring.DampingRatioMediumBouncy,
                stiffness = Spring.StiffnessMediumLow,
            )
        },
        label = "aiPressScale",
    )
    val view = LocalView.current
    LaunchedEffect(active, haptic) {
        if (active && haptic) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }
    Box(
        modifier = modifier
            .semantics { pressScale = scale }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier.graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
            content = content,
        )
    }
}

/** PULSE screen root: paper background, dark-on-paper status bar. */
@Composable
internal fun AiScreenSurface(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    PulseTheme {
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(PulseColors.paper)
                .statusBarsPadding(),
            content = content,
        )
    }
}

/**
 * Brutal back square (shadow 0, pressOffset 1) — PULSE stack chrome.
 *
 * TS uses a 38×38 bordered square on Stats/AI/Premium, but Genre Explorer
 * wraps a bare 34×34 chevron in Brutal with no border or paper fill.
 */
@Composable
internal fun AiBackButton(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    tag: String = "ai-back",
    size: Dp = 38.dp,
    bordered: Boolean = true,
) {
    Brutal(
        onClick = onBack,
        modifier = modifier.testTag(tag),
        shadow = 0.dp,
        pressOffset = 1.dp,
        haptic = true,
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .then(
                    if (bordered) {
                        Modifier
                            .border(2.dp, PulseColors.ink)
                            .background(PulseColors.paper)
                    } else {
                        Modifier
                    },
                )
                .semantics { contentDescription = AiSpec.BACK_LABEL },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "←",
                color = PulseColors.ink,
                style = TextStyle(
                    fontFamily = com.tsf.music.core.designsystem.PulseFonts.spaceMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                ),
            )
        }
    }
}

/** Section label + hard rule, exact PULSE broadsheet treatment. */
@Composable
internal fun AiSectionLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 14.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MonoText(text = text, size = 9.5.sp, color = PulseColors.ink60, bold = true, letterSpacing = 2.2.sp)
        Box(
            modifier = Modifier
                .weight(1f)
                .height(2.dp)
                .background(PulseColors.ink),
        )
    }
}

/** Zero-radius brutal text field used by Wire / Taste / Concert cards. */
@Composable
internal fun AiTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    testTag: String? = null,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    minHeight: Dp = 44.dp,
) {
    val tagged = if (testTag != null) modifier.testTag(testTag) else modifier
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = singleLine,
        textStyle = PulseTypeStyles.body.copy(color = PulseColors.ink, fontSize = 13.5.sp),
        cursorBrush = SolidColor(PulseColors.ink),
        modifier = tagged,
        decorationBox = { innerTextField ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(minHeight)
                    .border(2.dp, PulseColors.ink)
                    .background(PulseColors.paper)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        color = PulseColors.ink40,
                        style = PulseTypeStyles.caption,
                    )
                }
                innerTextField()
            }
        },
    )
}

/** Zero-radius PULSE action button with optional ink fill + acid label. */
@Composable
internal fun AiButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String? = null,
    onInk: Boolean = false,
    enabled: Boolean = true,
    shadow: Dp = 3.dp,
    textColor: androidx.compose.ui.graphics.Color = if (onInk) PulseColors.acid else PulseColors.ink,
) {
    val tagged = if (testTag != null) modifier.testTag(testTag) else modifier
    Brutal(
        onClick = onClick,
        modifier = tagged,
        enabled = enabled,
        shadow = shadow,
        onInk = onInk,
        haptic = true,
    ) {
        Box(
            modifier = Modifier
                .border(if (onInk) 2.dp else 1.5.dp, PulseColors.ink)
                .background(if (onInk) PulseColors.ink else PulseColors.paper)
                .padding(horizontal = 14.dp, vertical = 11.dp),
            contentAlignment = Alignment.Center,
        ) {
            MonoText(
                text = text,
                size = 10.sp,
                color = textColor,
                bold = true,
                letterSpacing = 1.2.sp,
            )
        }
    }
}

/** Bordered brutal card surface (no radius, paper fill). */
@Composable
internal fun AiCard(
    modifier: Modifier = Modifier,
    background: androidx.compose.ui.graphics.Color = PulseColors.paper,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .border(2.dp, PulseColors.ink)
            .background(background)
            .padding(14.dp),
        content = content,
    )
}

/** Honest artwork slot: no image loader is bundled in :feature:ai. */
@Composable
internal fun AiArtworkSlot(
    label: String,
    size: Dp,
    modifier: Modifier = Modifier,
    testTag: String? = null,
) {
    val tagged = if (testTag != null) modifier.testTag(testTag) else modifier
    Box(
        modifier = tagged
            .size(size)
            .border(2.dp, PulseColors.ink)
            .background(PulseColors.paper2)
            .semantics { contentDescription = "ARTWORK" },
        contentAlignment = Alignment.Center,
    ) {
        MonoText(
            text = label.take(2).uppercase(),
            size = 10.sp,
            color = PulseColors.ink,
            bold = true,
            letterSpacing = 0.6.sp,
        )
    }
}

/** Thin ink divider used between card rows. */
@Composable
internal fun AiRule(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(PulseColors.ink16),
    )
}

@Composable
internal fun AiSpacer(height: Dp = 8.dp) {
    Spacer(modifier = Modifier.height(height))
}

@Composable
internal fun AiHSpacer(width: Dp = 8.dp) {
    Spacer(modifier = Modifier.width(width))
}
