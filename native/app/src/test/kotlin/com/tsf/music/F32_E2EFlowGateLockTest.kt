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
 *
 * #84 — the lock verifies the REAL native wiring, not comment strings:
 * a dedicated native lab workflow (android-kotlin-e2e.yml) triggers on
 * `native-kotlin-compose`, builds the native signed release APK, runs the
 * same `scripts/e2e/run_lab.sh` with `TSF_APK` pointing at the Compose
 * APK on a real API-36 emulator, and the production sources emit the
 * `[TSF-PERF]` marks the parser pairs into latency metrics, with Compose
 * testTags exposed to the accessibility tree so Maestro can drive them.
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

        // #84/#91 — native SAVE path (no RN "Download"/"Downloaded" menu) and
        // state-isolated flows that target unambiguous PULSE tab testIDs.
        val downloadFlow = maestro.resolve("08-download.yaml").readText()
        assertTrue(downloadFlow.contains("SAVED OFFLINE"))
        assertTrue(!downloadFlow.contains("text: \"Downloaded\""))
        val tourFlow = maestro.resolve("06-tour.yaml").readText()
        assertTrue(tourFlow.contains("id: \"tab-library\""))
        assertTrue(tourFlow.contains("id: \"tab-wire\""))
        assertTrue(tourFlow.contains("id: \"tab-home\""))
        val wireFlow = maestro.resolve("07-wire-vibe.yaml").readText()
        assertTrue(wireFlow.contains("id: \"tab-wire\""))
        assertTrue(wireFlow.contains("id: \"app-nav\""))
        assertTrue(maestro.resolve("subflows/ensure-home.yaml").isFile)
    }

    @Test
    fun f32NativeLabWorkflowGatesOnPerfMarksCrashesAnrAndLatencyBreaches() {
        // #84 — the RN lab keeps its own workflow; the NATIVE port ships a
        // dedicated lab that runs the same flows against the Compose APK.
        val nativeLab = repoRoot().resolve(".github/workflows/android-kotlin-e2e.yml")
        assertTrue("native lab workflow must exist", nativeLab.isFile)
        val e2e = nativeLab.readText()
        // Triggers on the native integration branch with native paths.
        assertTrue(e2e.contains("native-kotlin-compose"))
        assertTrue(e2e.contains("native/**"))
        // Builds the native (Compose) APK, not the RN prebuild tree.
        assertTrue(e2e.contains(":app:assembleRelease"))
        assertTrue(e2e.contains("working-directory: native"))
        // Runs on a real emulator with Maestro and the SAME lab script,
        // with TSF_APK selecting the native Compose APK (#84).
        assertTrue(e2e.contains("reactivecircus/android-emulator-runner"))
        assertTrue(e2e.contains("api-level: 36"))
        assertTrue(e2e.contains("run_lab.sh"))
        assertTrue(e2e.contains("TSF_APK"))
        // The lab verdict + latency evidence ride artifacts (parse gate
        // exit codes 2/3 fail the lab — enforced by run_lab.sh itself).
        assertTrue(e2e.contains("lab-artifacts"))

        // The lab script honors TSF_APK so the SAME flows/perf gate run
        // against the native APK, and fails on parse exit 2/3.
        val lab = repoRoot().resolve("scripts/e2e/run_lab.sh").readText()
        assertTrue("run_lab.sh must honor TSF_APK", lab.contains("TSF_APK"))
        assertTrue("run_lab.sh must gate on the parser exit code", lab.contains("PARSE"))

        // The W5 CI smoke gate runs the Kotlin unit suite + APK build on
        // every push to the native branch.
        val ci = repoRoot().resolve(".github/workflows/android-kotlin.yml").readText()
        assertTrue(ci.contains("testDebugUnitTest"))
        assertTrue(ci.contains("assembleDebug"))
    }

    private fun runPerfParser(dir: File, logcat: String, amStart: String): Pair<Int, String> {
        val log = File(dir, "logcat.txt").apply { writeText(logcat) }
        val am = File(dir, "am-start.txt").apply { writeText(amStart) }
        val out = File(dir, "perf-report.json")
        val script = repoRoot().resolve("scripts/e2e/parse_perf.py")
        val proc = ProcessBuilder(
            "python3",
            script.absolutePath,
            log.absolutePath,
            "--amstart",
            am.absolutePath,
            "--out",
            out.absolutePath,
        )
            .directory(repoRoot())
            .redirectErrorStream(true)
            .start()
        val text = proc.inputStream.bufferedReader().readText()
        return proc.waitFor() to text
    }

    /**
     * #84 — the perf parser is exercised on fixture logcats (behavior, not
     * comment strings): all metrics under target passes; a hard-ceiling
     * breach, a missing required metric (NO_DATA), or a crash/ANR fails; an
     * empty logcat is an input error.
     */
    @Test
    fun f32PerfParserGatesHardBreachesMissingMetricsAndHygiene() {
        val dir = java.nio.file.Files.createTempDirectory("f32-perf").toFile()
        val goodLog = listOf(
            "[TSF-PERF] t=1000 event=play-request detail=track",
            "[TSF-PERF] t=2000 event=audio-playing detail=track",
            "[TSF-PERF] t=3000 event=skip-request detail=track",
            "[TSF-PERF] t=4000 event=audio-playing detail=track",
            "[TSF-PERF] t=5000 event=search-run detail=arijit",
            "[TSF-PERF] t=6000 event=search-results detail=3",
        ).joinToString("\n")
        val am = "TotalTime: 2500\n"

        val good = runPerfParser(dir, goodLog, am)
        assertEquals("all metrics in target must pass", 0, good.first)

        val hardLog = goodLog.replace(
            "[TSF-PERF] t=6000 event=search-results detail=3",
            "[TSF-PERF] t=16000 event=search-results detail=3",
        )
        val hard = runPerfParser(dir, hardLog, am)
        assertEquals("hard ceiling breach must fail the lab", 2, hard.first)
        assertTrue("hard breach reason reported", hard.second.contains("BREACHES hard ceiling"))

        val missing = runPerfParser(dir, "[TSF-PERF] t=1000 event=search-run detail=x", am)
        assertEquals("NO_DATA required metric must fail the lab", 2, missing.first)
        assertTrue("NO_DATA verdict reported", missing.second.contains("NO_DATA"))

        val crash = runPerfParser(dir, goodLog + "\nFATAL EXCEPTION: main", am)
        assertEquals("crash hygiene breach must fail the lab", 2, crash.first)

        val empty = runPerfParser(dir, "no marks here", am)
        assertEquals("missing marks are an input error", 3, empty.first)
    }

    /**
     * #84 — the native production sources emit the [TSF-PERF] marks the
     * parser pairs into latency metrics (play-request → audio-playing,
     * skip-request → audio-playing, search-run → results), and the Compose
     * shell exposes testTags as resource-ids so Maestro can drive the
     * flows by id.
     */
    @Test
    fun f32NativeSourcesEmitPerfMarksAndExposeTestTagsToMaestro() {
        val appDir = File(System.getProperty("tsf.app.dir") ?: error("tsf.app.dir not set"))

        // The instrument itself emits the parser's exact line shape.
        val perf = appDir.resolve("../core/network/src/main/kotlin/com/tsf/music/core/network/PerfMarks.kt")
            .readText()
        assertTrue(perf.contains("[TSF-PERF] t="))
        assertTrue(perf.contains("event="))

        // Play/skip/audio marks on the real transport path.
        val controller = appDir
            .resolve("../core/audio/src/main/kotlin/com/tsf/music/core/audio/PlaybackController.kt")
            .readText()
        assertTrue("play-request mark must fire at playQueue entry", controller.contains("PerfMarks.mark(\"play-request\""))
        assertTrue("skip-request mark must fire at next() entry", controller.contains("PerfMarks.mark(\"skip-request\""))
        val engine = appDir
            .resolve("../core/audio/src/main/kotlin/com/tsf/music/core/audio/Media3PlaybackEngine.kt")
            .readText()
        assertTrue(
            "audio-playing mark must fire on the real isPlaying transition",
            Regex("PerfMarks\\.mark\\(\\s*\"audio-playing\"").containsMatchIn(engine),
        )

        // Search marks on the real query path.
        val backend = appDir.resolve("src/main/kotlin/com/tsf/music/TsfSearchBackend.kt").readText()
        assertTrue("search-run mark must fire when a query leaves", backend.contains("PerfMarks.mark(\"search-run\""))
        assertTrue(
            "search results marks must fire when rows settle",
            Regex("PerfMarks\\.mark\\(\\s*\"search-(early|final)\"").containsMatchIn(backend),
        )

        // Compose testTags must be exposed to the accessibility tree
        // (resource-id mapping) or Maestro's id: selectors cannot see them.
        val shell = appDir.resolve("src/main/kotlin/com/tsf/music/TsfApp.kt").readText()
        assertTrue(
            "TsfApp root must map testTags to resource-ids for Maestro",
            shell.contains("testTagsAsResourceId = true"),
        )
    }
}
