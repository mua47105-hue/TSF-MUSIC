package com.tsf.music.core.network

import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * #127 regression locks: the visitorData single-flight is cleared on every
 * completion path (success/failure/cancellation) and on reset, matching the
 * TS `finally { sessionInFlight = null }` contract in `src/api/youtube.ts`.
 */
class YtSessionRegressionTest {

    private val visitorPrefix = "visitor-"

    @AfterEach
    fun tearDown() {
        resetYtKillSwitch()
        resetYtSession()
        clearYtCaches()
        setPoTokenProvider(null)
        setYtFetch(null)
        NetworkRuntime.resetForTests()
    }

    private fun visitorRouter(
        posts: AtomicInteger,
        searchBodies: MutableList<String>? = null,
        onVisitor: (suspend (Int) -> Unit)? = null,
    ): FetchFn = FetchFn { url, init, _ ->
        when {
            url.contains("/visitor_id") -> {
                val n = posts.incrementAndGet()
                onVisitor?.invoke(n)
                FetchResponse(200, """{"responseContext":{"visitorData":"$visitorPrefix$n"}}""")
            }
            url.contains("/search") -> {
                if (searchBodies != null) {
                    synchronized(searchBodies) {
                        searchBodies.add(init.body ?: "")
                    }
                }
                FetchResponse(200, "{}")
            }
            else -> FetchResponse(200, "{}")
        }
    }

    @Test
    @DisplayName("#127: resetYtSession and TTL expiry bootstrap a fresh visitorData and attach it to requests")
    fun resetAndTtlForceFreshVisitorBootstrap() = runBlocking {
        val nowRef = longArrayOf(1_000_000L)
        NetworkRuntime.now = { nowRef[0] }
        val posts = AtomicInteger(0)
        val bodies = Collections.synchronizedList(mutableListOf<String>())
        setYtFetch(visitorRouter(posts, bodies))

        ytSearchMusicMore("c1")
        assertEquals(1, posts.get())
        assertEquals("visitor-1", peekYtVisitorData())
        assertTrue(bodies.last().contains("\"visitorData\":\"visitor-1\""), "cold request attaches visitor-1")

        resetYtSession()
        ytSearchMusicMore("c2")
        assertEquals(2, posts.get(), "resetYtSession must force a fresh visitor_id POST")
        assertEquals("visitor-2", peekYtVisitorData())
        assertTrue(bodies.last().contains("\"visitorData\":\"visitor-2\""), "post-reset request attaches visitor-2")

        nowRef[0] += 3L * 60L * 60L * 1000L + 1L
        ytSearchMusicMore("c3")
        assertEquals(3, posts.get(), "TTL expiry must force a fresh visitor_id POST")
        assertEquals("visitor-3", peekYtVisitorData())
        assertTrue(bodies.last().contains("\"visitorData\":\"visitor-3\""), "post-TTL request attaches visitor-3")

        resetYtPoTokenBridge()
        ytSearchMusicMore("c4")
        assertEquals(4, posts.get(), "resetYtPoTokenBridge delegates to resetYtSession")
        assertEquals("visitor-4", peekYtVisitorData())
    }

    @Test
    @DisplayName("#127: a failed visitor_id POST does not poison sessionInFlight and the next call retries")
    fun failedVisitorBootstrapDoesNotPoisonSession() = runBlocking {
        val fail = AtomicBoolean(true)
        val posts = AtomicInteger(0)
        setYtFetch(FetchFn { url, _, _ ->
            when {
                url.contains("/visitor_id") -> {
                    val n = posts.incrementAndGet()
                    if (fail.get()) throw RuntimeException("offline visitor")
                    FetchResponse(200, """{"responseContext":{"visitorData":"$visitorPrefix$n"}}""")
                }
                else -> FetchResponse(200, "{}")
            }
        })
        val failures = Collections.synchronizedList(mutableListOf<String>())
        NetworkRuntime.onBestEffortFailure = { stage, _ ->
            if (stage == "youtube.visitor") failures.add(stage)
        }

        ytSearchMusicMore("c1")
        assertEquals(1, posts.get())
        assertEquals("", peekYtVisitorData())
        assertTrue(failures.isNotEmpty(), "failure stays observable via bestEffortFailure")

        ytSearchMusicMore("c2")
        assertEquals(2, posts.get(), "failed POST must be cleared so the next call retries")
        assertEquals("", peekYtVisitorData())

        fail.set(false)
        ytSearchMusicMore("c3")
        assertEquals(3, posts.get())
        assertEquals("visitor-3", peekYtVisitorData())
    }

    @Test
    @DisplayName("#127: concurrent cold-start callers share at most one visitor_id POST")
    fun concurrentColdStartCallersShareSingleVisitorPost() = runBlocking {
        val posts = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        setYtFetch(visitorRouter(posts) {
            firstStarted.complete(Unit)
            release.await()
        })

        withTimeout(10_000) {
            val jobs = (1..16).map { i ->
                async(Dispatchers.Default) { ytSearchMusicMore("c$i") }
            }
            firstStarted.await()
            delay(150)
            assertEquals(1, posts.get(), "only one visitor_id POST may be in flight")
            release.complete(Unit)
            jobs.awaitAll()
            assertEquals(1, posts.get(), "shared callers reuse the single in-flight POST")
            assertEquals("visitor-1", peekYtVisitorData())
        }
    }

    @Test
    @DisplayName("#127: a reset during an in-flight bootstrap prevents stale visitorData from being cached")
    fun resetDuringInFlightBootstrapDoesNotCacheStaleVisitor() = runBlocking {
        val posts = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        setYtFetch(visitorRouter(posts) { n ->
            if (n == 1) {
                firstStarted.complete(Unit)
                release.await()
            }
        })

        withTimeout(10_000) {
            val staleCall = async(Dispatchers.Default) { ytSearchMusicMore("stale") }
            firstStarted.await()
            resetYtSession()
            release.complete(Unit)
            staleCall.await()
            assertEquals("", peekYtVisitorData(), "pre-reset completion must not repopulate the session")

            ytSearchMusicMore("fresh")
            assertEquals(2, posts.get(), "post-reset call bootstraps a fresh visitor")
            assertEquals("visitor-2", peekYtVisitorData())
        }
    }
}
