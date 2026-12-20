package com.tsf.music.core.network

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder

/**
 * iTunes Search provider — exact port of `src/api/itunes.ts`.
 */

private fun qs(param: String): String = URLEncoder.encode(param, "UTF-8")

suspend fun searchItunes(
    query: String,
    limit: Int = 20,
    signal: AbortSignal? = null,
): List<Track> {
    val url = "${NetworkRuntime.itunesSearch}?term=${qs(query)}&media=music&limit=${qs(limit.toString())}"
    val res = fetchWithTimeout(
        url,
        FetchInit(method = "GET", signal = signal),
    )
    if (!res.ok) return emptyList()
    val root = (runCatchingCancellable { res.json() }.getOrNull() as? JsonObject) ?: return emptyList()
    val results = (root["results"] as? JsonArray) ?: return emptyList()
    return results.mapNotNull { e ->
        val r = e as? JsonObject ?: return@mapNotNull null
        val preview = r["previewUrl"]?.strOrNull()
        if (preview.isNullOrEmpty()) return@mapNotNull null
        val trackId = r["trackId"]?.strOrNull() ?: return@mapNotNull null
        Track(
            id = "itunes-$trackId",
            title = r.str("trackName") ?: "",
            artist = r.str("artistName") ?: "",
            album = r.str("collectionName"),
            artwork = (r.str("artworkUrl100") ?: "").replace("100x100bb", "600x600bb"),
            duration = 30.0,
            source = TrackSource.ITUNES,
            previewUrl = preview,
            previewOnly = true,
            genre = r.str("primaryGenreName")?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
}
