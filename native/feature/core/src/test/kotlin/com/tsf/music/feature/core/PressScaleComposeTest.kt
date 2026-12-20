package com.tsf.music.feature.core

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h900dp-mdpi")
class PressScaleComposeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun pressableScaleCompressesOnPressSpringsBackAndStillClicks() {
        var clicks = 0
        compose.setContent {
            PulseTheme {
                PulsePressableScale(
                    onClick = { clicks += 1 },
                    modifier = Modifier.testTag("press-scale"),
                ) {
                    Box(modifier = Modifier.size(80.dp))
                }
            }
        }
        val node = compose.onNodeWithTag("press-scale")
        assertEquals(1f, node.fetchSemanticsNode().config[PulsePressScaleKey], 0.001f)

        compose.mainClock.autoAdvance = false
        node.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(
            PressScaleSpec.SCALE_TO,
            node.fetchSemanticsNode().config[PulsePressScaleKey],
            0.001f,
        )
        node.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(2_000)
        compose.mainClock.autoAdvance = true
        assertEquals(1f, node.fetchSemanticsNode().config[PulsePressScaleKey], 0.001f)
        assertEquals("down+up tap triggers the click contract", 1, clicks)

        node.performClick()
        compose.waitForIdle()
        assertEquals(2, clicks)
    }
}
