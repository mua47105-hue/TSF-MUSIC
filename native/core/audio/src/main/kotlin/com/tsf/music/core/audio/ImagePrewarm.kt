package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.currentNetworkKind
import com.tsf.music.core.network.refreshNetworkKindNow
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
 * A47 — fresh network-kind gate for the shipped app/service prewarm wiring.
 * Re-probes the core provider when the 30s window elapsed so gates observe
 * Wi-Fi/cellular/offline transitions after boot (unknown is never Wi-Fi).
 */
fun freshNetworkKind(): NetworkKind {
    refreshNetworkKindNow(force = false)
    return NetworkKind.fromWire(currentNetworkKind())
}

/**
 * Throttled network-kind tracker (FIX-B3): injected test kind pins the
 * answer; production refreshes via injected source at most every 30s.
 * Module-resolution failure degrades honestly to unknown forever;
 * transient fetch failures keep the last cached value and retry later.
 * When [fresh] is supplied (shipped wiring) reads consult the live source
 * before the cache so a transport switch gates the very next prime.
 */
class NetworkKindState(
    private val fetch: (suspend () -> NetworkKind?)? = null,
    private val now: () -> Long = { NetworkRuntime.nowMs() },
    private val fresh: (() -> NetworkKind?)? = null,
) {
    @Volatile private var cached: NetworkKind = NetworkKind.UNKNOWN
    @Volatile private var injected: NetworkKind? = null
    @Volatile private var moduleFailed: Boolean = false
    @Volatile private var lastRefreshAt: Long = 0L

    fun current(): NetworkKind = injected ?: fresh?.invoke() ?: cached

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
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private var injectedPrefetcher: ImagePrefetcher? = prefetcher
    private val done = LinkedHashMap<String, Long>()
    private val inFlight = HashSet<String>()
    private val lock = Any()
    private var primedForId: String = ""
    private var primedFingerprint: String = ""

    fun currentNetworkKind(): NetworkKind = networkState.current()

    suspend fun refreshNetworkKind(force: Boolean = false) = networkState.refresh(force)

    fun setImagePrefetcher(fn: ImagePrefetcher?) {
        injectedPrefetcher = fn
    }

    fun imagePrewarmSize(): Int = synchronized(lock) { done.size }

    private fun evictIfNeededLocked() {
        while (done.size >= ImagePrewarmTuning.CAP) {
            val oldest = done.keys.firstOrNull() ?: break
            done.remove(oldest)
        }
    }

    /**
     * Warm the next rows' artwork. Fire-and-forget; idempotent inside
     * ttlMs per URI; prime key = (active id, queue fingerprint) so a
     * queue change under the same track clears the warmed set.
     *
     * #132: the done window is recorded only after a successful prefetch;
     * failures are reported through NetworkRuntime.bestEffortFailure and
     * remain retryable on the next prime. In-flight URIs are deduped so a
     * rapid re-prime cannot issue a duplicate request.
     */
    fun primeImagePrewarm(queue: List<Track>, activeIndex: Int, nowMs: Long = now()) {
        val active = queue.getOrNull(activeIndex) ?: return
        val fingerprint = queueFingerprintOf(queue)
        val pre = injectedPrefetcher
        val uris = imagePrefetchUris(queue, activeIndex, dataSaverActive(), currentNetworkKind())
        val pending = ArrayList<String>()
        synchronized(lock) {
            val sameTrackNewQueue = active.id == primedForId && fingerprint != primedFingerprint
            primedForId = active.id
            primedFingerprint = fingerprint
            if (sameTrackNewQueue) done.clear()
            for (uri in uris) {
                val hit = done[uri]
                if (hit != null) {
                    if (nowMs - hit <= ImagePrewarmTuning.TTL_MS) continue
                    done.remove(uri)
                }
                if (!inFlight.add(uri)) continue
                if (pre == null) {
                    inFlight.remove(uri)
                    evictIfNeededLocked()
                    done[uri] = nowMs
                } else {
                    pending.add(uri)
                }
            }
        }
        scope.launch {
            try {
                refreshNetworkKind()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                NetworkRuntime.bestEffortFailure("audio.imagePrewarm.networkState", t)
            }
        }
        if (pre == null) return
        for (uri in pending) {
            scope.launch {
                val ok = try {
                    pre.prefetch(uri)
                } catch (t: Throwable) {
                    synchronized(lock) { inFlight.remove(uri) }
                    rethrowCancellation(t)
                    NetworkRuntime.bestEffortFailure("audio.imagePrewarm.prefetch", t)
                    return@launch
                }
                synchronized(lock) {
                    inFlight.remove(uri)
                    if (ok) {
                        evictIfNeededLocked()
                        done[uri] = nowMs
                    }
                }
                if (!ok) {
                    NetworkRuntime.bestEffortFailure(
                        "audio.imagePrewarm.prefetch",
                        IllegalStateException("image prefetch did not complete for $uri"),
                    )
                }
            }
        }
    }

    fun resetForTests() {
        synchronized(lock) {
            done.clear()
            inFlight.clear()
        }
        primedForId = ""
        primedFingerprint = ""
        injectedPrefetcher = null
        networkState.resetForTests()
    }
}
