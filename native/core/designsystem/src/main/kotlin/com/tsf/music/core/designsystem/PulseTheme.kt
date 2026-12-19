package com.tsf.music.core.designsystem

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Material3 mapping of PULSE — paper surface, ink text, acid/orange accents. */
private val PulseColorScheme = lightColorScheme(
    primary = PulseColors.ink,
    onPrimary = PulseColors.paper,
    primaryContainer = PulseColors.paper2,
    onPrimaryContainer = PulseColors.ink,
    secondary = PulseColors.orange,
    onSecondary = PulseColors.onInk,
    secondaryContainer = PulseColors.acid,
    onSecondaryContainer = PulseColors.ink,
    tertiary = PulseColors.acid,
    onTertiary = PulseColors.ink,
    background = PulseColors.paper,
    onBackground = PulseColors.ink,
    surface = PulseColors.paper,
    onSurface = PulseColors.ink,
    surfaceVariant = PulseColors.paper2,
    onSurfaceVariant = PulseColors.ink60,
    outline = PulseColors.ink,
    outlineVariant = PulseColors.ink16,
    error = PulseColors.danger,
    onError = PulseColors.paper,
)

private val ZeroRadiusShapes = Shapes(
    extraSmall = RoundedCornerShape(0.dp),
    small = RoundedCornerShape(0.dp),
    medium = RoundedCornerShape(0.dp),
    large = RoundedCornerShape(0.dp),
    extraLarge = RoundedCornerShape(0.dp),
)

private val PulseMaterialTypography = Typography(
    displayLarge = PulseTypeStyles.heroDisplay.copy(
        fontSize = PulseTokens.TYPE_HERO.sp,
        lineHeight = 33.sp,
    ),
    displayMedium = PulseTypeStyles.heroDisplay.copy(fontSize = 28.sp, lineHeight = 30.sp),
    displaySmall = PulseTypeStyles.heroDisplay.copy(fontSize = 22.sp, lineHeight = 24.sp),
    headlineLarge = PulseTypeStyles.headline.copy(fontSize = 22.sp, lineHeight = 26.sp),
    headlineMedium = PulseTypeStyles.headline,
    headlineSmall = PulseTypeStyles.title.copy(fontWeight = FontWeight.W600),
    titleLarge = PulseTypeStyles.headline,
    titleMedium = PulseTypeStyles.title,
    titleSmall = PulseTypeStyles.subhead,
    bodyLarge = PulseTypeStyles.body.copy(fontSize = 15.sp),
    bodyMedium = PulseTypeStyles.body,
    bodySmall = PulseTypeStyles.caption,
    labelLarge = PulseTypeStyles.monoMeta.copy(fontWeight = FontWeight.Bold),
    labelMedium = PulseTypeStyles.monoMeta,
    labelSmall = PulseTypeStyles.monoMeta.copy(fontSize = PulseTokens.TYPE_MONO_XS.sp),
)

@Composable
fun PulseTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = PulseColorScheme,
        shapes = ZeroRadiusShapes,
        typography = PulseMaterialTypography,
        content = content,
    )
}
