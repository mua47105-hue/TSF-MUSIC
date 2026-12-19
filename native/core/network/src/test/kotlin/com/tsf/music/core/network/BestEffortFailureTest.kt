package com.tsf.music.core.network

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * G8 — defensive, observable failure handling. Best-effort provider work
 * never throws into its caller, but every swallowed failure is reported with
 * a stable stage label (the fix for the WIP NO_EMPTY_CATCH blocker).
 */
class BestEffortFailureTest {

    private fun track(id: String) = Track(
        id = id,
        title = "Title $id",
        artist = "Artist",
        artwork = "https://img.example/$id.jpg",
        duration = 100.0,
        source = TrackSource.SAAVN,
    )

    @AfterEach
    fun tearDown() {
        NetworkRuntime.resetForTests()
        resetImagePrewarmForTests()
    }

    @Test
    @DisplayName("G8: bestEffortFailure reports stage + cause to the injected observer")
    fun g8ReportsStageAndCause() {
        val seen = ArrayList<Pair<String, Throwable>>()
        NetworkRuntime.onBestEffortFailure = { stage, cause -> seen.add(stage to cause) }
        val boom = IllegalStateException("boom")
        NetworkRuntime.bestEffortFailure("unit.stage", boom)
        assertEquals(1, seen.size)
        assertEquals("unit.stage", seen[0].first)
        assertTrue(seen[0].second === boom)
    }

    @Test
    @DisplayName("G8: a throwing image prefetch is non-fatal but reported as 'image.prewarm'")
    fun g8PrefetchFailureIsReportedNotFatal() {
        resetImagePrewarmForTests()
        val seen = ArrayList<String>()
        NetworkRuntime.onBestEffortFailure = { stage, _ -> seen.add(stage) }
        setImagePrefetcherForTests { throw IllegalStateException("prefetch down") }
        val queue = listOf(track("1"), track("2"), track("3"))

        primeImagePrewarm(queue, 0, now = 1_000L)

        assertEquals(listOf("image.prewarm", "image.prewarm"), seen)
        assertEquals(2, imagePrewarmSize())
    }

    @Test
    @DisplayName("G8: with no observer the failure is still logged at FINE and never throws")
    fun g8NoObserverIsSafe() {
        val logger = Logger.getLogger("com.tsf.music.core.network.best-effort")
        val records = ArrayList<LogRecord>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { records.add(record) }
            override fun flush() {}
            override fun close() {}
        }
        val oldLevel = logger.level
        logger.level = Level.FINE
        logger.addHandler(handler)
        NetworkRuntime.onBestEffortFailure = null
        try {
            val cause = RuntimeException("ignored")
            assertDoesNotThrow { NetworkRuntime.bestEffortFailure("unit.noObserver", cause) }
            assertEquals(1, records.size)
            assertEquals(Level.FINE, records[0].level)
            assertTrue(records[0].message?.contains("unit.noObserver") == true)
            assertTrue(records[0].thrown === cause)
        } finally {
            logger.removeHandler(handler)
            logger.level = oldLevel
        }
    }
}
