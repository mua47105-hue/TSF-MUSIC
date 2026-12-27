package com.tsf.music.core.network

import com.tsf.music.core.model.BoundedLruMap
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.recordingKey
import com.tsf.music.core.model.reconcileRecordings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import org.mozilla.javascript.Context
import org.mozilla.javascript.Function
import org.mozilla.javascript.Scriptable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Supplemental YouTube source — exact port of `src/api/youtube.ts`.
 *
 * A21 kill switch, A22 verdict classes, A23 cooldown, A24 stream/cipher
 * cache, A25–A28 search + continuation, pickAudio, human count parsing.
 */

data class YtClient(
    val name: String,
    val clientName: String,
    val clientVersion: String,
    val apiKey: String,
    val userAgent: String,
    val extraContext: Map<String, JsonElement>? = null,
    val headers: Map<String, String>? = null,
    val needsPoToken: Boolean = false,
    val musicOrigin: Boolean = false,
)

private fun JsonPrimitive.toJson() = this

val YT_CLIENTS: List<YtClient> = listOf(
    YtClient(
        name = "VISIONOS",
        clientName = "VISIONOS",
        clientVersion = "1.04",
        apiKey = "",
        userAgent = "com.google.visionos.youtube/1.04(RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X; IN)",
        extraContext = linkedMapOf(
            "clientScreen" to JsonPrimitive("WATCH"),
            "deviceMake" to JsonPrimitive("Apple"),
            "deviceModel" to JsonPrimitive("RealityDevice17,1"),
            "osName" to JsonPrimitive("visionOS"),
            "osVersion" to JsonPrimitive("26.6.0.23O770"),
        ),
    ),
    YtClient(
        name = "WEB_REMIX",
        clientName = "WEB_REMIX",
        clientVersion = "1.20260707.12.00",
        apiKey = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30",
        userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0 Safari/537.36",
        needsPoToken = true,
        musicOrigin = true,
    ),
    YtClient(
        name = "ANDROID_VR",
        clientName = "ANDROID_VR",
        clientVersion = "1.65.10",
        apiKey = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
        userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
        extraContext = linkedMapOf(
            "deviceMake" to JsonPrimitive("Oculus"),
            "deviceModel" to JsonPrimitive("Quest 3"),
            "osName" to JsonPrimitive("Android"),
            "osVersion" to JsonPrimitive("12L"),
            "androidSdkVersion" to JsonPrimitive(32),
        ),
    ),
)

private const val GL = "IN"
private const val HL = "en"

@Volatile private var ytFetchImpl: FetchFn? = null

fun setYtFetch(fn: FetchFn?) {
    ytFetchImpl = fn
}

private fun ytFetch(): FetchFn = ytFetchImpl ?: effectiveFetch()

data class YtPoTokenPair(
    val visitorData: String,
    val webPot: String,
    val mintPlayerPot: suspend (videoId: String) -> String?,
)

@Volatile private var poTokenProvider: (suspend () -> YtPoTokenPair?)? = null

fun setPoTokenProvider(fn: (suspend () -> YtPoTokenPair?)?) {
    poTokenProvider = fn
}

// ── session ──

@Volatile private var sessionVisitorData: String? = null
@Volatile private var sessionVisitorAt: Long = 0L
private const val SESSION_TTL_MS = 3L * 60L * 60L * 1000L
private val netScope = CoroutineScope(Dispatchers.Default)
private val sessionLock = Any()
private var sessionInFlight: Deferred<String>? = null
/** Bumped on reset; a fetch started before reset must not repopulate the session. */
private var sessionGeneration: Long = 0L

private suspend fun ensureSession(): String {
    val now = NetworkRuntime.nowMs()
    val deferred: Deferred<String> = synchronized(sessionLock) {
        val current = sessionVisitorData
        if (!current.isNullOrEmpty() && now - sessionVisitorAt < SESSION_TTL_MS) return current
        sessionInFlight?.let { return@synchronized it }
        val generation = sessionGeneration
        netScope.async(start = CoroutineStart.LAZY) {
            var fetched = ""
            try {
                val body = buildJsonObject {
                    put(
                        "context",
                        buildJsonObject {
                            val client = linkedMapOf<String, JsonElement>()
                            client["clientName"] = JsonPrimitive(YT_CLIENTS[0].clientName)
                            client["clientVersion"] = JsonPrimitive(YT_CLIENTS[0].clientVersion)
                            client["hl"] = JsonPrimitive(HL)
                            client["gl"] = JsonPrimitive(GL)
                            YT_CLIENTS[0].extraContext?.forEach { (k, v) -> client[k] = v }
                            put("client", JsonObject(client))
                        },
                    )
                }
                val res = fetchWithTimeout(
                    "${NetworkRuntime.youtubeiBase}/visitor_id?prettyPrint=false",
                    FetchInit(
                        method = "POST",
                        headers = mapOf(
                            "Content-Type" to "application/json",
                            "User-Agent" to YT_CLIENTS[0].userAgent,
                            "X-Goog-Api-Format-Version" to "2",
                        ),
                        body = body.toString(),
                    ),
                    FetchWithTimeoutOptions(fetchImpl = ytFetch()),
                )
                val j = res.json() as? JsonObject
                val v = j?.obj("responseContext")?.str("visitorData") ?: ""
                if (v.isNotEmpty()) {
                    fetched = v
                    synchronized(sessionLock) {
                        if (sessionGeneration == generation) {
                            sessionVisitorData = v
                            sessionVisitorAt = now
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // Offline: proceed without a visitor; rungs handle it, but the
                // failure is reported rather than silently swallowed (G8).
                NetworkRuntime.bestEffortFailure("youtube.visitor", t)
            } finally {
                val self = coroutineContext[Job]
                synchronized(sessionLock) {
                    if (sessionInFlight === self) sessionInFlight = null
                }
            }
            fetched.ifEmpty { sessionVisitorData ?: "" }
        }.also { started ->
            sessionInFlight = started
            started.start()
        }
    }
    return deferred.await()
}

fun peekYtVisitorData(): String = sessionVisitorData ?: ""

fun resetYtSession() {
    synchronized(sessionLock) {
        sessionVisitorData = null
        sessionVisitorAt = 0L
        sessionGeneration += 1L
        sessionInFlight = null
    }
}

// ── kill switch ──

private const val SOFT_DISABLE_MS = 60L * 60L * 1000L
private const val FAILURE_LIMIT = 3
private var ytFailures = 0
private var ytDisabledUntil = 0L

fun ytAvailable(now: Long = NetworkRuntime.nowMs()): Boolean = now >= ytDisabledUntil

fun noteYtFailure(now: Long = NetworkRuntime.nowMs()) {
    ytFailures += 1
    if (ytFailures >= FAILURE_LIMIT) {
        ytDisabledUntil = now + SOFT_DISABLE_MS
        ytFailures = 0
    }
}

fun noteYtSuccess() {
    ytFailures = 0
    ytDisabledUntil = 0L
}

fun resetYtKillSwitch() {
    ytFailures = 0
    ytDisabledUntil = 0L
}

// ── innertube plumbing ──

data class PlayerAudio(
    val url: String,
    val itag: Int,
    val bitrate: Int,
    val mime: String,
    val expiresAt: Long,
)

private fun clientNameIndex(name: String): String = when (name) {
    "WEB" -> "1"
    "MWEB" -> "2"
    "ANDROID" -> "3"
    "IOS" -> "5"
    "TVHTML5" -> "7"
    "WEB_REMIX" -> "67"
    "ANDROID_VR" -> "28"
    "ANDROID_TESTSUITE" -> "30"
    "VISIONOS" -> "101"
    else -> "1"
}

private fun stringMapBody(body: Map<String, Any?>): MutableMap<String, JsonElement> {
    val out = LinkedHashMap<String, JsonElement>()
    for ((k, v) in body) {
        out[k] = when (v) {
            null -> JsonNull
            is JsonElement -> v
            is String -> JsonPrimitive(v)
            is Boolean -> JsonPrimitive(v)
            is Number -> JsonPrimitive(v)
            else -> JsonPrimitive(v.toString())
        }
    }
    return out
}

private suspend fun innertube(
    endpoint: String,
    client: YtClient,
    body: Map<String, Any?>,
    signal: AbortSignal? = null,
): JsonElement {
    val visitor = ensureSession()
    val clientMap = LinkedHashMap<String, JsonElement>()
    clientMap["clientName"] = JsonPrimitive(client.clientName)
    clientMap["clientVersion"] = JsonPrimitive(client.clientVersion)
    clientMap["hl"] = JsonPrimitive(HL)
    clientMap["gl"] = JsonPrimitive(GL)
    if (visitor.isNotEmpty()) clientMap["visitorData"] = JsonPrimitive(visitor)
    client.extraContext?.forEach { (k, v) -> clientMap[k] = v }
    val outBody = stringMapBody(body)
    if (client.needsPoToken) {
        val provider = poTokenProvider
        if (provider != null) {
            try {
                val pair = provider()
                if (pair != null) {
                    if (pair.visitorData.isNotEmpty()) clientMap["visitorData"] = JsonPrimitive(pair.visitorData)
                    val videoId = outBody["videoId"]?.strOrNull()
                    val playerPot: String? = if (!videoId.isNullOrEmpty()) {
                        try {
                            pair.mintPlayerPot(videoId)
                        } catch (caught: Throwable) {
                            if (caught is CancellationException) throw caught
                            null
                        }
                    } else null
                    val pot: String? = if (playerPot != null) playerPot else pair.webPot
                    if (!pot.isNullOrEmpty()) {
                        clientMap["poToken"] = JsonPrimitive(pot)
                        outBody["serviceIntegrityDimensions"] = buildJsonObject {
                            put("poToken", JsonPrimitive(pot))
                        }
                    }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                // PO-token attachment is best-effort; provider stays tokenless.
                NetworkRuntime.bestEffortFailure("youtube.poToken.attach", t)
            }
        }
    }
    val host = if (client.musicOrigin) NetworkRuntime.musicYoutubeiBase else NetworkRuntime.youtubeiBase
    val keyQ = if (client.apiKey.isNotEmpty()) "key=${client.apiKey}&" else ""
    val headers = linkedMapOf(
        "Content-Type" to "application/json",
        "User-Agent" to client.userAgent,
        "X-Goog-Api-Format-Version" to "2",
    )
    if (client.musicOrigin) {
        headers["Origin"] = "https://music.youtube.com"
        headers["Referer"] = "https://music.youtube.com/"
    }
    headers["X-YouTube-Client-Name"] = clientNameIndex(client.clientName)
    headers["X-YouTube-Client-Version"] = client.clientVersion
    client.headers?.forEach { (k, v) -> headers[k] = v }
    val payload = buildJsonObject {
        put("context", buildJsonObject { put("client", JsonObject(clientMap)) })
        for ((k, v) in outBody) put(k, v)
    }
    val res = fetchWithTimeout(
        "$host/$endpoint?${keyQ}prettyPrint=false",
        FetchInit(
            method = "POST",
            headers = headers,
            body = payload.toString(),
            signal = signal,
        ),
        FetchWithTimeoutOptions(fetchImpl = ytFetch()),
    )
    if (!res.ok) throw FetchException("yt ${client.name} http ${res.status}")
    return res.json()
}

// ── search parsing ──

const val SONGS_FILTER_PARAMS = "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D"

private val KIND_WORDS = setOf(
    "song", "video", "album", "single", "ep", "artist", "playlist",
    "episode", "podcast", "profile", "movie", "radio",
)
private val VIDEO_KIND_WORDS = setOf("video", "episode", "podcast", "movie", "radio")
private val DURATION_SEG_RE = Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$")
private val PLAYS_SEG_RE = Regex("views|plays", RegexOption.IGNORE_CASE)
private val WATCH_ID_RE = Regex("\"watchEndpoint\":\\{\"videoId\":\"([\\w-]{11})\"")
private val PLAYS_COUNT_RE = Regex("([\\d.]+)\\s*(lakh|crore|cr|k|m|b|l)?", RegexOption.IGNORE_CASE)
private val NUM_PREFIX_RE = Regex("^[+-]?(?:\\d+\\.?\\d*|\\.\\d+)")

fun parseDuration(text: String?): Int {
    if (text.isNullOrEmpty()) return 0
    val parts = text.split(":").map { p ->
        val m = Regex("^\\s*([+-]?\\d+)").find(p) ?: return 0
        m.groupValues[1].toIntOrNull() ?: return 0
    }
    return parts.fold(0) { acc, p -> acc * 60 + p }
}

fun parseHumanCount(text: String?): Long? {
    if (text.isNullOrEmpty()) return null
    val cleaned = text.replace(",", "")
    val m = PLAYS_COUNT_RE.find(cleaned) ?: return null
    val numStr = m.groupValues[1]
    if (numStr.isEmpty() || numStr == ".") return null
    val prefix = NUM_PREFIX_RE.find(numStr)?.value ?: return null
    val n = prefix.toDoubleOrNull() ?: return null
    if (!n.isFinite()) return null
    val unit = m.groupValues[2].lowercase()
    val mult = when (unit) {
        "k" -> 1e3
        "m" -> 1e6
        "b" -> 1e9
        "l", "lakh" -> 1e5
        "cr", "crore" -> 1e7
        else -> 1.0
    }
    // JS Math.round: floor(x + 0.5); Kotlin roundToLong is half-even for .5? use floor(x+0.5)
    return kotlin.math.floor(n * mult + 0.5).toLong()
}

private fun firstVideoId(item: JsonObject): String? {
    val text = item.toString()
    return WATCH_ID_RE.find(text)?.groupValues?.get(1)
}

private fun thumbFrom(renderer: JsonObject): String {
    val thumbs: JsonArray? =
        renderer.obj("thumbnail")?.obj("musicThumbnailRenderer")?.obj("thumbnail")?.get("thumbnails") as? JsonArray
            ?: renderer.obj("thumbnailRenderer")?.obj("musicThumbnailRenderer")?.obj("thumbnail")?.get("thumbnails") as? JsonArray
    val last = thumbs?.lastOrNull() as? JsonObject ?: return ""
    val url = last.str("url") ?: return ""
    return url.replace(Regex("^//"), "https://")
}

private fun flexRuns(r: JsonObject, col: Int): List<JsonObject> {
    val cols = r["flexColumns"] as? JsonArray ?: return emptyList()
    val colObj = cols.getOrNull(col) as? JsonObject ?: return emptyList()
    val renderer = colObj.obj("musicResponsiveListItemFlexColumnRenderer") ?: return emptyList()
    val runs = renderer.obj("text")?.get("runs") as? JsonArray ?: return emptyList()
    return runs.mapNotNull { it as? JsonObject }
}

fun toTrack(item: JsonObject): Track? {
    val r = item.obj("musicResponsiveListItemRenderer") ?: return null
    val runs0 = flexRuns(r, 0)
    val runs1 = flexRuns(r, 1)
    val title = runs0.firstOrNull()?.str("text") ?: return null
    val videoId = firstVideoId(r)
        ?: runs0.firstOrNull()?.obj("navigationEndpoint")?.obj("watchEndpoint")?.str("videoId")
        ?: return null
    val subtitle = runs1.joinToString("") { it.str("text") ?: "" }
    val segs = subtitle.split("•").map { it.trim() }
    val firstSeg = segs.firstOrNull() ?: ""
    val kindPrefixed = KIND_WORDS.contains(firstSeg.lowercase())
    val kindWord = if (kindPrefixed) firstSeg.lowercase() else ""
    val ytKind = if (VIDEO_KIND_WORDS.contains(kindWord)) "video" else "song"
    val artistSeg = if (kindPrefixed) segs.getOrNull(1) ?: "" else firstSeg
    val albumSeg = if (!kindPrefixed) segs.getOrNull(1) ?: "" else ""
    val durationSeg = segs.reversed().firstOrNull { DURATION_SEG_RE.matches(it) }
    val playsSeg = segs.firstOrNull { PLAYS_SEG_RE.containsMatchIn(it) }
    val artistsFull = if (artistSeg.isNotEmpty()) {
        artistSeg.split(Regex(",|&")).map { it.trim() }.filter { it.isNotEmpty() }
    } else null
    return Track(
        id = "yt-$videoId",
        title = title,
        artist = artistSeg.ifEmpty { "YouTube" },
        artwork = thumbFrom(r),
        duration = parseDuration(durationSeg).toDouble(),
        source = com.tsf.music.core.model.TrackSource.YOUTUBE,
        album = albumSeg.ifEmpty { null },
        artistsFull = artistsFull,
        previewOnly = false,
        playCount = playsSeg?.let { parseHumanCount(it) },
        youtubeId = videoId,
        ytKind = if (ytKind == "video") com.tsf.music.core.model.YtKind.VIDEO else com.tsf.music.core.model.YtKind.SONG,
    )
}

fun chipParamsFor(data: JsonElement?, labelRe: Regex): String? {
    if (data == null || data === JsonNull) return null
    return when (data) {
        is JsonArray -> {
            for (x in data) {
                val hit = chipParamsFor(x, labelRe)
                if (!hit.isNullOrEmpty()) return hit
            }
            null
        }
        is JsonObject -> {
            val chipCloud = data.obj("chipCloudRenderer")
            if (chipCloud != null) {
                val chips = chipCloud["chips"] as? JsonArray ?: return null
                for (c in chips) {
                    val cr = (c as? JsonObject)?.obj("chipCloudChipRenderer") ?: continue
                    val label = cr.obj("text")?.get("runs")?.let { it as? JsonArray }
                        ?.firstOrNull()?.let { it as? JsonObject }?.str("text") ?: ""
                    if (labelRe.containsMatchIn(label)) {
                        val params = cr.obj("navigationEndpoint")?.obj("searchEndpoint")?.str("params")
                        if (params != null) return params
                    }
                }
                return null
            }
            for ((k, v) in data) {
                if (k == "musicResponsiveListItemRenderer") continue
                val hit = chipParamsFor(v, labelRe)
                if (!hit.isNullOrEmpty()) return hit
            }
            null
        }
        else -> null
    }
}

data class SpellCorrections(val correctedTo: String? = null, val didYouMean: String? = null)

private fun runsText(e: JsonElement?): String {
    val obj = e as? JsonObject ?: return ""
    val runs = obj["runs"] as? JsonArray ?: return ""
    return runs.mapNotNull { (it as? JsonObject)?.str("text") }.joinToString("")
}

fun spellCorrections(data: JsonElement?): SpellCorrections {
    var correctedTo: String? = null
    var didYouMean: String? = null
    fun walk(node: JsonElement?) {
        when (node) {
            is JsonArray -> node.forEach(::walk)
            is JsonObject -> {
                node.obj("showingResultsForRenderer")?.let { r ->
                    val t = runsText(r["correctedQuery"])
                    if (t.isNotEmpty()) correctedTo = t
                }
                node.obj("didYouMeanRenderer")?.let { r ->
                    val t = runsText(r["correctedQuery"])
                    if (t.isNotEmpty()) didYouMean = t
                }
                for ((_, v) in node) walk(v)
            }
            else -> {}
        }
    }
    walk(data)
    return SpellCorrections(correctedTo, didYouMean)
}

fun songsContinuation(data: JsonElement?): String? {
    var token: String? = null
    fun walk(node: JsonElement?) {
        if (token != null) return
        when (node) {
            is JsonArray -> for (x in node) {
                walk(x)
                if (token != null) return
            }
            is JsonObject -> {
                val shelf = node.obj("musicShelfRenderer")
                if (shelf != null) {
                    val conts = shelf["continuations"] as? JsonArray
                    if (conts != null) {
                        for (c in conts) {
                            val t = (c as? JsonObject)?.obj("nextContinuationData")?.str("continuation")
                            if (!t.isNullOrEmpty()) {
                                token = t
                                return
                            }
                        }
                    }
                }
                for ((_, v) in node) {
                    walk(v)
                    if (token != null) return
                }
            }
            else -> {}
        }
    }
    walk(data)
    return token
}

fun collectRows(root: JsonElement?): List<JsonObject> {
    val rows = ArrayList<JsonObject>()
    fun walk(node: JsonElement?) {
        when (node) {
            is JsonArray -> node.forEach(::walk)
            is JsonObject -> {
                if (node["musicCardShelfRenderer"] != null && node["musicCardShelfRenderer"] !== JsonNull) return
                if (node["musicResponsiveListItemRenderer"] != null && node["musicResponsiveListItemRenderer"] !== JsonNull) {
                    rows.add(node)
                    return
                }
                for ((_, v) in node) walk(v)
            }
            else -> {}
        }
    }
    walk(root)
    return rows
}

data class YtAlbum(val title: String, val browseId: String? = null, val artist: String? = null)

data class YtParsed(val tracks: List<Track>, val albums: List<YtAlbum>)

fun parseSearchRows(data: JsonElement?): YtParsed {
    val tracks = ArrayList<Track>()
    val albums = ArrayList<YtAlbum>()
    val shelves = ((data as? JsonObject)?.obj("contents")?.obj("tabbedSearchResultsRenderer")
        ?.get("tabs") as? JsonArray)?.firstOrNull()?.let { it as? JsonObject }
        ?.obj("tabRenderer")?.obj("content")?.obj("sectionListRenderer")?.get("contents") as? JsonArray
    val rows: List<JsonObject> = if (shelves != null && shelves.isNotEmpty()) {
        shelves.flatMap { collectRows(it) }
    } else collectRows(data)
    for (row in rows) {
        toTrack(row)?.let { tracks.add(it) }
        val r = row.obj("musicResponsiveListItemRenderer") ?: continue
        val kind = (flexRuns(r, 1).firstOrNull()?.str("text") ?: "")
            .split("•").firstOrNull()?.trim()?.lowercase() ?: ""
        if (kind.startsWith("album") || kind.startsWith("single")) {
            val browse = r.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId")
            if (!browse.isNullOrEmpty()) {
                val title = flexRuns(r, 0).firstOrNull()?.str("text") ?: ""
                albums.add(YtAlbum(title = title, browseId = browse))
            }
        }
    }
    return YtParsed(tracks, albums)
}

data class YtSearchResult(
    val tracks: List<Track>,
    val albums: List<YtAlbum>,
    val latencyMs: Long,
    val continuation: String? = null,
    val correctedTo: String? = null,
    val didYouMean: String? = null,
)

data class YtMoreResult(
    val tracks: List<Track>,
    val continuation: String? = null,
    val latencyMs: Long,
    val error: Boolean? = null,
)

private suspend fun <T> probe(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (t: Throwable) {
    Result.failure(t)
}

suspend fun ytSearchMusic(
    query: String,
    limit: Int = 30,
    signal: AbortSignal? = null,
): YtSearchResult {
    val t0 = NetworkRuntime.nowMs()
    if (!ytAvailable()) return YtSearchResult(emptyList(), emptyList(), 0)
    val remix = YT_CLIENTS.first { it.name == "WEB_REMIX" }
    val (songsProbe, generalProbe) = coroutineScope {
        val a = async { probe { innertube("search", remix, mapOf("query" to query, "params" to SONGS_FILTER_PARAMS), signal) } }
        val b = async { probe { innertube("search", remix, mapOf("query" to query), signal) } }
        a.await() to b.await()
    }
    var songsData: JsonElement? = songsProbe.getOrNull()
    val generalData: JsonElement? = generalProbe.getOrNull()
    if (songsData == null && generalData == null) {
        return YtSearchResult(emptyList(), emptyList(), NetworkRuntime.nowMs() - t0)
    }
    var songsParsed = if (songsData != null) parseSearchRows(songsData) else YtParsed(emptyList(), emptyList())
    if ((songsData == null || songsParsed.tracks.isEmpty()) && generalData != null) {
        val chipParams = chipParamsFor(generalData, Regex("^songs$", RegexOption.IGNORE_CASE))
        if (chipParams != null && chipParams != SONGS_FILTER_PARAMS) {
            try {
                songsData = innertube("search", remix, mapOf("query" to query, "params" to chipParams), signal)
                songsParsed = parseSearchRows(songsData)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                NetworkRuntime.bestEffortFailure("youtube.songsChipRefetch", t)
            }
        }
    }
    val continuation = if (songsData != null) songsContinuation(songsData) else null
    val generalParsed = if (generalData != null) parseSearchRows(generalData) else YtParsed(emptyList(), emptyList())
    val corrections = if (generalData != null) spellCorrections(generalData) else SpellCorrections()

    val songs = songsParsed.tracks.filter { it.ytKind == com.tsf.music.core.model.YtKind.SONG }
    val generalSongs = generalParsed.tracks.filter {
        it.ytKind == com.tsf.music.core.model.YtKind.SONG && it.duration > 0 && it.duration <= 15 * 60
    }
    val videos = generalParsed.tracks.filter {
        it.ytKind != com.tsf.music.core.model.YtKind.SONG && it.duration > 0 && it.duration <= 15 * 60
    }
    val seenIds = HashSet<String>()
    val seenKeys = HashSet<String>()
    val merged = ArrayList<Track>()
    for (t in songs + generalSongs + videos) {
        val id = t.youtubeId!!
        if (!seenIds.add(id)) continue
        val key = recordingKey(t)
        if (!seenKeys.add(key)) continue
        merged.add(t)
    }
    val reconciled = reconcileRecordings(merged)
    val tracks = reconciled.take(limit)
    val keepContinuation = continuation != null &&
        (songsParsed.tracks.size >= 18 || merged.size >= minOf(limit, 20))
    return YtSearchResult(
        tracks = tracks,
        albums = generalParsed.albums.take(6),
        latencyMs = NetworkRuntime.nowMs() - t0,
        continuation = if (keepContinuation) continuation else null,
        correctedTo = corrections.correctedTo,
        didYouMean = corrections.didYouMean,
    )
}

suspend fun ytSearchMusicMore(
    continuation: String,
    limit: Int = 30,
    signal: AbortSignal? = null,
): YtMoreResult {
    val t0 = NetworkRuntime.nowMs()
    if (!ytAvailable()) return YtMoreResult(emptyList(), latencyMs = 0, error = true)
    val remix = YT_CLIENTS.first { it.name == "WEB_REMIX" }
    val data: JsonElement = try {
        innertube("search", remix, mapOf("continuation" to continuation), signal)
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("youtube.search.more", t)
        return YtMoreResult(emptyList(), latencyMs = NetworkRuntime.nowMs() - t0, error = true)
    }
    val parsed = parseSearchRows(data)
    val seenIds = HashSet<String>()
    val seenKeys = HashSet<String>()
    val tracks = ArrayList<Track>()
    for (t in parsed.tracks) {
        val id = t.youtubeId!!
        if (!seenIds.add(id)) continue
        val key = recordingKey(t)
        if (!seenKeys.add(key)) continue
        tracks.add(t)
    }
    val next = songsContinuation(data)
    return YtMoreResult(
        tracks = tracks.take(limit),
        continuation = next,
        latencyMs = NetworkRuntime.nowMs() - t0,
    )
}

// ── stream resolution ──

private val streamCache = BoundedLruMap<String, PlayerAudio>(100)

fun pickAudio(formats: List<JsonObject>): PlayerAudio? {
    val now = NetworkRuntime.nowMs()
    val audios = formats.mapNotNull { f ->
        val mimeType = f.str("mimeType")
        val url = f.str("url")
        if (mimeType == null || !mimeType.startsWith("audio/") || url == null) return@mapNotNull null
        val itag = f["itag"]?.doubleOrNullLenient()?.toInt() ?: 0
        val bitrate = f["bitrate"]?.doubleOrNullLenient()?.toInt() ?: 0
        PlayerAudio(
            url = url,
            itag = itag,
            bitrate = bitrate,
            mime = mimeType.split(";")[0],
            expiresAt = now + (5.5 * 60 * 60 * 1000).toLong(),
        )
    }
    if (audios.isEmpty()) return null
    audios.firstOrNull { it.itag == 140 }?.let { return it }
    audios.filter { it.mime == "audio/mp4" }.sortedByDescending { it.bitrate }.firstOrNull()?.let { return it }
    audios.filter { it.mime == "audio/webm" }.sortedByDescending { it.bitrate }.firstOrNull()?.let { return it }
    return audios.sortedByDescending { it.bitrate }.firstOrNull()
}

data class ResolveOutcome(
    val ok: Boolean,
    val reason: String? = null,
    val audio: PlayerAudio? = null,
    val trail: List<String>? = null,
)

private const val CLIENT_COOLDOWN_MS = 10L * 60L * 1000L
private data class ClientHealth(val cooldownUntil: Long, val lastStatus: String)
private val clientHealth = ConcurrentHashMap<String, ClientHealth>()
@Volatile private var lastTrail: List<String> = emptyList()

fun ytLastDiagnostics(): List<String> = lastTrail

private data class DecipherProgram(val jsPath: String, val body: String)

@Volatile private var decipherCache: DecipherProgram? = null

private fun balancedFrom(src: String, openIdx: Int): String? {
    var depth = 0
    var inStr = false
    var q = '\u0000'
    var esc = false
    var i = openIdx
    while (i < src.length) {
        val c = src[i]
        if (esc) {
            esc = false
            i += 1
            continue
        }
        if (c == '\\') {
            esc = true
            i += 1
            continue
        }
        if (inStr) {
            if (c == q) inStr = false
            i += 1
            continue
        }
        if (c == '\'' || c == '"') {
            inStr = true
            q = c
            i += 1
            continue
        }
        if (c == '{' || c == '[' || c == '(') depth += 1
        else if (c == '}' || c == ']' || c == ')') {
            depth -= 1
            if (depth == 0) return src.substring(openIdx, i + 1)
        }
        i += 1
    }
    return null
}

private fun compileCheck(body: String): Boolean {
    val cx = Context.enter()
    try {
        cx.optimizationLevel = -1
        val scope = cx.initStandardObjects()
        cx.evaluateString(scope, "(function(s){$body})", "tsf-decipher-check", 1, null)
        return true
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        return false
    } finally {
        Context.exit()
    }
}

private fun runDecipher(body: String, input: String): String {
    val cx = Context.enter()
    try {
        cx.optimizationLevel = -1
        val scope = cx.initStandardObjects()
        val fn = cx.evaluateString(scope, "(function(s){$body})", "tsf-decipher", 1, null) as Function
        val out = fn.call(cx, scope, scope as Scriptable, arrayOf<Any>(input))
        return Context.toString(out)
    } finally {
        Context.exit()
    }
}

private suspend fun getDecipherer(jsPath: String): suspend (String) -> String {
    val ram = decipherCache
    if (ram != null && ram.jsPath == jsPath) {
        return { s -> runDecipher(ram.body, s) }
    }
    val deps = NetworkRuntime.cipherCacheDeps
    if (deps != null) {
        try {
            val cached = loadCipherCache(deps, jsPath)
            if (cached != null) {
                if (compileCheck(cached.body)) {
                    val program = DecipherProgram(jsPath, cached.body)
                    decipherCache = program
                    return { s -> runDecipher(program.body, s) }
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            NetworkRuntime.bestEffortFailure("youtube.cipherCacheLoad", t)
        }
    }
    val res = fetchWithTimeout(
        "${NetworkRuntime.youtubeBase}$jsPath",
        FetchInit(),
        FetchWithTimeoutOptions(fetchImpl = ytFetch()),
    )
    if (!res.ok) throw FetchException("player js http ${res.status}")
    val js = res.body
    val fnMatch = Regex(
        "([\\w$]{1,8})\\s*=\\s*function\\(\\s*([\\w$]+)\\s*\\)\\s*\\{\\s*\\2\\s*=\\s*\\2\\.split\\(\\s*[\"']{2}\\s*\\)",
    ).find(js) ?: throw FetchException("decipher fn not found")
    val fnName = fnMatch.groupValues[1]
    val param = fnMatch.groupValues[2]
    val bodyStart = js.indexOf('{', fnMatch.range.first)
    val fnBody = (if (bodyStart >= 0) balancedFrom(js, bodyStart) else null)
        ?: throw FetchException("decipher fn body not found")
    val fullFn = js.substring(fnMatch.range.first, bodyStart + fnBody.length)
    var objSrc = ""
    val refRegex = Regex("([\\w$]+)\\.[\\w$]+\\s*\\(")
    outer@ for (ref in refRegex.findAll(fnBody)) {
        val objName = ref.groupValues[1]
        if (objName == param || objName == fnName) continue
        val declPatterns = listOf(
            "var $objName=",
            ",$objName=",
            ";$objName=",
            " $objName=",
            "let $objName=",
            "const $objName=",
        )
        for (pat in declPatterns) {
            val at = js.indexOf(pat)
            if (at >= 0) {
                val objOpen = js.indexOf('{', at + pat.length - 1)
                val objBody = if (objOpen >= 0) balancedFrom(js, objOpen) else null
                if (objBody != null) {
                    objSrc = "var $objName=$objBody;"
                    break@outer
                }
            }
        }
    }
    val body = "${objSrc}${fullFn}; return $fnName(s);"
    if (!compileCheck(body)) throw FetchException("decipher compile failed")
    val program = DecipherProgram(jsPath, body)
    decipherCache = program
    if (deps != null) {
        try {
            saveCipherCache(deps, jsPath, body)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            NetworkRuntime.bestEffortFailure("youtube.cipherCacheSave", t)
        }
    }
    return { s -> runDecipher(program.body, s) }
}

private suspend fun resolveCipherFormats(player: JsonObject): List<JsonObject> {
    val formats = (player.obj("streamingData")?.get("adaptiveFormats") as? JsonArray)
        ?.mapNotNull { it as? JsonObject } ?: emptyList()
    if (formats.any { !it.str("url").isNullOrEmpty() }) return formats
    val jsPath = player.obj("assets")?.str("js") ?: return formats
    return try {
        val decipher = getDecipherer(jsPath)
        formats.map { f ->
            val cipher = f.str("signatureCipher") ?: f.str("cipher")
            if (cipher.isNullOrEmpty() || !f.str("url").isNullOrEmpty()) return@map f
            val params = parseQueryString(cipher)
            val s = params["s"]
            val sp = params["sp"] ?: "signature"
            val base = params["url"]
            if (s.isNullOrEmpty() || base.isNullOrEmpty()) return@map f
            val out = LinkedHashMap<String, JsonElement>(f)
            out["url"] = JsonPrimitive("$base&$sp=${decipher(s)}")
            JsonObject(out)
        }
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        formats
    }
}

private fun parseQueryString(qs: String): Map<String, String> {
    val out = HashMap<String, String>()
    for (pair in qs.split("&")) {
        if (pair.isEmpty()) continue
        val idx = pair.indexOf('=')
        val rawK = if (idx >= 0) pair.substring(0, idx) else pair
        val rawV = if (idx >= 0) pair.substring(idx + 1) else ""
        val k = java.net.URLDecoder.decode(rawK, "UTF-8")
        val v = java.net.URLDecoder.decode(rawV, "UTF-8")
        out[k] = v
    }
    return out
}

suspend fun ytResolveStream(videoId: String, signal: AbortSignal? = null): ResolveOutcome {
    if (!ytAvailable()) return ResolveOutcome(false, reason = "disabled")
    val hit = streamCache.get(videoId)
    val now0 = NetworkRuntime.nowMs()
    if (hit != null && now0 < hit.expiresAt) {
        return ResolveOutcome(true, audio = hit)
    }
    if (hit != null) streamCache.delete(videoId)
    val trail = ArrayList<String>()
    trail.add("resolve $videoId @${isoUtcMillis(now0)}")
    lastTrail = trail
    val now = now0
    var wallCount = 0
    var videoVerdict = 0
    var threwCount = 0
    val cooldownStatuses = ArrayList<String>()
    val order = YT_CLIENTS.filter { c ->
        val h = clientHealth[c.name]
        if (h != null && now < h.cooldownUntil) {
            trail.add("${c.name}: SKIP (cooldown after ${h.lastStatus})")
            cooldownStatuses.add(h.lastStatus)
            false
        } else true
    }
    for (client in order) {
        try {
            val player = innertube(
                "player",
                client,
                mapOf("videoId" to videoId, "contentCheckOk" to true, "racyCheckOk" to true),
                signal,
            ) as? JsonObject ?: throw FetchException("player non-object")
            val playability = player.obj("playabilityStatus")
            val status = playability?.str("status")
            val reason = playability?.str("reason")
            trail.add(
                "${client.name}: ${status ?: "no-status"}" +
                    if (!reason.isNullOrEmpty()) " ($reason)" else "",
            )
            if (!status.isNullOrEmpty() && status != "OK") {
                if (status == "LOGIN_REQUIRED" || status == "UNPLAYABLE") {
                    clientHealth[client.name] = ClientHealth(now + CLIENT_COOLDOWN_MS, status)
                }
                if (status == "LOGIN_REQUIRED") wallCount += 1
                else videoVerdict += 1
                continue
            }
            val formatsRaw = (player.obj("streamingData")?.get("adaptiveFormats") as? JsonArray)
                ?.mapNotNull { it as? JsonObject } ?: emptyList()
            val formats = if (client.needsPoToken) resolveCipherFormats(player) else formatsRaw
            val audio = pickAudio(formats)
            if (audio == null) {
                trail.add("${client.name}: OK but 0 direct audio urls")
                videoVerdict += 1
                continue
            }
            trail.add("${client.name}: RESOLVED itag ${audio.itag} ${audio.mime} ${audio.bitrate}bps")
            streamCache.set(videoId, audio)
            noteYtSuccess()
            return ResolveOutcome(true, audio = audio, trail = trail.toList())
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            threwCount += 1
            val msg = e.message ?: e.toString()
            trail.add("${client.name}: threw ${msg.take(60)}")
        }
    }
    if (wallCount > 0 && videoVerdict == 0) {
        noteYtFailure()
        return ResolveOutcome(false, reason = "bot-walled", trail = trail.toList())
    }
    if (threwCount > 0 && wallCount == 0 && videoVerdict == 0) {
        noteYtFailure()
        return ResolveOutcome(false, reason = "network", trail = trail.toList())
    }
    if (order.isEmpty() && cooldownStatuses.isNotEmpty() && cooldownStatuses.all { it == "LOGIN_REQUIRED" }) {
        noteYtFailure()
        return ResolveOutcome(false, reason = "bot-walled", trail = trail.toList())
    }
    if (videoVerdict > 0 && wallCount == 0) {
        noteYtSuccess()
        return ResolveOutcome(false, reason = "no-audio", trail = trail.toList())
    }
    return ResolveOutcome(false, reason = "no-audio", trail = trail.toList())
}

suspend fun ytRefreshStream(track: Track): String? {
    val id = track.youtubeId ?: if (track.id.startsWith("yt-")) track.id.substring(3) else track.id
    if (id.isEmpty()) return null
    streamCache.delete(id)
    val out = try {
        ytResolveStream(id)
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        ResolveOutcome(false)
    }
    return if (out.ok) out.audio?.url else null
}

suspend fun ytStreamUrlForTrack(track: Track): String? {
    val id = track.youtubeId ?: if (track.id.startsWith("yt-")) track.id.substring(3) else track.id
    if (id.isEmpty()) return null
    val out = try {
        ytResolveStream(id)
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        ResolveOutcome(false)
    }
    return if (out.ok) out.audio?.url else null
}

fun clearYtCaches() {
    streamCache.clear()
    clientHealth.clear()
    decipherCache = null
    lastTrail = emptyList()
}

/**
 * #149: API-24-safe reproduction of `Instant.ofEpochMilli(ms).toString()`
 * (ISO-8601 UTC, 0 or 3 fractional millisecond digits) without java.time,
 * which is unavailable before API 26 unless core library desugaring is on.
 */
internal fun isoUtcMillis(epochMs: Long): String {
    val millis = ((epochMs % 1000L) + 1000L) % 1000L
    val seconds = (epochMs - millis) / 1000L
    val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
    fmt.timeZone = TimeZone.getTimeZone("UTC")
    val base = fmt.format(Date(seconds * 1000L))
    return if (millis == 0L) "${base}Z" else "$base.${millis.toString().padStart(3, '0')}Z"
}
