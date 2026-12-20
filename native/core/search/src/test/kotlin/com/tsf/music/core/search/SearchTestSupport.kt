package com.tsf.music.core.search

import java.net.URLDecoder

/**
 * Pure-JVM fixtures for the :core:search lock tests. Every provider
 * request is served by the injected NetworkRuntime.fetchImpl seam.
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

internal fun saavnSongJson(
    id: String,
    title: String,
    artist: String = "Artist",
    explicit: Boolean = false,
    playCount: Long? = null,
    albumId: String? = null,
    album: String? = null,
    has320: Boolean = false,
    hasLyrics: Boolean = false,
    lyricsSnippet: String? = null,
    year: String? = null,
    duration: Int = 200,
): String {
    val artistMap = """{"primary_artists":[{"name":${jsonStr(artist)}}]}"""
    val more = buildString {
        append("\"artistMap\":").append(artistMap)
        append(",\"320kbps\":").append(if (has320) "\"true\"" else "\"false\"")
        if (albumId != null) append(",\"album_id\":").append(jsonStr(albumId))
        if (album != null) append(",\"album\":").append(jsonStr(album))
        if (playCount != null) append(",\"play_count\":").append(playCount)
        if (hasLyrics) append(",\"has_lyrics\":\"true\"")
        if (lyricsSnippet != null) append(",\"lyrics_snippet\":").append(jsonStr(lyricsSnippet))
        if (year != null) append(",\"year\":").append(jsonStr(year))
    }
    return """{"id":${jsonStr(id)},"title":${jsonStr(title)},"image":"https://cdn/150x150.jpg",
        "encrypted_media_url":${jsonStr("enc-$id")},"explicit_content":${jsonStr(if (explicit) "1" else "0")},
        "duration":"$duration","play_count":${playCount ?: 0},"more_info":{$more}}"""
}

internal fun saavnResultsBody(vararg rows: String): String =
    """{"results":[${rows.joinToString(",")}]}"""

internal fun ytRowJson(videoId: String, title: String, subtitle: String): String =
    """{"musicResponsiveListItemRenderer":{"flexColumns":[
        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":${jsonStr(title)},
          "navigationEndpoint":{"watchEndpoint":{"videoId":${jsonStr(videoId)}}}}]}}},
        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":${jsonStr(subtitle)}}]}}}
    ]}}"""

internal fun ytShelfBody(rows: List<String>, continuation: String? = null): String {
    val cont = if (continuation != null) {
        ""","continuations":[{"nextContinuationData":{"continuation":${jsonStr(continuation)}}}]"""
    } else ""
    return """{"contents":{"musicShelfRenderer":{"contents":[${rows.joinToString(",")}]$cont}}}"""
}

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
