package com.tsf.music.core.designsystem

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Compose TextStyle shortcuts derived from the locked PULSE scale. */
object PulseTypeStyles {
    val heroDisplay: TextStyle = TextStyle(
        fontFamily = PulseFonts.display,
        fontWeight = FontWeight.W400,
        fontSize = PulseTokens.TYPE_HERO.sp,
        lineHeight = 33.sp,
        letterSpacing = (-0.2).sp,
    )

    val title: TextStyle = TextStyle(
        fontFamily = PulseFonts.archivo,
        fontWeight = FontWeight.W600,
        fontSize = PulseTokens.TYPE_TITLE.sp,
    )

    val headline: TextStyle = TextStyle(
        fontFamily = PulseFonts.archivo,
        fontWeight = FontWeight.W600,
        fontSize = PulseTokens.TYPE_HEADLINE.sp,
    )

    val subhead: TextStyle = TextStyle(
        fontFamily = PulseFonts.archivo,
        fontWeight = FontWeight.W500,
        fontSize = PulseTokens.TYPE_SUBHEAD.sp,
    )

    val body: TextStyle = TextStyle(
        fontFamily = PulseFonts.archivo,
        fontWeight = FontWeight.W400,
        fontSize = PulseTokens.TYPE_BODY.sp,
    )

    val caption: TextStyle = TextStyle(
        fontFamily = PulseFonts.archivo,
        fontWeight = FontWeight.W400,
        fontSize = PulseTokens.TYPE_CAPTION.sp,
    )

    val kicker: TextStyle = TextStyle(
        fontFamily = PulseFonts.spaceMono,
        fontWeight = FontWeight.Bold,
        fontSize = PulseTokens.KICKER_HELPER_FONT_SIZE.sp,
        letterSpacing = 2.2.sp,
    )

    val monoMeta: TextStyle = TextStyle(
        fontFamily = PulseFonts.spaceMono,
        fontWeight = FontWeight.W400,
        fontSize = PulseTokens.MONO_META_FONT_SIZE.sp,
        letterSpacing = 0.6.sp,
    )
}
