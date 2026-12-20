package com.tsf.music.core.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * A1/A2 locks for the bounded fetch seam (`src/api/fetchWithTimeout.ts`).
 */
class FetchWithTimeoutTest {

    @AfterEach
    fun tearDown() = NetworkRuntime.resetForTests()

    @Test
    @DisplayName("A1: already-aborted signal rejects 'aborted before start' without opening a request")
    fun a1PreAborted() = runBlocking {
        val calls = AtomicInteger(0)
        val ctrl = AbortController()
        ctrl.abort()
        val fetch = FetchFn { _, _, _ ->
            calls.incrementAndGet()
            FetchResponse(200, "{}")
        }
        val ex = try {
            fetchWithTimeout(
                "https://example.invalid",
                FetchInit(signal = ctrl.signal),
                FetchWithTimeoutOptions(fetchImpl = fetch),
            )
            null
        } catch (t: FetchException) {
            t
        }
        assertNotNull(ex)
        assertEquals("aborted before start", ex!!.message)
        assertEquals(0, calls.get())
    }

    @Test
    @DisplayName("A1: outer abort settles instantly with 'aborted' (settle-once latch)")
    fun a1OuterAbort() = runBlocking {
        val fetch = FetchFn { _, _, signal ->
            val d = CompletableDeferred<FetchResponse>()
            signal?.onAbort { d.completeExceptionally(FetchException("injected-abort")) }
            d.await()
        }
        val ctrl = AbortController()
        val aborter = launch {
            delay(25)
            ctrl.abort()
        }
        val ex = try {
            fetchWithTimeout(
                "https://example.invalid",
                FetchInit(signal = ctrl.signal),
                FetchWithTimeoutOptions(timeoutMs = 5_000, fetchImpl = fetch),
            )
            null
        } catch (t: FetchException) {
            t
        }
        assertNotNull(ex)
        assertEquals("aborted", ex!!.message)
        aborter.join()
    }

    @Test
    @DisplayName("A2: timeout rejects exactly 'provider fetch timeout after Nms' within budget")
    fun a2Timeout() = runBlocking {
        val fetch = FetchFn { _, _, _ ->
            delay(2_000) // deliberately hangs past the budget
            FetchResponse(200, "{}")
        }
        val start = System.currentTimeMillis()
        val ex = try {
            fetchWithTimeout(
                "https://example.invalid",
                FetchInit(),
                FetchWithTimeoutOptions(timeoutMs = 40, fetchImpl = fetch),
            )
            null
        } catch (t: FetchException) {
            t
        }
        assertNotNull(ex)
        assertEquals("provider fetch timeout after 40ms", ex!!.message)
        assert(System.currentTimeMillis() - start < 1_000) { "must settle within budget" }
    }

    @Test
    @DisplayName("A2: a successful bounded fetch resolves with status and body unchanged")
    fun a2Success() = runBlocking {
        val fetch = FetchFn { _, _, _ -> FetchResponse(200, "{\"ok\":true}") }
        val res = fetchWithTimeout(
            "https://example.invalid",
            FetchInit(),
            FetchWithTimeoutOptions(fetchImpl = fetch),
        )
        assertEquals(200, res.status)
        assertEquals("{\"ok\":true}", res.body)
        assertEquals(true, res.ok)
    }

    @Test
    @DisplayName("P2 #12: caller cancellation cancels the structured fetch child (no leaked job)")
    fun callerCancellationCancelsFetchChild() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val childCancelled = CompletableDeferred<Unit>()
        val fetch = FetchFn { _, _, _ ->
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                childCancelled.complete(Unit)
            }
        }
        val job = launch {
            fetchWithTimeout(
                "https://example.invalid",
                FetchInit(),
                FetchWithTimeoutOptions(timeoutMs = 5_000, fetchImpl = fetch),
            )
        }
        withTimeout(2_000) { started.await() }
        job.cancelAndJoin()
        withTimeout(2_000) { childCancelled.await() }
    }
}
