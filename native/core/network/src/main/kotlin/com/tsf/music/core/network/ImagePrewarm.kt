package com.tsf.music.core.network

import com.tsf.music.core.model.Track

/**
 * IMAGE PREWARM (F3) + network kind mapping (FIX-B3, A47) — exact port
 * of `src/player/imagePrewarm.ts`.
 */

private const val AHEAD = ImagePrewarmLimits.ahead
private const val CAP = ImagePrewarmLimits.cap
private const val TTL_MS = ImagePrewarmLimits.ttlMs
private const val NET_REFRESH_MS = ImagePrewarmLimits.netRefreshMs

fun imagePrefetchUris(
    queue: List<Track>,
    currentIndex: Int,
    dataSaver: Boolean,
    networkType: String,
): List<String> {
    if (networkType == "none") return emptyList()
    if (dataSaver && networkType != "wifi") return emptyList()
    if (currentIndex < 0 || currentIndex >= queue.size) return emptyList()
    val out = ArrayList<String>()
    val seen = HashSet<String>()
    var i = currentIndex + 1
    while (i < queue.size && out.size < AHEAD) {
        val uri = queue[i].artwork
        if (uri.isNotEmpty() && seen.add(uri)) out.add(uri)
        i += 1
    }
    return out
}

/** FNV-1a (32-bit) over the id list in order. */
fun queueFingerprintOf(queue: List<Track>): String {
    var h = 0x811c9dc5.toInt()
    for (t in queue) {
        val s = t.id
        for (ch in s) {
            h = h xor ch.code
            h *= 0x01000193
        }
        h = h xor 0x1f
        h *= 0x01000193
    }
    return "q${h.toUInt().toString(36)}"
}

private val done = LinkedHashMap<String, Long>()
private var primedForId = ""
private var primedFingerprint = ""

private fun evictIfNeeded() {
    while (done.size >= CAP) {
        val oldest = done.keys.firstOrNull() ?: break
        done.remove(oldest)
    }
}

fun interface ImagePrefetcher {
    fun prefetch(uri: String): Boolean
}

@Volatile private var injectedPrefetcher: ImagePrefetcher? = null

fun setImagePrefetcherForTests(fn: ImagePrefetcher?) {
    injectedPrefetcher = fn
}

fun setImagePrefetcher(fn: ImagePrefetcher?) {
    injectedPrefetcher = fn
}

private fun nativePrefetch(uri: String): Boolean = false

fun primeImagePrewarm(queue: List<Track>, activeIndex: Int, now: Long = NetworkRuntime.nowMs()) {
    val active = queue.getOrNull(activeIndex) ?: return
    val fingerprint = queueFingerprintOf(queue)
    if (active.id == primedForId && fingerprint == primedFingerprint) return
    val sameTrackNewQueue = active.id == primedForId && fingerprint != primedFingerprint
    primedForId = active.id
    primedFingerprint = fingerprint
    if (sameTrackNewQueue) done.clear()
    // Throttled; the cached kind gates this prime (A47 wiring also uses
    // the explicit force=true refresh at boot).
    kotlinx.coroutines.runBlocking { refreshNetworkKind(false) }
    val uris = imagePrefetchUris(queue, activeIndex, NetworkRuntime.dataSaverActive, currentNetworkKind())
    val prefetch = injectedPrefetcher ?: ImagePrefetcher { uri -> nativePrefetch(uri) }
    for (uri in uris) {
        val hit = done[uri]
        if (hit != null) {
            if (now - hit <= TTL_MS) continue
            done.remove(uri)
        }
        evictIfNeeded()
        done[uri] = now
        try {
            prefetch.prefetch(uri)
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("image.prewarm", t)
        }
    }
}

// ── network kind (FIX-B3) ─────────────────────────────────────────────

data class NetworkState(val type: String? = null, val isConnected: Boolean? = null)

@Volatile private var cachedNetworkKind: String = "unknown"
@Volatile private var injectedNetworkKind: String? = null
@Volatile private var networkModuleFailed = false
@Volatile private var lastRefreshAt: Long = 0L

/** Native network-state provider (the app wires ConnectivityManager). */
@Volatile var networkStateProvider: (suspend () -> NetworkState?)? = null

fun isNetworkModuleFailed(): Boolean = networkModuleFailed

fun currentNetworkKind(): String = injectedNetworkKind ?: cachedNetworkKind

suspend fun refreshNetworkKind(force: Boolean = false) {
    if (injectedNetworkKind != null) return
    val now = NetworkRuntime.nowMs()
    if (!force && now - lastRefreshAt < NET_REFRESH_MS) return
    lastRefreshAt = now
    val provider = networkStateProvider
    if (provider == null) {
        networkModuleFailed = true
        cachedNetworkKind = "unknown"
        return
    }
    try {
        val state = provider()
        val type = (state?.type ?: "").uppercase()
        cachedNetworkKind = when (type) {
            "WIFI" -> "wifi"
            "CELLULAR", "MOBILE" -> "cellular"
            "NONE" -> "none"
            else -> "unknown"
        }
    } catch (_: Throwable) {
        // transient — keep the last-known kind; next window retries
    }
}

fun imagePrewarmSize(): Int = done.size

fun setNetworkKindForTests(kind: String?) {
    injectedNetworkKind = kind
}

fun resetImagePrewarmForTests() {
    done.clear()
    primedForId = ""
    primedFingerprint = ""
    injectedPrefetcher = null
    injectedNetworkKind = null
    cachedNetworkKind = "unknown"
    networkModuleFailed = false
    lastRefreshAt = 0L
    networkStateProvider = null
}
