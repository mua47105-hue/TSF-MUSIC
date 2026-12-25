package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.NetworkRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Predictive stream-URL pre-warm + 64 kB range warm — exact port of
 * `src/player/prewarm.ts` (F1 / D32 / D33). Pure strategy + a runtime
 * store of single-use resolvers with TTL 30s and LRU cap 5. Range
 * warm: ONE `Range: bytes=0-65535` GET (body discarded) per parked URL
 * per 30s, WiFi AND no data-saver only, LRU cap 8.
 */

enum class NetworkKind(val wire: String) {
    WIFI("wifi"),
    CELLULAR("cellular"),
    NONE("none"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(raw: String?): NetworkKind = when (raw?.trim()?.lowercase()) {
            "wifi" -> WIFI
            "cellular", "mobile" -> CELLULAR
            "none" -> NONE
            else -> UNKNOWN
        }
    }
}

data class PrewarmResult(
    val url: String,
    val row: Track? = null,
)

fun interface PrewarmResolver {
    suspend fun resolve(track: Track): PrewarmResult?
}

fun interface RangeFetcher {
    suspend fun fetch(url: String, bytes: Int)
}

/**
 * Pure strategy: offline → []; dataSaver && non-WiFi → []; otherwise the
 * next PREWARM.ahead queue ids, deduped in order.
 */
fun prewarmStrategy(
    queue: List<Track>,
    currentIndex: Int,
    dataSaver: Boolean,
    networkType: NetworkKind,
): List<String> {
    if (networkType == NetworkKind.NONE) return emptyList()
    if (dataSaver && networkType != NetworkKind.WIFI) return emptyList()
    if (currentIndex < 0 || currentIndex >= queue.size) return emptyList()
    val out = ArrayList<String>()
    var i = currentIndex + 1
    while (i < queue.size && out.size < PrewarmTuning.AHEAD) {
        val t = queue[i]
        if (!out.contains(t.id)) out.add(t.id)
        i += 1
    }
    return out
}

private val BASE64_DES = Regex("^[A-Za-z0-9+/]+={0,2}$")

/** Mirrors resolveStreamUrl(track) != null without touching the network. */
fun saavnSyncResolvable(t: Track): Boolean {
    if (!t.localUri.isNullOrBlank()) return true
    if (!t.previewUrl.isNullOrBlank()) return true
    val enc = t.encryptedUrl?.trim() ?: return false
    if (enc.length < 8 || enc.length % 4 != 0) return false
    return BASE64_DES.matches(enc)
}

/** Whether a row is worth parking (downloaded never, YT always, saavn only URL-less). */
fun needsPrewarm(t: Track): Boolean {
    if (!t.localUri.isNullOrBlank()) return false
    if (t.source == TrackSource.YOUTUBE) return true
    if (t.source == TrackSource.SAAVN) return !saavnSyncResolvable(t)
    return false
}

data class RangeWarmOptions(
    val dataSaver: Boolean? = null,
    val networkType: NetworkKind? = null,
    val now: Long? = null,
)

/** Real default range fetcher: GET with Range header, body never read (off-main I/O). */
object HttpRangeFetcher : RangeFetcher {
    override suspend fun fetch(url: String, bytes: Int) {
        withContext(Dispatchers.IO) {
            val conn = URL(url).openConnection() as? HttpURLConnection
                ?: throw IllegalStateException("range prewarm requires an HTTP URL: $url")
            try {
                conn.requestMethod = "GET"
                conn.setRequestProperty("Range", "bytes=0-${bytes - 1}")
                conn.connectTimeout = 5_000
                conn.readTimeout = 5_000
                val code = conn.responseCode
                if (code !in 200..399) {
                    throw IllegalStateException("range prewarm HTTP $code for $url")
                }
            } finally {
                runCatching { conn.disconnect() }
            }
        }
    }
}

private data class ParkedEntry(
    val at: Long,
    val result: CompletableDeferred<PrewarmResult?>,
)

class PrewarmManager(
    private val defaultResolver: PrewarmResolver = PrewarmResolver { null },
    private val dataSaverActive: () -> Boolean = { false },
    private val networkKind: () -> NetworkKind = { NetworkKind.UNKNOWN },
    private val now: () -> Long = { System.currentTimeMillis() },
    private val rangeFetcher: RangeFetcher = HttpRangeFetcher,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private var resolver: PrewarmResolver = defaultResolver
    private var injectedRangeFetcher: RangeFetcher? = null
    private val store = LinkedHashMap<String, ParkedEntry>()
    private val rangeWarmed = LinkedHashMap<String, Long>()
    private var primedForId: String = ""

    fun setPrewarmResolver(fn: PrewarmResolver?) {
        resolver = fn ?: defaultResolver
    }

    fun setRangeFetcher(fn: RangeFetcher?) {
        injectedRangeFetcher = fn
    }

    fun prewarmSize(): Int = store.size

    fun rangeWarmSize(): Int = synchronized(rangeWarmed) { rangeWarmed.size }

    private fun evictIfNeeded() {
        while (store.size >= PrewarmTuning.CAP) {
            val oldest = store.keys.firstOrNull() ?: break
            store.remove(oldest)
        }
    }

    /**
     * Prime the upcoming rows. Idempotent per active id (a seek never
     * re-primes); reset on queue change. Fire-and-forget resolution.
     */
    fun primePrewarm(queue: List<Track>, activeIndex: Int) {
        val active = queue.getOrNull(activeIndex) ?: return
        if (active.id == primedForId) return
        primedForId = active.id
        val ids = prewarmStrategy(queue, activeIndex, dataSaverActive(), networkKind())
        for (id in ids) {
            if (store.containsKey(id)) continue
            val t = queue.firstOrNull { it.id == id } ?: continue
            if (!needsPrewarm(t)) continue
            evictIfNeeded()
            val deferred = CompletableDeferred<PrewarmResult?>()
            store[id] = ParkedEntry(now(), deferred)
            val chosenResolver = resolver
            scope.launch {
                val res = try {
                    chosenResolver.resolve(t)
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    NetworkRuntime.bestEffortFailure("audio.prewarm.resolve", t)
                    null
                }
                deferred.complete(res)
                val url = res?.url
                if (!url.isNullOrBlank()) rangePrewarmUrl(url)
            }
        }
    }

    /**
     * Single-use consume: removes the entry whether fresh or expired.
     * Null when absent, expired, or the resolver produced nothing.
     */
    suspend fun takePrewarmed(id: String, nowMs: Long = now()): PrewarmResult? {
        val e = store.remove(id) ?: return null
        if (nowMs - e.at > PrewarmTuning.TTL_MS) return null
        return e.result.await()
    }

    suspend fun consumePrewarm(t: Track, nowMs: Long = now()): PrewarmResult? =
        takePrewarmed(t.id, nowMs)

    /** Queue changed → parked URLs and the prime key are obsolete. */
    fun resetPrewarm() {
        store.clear()
        primedForId = ""
    }

    /** Reset all test seams + range-warm set. */
    fun resetPrewarmForTests() {
        resetPrewarm()
        resolver = defaultResolver
        injectedRangeFetcher = null
        synchronized(rangeWarmed) { rangeWarmed.clear() }
    }

    /**
     * Range-warm one resolved URL. Gate: offline never, data-saver
     * never, non-WiFi never (unknown is conservatively NOT WiFi).
     * Single-flight per URL per rangeTtlMs, LRU cap 8.
     */
    fun rangePrewarmUrl(url: String?, opts: RangeWarmOptions = RangeWarmOptions()): Boolean {
        if (url.isNullOrBlank()) return false
        val ds = opts.dataSaver ?: dataSaverActive()
        val net = opts.networkType ?: networkKind()
        val at = opts.now ?: now()
        if (net == NetworkKind.NONE) return false
        if (ds) return false
        if (net != NetworkKind.WIFI) return false
        synchronized(rangeWarmed) {
            val prev = rangeWarmed[url]
            if (prev != null && at - prev < PrewarmTuning.RANGE_TTL_MS) return false
            while (rangeWarmed.size >= PrewarmTuning.RANGE_CAP) {
                val oldest = rangeWarmed.keys.firstOrNull() ?: break
                rangeWarmed.remove(oldest)
            }
            rangeWarmed[url] = at
        }
        val fetcher = injectedRangeFetcher ?: rangeFetcher
        scope.launch {
            try {
                fetcher.fetch(url, PrewarmTuning.RANGE_BYTES)
            } catch (t: Throwable) {
                // #132: report the failed warm and release the single-flight
                // slot so a later tick can retry instead of waiting out TTL.
                synchronized(rangeWarmed) { rangeWarmed.remove(url) }
                rethrowCancellation(t)
                NetworkRuntime.bestEffortFailure("audio.rangePrewarm.fetch", t)
            }
        }
        return true
    }
}
