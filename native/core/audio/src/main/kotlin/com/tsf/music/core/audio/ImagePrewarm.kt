package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Image pre-warm — exact port of `src/player/imagePrewarm.ts` (F3 / D34).
 * Pure URI list: next 5 unique non-empty artworks; offline never;
 * data saver ⇒ WiFi only. Runtime adds LRU done-set cap 60 + 10min TTL,
 * throttled network-kind refresh (30s), and the FIX-B3 queue fingerprint
 * prime key (active id, FNV-1a id list).
 */

fun imagePrefetchUris(
    queue: List<Track>,
    currentIndex: Int,
    dataSaver: Boolean,
    networkType: NetworkKind,
): List<String> {
    if (networkType == NetworkKind.NONE) return emptyList()
    if (dataSaver && networkType != NetworkKind.WIFI) return emptyList()
    if (currentIndex < 0 || currentIndex >= queue.size) return emptyList()
    val out = ArrayList<String>()
    val seen = HashSet<String>()
    var i = currentIndex + 1
    while (i < queue.size && out.size < ImagePrewarmTuning.AHEAD) {
        val uri = queue[i].artwork
        if (uri.isNotBlank() && seen.add(uri)) out.add(uri)
        i += 1
    }
    return out
}

/** FNV-1a over queue ids in order, id-separator included, base36 ('q' + unsigned). */
fun queueFingerprintOf(queue: List<Track>): String {
    var h = 0x811c9dc5.toInt()
    for (t in queue) {
        val id = t.id
        for (ch in id) {
            h = h xor ch.code
            h *= 0x01000193
        }
        h = h xor 0x1f
        h *= 0x01000193
    }
    return "q" + java.lang.Integer.toUnsignedLong(h).toString(36)
}

/**
 * Throttled network-kind tracker (FIX-B3): injected test kind pins the
 * answer; production refreshes via injected source at most every 30s.
 * Module-resolution failure degrades honestly to unknown forever;
 * transient fetch failures keep the last cached value and retry later.
 */
class NetworkKindState(
    private val fetch: (suspend () -> NetworkKind?)? = null,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private var cached: NetworkKind = NetworkKind.UNKNOWN
    private var injected: NetworkKind? = null
    private var moduleFailed: Boolean = false
    private var lastRefreshAt: Long = 0L

    fun current(): NetworkKind = injected ?: cached

    fun setForTests(kind: NetworkKind?) {
        injected = kind
    }

    suspend fun refresh(force: Boolean = false) {
        if (injected != null) return
        val at = now()
        if (!force && at - lastRefreshAt < ImagePrewarmTuning.NET_REFRESH_MS) return
        lastRefreshAt = at
        if (moduleFailed) return
        val source = fetch ?: run {
            moduleFailed = true
            cached = NetworkKind.UNKNOWN
            return
        }
        val kind = try {
            source()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            null
        }
        if (kind != null) cached = kind
    }

    fun resetForTests() {
        injected = null
        cached = NetworkKind.UNKNOWN
        moduleFailed = false
        lastRefreshAt = 0L
    }
}

fun interface ImagePrefetcher {
    suspend fun prefetch(uri: String): Boolean
}

class ImagePrewarmManager(
    private val dataSaverActive: () -> Boolean = { false },
    private val networkState: NetworkKindState = NetworkKindState(),
    private val prefetcher: ImagePrefetcher? = null,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
) {
    private var injectedPrefetcher: ImagePrefetcher? = prefetcher
    private val done = LinkedHashMap<String, Long>()
    private var primedForId: String = ""
    private var primedFingerprint: String = ""

    fun currentNetworkKind(): NetworkKind = networkState.current()

    suspend fun refreshNetworkKind(force: Boolean = false) = networkState.refresh(force)

    fun setImagePrefetcher(fn: ImagePrefetcher?) {
        injectedPrefetcher = fn
    }

    fun imagePrewarmSize(): Int = done.size

    private fun evictIfNeeded() {
        while (done.size >= ImagePrewarmTuning.CAP) {
            val oldest = done.keys.firstOrNull() ?: break
            done.remove(oldest)
        }
    }

    /**
     * Warm the next rows' artwork. Fire-and-forget; idempotent inside
     * ttlMs per URI; prime key = (active id, queue fingerprint) so a
     * queue change under the same track clears the warmed set.
     */
    fun primeImagePrewarm(queue: List<Track>, activeIndex: Int, nowMs: Long = now()) {
        val active = queue.getOrNull(activeIndex) ?: return
        val fingerprint = queueFingerprintOf(queue)
        if (active.id == primedForId && fingerprint == primedFingerprint) return
        val sameTrackNewQueue = active.id == primedForId && fingerprint != primedFingerprint
        primedForId = active.id
        primedFingerprint = fingerprint
        if (sameTrackNewQueue) done.clear()
        scope.launch {
            try {
                refreshNetworkKind()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
        }
        val uris = imagePrefetchUris(queue, activeIndex, dataSaverActive(), currentNetworkKind())
        val pre = injectedPrefetcher
        for (uri in uris) {
            val hit = done[uri]
            if (hit != null) {
                if (nowMs - hit <= ImagePrewarmTuning.TTL_MS) continue
                done.remove(uri)
            }
            evictIfNeeded()
            done[uri] = nowMs
            if (pre != null) {
                scope.launch {
                    try {
                        pre.prefetch(uri)
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        false
                    }
                }
            }
        }
    }

    fun resetForTests() {
        done.clear()
        primedForId = ""
        primedFingerprint = ""
        injectedPrefetcher = null
        networkState.resetForTests()
    }
}
