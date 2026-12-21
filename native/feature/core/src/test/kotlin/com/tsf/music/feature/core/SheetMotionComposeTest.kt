package com.tsf.music.feature.core

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.tsf.music.core.designsystem.PulseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h900dp-mdpi")
class SheetMotionComposeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun pulseSheetAnimatesSlideInAndWaitsForExitBeforeDisposing() {
        val visible = mutableStateOf(false)
        compose.setContent {
            PulseTheme {
                Box(Modifier.size(400.dp, 400.dp)) {
                    PulseSheet(
                        visible = visible.value,
                        modifier = Modifier.fillMaxSize().testTag("sheet-probe"),
                        slideFromBottom = true,
                    ) {
                        Box(Modifier.fillMaxSize().background(Color.Red))
                    }
                }
            }
        }
        compose.onNodeWithTag("sheet-probe").assertDoesNotExist()

        compose.mainClock.autoAdvance = false
        compose.runOnUiThread {
            visible.value = true
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(100L)
        val entering = compose.onNodeWithTag("sheet-probe")
            .fetchSemanticsNode().config[PulseSheetProgressKey]
        assertTrue("sheet should be mid-transition after 100ms, got $entering", entering > 0f && entering < 1f)

        compose.mainClock.advanceTimeBy(800L)
        val settled = compose.onNodeWithTag("sheet-probe")
            .fetchSemanticsNode().config[PulseSheetProgressKey]
        assertEquals(1f, settled, 0.001f)

        compose.runOnUiThread {
            visible.value = false
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(100L)
        val exiting = compose.onNodeWithTag("sheet-probe")
            .fetchSemanticsNode().config[PulseSheetProgressKey]
        assertTrue("sheet should stay composed while exiting, got $exiting", exiting > 0f && exiting < 1f)

        compose.mainClock.advanceTimeBy(800L)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithTag("sheet-probe").assertDoesNotExist()
    }

    @Test
    fun pulseSheetFadeModeEntersAndExitsCleanly() {
        val visible = mutableStateOf(false)
        compose.setContent {
            PulseTheme {
                Box(Modifier.size(400.dp, 400.dp)) {
                    PulseSheet(
                        visible = visible.value,
                        modifier = Modifier.fillMaxSize().testTag("fade-probe"),
                        slideFromBottom = false,
                    ) {
                        Box(Modifier.fillMaxSize().background(Color.Red))
                    }
                }
            }
        }
        compose.onNodeWithTag("fade-probe").assertDoesNotExist()
        compose.runOnUiThread { visible.value = true }
        compose.waitForIdle()
        assertEquals(
            1f,
            compose.onNodeWithTag("fade-probe")
                .fetchSemanticsNode().config[PulseSheetProgressKey],
            0.001f,
        )
        compose.runOnUiThread { visible.value = false }
        compose.waitForIdle()
        compose.onNodeWithTag("fade-probe").assertDoesNotExist()
    }
}
