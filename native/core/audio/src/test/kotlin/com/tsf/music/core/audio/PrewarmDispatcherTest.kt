package com.tsf.music.core.audio

import com.tsf.music.core.network.NetworkRuntime
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * #132 — shipped prewarm managers must execute their blocking HTTP work off
 * the caller (Android main) thread, keep failed URIs retryable, and report
 * failures through NetworkRuntime.bestEffortFailure (G8).
 */
class PrewarmDispatcherTest {

    private fun awaitTrue(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(10L)
        assertTrue(condition(), "condition not met within ${timeoutMs}ms")
    }

    @Test
    @DisplayName("#132: image prewarm runs off caller thread; failed URI is reported and retried")
    fun imagePrewarmRunsOffCallerThreadReportsFailureAndRetries() {
        val failures = Collections.synchronizedList(ArrayList<Pair<String, Throwable>>())
        val previous = NetworkRuntime.onBestEffortFailure
        NetworkRuntime.onBestEffortFailure = { stage, cause -> failures += stage to cause }
        try {
            val caller = Thread.currentThread()
            val threads = Collections.synchronizedList(ArrayList<Thread>())
            val calls = Collections.synchronizedMap(HashMap<String, Int>())
            val failOnce = "https://art/d2.jpg"
            val prefetcher = ImagePrefetcher { uri ->
                threads += Thread.currentThread()
                val n = calls.merge(uri, 1, Int::plus) ?: 1
                !(uri == failOnce && n == 1)
            }
            val manager = ImagePrewarmManager(
                dataSaverActive = { false },
                networkState = NetworkKindState(now = { 0L }).apply { setForTests(NetworkKind.WIFI) },
                prefetcher = prefetcher,
                now = { 1_000L },
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            )
            val queue = (0..6).map { testTrack("d$it") }

            manager.primeImagePrewarm(queue, 0)
            awaitTrue {
                calls.size == 5 &&
                    manager.imagePrewarmSize() == 4 &&
                    failures.any { it.first == "audio.imagePrewarm.prefetch" }
            }
            assertEquals(1, calls[failOnce] ?: -1)
            assertTrue(threads.isNotEmpty() && threads.none { it === caller }, "image prefetch must never run on caller thread")

            // Re-priming the same active row re-attempts only the failed URI;
            // successful rows inside TTL stay cached.
            manager.primeImagePrewarm(queue, 0)
            awaitTrue { manager.imagePrewarmSize() == 5 && calls[failOnce] == 2 }
            assertEquals(5, calls.size, "retry must not introduce a new URI")
            assertEquals(1, calls["https://art/d1.jpg"] ?: -1)

            // Advancing the window warms the new tail row without re-fetching
            // already-warm rows.
            manager.primeImagePrewarm(queue, 1)
            awaitTrue { manager.imagePrewarmSize() == 6 }
            assertEquals(6, calls.size)
            assertEquals(2, calls[failOnce] ?: -1)
            assertTrue(threads.none { it === caller }, "retry prefetch must also stay off caller thread")
        } finally {
            NetworkRuntime.onBestEffortFailure = previous
        }
    }

    @Test
    @DisplayName("#132: default manager scope executes prefetch off the caller thread")
    fun defaultManagerScopeRunsOffCallerThread() {
        val caller = Thread.currentThread()
        val threads = Collections.synchronizedList(ArrayList<Thread>())
        val manager = ImagePrewarmManager(
            dataSaverActive = { false },
            networkState = NetworkKindState(now = { 0L }).apply { setForTests(NetworkKind.WIFI) },
            prefetcher = ImagePrefetcher { _ ->
                threads += Thread.currentThread()
                true
            },
            now = { 1_000L },
        )
        manager.primeImagePrewarm((0..3).map { testTrack("z$it") }, 0)
        awaitTrue { threads.size == 3 }
        assertTrue(threads.none { it === caller }, "default scope must not execute image prefetch on caller thread")
    }

    @Test
    @DisplayName("#132: resolver and range fetch run off caller thread; failed range warm releases slot and reports")
    fun resolverAndRangeFetchRunOffCallerThreadAndRetryAfterFailure() {
        val failures = Collections.synchronizedList(ArrayList<Pair<String, Throwable>>())
        val previous = NetworkRuntime.onBestEffortFailure
        NetworkRuntime.onBestEffortFailure = { stage, cause -> failures += stage to cause }
        try {
            val caller = Thread.currentThread()
            val resolverThreads = Collections.synchronizedList(ArrayList<Thread>())
            val rangeThreads = Collections.synchronizedList(ArrayList<Thread>())
            val fetches = AtomicInteger(0)
            val rangeFetcher = RangeFetcher { _, _ ->
                rangeThreads += Thread.currentThread()
                if (fetches.getAndIncrement() == 0) error("range warm failed")
            }
            val manager = PrewarmManager(
                defaultResolver = PrewarmResolver { track ->
                    resolverThreads += Thread.currentThread()
                    PrewarmResult("https://cdn/${track.id}")
                },
                dataSaverActive = { false },
                networkKind = { NetworkKind.WIFI },
                now = { 2_000L },
                rangeFetcher = rangeFetcher,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            )

            manager.primePrewarm(listOf(testTrack("anchor"), testTrack("b")), 0)
            awaitTrue {
                resolverThreads.isNotEmpty() &&
                    rangeThreads.isNotEmpty() &&
                    failures.any { it.first == "audio.rangePrewarm.fetch" }
            }
            assertTrue(resolverThreads.none { it === caller }, "resolver must run off caller thread")
            assertTrue(rangeThreads.none { it === caller }, "range fetch must run off caller thread")
            assertEquals(0, manager.rangeWarmSize(), "failed range warm must release its single-flight slot")

            assertTrue(manager.rangePrewarmUrl("https://cdn/b", RangeWarmOptions(now = 3_000L)))
            awaitTrue { fetches.get() == 2 && manager.rangeWarmSize() == 1 }
            assertTrue(rangeThreads.none { it === caller }, "retry range fetch must stay off caller thread")
        } finally {
            NetworkRuntime.onBestEffortFailure = previous
        }
    }
}
