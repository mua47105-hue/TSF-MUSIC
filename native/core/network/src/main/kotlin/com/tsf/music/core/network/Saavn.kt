package com.tsf.music.core.network

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.recordingKey
import com.tsf.music.core.model.reconcileRecordings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import java.net.URLEncoder

/**
 * JioSaavn provider — exact port of `src/api/saavn.ts` (v5.3.0).
 */

private const val SAAVN_API_DEFAULT = "https://www.jiosaavn.com/api.php"
private val DES_KEY = "38346591".toByteArray(Charsets.UTF_8)
private const val BROWSER_UA =
    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

/** Ordered param map preserving insertion (defaults first, then params). */
private fun queryString(params: Map<String, String>): String {
    val base = linkedMapOf(
        "_format" to "json",
        "_marker" to "0",
        "api_version" to "4",
        "ctx" to "web6dot0",
    )
    base.putAll(params)
    return base.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
}

fun saavnBase(): String = if (NetworkRuntime.saavnApi == SAAVN_API_DEFAULT) NetworkRuntime.saavnApi else NetworkRuntime.saavnApi

suspend fun saavnGet(
    params: Map<String, String>,
    signal: AbortSignal? = null,
): JsonElement {
    val url = "${NetworkRuntime.saavnApi}?${queryString(params)}"
    val res = fetchWithTimeout(
        url,
        FetchInit(
            method = "GET",
            headers = mapOf("User-Agent" to BROWSER_UA, "Accept" to "application/json, text/plain, */*"),
            signal = signal,
        ),
    )
    if (!res.ok) throw FetchException("saavn ${res.status}")
    val text = res.body
    val start = text.indexOf('{')
    val arr = text.indexOf('[')
    val from = when {
        start == -1 -> arr
        arr == -1 -> start
        else -> minOf(start, arr)
    }
    if (from == -1) throw FetchException("saavn: no json")
    try {
        return Json.parseToJsonElement(text.substring(from))
    } catch (e: Throwable) {
        if (e is CancellationException) throw e
        throw FetchException("saavn: invalid json")
    }
}

/** DES-ECB decrypt (PKCS7 padding) — null on error / non-http result. */
fun decryptMediaUrl(encrypted: String?): String? {
    if (encrypted.isNullOrEmpty()) return null
    return try {
        val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(DES_KEY, "DES"))
        val bytes = cipher.doFinal(java.util.Base64.getDecoder().decode(encrypted))
        val url = String(bytes, Charsets.UTF_8)
        if (url.startsWith("http")) url else null
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        null
    }
}

private fun dataSaverActive(): Boolean = NetworkRuntime.dataSaverActive

fun resolveStreamUrl(track: Track): String? {
    if (!track.localUri.isNullOrEmpty()) return track.localUri
    val base = decryptMediaUrl(track.encryptedUrl) ?: track.previewUrl ?: return null
    if (dataSaverActive()) return base
    if (track.has320 == false) return base
    return base.replace("_96.mp4", "_320.mp4").replace("_160.mp4", "_320.mp4")
}

suspend fun refreshStreamUrl(track: Track): String? {
    val saavnId = track.saavnId ?: return null
    return try {
        val data = saavnGet(mapOf("__call" to "song.getDetails", "pids" to saavnId))
        val songs: List<JsonElement> = when {
            data is JsonObject && data["songs"] is JsonArray -> (data["songs"] as JsonArray).toList()
            data is JsonObject && data["songs"].isTruthyElement() -> listOf(data)
            data is JsonObject -> listOf(data)
            else -> emptyList()
        }
        val song = songs.firstOrNull() as? JsonObject ?: return null
        val moreInfo = song.obj("more_info") ?: song
        val enc = firstNonNull(
            moreInfo["encrypted_media_url"],
            song["encrypted_media_url"],
        )?.strOrNull()
        val fresh = decryptMediaUrl(enc) ?: return null
        val has320 = moreInfo.str("320kbps") == "true" || song.str("320kbps") == "true"
        if (!has320 || dataSaverActive()) fresh
        else fresh.replace("_96.mp4", "_320.mp4").replace("_160.mp4", "_320.mp4")
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        null
    }
}

private fun JsonElement?.isTruthyElement(): Boolean {
    if (this == null || this === JsonNull) return false
    val p = this as? JsonPrimitive ?: return false
    return when {
        p.isString -> p.content.isNotEmpty()
        else -> p.booleanOrNull ?: (p.content != "0" && p.content != "null")
    }
}

private fun firstNonNull(a: JsonElement?, b: JsonElement?): JsonElement? =
    if (a != null && a !== JsonNull) a else b

private fun art500(image: String?): String {
    if (image.isNullOrEmpty()) return ""
    return image
        .replace("150x150", "500x500")
        .replace("50x50", "500x500")
        .replace(Regex("^http:"), "https:")
}

private fun truthyExplicitJson(v: JsonElement?): Boolean = truthyExplicit(v)

fun mapSaavnSong(raw: JsonObject): Track? {
    val mi = raw.obj("more_info") ?: raw
    val id = firstNonNull(raw["id"], raw["id"]?.let { null })?.strOrNull() ?: mi.str("id")
    val rawId = raw["id"]?.strOrNull() ?: mi["id"]?.strOrNull()
    val enc = firstNonNull(mi["encrypted_media_url"], raw["encrypted_media_url"])?.strOrNull()
    if (rawId.isNullOrEmpty() || enc.isNullOrEmpty()) return null
    val artistMap = mi.obj("artistMap") ?: JsonObject(emptyMap())
    val primaryList = (artistMap["primary_artists"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
    val featuredList = (artistMap["featured_artists"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()

    val artistsFull = primaryList.mapNotNull { a ->
        val n = a["name"] as? JsonPrimitive
        if (n != null && n.isString) decodeEntities(n.content).takeIf { it.isNotEmpty() } else null
    }
    val primaryArtist = primaryList.firstOrNull()
    val artist = when {
        artistsFull.isNotEmpty() -> artistsFull.joinToString(", ")
        else -> {
            val primaryName = primaryArtist?.str("name")
            when {
                !primaryName.isNullOrEmpty() -> primaryName
                !mi.str("primary_artists").isNullOrEmpty() -> mi.str("primary_artists")!!
                !raw.str("subtitle").isNullOrEmpty() -> raw.str("subtitle")!!
                else -> "Unknown artist"
            }
        }
    }
    val featured = featuredList.mapNotNull { a ->
        val n = a["name"] as? JsonPrimitive
        if (n != null && n.isString) decodeEntities(n.content).takeIf { it.isNotEmpty() } else null
    }
    val hasLyrics = truthyExplicitJson(mi["has_lyrics"])
    val snippetRaw = mi["lyrics_snippet"]
    val snippet = if (snippetRaw is JsonPrimitive && snippetRaw.isString && snippetRaw.content.isNotEmpty()) {
        decodeEntities(snippetRaw.content)
    } else null
    val album = firstNonNull(mi["album"], raw["album"])?.strOrNull()
    val albumIdRaw = firstNonNull(mi["album_id"], raw["album_id"])?.strOrNull()
    val albumId = (albumIdRaw ?: "").takeIf { it.isNotEmpty() }
    val artistId = primaryArtist?.get("id")?.strOrNull()?.takeIf { it.isNotEmpty() }
    val artwork = art500(firstNonNull(mi["image"], raw["image"])?.strOrNull())
    val duration = (jsParseInt(firstNonNull(mi["duration"], raw["duration"])) ?: 0).toDouble()
    val explicit = truthyExplicitJson(firstNonNull(mi["explicit_content"], raw["explicit_content"]))
    val language = (firstNonNull(mi["language"], raw["language"])?.strOrNull() ?: "").lowercase().takeIf { it.isNotEmpty() }
    val year = (jsParseInt(firstNonNull(mi["year"], raw["year"])) ?: 0).takeIf { it != 0 }
    val playCount = (firstNonNull(raw["play_count"], mi["play_count"])?.doubleOrNullLenient() ?: 0.0)
        .toLong().takeIf { it != 0L }
    val releaseDateElement = firstNonNull(mi["release_date"], raw["release_date"])
    val releaseDate = releaseDateElement?.strictStringOrNull()
    val has320 = (mi.str("320kbps") == "true" || raw.str("320kbps") == "true").takeIf { it }

    return Track(
        id = "saavn-$rawId",
        title = decodeEntities(raw.str("title") ?: mi.str("title") ?: "Unknown"),
        artist = decodeEntities(artist),
        artwork = artwork,
        duration = duration,
        source = TrackSource.SAAVN,
        album = album,
        albumId = albumId,
        artistId = artistId,
        saavnId = rawId,
        encryptedUrl = enc,
        previewOnly = false,
        has320 = has320,
        language = language,
        year = year,
        artistsFull = artistsFull.takeIf { it.isNotEmpty() },
        featuredArtists = featured,
        hasLyrics = if (hasLyrics) true else null,
        lyricsSnippet = snippet,
        releaseDate = releaseDate,
        playCount = playCount,
        explicit = explicit,
    )
}

private fun mapSaavnElem(e: JsonElement): Track? = (e as? JsonObject)?.let(::mapSaavnSong)

suspend fun searchSaavn(
    query: String,
    limit: Int = 30,
    signal: AbortSignal? = null,
    page: Int = 1,
): List<Track> {
    val data = saavnGet(
        mapOf(
            "__call" to "search.getResults",
            "q" to query,
            "p" to page.toString(),
            "n" to limit.toString(),
        ),
        signal,
    )
    val results = ((data as? JsonObject)?.get("results") as? JsonArray)?.toList() ?: emptyList()
    return dedupeRecordings(results.mapNotNull(::mapSaavnElem))
}

/** Collapse duplicate ids + recording keys, then nested-credit reconcile. */
fun dedupeRecordings(tracks: List<Track>): List<Track> {
    val seenIds = HashSet<String>()
    val seenKeys = HashSet<String>()
    val keyPass = ArrayList<Track>()
    for (t in tracks) {
        if (!seenIds.add(t.id)) continue
        val key = recordingKey(t)
        if (!seenKeys.add(key)) continue
        keyPass.add(t)
    }
    return reconcileRecordings(keyPass)
}

fun mergeUniqueTracks(prev: List<Track>, next: List<Track>): List<Track> {
    val seen = prev.map { it.id }.toHashSet()
    val seenKeys = prev.map { recordingKey(it) }.toHashSet()
    val fresh = ArrayList<Track>()
    for (t in next) {
        if (seen.any { it == t.id }) continue
        val key = recordingKey(t)
        if (seenKeys.any { it == key }) continue
        seen.add(t.id)
        seenKeys.add(key)
        fresh.add(t)
    }
    if (fresh.isEmpty()) return prev
    return reconcileRecordings(prev + fresh)
}

fun searchHasMore(received: Int, fresh: Int): Boolean {
    if (received <= 0) return false
    return fresh >= Math.ceil(received / 4.0).toInt()
}

suspend fun getCharts(): List<Collection> {
    val data = saavnGet(mapOf("__call" to "content.getCharts"))
    if (data !is JsonArray) return emptyList()
    return data.toList().take(6).mapNotNull { e ->
        val c = e as? JsonObject ?: return@mapNotNull null
        val id = c["id"]?.strOrNull() ?: return@mapNotNull null
        val mi = c.obj("more_info")
        Collection(
            id = id,
            title = decodeEntities(c.str("title") ?: ""),
            artwork = art500(c["image"]?.strOrNull()),
            subtitle = mi?.str("firstname") ?: "JioSaavn Chart",
            trackCount = (c["count"]?.let { jsParseInt(it) }),
            kind = CollectionKind.CHART,
        )
    }
}

data class HomepageFeed(
    val newAlbums: List<Collection>,
    val featured: List<Collection>,
)

@Volatile private var feedMemo: HomepageFeed? = null

fun resetSaavnMemosForTests() {
    feedMemo = null
}

suspend fun getHomepageFeed(): HomepageFeed {
    feedMemo?.let { return it }
    val data = saavnGet(mapOf("__call" to "content.getHomepageData")) as? JsonObject
    fun mapAlbum(a: JsonObject): Collection {
        val mi = a.obj("more_info")
        val art = art500(a["image"]?.strOrNull())
        return Collection(
            id = a["id"]?.strOrNull() ?: "",
            title = decodeEntities(a.str("title") ?: ""),
            artwork = art,
            subtitle = a.str("subtitle") ?: mi?.str("music") ?: "Album",
            trackCount = mi?.get("song_count")?.let { jsParseInt(it) },
            kind = CollectionKind.ALBUM,
        )
    }
    fun mapPlaylist(p: JsonObject): Collection = Collection(
        id = p["listid"]?.strOrNull() ?: p["id"]?.strOrNull() ?: "",
        title = decodeEntities(p.str("title") ?: ""),
        artwork = art500(p["image"]?.strOrNull()),
        subtitle = p.str("subtitle") ?: "Playlist",
        trackCount = p["count"]?.let { jsParseInt(it) },
        kind = CollectionKind.CHART,
    )
    val newAlbums = ((data?.get("new_albums") as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList())
        .map(::mapAlbum).filter { it.id.isNotEmpty() && it.title.isNotEmpty() }
    val featured = ((data?.get("featured_playlists") as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList())
        .map(::mapPlaylist).filter { it.id.isNotEmpty() && it.title.isNotEmpty() }
    val feed = HomepageFeed(newAlbums, featured)
    feedMemo = feed
    return feed
}

suspend fun getCollectionTracks(collectionId: String): List<Track> {
    val data = saavnGet(mapOf("__call" to "playlist.getDetails", "listid" to collectionId))
    val list = ((data as? JsonObject)?.get("list") as? JsonArray)?.toList() ?: emptyList()
    return list.mapNotNull(::mapSaavnElem)
}

data class AlbumSearchRow(val id: String, val title: String, val music: String? = null)

suspend fun searchAlbumResults(
    query: String,
    limit: Int = 5,
    signal: AbortSignal? = null,
    page: Int = 1,
): List<AlbumSearchRow> {
    return try {
        val data = saavnGet(
            mapOf("__call" to "search.getAlbumResults", "q" to query, "p" to page.toString(), "n" to limit.toString()),
            signal,
        )
        val results = ((data as? JsonObject)?.get("results") as? JsonArray)?.toList() ?: emptyList()
        results.mapNotNull { e ->
            val r = e as? JsonObject ?: return@mapNotNull null
            val id = r["id"]?.strOrNull() ?: return@mapNotNull null
            AlbumSearchRow(id, r.str("title") ?: "", r["music"]?.strOrNull())
        }
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        emptyList()
    }
}

suspend fun searchAlbumCollections(
    query: String,
    page: Int,
    limit: Int = 20,
    signal: AbortSignal? = null,
): List<Collection> {
    return try {
        val data = saavnGet(
            mapOf("__call" to "search.getAlbumResults", "q" to query, "p" to page.toString(), "n" to limit.toString()),
            signal,
        )
        val results = ((data as? JsonObject)?.get("results") as? JsonArray)?.toList() ?: emptyList()
        results.mapNotNull { e ->
            val r = e as? JsonObject ?: return@mapNotNull null
            val id = r["id"]?.strOrNull() ?: return@mapNotNull null
            val title = r.str("title") ?: return@mapNotNull null
            Collection(
                id = id,
                title = decodeEntities(title),
                artwork = art500(r["image"]?.strOrNull() ?: ""),
                subtitle = r.str("subtitle")?.let { decodeEntities(it) } ?: "Album",
                trackCount = r["song_count"]?.let { NumberOrNull(it) },
                kind = CollectionKind.ALBUM,
            )
        }.filter { collectionIsClean(it) }
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        emptyList()
    }
}

private fun NumberOrNull(el: JsonElement): Int? {
    val d = el.doubleOrNullLenient() ?: return null
    return if (d == 0.0) null else d.toInt()
}

private val SAMPLE_TRAILER_RE = Regex("sample trailer", RegexOption.IGNORE_CASE)

suspend fun getAlbumTracks(albumId: String, title: String? = null): List<Track> {
    suspend fun usable(id: String): List<Track> {
        return try {
            val data = saavnGet(mapOf("__call" to "content.getAlbumDetails", "albumid" to id))
            val list: List<JsonElement> = when {
                data is JsonObject && data["list"] is JsonArray -> (data["list"] as JsonArray).toList()
                data is JsonObject && data["songs"] is JsonArray -> (data["songs"] as JsonArray).toList()
                else -> emptyList()
            }
            list.filter { it ->
                val t = (it as? JsonObject)?.str("title") ?: ""
                !SAMPLE_TRAILER_RE.containsMatchIn(t)
            }.mapNotNull { mapSaavnElem(it) }
        } catch (caught: Throwable) {
            if (caught is CancellationException) throw caught
            emptyList()
        }
    }

    val direct = usable(albumId)
    if (direct.isNotEmpty()) return dedupeRecordings(direct)

    if (!title.isNullOrBlank()) {
        val candidates = try {
            searchAlbumResults(title, 5)
        } catch (caught: Throwable) {
            if (caught is CancellationException) throw caught
            emptyList()
        }
        candidates.take(3).forEach { cand ->
            if (cand.id.isEmpty() || cand.id == albumId) return@forEach
            val alt = usable(cand.id)
            if (alt.isNotEmpty()) return dedupeRecordings(alt)
        }
        try {
            val data = saavnGet(
                mapOf("__call" to "search.getResults", "q" to title, "p" to "1", "n" to "30"),
            )
            val rows = ((data as? JsonObject)?.get("results") as? JsonArray)?.toList() ?: emptyList()
            val want = title.lowercase().replace(Regex("\\s+"), " ").trim()
            val matches = rows.mapNotNull { e ->
                val it = e as? JsonObject ?: return@mapNotNull null
                val mi = it.obj("more_info") ?: JsonObject(emptyMap())
                val albumIdValue = mi.str("album_id") ?: ""
                val albumName = collapseSpaces(mi.str("album") ?: it.str("album") ?: "")
                val matchesAlbum = albumIdValue == albumId ||
                    (albumName.isNotEmpty() && (albumName == want || want.startsWith(albumName) || albumName.startsWith(want)))
                if (!matchesAlbum) null else mapSaavnSong(it)
            }
            if (matches.isNotEmpty()) return dedupeRecordings(matches)
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            // Expand failure degrades to an honest empty pool, observably.
            NetworkRuntime.bestEffortFailure("saavn.artist.expand", t)
        }
    }
    return emptyList()
}

fun primaryArtistName(name: String): String =
    decodeEntities(name)
        .split(" feat")[0]
        .split(" ft.")[0]
        .split(",")[0]
        .trim()

private fun artistNameMatches(artistField: String, needle: String): Boolean {
    val a = artistField.lowercase()
    return a.contains(needle) || needle.contains(a.split(" feat")[0])
}

suspend fun getArtistTracks(artistName: String, limit: Int = 14): List<Track> {
    val wanted = primaryArtistName(artistName).ifEmpty { artistName.trim() }
    val tracks = searchSaavn(wanted, maxOf(20, limit * 2))
    val needle = wanted.lowercase().trim()
    val matched = tracks.filter { artistNameMatches(it.artist, needle) }
    val pool = if (matched.size >= 3) matched else tracks
    return SafetyFilter.filterClean(pool).take(limit)
}

data class ArtistCatalog(
    val tracks: List<Track>,
    val albums: List<Collection>,
    val artistId: String? = null,
    val expand: suspend () -> List<Track>,
)

suspend fun getArtistCatalog(rawName: String, limit: Int = 60): ArtistCatalog {
    val primary = primaryArtistName(rawName).ifEmpty { rawName.trim() }
    val needle = primary.lowercase().trim()
    fun norm(s: String): String = s.lowercase().replace(Regex("\\s+"), " ").trim()

    var seed: MutableList<Track> = ArrayList()
    var rawRows: List<JsonObject> = emptyList()
    try {
        val data = saavnGet(mapOf("__call" to "search.getResults", "q" to primary, "p" to "1", "n" to "40"))
        rawRows = ((data as? JsonObject)?.get("results") as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        seed = dedupeRecordings(rawRows.mapNotNull(::mapSaavnSong)).toMutableList()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        NetworkRuntime.bestEffortFailure("saavn.artistCatalog.seed", t)
    }
    var matched = seed.filter { artistNameMatches(it.artist, needle) }
    if (matched.isEmpty() && primary != rawName.trim()) {
        val alt = try {
            searchSaavn(rawName.trim(), 40)
        } catch (caught: Throwable) {
            if (caught is CancellationException) throw caught
            emptyList()
        }
        seed.addAll(alt)
        matched = alt.filter { artistNameMatches(it.artist, rawName.trim().lowercase()) }
    }
    var artistId: String? = null
    try {
        for (row in rawRows) {
            val am = row.obj("more_info")?.obj("artistMap") ?: JsonObject(emptyMap())
            val pools = listOf(am["primary_artists"], am["featured_artists"])
            for (pool in pools) {
                val arr = pool as? JsonArray ?: continue
                // TS `.find` semantics: only the FIRST name match in the pool is
                // considered; a hit without an id falls through to the next pool.
                val hit = arr.mapNotNull { it as? JsonObject }
                    .firstOrNull { a -> norm(a.str("name") ?: "") == norm(primary) }
                if (hit != null && !hit["id"]?.strOrNull().isNullOrEmpty()) {
                    artistId = hit["id"]?.strOrNull()
                    break
                }
            }
            if (artistId != null) break
        }
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        NetworkRuntime.bestEffortFailure("saavn.artistCatalog.idLookup", t)
    }

    if (artistId == null) {
        val pool = if (matched.size >= 3) matched else seed
        return ArtistCatalog(
            tracks = SafetyFilter.filterClean(pool).take(limit),
            albums = emptyList(),
            artistId = null,
            expand = { emptyList() },
        )
    }

    val page = try {
        saavnGet(mapOf("__call" to "artist.getArtistPageDetails", "artistId" to artistId)) as? JsonObject
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        null
    }
    val topRaw = (page?.get("topSongs") as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
    val topSongs = topRaw
        .filter { !SAMPLE_TRAILER_RE.containsMatchIn(it.str("title") ?: "") }
        .mapNotNull(::mapSaavnSong)

    val albRaw = (page?.get("topAlbums") as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
    val albums = albRaw.mapNotNull { a ->
        val id = a["id"]?.strOrNull() ?: ""
        val title = decodeEntities(a.str("title") ?: "")
        val mi = a.obj("more_info")
        Collection(
            id = id,
            title = title,
            artwork = art500(a["image"]?.strOrNull()),
            subtitle = a.str("subtitle")?.let { decodeEntities(it) } ?: "Album",
            trackCount = mi?.get("song_count")?.let { NumberOrNull(it) },
            kind = CollectionKind.ALBUM,
        )
    }.filter { it.id.isNotEmpty() && it.title.isNotEmpty() && collectionIsClean(it) }.take(12)

    val dp = (page?.get("dedicated_artist_playlist") as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
    val dedicatedIds = dp.mapNotNull { it["id"]?.strOrNull() }.filter { it.isNotEmpty() }.take(3)

    val quick = dedupeRecordings(SafetyFilter.filterClean(topSongs + matched))

    var expandCalled = false
    val expand: suspend () -> List<Track> = {
        if (expandCalled || dedicatedIds.isEmpty()) {
            emptyList()
        } else {
            expandCalled = true
            val lists = dedicatedIds.map { id ->
                try {
                    getCollectionTracks(id)
                } catch (caught: Throwable) {
                    if (caught is CancellationException) throw caught
                    emptyList()
                }
            }.flatten()
            val deep = dedupeRecordings(SafetyFilter.filterClean(topSongs + lists + matched))
            if (deep.size > quick.size) deep else emptyList()
        }
    }

    return ArtistCatalog(
        tracks = quick.take(limit),
        albums = albums,
        artistId = artistId,
        expand = expand,
    )
}

suspend fun getTrending(limit: Int = 14): List<Track> {
    val charts = try {
        getCharts()
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        emptyList()
    }
    for (chart in charts) {
        try {
            val tracks = getCollectionTracks(chart.id)
            val clean = dedupeRecordings(SafetyFilter.filterClean(tracks))
            if (clean.size >= 5) return clean.take(limit)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            NetworkRuntime.bestEffortFailure("saavn.trending.chart", t)
        }
    }
    return emptyList()
}

fun collectionIsClean(c: Collection): Boolean = SafetyFilter.collectionIsClean(c)

data class SuggRow(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val image: String? = null,
    val type: String,
)

data class AutocompleteBundle(
    val songs: List<SuggRow>,
    val albums: List<SuggRow>,
    val artists: List<SuggRow>,
    val playlists: List<SuggRow>,
    val topQuery: SuggRow? = null,
)

private fun mapSugg(rows: JsonElement?): List<SuggRow> {
    val obj = rows as? JsonObject ?: return emptyList()
    val list = (obj["data"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: return emptyList()
    return list.filter { !it.str("title").isNullOrEmpty() && !it.str("type").isNullOrEmpty() }
        .mapNotNull { r ->
            val id = r["id"]?.strOrNull() ?: ""
            if (id.isEmpty()) return@mapNotNull null
            val sub = r.str("subtitle")
            val img = r.str("image")
            SuggRow(
                id = id,
                title = decodeEntities(r.str("title") ?: ""),
                subtitle = sub?.let { decodeEntities(it) },
                image = img?.let { art500(it) },
                type = r.str("type") ?: "",
            )
        }
}

suspend fun getAutocomplete(query: String, signal: AbortSignal? = null): AutocompleteBundle {
    val data = saavnGet(mapOf("__call" to "autocomplete.get", "query" to query), signal) as? JsonObject
    val topQ = mapSugg(data?.get("topquery"))
    return AutocompleteBundle(
        songs = mapSugg(data?.get("songs")).take(6),
        albums = mapSugg(data?.get("albums")).take(4),
        artists = mapSugg(data?.get("artists")).take(4),
        playlists = mapSugg(data?.get("playlists")).take(4),
        topQuery = topQ.firstOrNull(),
    )
}

suspend fun getSongById(songId: String, signal: AbortSignal? = null): Track? {
    return try {
        val data = saavnGet(mapOf("__call" to "song.getDetails", "pids" to songId), signal)
        val songs: List<JsonElement> = when {
            data is JsonObject && data["songs"] is JsonArray -> (data["songs"] as JsonArray).toList()
            data is JsonObject -> listOf(data)
            else -> emptyList()
        }
        songs.firstOrNull()?.let { mapSaavnElem(it) }
    } catch (caught: Throwable) {
        if (caught is CancellationException) throw caught
        null
    }
}
