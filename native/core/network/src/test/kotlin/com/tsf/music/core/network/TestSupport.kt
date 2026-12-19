package com.tsf.music.core.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.net.URLDecoder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import java.util.Base64

/**
 * Shared fixtures for the provider lock tests. Everything here is pure
 * JVM — no Android, no network. The fetch seam is always injected.
 */

internal fun queryParams(url: String): Map<String, String> {
    val idx = url.indexOf('?')
    if (idx < 0) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (pair in url.substring(idx + 1).split('&')) {
        if (pair.isEmpty()) continue
        val eq = pair.indexOf('=')
        val k = if (eq < 0) pair else pair.substring(0, eq)
        val v = if (eq < 0) "" else pair.substring(eq + 1)
        out[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
    }
    return out
}

internal fun jsonObj(s: String): JsonObject = Json.parseToJsonElement(s) as JsonObject

internal fun jsonValue(s: String) = Json.parseToJsonElement(s)

/** DES-ECB/PKCS5 encrypt with the shipped fixed key (test-only fixture maker). */
internal fun desEncrypt(url: String): String {
    val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec("38346591".toByteArray(Charsets.UTF_8), "DES"))
    return Base64.getEncoder().encodeToString(cipher.doFinal(url.toByteArray(Charsets.UTF_8)))
}

/**
 * A JioSaavn song row shaped exactly like `search.getResults` / album
 * payloads: id + encrypted_media_url are required by `mapSaavnSong`.
 */
internal fun saavnSongJson(
    id: String,
    title: String,
    artist: String = "Artist",
    enc: String = "enc-$id",
    explicit: Boolean = false,
    playCount: Long? = null,
    albumId: String? = null,
    album: String? = null,
    has320: Boolean = false,
    artistId: String? = null,
    duration: Int = 200,
): String {
    val artistMap = """{"primary_artists":[{"name":${jsonStr(artist)}${artistId?.let { ",\"id\":${jsonStr(it)}" } ?: ""}}]}"""
    val more = buildString {
        append("\"artistMap\":").append(artistMap)
        append(",\"320kbps\":").append(if (has320) "\"true\"" else "\"false\"")
        if (albumId != null) append(",\"album_id\":").append(jsonStr(albumId))
        if (album != null) append(",\"album\":").append(jsonStr(album))
        if (playCount != null) append(",\"play_count\":").append(playCount)
    }
    return """{"id":${jsonStr(id)},"title":${jsonStr(title)},"image":"https://cdn/150x150.jpg",
        "encrypted_media_url":${jsonStr(enc)},"explicit_content":${jsonStr(if (explicit) "1" else "0")},
        "duration":"$duration","play_count":${playCount ?: 0},"more_info":{$more}}"""
}

internal fun saavnResultsBody(vararg rows: String): String =
    """{"results":[${rows.joinToString(",")}]}"""

internal fun jsonStr(s: String): String {
    val sb = StringBuilder("\"")
    for (c in s) {
        when (c) {
            '\\' -> sb.append("\\\\")
            '"' -> sb.append("\\\"")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
    }
    sb.append("\"")
    return sb.toString()
}

/**
 * A YouTube Music list row (`musicResponsiveListItemRenderer`). Subtitle
 * is the raw `•`-joined string, e.g. "Song • Arijit Singh • 3:45".
 */
internal fun ytRowJson(videoId: String, title: String, subtitle: String): String =
    """{"musicResponsiveListItemRenderer":{"flexColumns":[
        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":${jsonStr(title)},
          "navigationEndpoint":{"watchEndpoint":{"videoId":${jsonStr(videoId)}}}}]}}},
        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":${jsonStr(subtitle)}}]}}}
    ]}}"""

/** Wrap rows in a musicShelfRenderer (+ optional continuation token). */
internal fun ytShelfBody(rows: List<String>, continuation: String? = null): String {
    val cont = if (continuation != null) {
        ""","continuations":[{"nextContinuationData":{"continuation":${jsonStr(continuation)}}}]"""
    } else ""
    return """{"contents":{"musicShelfRenderer":{"contents":[${rows.joinToString(",")}]$cont}}}"""
}

/** Player payload for one client: playability status + optional direct formats. */
internal fun ytPlayerBody(
    status: String,
    reason: String? = null,
    audioUrl: String? = null,
    itag: Int = 140,
): String {
    val reasonPart = if (reason != null) ""","reason":${jsonStr(reason)}""" else ""
    val formats = if (audioUrl != null) {
        ""","streamingData":{"adaptiveFormats":[{"mimeType":"audio/mp4;codecs=mp4a.40.2","itag":$itag,
            "bitrate":128000,"url":${jsonStr(audioUrl)}}]}"""
    } else ""
    return """{"playabilityStatus":{"status":${jsonStr(status)}$reasonPart}$formats}"""
}

internal fun clientNameOf(init: FetchInit): String {
    val body = init.body ?: return ""
    val parsed = try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (_: Throwable) {
        null
    } ?: return ""
    return parsed.obj("context")?.obj("client")?.str("clientName") ?: ""
}

internal fun videoIdOf(init: FetchInit): String {
    val body = init.body ?: return ""
    val parsed = try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (_: Throwable) {
        null
    } ?: return ""
    return parsed.str("videoId") ?: ""
}
