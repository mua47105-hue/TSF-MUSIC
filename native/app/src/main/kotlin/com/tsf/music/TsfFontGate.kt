package com.tsf.music

import android.content.Context
import androidx.core.content.res.ResourcesCompat
import com.tsf.music.core.designsystem.PulseFonts

/**
 * F7 — the app renders nothing until the bundled fonts are loaded.
 *
 * The RN shell gated first paint on its fonts-ready mark; the Kotlin port
 * preloads the seven bundled typefaces (Archivo 400–700, ArchivoBlack 400,
 * SpaceMono 400/700) through the real resource pipeline before the app root
 * composes, so the first frame never flashes a fallback typeface.
 */
object TsfFontGate {

    /**
     * Loads every bundled font typeface into the platform font cache.
     * Returns true when all seven resolved; a packaging miss returns false
     * (caught separately by the F2 font-resource locks) and never fakes a
     * successful preload.
     */
    fun preloadBundledFonts(context: Context): Boolean {
        val appContext = context.applicationContext
        val resources = appContext.resources
        val packageName = appContext.packageName
        var allLoaded = true
        for (name in PulseFonts.LOADED_TTF_RESOURCES) {
            // Resource names strip the .ttf extension (aapt's font type).
            val id = resources.getIdentifier(name.removeSuffix(".ttf"), "font", packageName)
            if (id == 0) {
                allLoaded = false
                continue
            }
            try {
                // #165: Resources.getFont is API 26+; ResourcesCompat keeps minSdk 24 working.
                ResourcesCompat.getFont(appContext, id)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                allLoaded = false
            }
        }
        return allLoaded
    }
}
