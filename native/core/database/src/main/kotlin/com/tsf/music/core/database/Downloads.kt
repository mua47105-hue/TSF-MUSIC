package com.tsf.music.core.database

import com.tsf.music.core.model.Track
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

/** E9 — download file naming + honest index verification (real filesystem). */
object Downloads {
    const val DIR_NAME: String = "tsf-downloads"
    const val EXT: String = ".m4a"

    /** Non `[a-zA-Z0-9_-]` becomes `_` — no path traversal, no surprises. */
    fun safeName(id: String): String = id.replace(Regex("[^a-zA-Z0-9_-]"), "_")

    fun localPathFor(appPrivateDir: String, trackId: String): String =
        "$appPrivateDir/$DIR_NAME/${safeName(trackId)}$EXT"

    fun isDownloaded(appPrivateDir: String, trackId: String): Boolean =
        File(localPathFor(appPrivateDir, trackId)).exists()

    /** Prune rows whose file is missing; keep the rest in order (E9). */
    fun verifyIndex(appPrivateDir: String, index: List<Track>): List<Track> =
        index.filter { !it.localUri.isNullOrEmpty() && isDownloaded(appPrivateDir, it.id) }
}

/**
 * Streaming transport seam. The shipped implementation is real OkHttp with
 * HTTP Range resume; JVM lock tests inject a fake that writes bytes and
 * reports status (no live network, no mocked library behaviour).
 */
fun interface DownloadHttp {
    /** Writes/streams [url] into [target]; returns the HTTP status code. */
    fun downloadTo(url: String, target: String, onProgress: (Float) -> Unit): Int
}

/**
 * Real OkHttp downloader: resumes from an existing partial file with a Range
 * request (206 appends), restarts on 200, streams without buffering the body,
 * and reports progress as bytes-written / total.
 */
class OkHttpDownloadHttp : DownloadHttp {
    private val client: OkHttpClient by lazy { OkHttpClient.Builder().build() }

    override fun downloadTo(url: String, target: String, onProgress: (Float) -> Unit): Int {
        val file = File(target)
        val existing = if (file.exists()) file.length() else 0L
        val builder = Request.Builder().url(url)
        if (existing > 0L) builder.header("Range", "bytes=$existing-")
        client.newCall(builder.build()).execute().use { response ->
            val status = response.code
            val append = existing > 0L && status == 206
            if (status != 200 && !append) return status
            val body = response.body
            val contentLength = body.contentLength()
            // #170: on a 200 restart the partial file is truncated, so the
            // transfer and denominator both start from zero; only a 206 append
            // counts the retained prefix. Unknown length (-1) means no honest
            // total, so skip progress instead of coercing -1 to zero.
            val total: Long = when {
                contentLength < 0L -> -1L
                append -> existing + contentLength
                else -> contentLength
            }
            FileOutputStream(file, append).use { out ->
                val source = body.byteStream()
                val buffer = ByteArray(16 * 1024)
                var written = if (append) existing else 0L
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    written += read.toLong()
                    if (total > 0L) onProgress((written.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                }
            }
            return status
        }
    }
}

/**
 * E9 — the full TS `storage/downloads.ts` lifecycle over [DownloadHttp] and
 * [TsfStore]. Only success (2xx) updates the index; every failure removes the
 * partial file and leaves the index untouched.
 */
class DownloadManager(
    private val appPrivateDir: String,
    private val store: TsfStore,
    private val http: DownloadHttp,
    private val resolveStreamUrl: (Track) -> String? = { it.streamUrl ?: it.previewUrl },
) {
    @Synchronized
    fun downloadTrack(track: Track, onProgress: (Float) -> Unit = {}): Boolean {
        val dir = File(appPrivateDir, Downloads.DIR_NAME)
        if (!dir.exists() && !dir.mkdirs()) {
            DatabaseRuntime.degraded("downloads.mkdir", IllegalStateException("cannot create $dir"))
            return false
        }
        val remote = resolveStreamUrl(track)
        if (remote.isNullOrEmpty()) return false
        val target = Downloads.localPathFor(appPrivateDir, track.id)
        return try {
            val status = http.downloadTo(remote, target, onProgress)
            if (status !in 200..299) {
                deleteQuietly(target)
                DatabaseRuntime.degraded("downloads.status", IllegalStateException("HTTP $status"))
                return false
            }
            val next = listOf(track.copy(localUri = target)) +
                store.getDownloadIndex().filterNot { it.id == track.id }
            store.setDownloadIndex(next)
            true
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            deleteQuietly(target)
            DatabaseRuntime.degraded("downloads.io", t)
            false
        }
    }

    @Synchronized
    fun deleteDownload(track: Track) {
        deleteQuietly(Downloads.localPathFor(appPrivateDir, track.id))
        store.removeFromDownloadIndex(track.id)
    }

    @Synchronized
    fun verifyDownloads(): List<Track> {
        val index = store.getDownloadIndex()
        val valid = Downloads.verifyIndex(appPrivateDir, index)
        if (valid.size != index.size) store.setDownloadIndex(valid)
        return valid
    }

    private fun deleteQuietly(path: String) {
        try {
            File(path).delete() // idempotent: false when already gone
        } catch (t: Throwable) {
            DatabaseRuntime.degraded("downloads.delete", t)
        }
    }
}
