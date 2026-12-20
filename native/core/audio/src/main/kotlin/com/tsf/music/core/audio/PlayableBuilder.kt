package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * buildPlayable — port of `buildPlayable` in `src/player/PlayerProvider.tsx`
 * (D5). Ladder: download index (localUri wins) → prewarmed URL → row
 * streamUrl → fresh resolve. YouTube rows resolve through a worker pool
 * of 4 over a shared cursor; saavn URL-less rows get ONE by-id rescue
 * before being dropped (prewarm's parked rescue satisfies that budget);
 * failures drop the row and never stall the queue.
 */

fun interface DownloadIndex {
    suspend fun localUriFor(id: String): String?
}

class MemoryDownloadIndex(initial: Map<String, String> = emptyMap()) : DownloadIndex {
    private val map = LinkedHashMap(initial)
    fun put(id: String, uri: String) {
        map[id] = uri
    }

    override suspend fun localUriFor(id: String): String? = map[id]
}

enum class PlayableOrigin { DOWNLOAD, PREWARM, ROW_STREAM_URL, SYNC_RESOLVE, FRESH_RESOLVE, RESCUE, YOUTUBE }

data class PlayableRow(
    val track: Track,
    val url: String,
    val origin: PlayableOrigin,
)

data class BuildStats(
    val downloadHits: Int = 0,
    val prewarmHits: Int = 0,
    val rowUrlHits: Int = 0,
    val syncResolves: Int = 0,
    val freshResolves: Int = 0,
    val rescueCalls: Int = 0,
    val youtubeResolved: Int = 0,
    val youtubeWorkers: Int = 0,
    val failures: Int = 0,
)

data class BuildPlayableResult(
    val rows: List<PlayableRow>,
    val stats: BuildStats,
)

/** Rescue/prewarm row merge: provider metadata fills gaps, original identity stays. */
private fun mergeRescuedRow(t: Track, freshRow: Track): Track = t.copy(
    artwork = freshRow.artwork.ifBlank { t.artwork },
    saavnId = freshRow.saavnId ?: t.saavnId,
    encryptedUrl = freshRow.encryptedUrl ?: t.encryptedUrl,
    previewUrl = freshRow.previewUrl ?: t.previewUrl,
    has320 = freshRow.has320 ?: t.has320,
    album = freshRow.album ?: t.album,
    localUri = freshRow.localUri ?: t.localUri,
)

interface PlaybackStreamResolver {
    /** Synchronous local resolution (saavn decrypt/preview 320-upgrade, itunes preview). */
    suspend fun resolveSync(track: Track): String? = null

    /** ONE provider by-id rescue for a URL-less saavn row. */
    suspend fun rescueSaavn(track: Track): Track? = null

    /** Fresh single-row resolve (non-YT fallback). */
    suspend fun resolveFresh(track: Track): String? = null

    /** Fresh YouTube stream resolve (worker pool controlled by the builder). */
    suspend fun resolveYoutube(track: Track): String? = null

    /** Called before a fresh YouTube retry ladder (D6/D18). */
    fun invalidateYoutubeCache() {}

    /** D18 stale-URL recovery: cache-invalidated YouTube re-resolve. */
    suspend fun recoverYoutube(track: Track): String? {
        invalidateYoutubeCache()
        return resolveYoutube(track)
    }

    /** D18 stale-URL recovery: saavn refresh + decrypt + 320-upgrade. */
    suspend fun recoverSaavn(track: Track): String? = resolveFresh(track)
}

class PlayableBuilder(
    private val resolver: PlaybackStreamResolver,
    private val prewarm: PrewarmManager? = null,
    private val downloadIndex: DownloadIndex = DownloadIndex { null },
    private val workerPoolSize: Int = 4,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    /** The production ladder: places the row's URL in `streamUrl`. */
    suspend fun build(tracks: List<Track>, invalidateYoutubeCacheFirst: Boolean = false): BuildPlayableResult {
        var downloadHits = 0
        var prewarmHits = 0
        var rowUrlHits = 0
        var syncResolves = 0
        var freshResolves = 0
        var rescueCalls = 0
        var youtubeResolved = 0
        var failures = 0
        var youtubeWorkers = 0

        val out = arrayOfNulls<PlayableRow>(tracks.size)
        val ytPending = ArrayList<Pair<Int, Track>>()
        val saavnPending = ArrayList<Pair<Int, Track>>()
        val otherPending = ArrayList<Pair<Int, Track>>()

        // Pass 1: synchronous rungs in ladder order.
        for ((i, original) in tracks.withIndex()) {
            val t = original
            val local = if (!t.localUri.isNullOrBlank()) t.localUri else {
                try {
                    downloadIndex.localUriFor(t.id)
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    null
                }
            }
            if (!local.isNullOrBlank()) {
                downloadHits += 1
                val withLocal = if (t.localUri == local) t else t.copy(localUri = local)
                out[i] = PlayableRow(withLocal.copy(streamUrl = local), local, PlayableOrigin.DOWNLOAD)
                continue
            }
            if (prewarm != null) {
                val pre = try {
                    prewarm.consumePrewarm(t, now())
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    null
                }
                if (pre != null && pre.url.isNotBlank()) {
                    prewarmHits += 1
                    val withRow = pre.row?.let { mergeRescuedRow(t, it) } ?: t
                    out[i] = PlayableRow(withRow.copy(streamUrl = pre.url), pre.url, PlayableOrigin.PREWARM)
                    continue
                }
            }
            val rowStreamUrl = t.streamUrl
            if (!rowStreamUrl.isNullOrBlank()) {
                rowUrlHits += 1
                out[i] = PlayableRow(t.copy(streamUrl = rowStreamUrl), rowStreamUrl, PlayableOrigin.ROW_STREAM_URL)
                continue
            }
            when (t.source) {
                TrackSource.YOUTUBE -> ytPending.add(i to t)
                TrackSource.SAAVN -> saavnPending.add(i to t)
                TrackSource.ITUNES -> otherPending.add(i to t)
            }
        }

        // YouTube batch: worker pool 4 over shared cursor; failures drop.
        if (ytPending.isNotEmpty()) {
            if (invalidateYoutubeCacheFirst) resolver.invalidateYoutubeCache()
            val urls = HashMap<String, String>()
            val cursor = AtomicInteger(0)
            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            val workers = minOf(maxOf(1, workerPoolSize), ytPending.size)
            coroutineScope {
                repeat(workers) {
                    launch {
                        while (true) {
                            val idx = cursor.getAndIncrement()
                            if (idx >= ytPending.size) break
                            val (_, t) = ytPending[idx]
                            val nowActive = active.incrementAndGet()
                            if (nowActive > maxActive.get()) maxActive.set(nowActive)
                            val url = try {
                                resolver.resolveYoutube(t)
                            } catch (t: Throwable) {
                                rethrowCancellation(t)
                                null
                            } finally {
                                active.decrementAndGet()
                            }
                            if (!url.isNullOrBlank()) urls[t.id] = url
                        }
                    }
                }
            }
            for ((i, t) in ytPending) {
                val url = urls[t.id]
                if (!url.isNullOrBlank()) {
                    youtubeResolved += 1
                    out[i] = PlayableRow(t.copy(streamUrl = url), url, PlayableOrigin.YOUTUBE)
                } else {
                    failures += 1
                }
            }
            youtubeWorkers = workers
        }

        // Synchronous non-YT resolution + fresh fallback.
        for ((i, t) in otherPending) {
            val sync = try {
                resolver.resolveSync(t)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                null
            }
            if (!sync.isNullOrBlank()) {
                syncResolves += 1
                out[i] = PlayableRow(t.copy(streamUrl = sync), sync, PlayableOrigin.SYNC_RESOLVE)
                continue
            }
            val fresh = try {
                resolver.resolveFresh(t)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                null
            }
            if (!fresh.isNullOrBlank()) {
                freshResolves += 1
                out[i] = PlayableRow(t.copy(streamUrl = fresh), fresh, PlayableOrigin.FRESH_RESOLVE)
            } else {
                failures += 1
            }
        }

        // Saavn: sync resolve, then ONE by-id rescue, then sync resolve on fresh.
        for ((i, t) in saavnPending) {
            val sync = try {
                resolver.resolveSync(t)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                null
            }
            if (!sync.isNullOrBlank()) {
                syncResolves += 1
                out[i] = PlayableRow(t.copy(streamUrl = sync), sync, PlayableOrigin.SYNC_RESOLVE)
                continue
            }
            rescueCalls += 1
            val freshRow = try {
                resolver.rescueSaavn(t)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                null
            }
            if (freshRow == null) {
                failures += 1
                continue
            }
            var freshUrl = freshRow.streamUrl?.takeIf { it.isNotBlank() }
            if (freshUrl == null && !freshRow.localUri.isNullOrBlank()) freshUrl = freshRow.localUri
            if (freshUrl == null) {
                freshUrl = try {
                    resolver.resolveSync(freshRow)
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    null
                }?.takeIf { it.isNotBlank() }
            }
            if (freshUrl != null) {
                val merged = mergeRescuedRow(t, freshRow)
                out[i] = PlayableRow(merged.copy(streamUrl = freshUrl), freshUrl, PlayableOrigin.RESCUE)
            } else {
                failures += 1
            }
        }

        val rows = out.filterNotNull()
        lastYoutubeWorkers = youtubeWorkers
        return BuildPlayableResult(
            rows = rows,
            stats = BuildStats(
                downloadHits = downloadHits,
                prewarmHits = prewarmHits,
                rowUrlHits = rowUrlHits,
                syncResolves = syncResolves,
                freshResolves = freshResolves,
                rescueCalls = rescueCalls,
                youtubeResolved = youtubeResolved,
                youtubeWorkers = youtubeWorkers,
                failures = failures,
            ),
        )
    }

    var lastYoutubeWorkers: Int = 0
        private set
}
