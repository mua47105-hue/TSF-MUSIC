package com.tsf.music.core.network

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * P1 #22 — suspend paths in `:core:network` must rethrow coroutine
 * cancellation instead of returning partial/empty fallbacks.
 */
class NetworkCancellationTest {
    private class ThrowingLearnDeps(
        private val failure: () -> Throwable,
    ) : SearchLearnDeps {
        override suspend fun kvGet(key: String): JsonElement? = throw failure()
        override suspend fun kvSet(key: String, value: JsonElement) = throw failure()
        override suspend fun eventsSince(ts: Long): List<SearchEvent> = throw failure()
        override fun disabled(): Boolean = false
    }

    private class ThrowingCipherDeps(
        private val failure: () -> Throwable,
    ) : CipherCacheDeps {
        override suspend fun getRaw(key: String): String? = throw failure()
        override suspend fun setRaw(key: String, value: String) = throw failure()
        override fun now(): Long = 1_000L
    }

    private fun track(id: String) = Track(
        id = id,
        title = "Title $id",
        artist = "Artist",
        artwork = "",
        duration = 200.0,
        source = TrackSource.SAAVN,
    )

    @AfterEach
    fun tearDown() {
        NetworkRuntime.resetForTests()
        resetImagePrewarmForTests()
        clearYtCaches()
    }

    @Test
    @DisplayName("#22: learn seams rethrow CancellationException and keep non-cancel fallbacks")
    fun learnSeamsRethrowCancellation() {
        val cancelling = ThrowingLearnDeps { CancellationException("cancelled") }
        assertThrows(CancellationException::class.java) {
            runBlocking { rememberResolve(cancelling, "q", track("t1")) }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { recallResolve(cancelling, "q") }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { engagementForQuery(cancelling, "q") }
        }

        val failing = ThrowingLearnDeps { IllegalStateException("kv down") }
        runBlocking {
            rememberResolve(failing, "q", track("t1"))
            assertNull(recallResolve(failing, "q"))
            assertTrue(engagementForQuery(failing, "q").isEmpty())
        }
    }

    @Test
    @DisplayName("#22: cipher cache load rethrows CancellationException and keeps non-cancel null")
    fun cipherCacheLoadRethrowsCancellation() {
        val cancelling = ThrowingCipherDeps { CancellationException("cancelled") }
        assertThrows(CancellationException::class.java) {
            runBlocking { loadCipherCache(cancelling, "https://example.test/base.js") }
        }
        val failing = ThrowingCipherDeps { IllegalStateException("store down") }
        runBlocking {
            assertNull(loadCipherCache(failing, "https://example.test/base.js"))
        }
    }

    @Test
    @DisplayName("#22: endless feed pager rethrows CancellationException from song fetcher")
    fun feedSongFetchRethrowsCancellation() {
        val pager = EndlessFeedPager(
            FeedFetchers(
                searchSongs = { _, _, _ -> throw CancellationException("cancelled songs") },
                searchAlbums = { _, _, _ -> emptyList() },
            ),
        )
        assertThrows(CancellationException::class.java) {
            runBlocking { pager.next() }
        }
    }

    @Test
    @DisplayName("#22: endless feed pager rethrows CancellationException from album fetcher")
    fun feedAlbumFetchRethrowsCancellation() {
        val pager = EndlessFeedPager(
            FeedFetchers(
                searchSongs = { _, _, _ -> (0 until SONGS_PER_BATCH).map { track("s$it") } },
                searchAlbums = { _, _, _ -> throw CancellationException("cancelled albums") },
            ),
        )
        assertThrows(CancellationException::class.java) {
            runBlocking {
                assertTrue(pager.next() is FeedBatch.Songs)
                pager.next()
            }
        }
    }

    @Test
    @DisplayName("#22: provider catch rethrows caller cancellation instead of returning fallback")
    fun providerCatchRethrowsCancellation() = runBlocking {
        val started = CompletableDeferred<Unit>()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        var observed: Throwable? = null
        val job = launch {
            try {
                getArtistPhoto("artist-cancellation-lock")
                observed = null
            } catch (t: Throwable) {
                observed = t
            }
        }
        started.await()
        yield()
        job.cancelAndJoin()
        assertTrue(observed is CancellationException, "expected CancellationException, got $observed")
        assertEquals(true, job.isCancelled)
    }
}
