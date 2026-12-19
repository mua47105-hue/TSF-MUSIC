package com.tsf.music.core.designsystem

import java.io.File
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class FontResourcesTest {
    private fun designsystemDir(): File {
        val prop = System.getProperty("tsf.designsystem.dir")
            ?: error("tsf.designsystem.dir not set by Gradle")
        return File(prop)
    }

    @DisplayName("F2: bundled fonts are exactly the 7 Archivo/ArchivoBlack/SpaceMono TTFs")
    @Test
    fun bundledFontSet() {
        val fontDir = File(designsystemDir(), "src/main/res/font")
        assertTrue(fontDir.isDirectory, "missing res/font at ${fontDir.absolutePath}")
        val files = fontDir.listFiles { f -> f.isFile && f.name.endsWith(".ttf") }
            ?.map { it.name }?.sorted() ?: emptyList()
        assertEquals(PulseFonts.LOADED_TTF_RESOURCES.sorted(), files)
        assertFalse(files.any { it.contains("figtree", ignoreCase = true) })
    }

    @DisplayName("F2: bundled font bytes match assets/fonts originals; zero Figtree resources")
    @Test
    fun bundledFontBytesMatchSource() {
        val moduleDir = designsystemDir()
        val sourceDir = File(moduleDir, "../../../assets/fonts").canonicalFile
        assertTrue(sourceDir.isDirectory, "missing source assets/fonts at ${sourceDir.absolutePath}")
        val mapping = mapOf(
            "archivo_400.ttf" to "Archivo-400.ttf",
            "archivo_500.ttf" to "Archivo-500.ttf",
            "archivo_600.ttf" to "Archivo-600.ttf",
            "archivo_700.ttf" to "Archivo-700.ttf",
            "archivo_black_400.ttf" to "ArchivoBlack-400.ttf",
            "space_mono_400.ttf" to "SpaceMono-400.ttf",
            "space_mono_700.ttf" to "SpaceMono-700.ttf",
        )
        for ((resName, sourceName) in mapping) {
            val res = File(moduleDir, "src/main/res/font/$resName")
            val src = File(sourceDir, sourceName)
            assertTrue(res.isFile, "missing bundled font $resName")
            assertTrue(src.isFile, "missing source font $sourceName")
            assertArrayEquals(src.readBytes(), res.readBytes(), "font bytes differ for $sourceName")
        }
        // Figtree stays on disk in the RN source tree, never in the native APK resources.
        assertTrue(File(sourceDir, "Figtree-400.ttf").isFile)
        val resDir = File(moduleDir, "src/main")
        val figtreeHits = resDir.walkTopDown()
            .filter { it.isFile && it.name.contains("figtree", ignoreCase = true) }
            .toList()
        assertTrue(figtreeHits.isEmpty(), "Figtree must never be bundled: $figtreeHits")
    }
}
