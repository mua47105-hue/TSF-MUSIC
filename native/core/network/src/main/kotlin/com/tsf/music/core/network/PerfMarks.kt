package com.tsf.music.core.network

import android.util.Log

/**
 * The tiny lab instrument — native port of `src/perf/perf.ts`.
 *
 * The Android E2E lab (`.github/workflows/android-e2e.yml` for the RN app
 * and `.github/workflows/android-kotlin-e2e.yml` for the Compose port)
 * greps logcat for `[TSF-PERF]` lines and pairs them into latency metrics
 * (`scripts/e2e/parse_perf.py`):
 *
 *   play-request <id>   a play tap entered the playback controller
 *   skip-request        the user pressed next
 *   audio-playing <id>  playback state actually reached "playing"
 *   search-run <q>      a search request left the client
 *   search-early <n>    progressive rows painted before the final outcome
 *   search-final <n>    the final search outcome settled
 *   search-yt <n>       the YouTube-mode outcome settled
 *
 * Metrics computed by the parser:
 *   time-to-audio  = play-request → next audio-playing
 *   skip latency   = skip-request → next audio-playing
 *   search latency = search-run → first results mark with n > 0
 *
 * Cost: one string concat + one Log.d per user action. Negligible. Logs
 * stay in release builds (minify is off) — the lab runs release builds,
 * exactly like the RN lab kept console.log on purpose.
 */
object PerfMarks {
    private const val TAG = "TSFPerf"

    /** Shared epoch: first class load; only relative deltas are parsed. */
    private val t0 = System.currentTimeMillis()

    fun mark(event: String, detail: String = "") {
        val suffix = if (detail.isNotEmpty()) " detail=$detail" else ""
        val line = "[TSF-PERF] t=${System.currentTimeMillis() - t0} event=$event$suffix"
        try {
            Log.d(TAG, line)
        } catch (t: Throwable) {
            // Plain-JVM unit tests (no Robolectric) have no android.util.Log
            // ("Method d in android.util.Log not mocked"); fall back to
            // stdout so the marks stay observable there. On-device and under
            // Robolectric the logcat line is the real lab evidence.
            println(line)
        }
    }
}
