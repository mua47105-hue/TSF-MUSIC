package com.tsf.music.core.network

import com.tsf.music.core.model.Track
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.Executors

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

private val prefetchHttpClient: OkHttpClient by lazy { OkHttpClient.Builder().build() }

/**
 * Production image prefetch: a real GET that warms the connection and cache,
 * dropping the body without materializing it. Transport failures are observed
 * through [NetworkRuntime.bestEffortFailure] (G8) and never thrown into the
 * player. Tests inject [setImagePrefetcherForTests] instead of hitting network.
 */
private fun nativePrefetch(uri: String): Boolean {
    if (uri.isBlank()) return false
    return try {
        val request = Request.Builder().url(uri).get().build()
        prefetchHttpClient.newCall(request).execute().use { response -> response.isSuccessful }
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("image.prewarm.fetch", t)
        false
    }
}

/** Off-thread dispatcher so the player never blocks on network-state I/O (A47). */
private val networkRefreshExecutor by lazy {
    Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tsf-network-kind-refresh").apply { isDaemon = true }
    }
}

fun primeImagePrewarm(queue: List<Track>, activeIndex: Int, now: Long = NetworkRuntime.nowMs()) {
    val active = queue.getOrNull(activeIndex) ?: return
    val fingerprint = queueFingerprintOf(queue)
    if (active.id == primedForId && fingerprint == primedFingerprint) return
    val sameTrackNewQueue = active.id == primedForId && fingerprint != primedFingerprint
    primedForId = active.id
    primedFingerprint = fingerprint
    if (sameTrackNewQueue) done.clear()
    // Throttled; the cached kind gates this prime (A47 boot wiring calls the
    // explicit force=true refresh separately). Dispatch off the caller thread:
    // the player must never block on ConnectivityManager / provider I/O.
    if (networkStateProvider != null) {
        networkRefreshExecutor.execute {
            try {
                refreshNetworkKindNow(force = false)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                NetworkRuntime.bestEffortFailure("network.kind.refresh", t)
            }
        }
    }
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
            if (t is CancellationException) throw t
            NetworkRuntime.bestEffortFailure("image.prewarm", t)
        }
    }
}

// ── network kind (FIX-B3) ─────────────────────────────────────────────

data class NetworkState(val type: String? = null, val isConnected: Boolean? = null)

@Volatile private var cachedNetworkKind: String = "unknown"
@Volatile private var injectedNetworkKind: String? = null
@Volatile private var networkModuleFailed = false
private const val NO_REFRESH = Long.MIN_VALUE
@Volatile private var lastRefreshAt: Long = NO_REFRESH
private val networkKindLock = Any()

/** Native network-state provider (the app wires ConnectivityManager). */
@Volatile var networkStateProvider: (() -> NetworkState?)? = null

fun isNetworkModuleFailed(): Boolean = networkModuleFailed

/**
 * A47 — reads the current kind and re-probes the installed provider when the
 * 30s freshness window has elapsed, so every shipped gate observes
 * Wi-Fi/cellular/offline transitions instead of a frozen boot snapshot.
 * Without a provider (tests / uninitialised) it degrades to last-known /
 * "unknown" without fabricating Wi-Fi.
 */
fun currentNetworkKind(): String {
    if (injectedNetworkKind == null && networkStateProvider != null) {
        refreshNetworkKindNow(force = false)
    }
    return injectedNetworkKind ?: cachedNetworkKind
}

/**
 * A47 — non-suspend throttled/forced refresh shared by boot, connectivity
 * callbacks and the audio prewarm gates. Serialized so concurrent gates do
 * not double-probe or race the throttle; transient failures keep the
 * last-known kind and are reported through G8 bestEffortFailure.
 */
fun refreshNetworkKindNow(force: Boolean = false) {
    synchronized(networkKindLock) {
        if (injectedNetworkKind != null) return
        val now = NetworkRuntime.nowMs()
        if (!force && lastRefreshAt != NO_REFRESH && now - lastRefreshAt < NET_REFRESH_MS) return
        lastRefreshAt = now
        val provider = networkStateProvider
        if (provider == null) {
            networkModuleFailed = true
            cachedNetworkKind = "unknown"
            NetworkRuntime.bestEffortFailure(
                "network.kind.missing",
                IllegalStateException("network state provider is not installed"),
            )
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
            networkModuleFailed = false
        } catch (t: CancellationException) {
            throw t // cancellation is control flow, never a transient provider failure
        } catch (t: Throwable) {
            // transient — keep the last-known kind; next window retries. Reported
            // so the degradation is observable (G8) instead of silently swallowed.
            NetworkRuntime.bestEffortFailure("network.kind", t)
        }
    }
}

suspend fun refreshNetworkKind(force: Boolean = false) {
    refreshNetworkKindNow(force)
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
    lastRefreshAt = NO_REFRESH
    networkStateProvider = null
}
