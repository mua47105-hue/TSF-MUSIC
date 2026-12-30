package com.tsf.music

import com.tsf.music.core.designsystem.PulseFonts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * P1 #165 (F7): the bundled font gate must load all seven PULSE typefaces on
 * minSdk 24 where `Resources.getFont(int)` does not exist.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24])
class F7_FontGateApi24Test {

    @Test
    fun preloadBundledFontsResolvesAllSevenTypefacesOnApi24() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals(7, PulseFonts.LOADED_TTF_RESOURCES.size)
        assertTrue(
            "TsfFontGate must preload all seven bundled fonts on API 24",
            TsfFontGate.preloadBundledFonts(app),
        )
    }
}
