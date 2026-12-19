package com.tsf.music

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File

/**
 * P0 #3 wiring lock. Android framework classes cannot be exercised by plain
 * JVM unit tests, so this asserts the real compiled graph plus source-level
 * wiring — the same honest technique used by the F31 manifest lock.
 */
class TsfContainerWiringTest {
    private val appDir = System.getProperty("tsf.app.dir")?.let(::File) ?: File(".")
    private val nativeDir = appDir.parentFile ?: File(".")

    private fun appSource(relative: String): String = File(appDir, relative).readText()

    @Test
    @DisplayName("P0: app depends on :core:network and :core:database; no java.sql ships in any main source")
    fun appDependsOnCoreModules() {
        val gradle = appSource("build.gradle.kts")
        assertTrue(gradle.contains("project(\":core:network\")"))
        assertTrue(gradle.contains("project(\":core:database\")"))

        val roots = listOf("core/database", "core/network", "core/model", "core/designsystem", "app")
            .map { File(nativeDir, "$it/src/main/kotlin") }
        val jdbcMain = ArrayList<String>()
        for (root in roots) {
            if (!root.exists()) continue
            java.nio.file.Files.walk(root.toPath()).use { stream ->
                stream.filter { it.toFile().isFile && it.toString().endsWith(".kt") }
                    .filter { java.nio.file.Files.readString(it).contains("java.sql.") }
                    .forEach { jdbcMain.add(it.toString()) }
            }
        }
        assertTrue(jdbcMain.isEmpty(), "desktop JDBC leaked into shipped sources: $jdbcMain")
    }

    @Test
    @DisplayName("P0/A47: MainActivity installs the real graph and force-refreshes network kind at boot")
    fun mainActivityWiring() {
        val main = appSource("src/main/kotlin/com/tsf/music/MainActivity.kt")
        assertTrue(main.contains("TsfContainer.init("))
        assertTrue(main.contains("refreshAtBoot()"))

        val container = appSource("src/main/kotlin/com/tsf/music/TsfContainer.kt")
        assertTrue(container.contains("AndroidSqliteDriver.install()"))
        assertTrue(container.contains("ContentStoreImpl("))
        assertTrue(container.contains("DownloadManager("))
        assertTrue(container.contains("refreshNetworkKind(force = true)"))
        assertTrue(container.contains("getSystemService(Context.CONNECTIVITY_SERVICE)"))

        assertNotNull(Class.forName("com.tsf.music.TsfContainer"))
        assertNotNull(Class.forName("com.tsf.music.AndroidKeyValueStore"))
    }

    @Test
    @DisplayName("P0: Android backend is real SQLiteDatabase with WAL + NORMAL and no desktop driver")
    fun androidSqliteBackend() {
        val file = File(
            nativeDir,
            "core/database/src/main/kotlin/com/tsf/music/core/database/AndroidSqlite.kt",
        )
        val text = file.readText()
        assertTrue(text.contains("SQLiteDatabase.openOrCreateDatabase"))
        assertTrue(text.contains("PRAGMA journal_mode = WAL"))
        assertTrue(text.contains("PRAGMA synchronous = NORMAL"))
        assertTrue(text.contains("rawQuery("))
        assertFalse(text.contains("java.sql"))
        assertNotNull(Class.forName("com.tsf.music.core.database.AndroidSqliteConnection"))
    }
}
