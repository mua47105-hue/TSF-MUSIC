package com.tsf.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * F32 E2E flow-gate lock: the native port ships the nine Maestro flows
 * (fresh-boot, search, playback, skip, artist, tour, wire-vibe, download,
 * share), the lab workflow turns `[TSF-PERF]` logcat marks into latency
 * metrics, and crash/ANR/hard-latency breaches fail the lab. The W5 CI
 * smoke (android-kotlin.yml) gates every push.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class F32_E2EFlowGateLockTest {

    private fun repoRoot(): File {
        val appDir = File(System.getProperty("tsf.app.dir") ?: error("tsf.app.dir not set"))
        return appDir.resolve("../..").normalize()
    }

    @Test
    fun f32NineMaestroFlowFilesExistWithTheFlowSetAndTestIds() {
        val maestro = repoRoot().resolve(".maestro")
        assertTrue(".maestro directory must exist", maestro.isDirectory)
        val expected = listOf(
            "01-fresh-boot.yaml",
            "02-search.yaml",
            "03-playback.yaml",
            "04-skip.yaml",
            "05-artist.yaml",
            "06-tour.yaml",
            "07-wire-vibe.yaml",
            "08-download.yaml",
            "09-share.yaml",
        )
        val files = maestro.listFiles { f -> f.isFile && f.name.endsWith(".yaml") }
            ?.map { it.name }?.sorted() ?: emptyList()
        assertEquals(expected, files)

        // The flows drive the real UI testIDs (F11), not coordinates.
        val searchFlow = maestro.resolve("02-search.yaml").readText()
        assertTrue(searchFlow.contains("search-input"))
        val playbackFlow = maestro.resolve("03-playback.yaml").readText()
        assertTrue(playbackFlow.contains("player-toggle"))
    }

    @Test
    fun f32LabWorkflowGatesOnPerfMarksCrashesAnrAndLatencyBreaches() {
        val e2e = repoRoot().resolve(".github/workflows/android-e2e.yml").readText()
        // [TSF-PERF] marks become latency metrics (cold start · play→audio ·
        // skip→audio · search).
        assertTrue(e2e.contains("TSF-PERF"))
        // Crash / ANR / hard-latency-ceiling breaches fail the lab.
        assertTrue(e2e.contains("Crash / ANR / hard-latency-ceiling breaches fail the lab"))
        // Required flows gate the run.
        assertTrue(e2e.contains("Required flows (01-06) gate the run"))

        // The W5 CI smoke gate runs the Kotlin unit suite + APK build on
        // every push to the native branch.
        val ci = repoRoot().resolve(".github/workflows/android-kotlin.yml").readText()
        assertTrue(ci.contains("testDebugUnitTest"))
        assertTrue(ci.contains("assembleDebug"))
    }
}
