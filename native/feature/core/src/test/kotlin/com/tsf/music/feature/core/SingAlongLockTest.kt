package com.tsf.music.feature.core

import com.tsf.music.core.audio.KineticSpec
import com.tsf.music.core.audio.LrcLine
import com.tsf.music.core.audio.activeLrcIndex
import com.tsf.music.core.audio.kineticLineSpec
import com.tsf.music.core.audio.kineticScrollTarget
import com.tsf.music.core.audio.parseLrc
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * F24 SingAlong locks: the player's synced-lyrics card must paint the shared
 * `:core:audio` LRC timeline (24/14sp rows, uniform 40px, 190px viewport,
 * 0.38 inactive opacity) and tap-to-seek to the tapped stamp in seconds.
 * Mirrors `src/player/singalong.ts` + `src/components/SingAlong.tsx`.
 */
class SingAlongLockTest {
    private fun source(relative: String): String {
        val dir = File(System.getProperty("tsf.feature.core.dir") ?: ".")
        return File(dir, relative).readText()
    }

    @Test
    fun F24_singAlongUiUsesSharedTimelineAndExactConstants() {
        val tsConstants = source("../../../src/ai/core/constants.ts")
        assertTrue(tsConstants.contains("activeFontSize: 24"))
        assertTrue(tsConstants.contains("inactiveFontSize: 14"))
        assertTrue(tsConstants.contains("lineHeight: 40"))
        assertTrue(tsConstants.contains("inactiveOpacity: 0.38"))

        val tsComponent = source("../../../src/components/SingAlong.tsx")
        assertTrue(tsComponent.contains("const VIEW_H = 190"))
        assertTrue(tsComponent.contains("testID=\"singalong-scroll\""))
        assertTrue(tsComponent.contains("'singalong-active'"))
        assertTrue(tsComponent.contains("tMs / 1000"))

        val tsCore = source("../../../src/player/singalong.ts")
        assertTrue(tsCore.contains("export function parseLrc"))
        assertTrue(tsCore.contains("export function activeLrcIndex"))
        assertTrue(tsCore.contains("export function kineticLineSpec"))
        assertTrue(tsCore.contains("export function kineticScrollTarget"))

        assertEquals(190, SingAlongViewSpec.VIEW_HEIGHT_DP)
        assertEquals(75, SingAlongViewSpec.BOTTOM_BREATHING_DP)
        assertEquals("singalong-scroll", SingAlongViewSpec.SCROLL_TAG)
        assertEquals("singalong-active", SingAlongViewSpec.ACTIVE_ROW_TAG)
        assertEquals("singalong-line-3", SingAlongViewSpec.lineTag(3))

        val view = mainSourceText("SingAlongView.kt")
        assertTrue(view.contains("activeLrcIndex(lines, positionMs)"))
        assertTrue(view.contains("kineticLineSpec(active, tint)"))
        assertTrue(view.contains("kineticScrollTarget(activeIdx, viewportPx)"))
        assertTrue(view.contains("graphicsLayer { alpha = spec.opacity.toFloat() }"))
        assertTrue(view.contains("onSeek(line.tMs / 1000.0)"))
        assertTrue(view.contains("SingAlongViewSpec.ACTIVE_ROW_TAG"))
        assertTrue(view.contains("SingAlongViewSpec.VIEW_HEIGHT_DP.dp"))
        assertFalse(view.contains("take(4)"))

        val player = mainSourceText("PlayerScreen.kt")
        assertTrue(player.contains("syncedLines: List<LrcLine>"))
        assertTrue(player.contains("SingAlongCard("))
        assertTrue(player.contains("positionMs = state.positionMs"))
        assertTrue(player.contains("tint = activePalette.glow"))
        assertTrue(player.contains("controller.seekTo((seconds * 1000.0).roundToInt().toLong())"))
        assertFalse(player.contains("syncedLines.take("))
        assertFalse(player.contains("syncedLines: List<String>"))

        val app = mainSourceText("PulseApp.kt")
        assertTrue(app.contains("syncedLyricsByTrack: Map<String, String>"))
        assertTrue(app.contains("parseLrc(syncedLyricsByTrack[activeShown?.id])"))
        assertTrue(app.contains("remember(syncedLyricsByTrack, activeShown?.id)"))
        assertTrue(app.contains("syncedLines = activeSyncedLines"))
        assertFalse(app.contains("mapValues { (_, raw) -> parseLrc(raw) }"))
    }

    @Test
    fun F24_singAlongTimelineParsesOffsetsFractionsMultiStampsAndActiveIndex() {
        val raw = listOf(
            "[offset:+250]",
            "[00:01.50]first line",
            "[00:02.05][00:03.10]chorus",
            "[ar:Artist]",
            "[00:09.00]   ",
            "[00:04]last line",
        ).joinToString("\n")
        val lines = parseLrc(raw)
        assertEquals(
            listOf(
                LrcLine(1750L, "first line"),
                LrcLine(2300L, "chorus"),
                LrcLine(3350L, "chorus"),
                LrcLine(4250L, "last line"),
            ),
            lines,
        )

        assertEquals(-1, activeLrcIndex(lines, 1749L))
        assertEquals(0, activeLrcIndex(lines, 1750L))
        assertEquals(0, activeLrcIndex(lines, 2299L))
        assertEquals(1, activeLrcIndex(lines, 2300L))
        assertEquals(1, activeLrcIndex(lines, 3349L))
        assertEquals(2, activeLrcIndex(lines, 3350L))
        assertEquals(3, activeLrcIndex(lines, 999_999L))
        assertEquals(-1, activeLrcIndex(emptyList(), 0L))

        assertEquals(listOf(LrcLine(1123L, "trunc")), parseLrc("[00:01.1234]trunc"))
        assertEquals(listOf(LrcLine(1050L, "half")), parseLrc("[00:01.05]half"))
        assertEquals(emptyList<LrcLine>(), parseLrc(null))
        assertEquals(emptyList<LrcLine>(), parseLrc("[ar:only-meta]\nplain text"))
    }

    @Test
    fun F24_singAlongKineticSpecsAndScrollTargetMatchSourceLiterals() {
        assertEquals(KineticSpec(24, 40, 1.0, "#D9FF3D"), kineticLineSpec(true, "#D9FF3D"))
        assertEquals(KineticSpec(14, 40, 0.38, null), kineticLineSpec(false, "#D9FF3D"))
        assertEquals(KineticSpec(14, 40, 0.38, null), kineticLineSpec(false, null))

        assertEquals(0.0, kineticScrollTarget(0, 190), 1e-9)
        assertEquals(45.0, kineticScrollTarget(3, 190), 1e-9)
        assertEquals(0.0, kineticScrollTarget(-1, 190), 1e-9)
    }
}
