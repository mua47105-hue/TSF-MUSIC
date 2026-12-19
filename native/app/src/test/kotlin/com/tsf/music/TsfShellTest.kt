package com.tsf.music

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class TsfShellTest {
    @DisplayName("shell: four tab destinations carry Front/Index/Crates/Wire labels + testIDs")
    @Test
    fun tabs() {
        val tabs = TsfTab.entries
        assertEquals(4, tabs.size)
        assertEquals(listOf("Front", "Index", "Crates", "Wire"), tabs.map { it.label })
        assertEquals(listOf("tab-home", "tab-search", "tab-library", "tab-wire"), tabs.map { it.testTag })
        assertEquals(listOf("home", "search", "library", "wire"), tabs.map { it.route })
    }

    @DisplayName("shell: MainActivity + TsfApp composable are real compiled classes")
    @Test
    fun compiledShell() {
        val activity = Class.forName("com.tsf.music.MainActivity")
        assertTrue(android.app.Activity::class.java.isAssignableFrom(activity))
        val appMethods = Class.forName("com.tsf.music.TsfAppKt").declaredMethods.map { it.name }.toSet()
        assertTrue("TsfApp" in appMethods)
    }
}
