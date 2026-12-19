package com.tsf.music.core.designsystem

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class WindowingTest {
    @DisplayName("F12: browseColumnsFor phone widths keep 2 columns")
    @Test
    fun browsePhoneWidths() {
        for (w in listOf(320, 360, 390, 412, 430, 480, 600, 719)) {
            assertEquals(2, Windowing.browseColumnsFor(w))
        }
        assertEquals(2, Windowing.browseColumnsFor(719.99))
    }

    @DisplayName("F12: browseColumnsFor ≥720 gets 4 columns; boundary exactly 720")
    @Test
    fun browseWideWidths() {
        for (w in listOf(720, 736, 800, 834, 910, 960, 1280, 1600)) {
            assertEquals(4, Windowing.browseColumnsFor(w))
        }
        assertEquals(4, Windowing.browseColumnsFor(720.0))
        assertEquals(2, Windowing.browseColumnsFor(719.9999))
    }

    @DisplayName("F12: browseColumnsFor degenerate inputs fall back to 2, never throw")
    @Test
    fun browseDegenerate() {
        assertEquals(2, Windowing.browseColumnsFor(Double.NaN))
        assertEquals(2, Windowing.browseColumnsFor(0.0))
        assertEquals(2, Windowing.browseColumnsFor(-400.0))
        assertEquals(2, Windowing.browseColumnsFor(Double.POSITIVE_INFINITY))
        assertEquals(2, Windowing.browseColumnsFor(Double.NEGATIVE_INFINITY))
        assertEquals(2, Windowing.browseColumnsFor(Float.NaN))
    }

    @DisplayName("F12: playerArtSize portrait phones stay width-driven (width - 32)")
    @Test
    fun artPortraitPhones() {
        assertEquals(380, Windowing.playerArtSize(412, 915))
        assertEquals(358, Windowing.playerArtSize(390, 844))
        assertEquals(328, Windowing.playerArtSize(360, 800))
        assertEquals(568, Windowing.playerArtSize(600, 960))
        assertEquals(768, Windowing.playerArtSize(800, 1280))
    }

    @DisplayName("F12: playerArtSize landscape windows cap at 62% of height")
    @Test
    fun artLandscapeCap() {
        assertEquals(372, Windowing.playerArtSize(960, 600))
        assertEquals(496, Windowing.playerArtSize(1280, 800))
        assertEquals(255, Windowing.playerArtSize(915, 412))
        assertEquals(200, Windowing.playerArtSize(915, 300))
        assertEquals(200, Windowing.playerArtSize(1000, 240))
    }

    @DisplayName("F12: playerArtSize degenerate inputs use 400x800 fallback => 368")
    @Test
    fun artDegenerate() {
        assertEquals(368, Windowing.playerArtSize(Double.NaN, 800.0))
        assertEquals(368, Windowing.playerArtSize(0, 0))
        assertEquals(368, Windowing.playerArtSize(-50, -10))
        assertEquals(368, Windowing.playerArtSize(Double.NaN, Double.NaN))
        assertEquals(368, Windowing.playerArtSize(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY))
        assertEquals(368, Windowing.playerArtSize(Float.NaN, Float.NaN))
        assertEquals(380, Windowing.playerArtSize(412.0, 915.0))
    }
}
