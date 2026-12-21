package com.tsf.music

import com.tsf.music.core.database.ContentStoreImpl
import com.tsf.music.core.database.DownloadManager
import com.tsf.music.core.database.TsfStore
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * F30 release-purity lock: no test double ever leaks into the shipped DI
 * graph. The web-lab's "no test mock in the shipped path" law ports as a
 * source + runtime gate over the `:app` production sourceset: the shipped
 * `TsfApp -> PulseApp` path instantiates zero demo repositories and zero
 * in-memory controllers, and `TsfContainer` resolves only production
 * store/content/download/mindbeat types.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class F30_ReleasePurityLockTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        TsfContainer.resetForTests()
        TsfContainer.init(app)
    }

    private fun appMain(): File {
        val appDir = File(System.getProperty("tsf.app.dir") ?: error("tsf.app.dir not set"))
        return appDir.resolve("src/main").normalize()
    }

    @Test
    fun f30NoTestDoubleOrDemoRepositoryInShippedAppSources() {
        val bannedPatterns = listOf(
            "DemoPulseAppRepository",
            "DemoCatalog",
            "InMemoryPlayerController",
            "mockito",
            "org.mockito",
            "io.mockk",
            "testImplementation",
            "FakeTsf",
        )
        var scanned = 0
        appMain().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                scanned += 1
                val text = file.readText()
                for (pattern in bannedPatterns) {
                    assertTrue(
                        "shipped app source ${file.path} must not reference $pattern",
                        !text.contains(pattern),
                    )
                }
            }
        assertTrue("expected the app main sourceset, scanned $scanned files", scanned > 15)
    }

    @Test
    fun f30ShippedContainerGraphResolvesOnlyProductionTypes() {
        val runtime = TsfContainer.get()
        // Runtime DI members are the production classes (no test doubles,
        // no in-memory backend swaps).
        assertTrue(runtime.store is TsfStore)
        assertTrue(runtime.store is TsfStore)
        assertTrue(runtime.content is ContentStoreImpl)
        assertTrue(runtime.downloads is DownloadManager)
        assertTrue(runtime.mindbeat is TsfMindbeatRuntime)

        // The shipped player controller is the real audio adapter.
        val controller = TsfContainer.playerController()
        assertTrue(controller is TsfPlayerController)

        // The shared engine graph is the one Media3 engine (no fake engine).
        assertTrue(
            com.tsf.music.core.audio.PlaybackEngineGraph.engine != null,
        )
    }
}
