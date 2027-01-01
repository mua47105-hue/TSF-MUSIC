package com.tsf.music.core.database

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

/** E9 — full TS downloads.ts lifecycle: status-200 gate, resume, index-on-success. */
class DownloadManagerTest {
    @TempDir lateinit var dir: Path

    private class MemoryKv : KeyValueStore {
        private val map = LinkedHashMap<String, String>()
        @Synchronized override fun get(key: String) = map[key]
        @Synchronized override fun set(key: String, value: String) { map[key] = value }
        @Synchronized override fun remove(key: String) { map.remove(key) }
    }

    private fun track(id: String) = Track(
        id = id, title = id, artist = "a", artwork = "", duration = 100.0,
        source = TrackSource.SAAVN, streamUrl = "https://unused.example/$id",
    )

    private fun newStore() = TsfStore(MemoryKv(), now = { 1_000L })

    @AfterEach
    fun tearDown() { DatabaseRuntime.resetForTests() }

    @Test
    @DisplayName("E9: status 200 writes the file, reports progress, and upserts index ONLY on success")
    fun e9SuccessUpdatesIndex() {
        val store = newStore()
        val seen = ArrayList<Float>()
        val http = DownloadHttp { _, target, progress ->
            File(target).writeBytes(byteArrayOf(1, 2, 3, 4))
            progress(0.5f); progress(1.0f)
            200
        }
        val mgr = DownloadManager(dir.toString(), store, http)
        val t = track("song?1") // unsafe id must be sanitized in the path
        assertTrue(mgr.downloadTrack(t, seen::add))
        assertEquals(listOf(0.5f, 1.0f), seen)
        assertTrue(File(Downloads.localPathFor(dir.toString(), t.id)).exists())
        val indexed = store.getDownloadIndex().single()
        assertEquals(t.id, indexed.id)
        assertEquals(Downloads.localPathFor(dir.toString(), t.id), indexed.localUri)
        assertTrue(mgr.verifyDownloads().isNotEmpty())
    }

    @Test
    @DisplayName("E9: non-200 deletes the partial file and leaves the index untouched")
    fun e9Non200DeletesPartial() {
        val store = newStore()
        store.setDownloadIndex(listOf(track("keep").copy(localUri = "somewhere")))
        val http = DownloadHttp { _, target, _ -> File(target).writeBytes(byteArrayOf(9)); 404 }
        val stages = ArrayList<String>()
        DatabaseRuntime.onDegraded = { stage, _ -> stages.add(stage) }
        val mgr = DownloadManager(dir.toString(), store, http)
        assertFalse(mgr.downloadTrack(track("bad")))
        assertFalse(File(Downloads.localPathFor(dir.toString(), "bad")).exists())
        assertEquals(listOf("keep"), store.getDownloadIndex().map { it.id })
        assertTrue("downloads.status" in stages, "HTTP failure must be reported (G8)")
    }

    @Test
    @DisplayName("E9: transport exception deletes the partial file, index untouched, failure observable")
    fun e9ExceptionDeletesPartial() {
        val store = newStore()
        val http = DownloadHttp { _, target, _ ->
            File(target).writeBytes(byteArrayOf(9))
            throw IllegalStateException("socket died")
        }
        val stages = ArrayList<String>()
        DatabaseRuntime.onDegraded = { stage, _ -> stages.add(stage) }
        val mgr = DownloadManager(dir.toString(), store, http)
        assertFalse(mgr.downloadTrack(track("boom")))
        assertFalse(File(Downloads.localPathFor(dir.toString(), "boom")).exists())
        assertTrue(store.getDownloadIndex().isEmpty())
        assertTrue("downloads.io" in stages)
    }

    @Test
    @DisplayName("E9: deleteDownload removes file + row idempotently; verifyDownloads persists pruning")
    fun e9DeleteAndPrune() {
        val store = newStore()
        val http = DownloadHttp { _, target, _ -> File(target).writeBytes(byteArrayOf(7)); 200 }
        val mgr = DownloadManager(dir.toString(), store, http)
        val a = track("a")
        val b = track("b")
        assertTrue(mgr.downloadTrack(a))
        assertTrue(mgr.downloadTrack(b))
        assertEquals(2, store.getDownloadIndex().size)

        mgr.deleteDownload(a)
        assertFalse(File(Downloads.localPathFor(dir.toString(), "a")).exists())
        assertEquals(listOf("b"), store.getDownloadIndex().map { it.id })
        mgr.deleteDownload(a) // idempotent

        // Remove b's file behind the manager's back: verify must prune + persist.
        File(Downloads.localPathFor(dir.toString(), "b")).delete()
        assertTrue(mgr.verifyDownloads().isEmpty())
        assertTrue(store.getDownloadIndex().isEmpty())
    }

    @Test
    @DisplayName("E9: no stream URL is an honest no-op (no file, no index row)")
    fun e9NoStreamUrl() {
        val store = newStore()
        val mgr = DownloadManager(dir.toString(), store, DownloadHttp { _, _, _ -> 200 }) { null }
        assertFalse(mgr.downloadTrack(track("none")))
        assertTrue(store.getDownloadIndex().isEmpty())
    }

    @Test
    @DisplayName("E9: real OkHttp downloader resumes with Range (206 append) and restarts on 200")
    fun e9RealHttpResume() {
        // JDK's real HTTP server: no mock library, genuine range/status behaviour.
        val server = HttpServer.create(java.net.InetSocketAddress(0), 0)
        val seenRanges = ArrayList<String?>()
        server.createContext("/song") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            seenRanges.add(range)
            val bytes = if (range == "bytes=3-") "def".toByteArray() else "XYZ".toByteArray()
            val status = if (range == "bytes=3-") 206 else 200
            if (status == 206) exchange.responseHeaders.set("Content-Range", "bytes 3-5/6")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/song"
        try {
            val target = File(dir.toString(), Downloads.DIR_NAME).also { it.mkdirs() }
                .resolve("resume${Downloads.EXT}")
            target.writeBytes("abc".toByteArray()) // partial file (3 bytes)
            val http = OkHttpDownloadHttp()
            assertEquals(206, http.downloadTo(url, target.path) {})
            assertEquals("abcdef", target.readText()) // appended at offset 3
            assertEquals("bytes=3-", seenRanges.last())

            // A 200 (no Range honored) restarts from scratch rather than appending.
            seenRanges.clear()
            assertEquals(200, http.downloadTo(url, target.path) {})
            assertEquals("XYZ", target.readText())
        } finally {
            server.stop(0)
        }
    }

    @Test
    @DisplayName("#170: fresh download progress starts near zero, increases monotonically, and ends at 1.0")
    fun p170FreshDownloadReportsMonotonicProgress() {
        val body = ByteArray(40_000) { (it % 251).toByte() }
        val server = HttpServer.create(java.net.InetSocketAddress(0), 0)
        server.createContext("/fresh") { exchange ->
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val target = File(dir.toString(), "fresh${Downloads.EXT}")
            val progress = ArrayList<Float>()
            val status = OkHttpDownloadHttp().downloadTo(
                "http://127.0.0.1:${server.address.port}/fresh",
                target.path,
                progress::add,
            )
            assertEquals(200, status)
            assertEquals(body.size.toLong(), target.length())
            assertTrue(progress.isNotEmpty(), "fresh download must report progress")
            assertTrue(progress.first() <= 16_384f / 40_000f + 1e-4f, "first progress must not jump past the first read")
            assertEquals(1f, progress.last(), 1e-6f)
            assertTrue(progress.zipWithNext().all { (a, b) -> b >= a }, "progress must be monotonic")
        } finally {
            server.stop(0)
        }
    }

    @Test
    @DisplayName("#170: 206 resume progress counts the retained prefix in numerator and denominator")
    fun p170ResumeProgressCountsExistingBytes() {
        val retained = 5_000
        val body = ByteArray(40_000) { (it % 241).toByte() }
        val server = HttpServer.create(java.net.InetSocketAddress(0), 0)
        server.createContext("/resume") { exchange ->
            exchange.responseHeaders.set("Content-Range", "bytes $retained-${retained + body.size - 1}/${retained + body.size}")
            exchange.sendResponseHeaders(206, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val target = File(dir.toString(), "resume${Downloads.EXT}")
            target.writeBytes(ByteArray(retained) { 7 })
            val progress = ArrayList<Float>()
            val status = OkHttpDownloadHttp().downloadTo(
                "http://127.0.0.1:${server.address.port}/resume",
                target.path,
                progress::add,
            )
            assertEquals(206, status)
            assertEquals((retained + body.size).toLong(), target.length())
            assertTrue(progress.isNotEmpty())
            assertTrue(progress.first() > retained / (retained + body.size).toFloat(), "resume progress starts above the retained prefix")
            assertEquals(1f, progress.last(), 1e-6f)
            assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        } finally {
            server.stop(0)
        }
    }

    @Test
    @DisplayName("#170: 200 restart after a large partial file resets progress to the new body, not the discarded bytes")
    fun p170RestartAfterPartialResetsProgressDenominator() {
        val discarded = 200_000
        val body = ByteArray(40_000) { (it % 239).toByte() }
        val server = HttpServer.create(java.net.InetSocketAddress(0), 0)
        server.createContext("/restart") { exchange ->
            // Ignore Range: always reply 200 with the full body.
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val target = File(dir.toString(), "restart${Downloads.EXT}")
            target.writeBytes(ByteArray(discarded) { 9 })
            val progress = ArrayList<Float>()
            val status = OkHttpDownloadHttp().downloadTo(
                "http://127.0.0.1:${server.address.port}/restart",
                target.path,
                progress::add,
            )
            assertEquals(200, status)
            assertEquals(body.size.toLong(), target.length())
            assertTrue(progress.isNotEmpty())
            assertEquals(1f, progress.last(), 1e-6f)
            assertTrue(
                progress.dropLast(1).all { it < 0.82f },
                "discarded partial bytes must not inflate restart progress: $progress",
            )
            assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        } finally {
            server.stop(0)
        }
    }

    @Test
    @DisplayName("#170: unknown Content-Length skips progress instead of emitting misleading 100%")
    fun p170UnknownContentLengthSkipsProgress() {
        val body = ByteArray(30_000) { (it % 233).toByte() }
        val server = HttpServer.create(java.net.InetSocketAddress(0), 0)
        server.createContext("/chunked") { exchange ->
            // Response length 0 selects chunked transfer encoding (Content-Length unknown).
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/chunked-resume") { exchange ->
            exchange.responseHeaders.set("Content-Range", "bytes 3-${3 + body.size - 1}/${3 + body.size}")
            exchange.sendResponseHeaders(206, 0)
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val http = OkHttpDownloadHttp()
            val freshTarget = File(dir.toString(), "chunked${Downloads.EXT}")
            val freshProgress = ArrayList<Float>()
            assertEquals(
                200,
                http.downloadTo("http://127.0.0.1:${server.address.port}/chunked", freshTarget.path, freshProgress::add),
            )
            assertEquals(body.size.toLong(), freshTarget.length())
            assertTrue(freshProgress.isEmpty(), "unknown length must not fabricate progress: $freshProgress")

            val resumeTarget = File(dir.toString(), "chunked-resume${Downloads.EXT}")
            resumeTarget.writeBytes("abc".toByteArray())
            val resumeProgress = ArrayList<Float>()
            assertEquals(
                206,
                http.downloadTo("http://127.0.0.1:${server.address.port}/chunked-resume", resumeTarget.path, resumeProgress::add),
            )
            assertEquals((3 + body.size).toLong(), resumeTarget.length())
            assertTrue(resumeProgress.isEmpty(), "unknown resume length must not clamp to 1.0: $resumeProgress")
        } finally {
            server.stop(0)
        }
    }
}
