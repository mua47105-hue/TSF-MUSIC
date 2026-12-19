package com.tsf.music.core.network

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * JioSaavn catalog locks (A6, A13, A14) against the shipped
 * `src/api/saavn.ts` contracts. Every call is served by an injected
 * fetch router — no network, no mocks in production paths.
 */
class SaavnCatalogTest {

    @AfterEach
    fun tearDown() {
        NetworkRuntime.resetForTests()
        resetSaavnMemosForTests()
        clearArtistCachesForTests()
    }

    private fun saavnTrack(saavnId: String = "9") = Track(
        id = "saavn-$saavnId",
        title = "T",
        artist = "A",
        artwork = "",
        duration = 0.0,
        source = TrackSource.SAAVN,
        saavnId = saavnId,
    )

    @Test
    @DisplayName("A6: refreshStreamUrl song.getDetails -> re-decrypt -> re-upgrade; 320 gate; catch => null")
    fun a6RefreshStreamUrl() = runBlocking {
        val enc96 = desEncrypt("https://cdn.example.com/x_96.mp4")
        val urls = ArrayList<String>()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            urls.add(url)
            FetchResponse(
                200,
                """{"songs":[{"id":"9","more_info":{"encrypted_media_url":${jsonStr(enc96)},"320kbps":"true"}}]}""",
            )
        }
        // Re-decrypt + re-upgrade to 320 when the provider says it exists.
        assertEquals("https://cdn.example.com/x_320.mp4", refreshStreamUrl(saavnTrack()))
        assertEquals("song.getDetails", queryParams(urls.last())["__call"])
        assertEquals("9", queryParams(urls.last())["pids"])

        // Data saver keeps the native bitrate.
        NetworkRuntime.dataSaverActive = true
        assertEquals("https://cdn.example.com/x_96.mp4", refreshStreamUrl(saavnTrack()))
        NetworkRuntime.dataSaverActive = false

        // No 320 flag => keep native bitrate.
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ ->
            FetchResponse(200, """{"songs":[{"id":"9","more_info":{"encrypted_media_url":${jsonStr(enc96)}}}]}""")
        }
        assertEquals("https://cdn.example.com/x_96.mp4", refreshStreamUrl(saavnTrack()))

        // No saavnId => null without opening a request.
        var calls = 0
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> calls += 1; FetchResponse(200, "{}") }
        assertNull(refreshStreamUrl(saavnTrack().copy(saavnId = null)))
        assertEquals(0, calls)

        // Provider failure / junk body => null (never a parse crash).
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(500, "nope") }
        assertNull(refreshStreamUrl(saavnTrack()))
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "<html>no json</html>") }
        assertNull(refreshStreamUrl(saavnTrack()))
    }

    @Test
    @DisplayName("A13: getAlbumTracks 3-step never-throw ladder filters sample trailers and dedupes")
    fun a13AlbumLadder() = runBlocking {
        val calls = ArrayList<String>()
        var albumBodies = mapOf(
            "a1" to """{"list":[
                ${saavnSongJson("1", "One")},
                ${saavnSongJson("1", "One")},
                ${saavnSongJson("2", "This is a sample trailer - testing")},
                ${saavnSongJson("3", "Three")}
            ]}""",
        )
        var albumSearchBody = """{"results":[]}"""
        var songSearchBody = """{"results":[]}"""
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            val p = queryParams(url)
            val call = p["__call"] ?: ""
            calls.add("$call:${p["albumid"] ?: p["q"] ?: ""}")
            when (call) {
                "content.getAlbumDetails" -> FetchResponse(200, albumBodies[p["albumid"]] ?: """{"list":[]}""")
                "search.getAlbumResults" -> FetchResponse(200, albumSearchBody)
                "search.getResults" -> FetchResponse(200, songSearchBody)
                else -> FetchResponse(200, "{}")
            }
        }

        // Step 1: direct album details (trailer filtered, duplicate id collapsed).
        val direct = getAlbumTracks("a1")
        assertEquals(listOf("saavn-1", "saavn-3"), direct.map { it.id })

        // Step 2: stub id -> real album candidate by title (skip the stub itself).
        albumBodies = mapOf(
            "a2" to """{"list":[${saavnSongJson("21", "Real Row")}]}""",
        )
        albumSearchBody = """{"results":[{"id":"a1","title":"Stub"},{"id":"a2","title":"Stub"}]}"""
        val viaCandidate = getAlbumTracks("a1", "Stub Album")
        assertEquals(listOf("saavn-21"), viaCandidate.map { it.id })

        // Step 3: song search rows matching album_id OR the normalized album name.
        albumSearchBody = """{"results":[]}"""
        songSearchBody = saavnResultsBody(
            saavnSongJson("31", "By Id", albumId = "a1"),
            saavnSongJson("32", "By Name", album = "Stub  Album"),
            saavnSongJson("33", "Other", album = "Unrelated"),
            saavnSongJson("31", "By Id", albumId = "a1"),
        )
        val viaSearch = getAlbumTracks("a1", "Stub Album")
        assertEquals(listOf("saavn-31", "saavn-32"), viaSearch.map { it.id })

        // Never throws: a dead provider degrades to an honest empty list.
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> throw FetchException("offline") }
        assertEquals(emptyList<Track>(), getAlbumTracks("a1", "Stub Album"))
    }

    @Test
    @DisplayName("A14: artist catalog search n=40, matched>=3 pool, 12 albums, 3 playlists, expand one-shot grow-only")
    fun a14ArtistCatalog() = runBlocking {
        val seedRows = listOf(
            saavnSongJson("s1", "Hit One", artist = "Pritam", artistId = "artist-1", playCount = 100),
            saavnSongJson("s2", "Hit Two", artist = "Pritam, Arijit", playCount = 50),
            saavnSongJson("s3", "Other", artist = "Someone Else"),
        )
        val albums = (1..14).joinToString(",") { i ->
            """{"id":"a$i","title":"Album $i","image":"https://cdn/150x150.jpg","subtitle":"Pritam","more_info":{"song_count":10}}"""
        }
        val pageBody = """{
            "topSongs":[
                ${saavnSongJson("t1", "Top Song", artist = "Pritam", playCount = 900)},
                ${saavnSongJson("t2", "This is a sample trailer - testing")}
            ],
            "topAlbums":[$albums],
            "dedicated_artist_playlist":[{"id":"p1"},{"id":"p2"},{"id":"p3"},{"id":"p4"}]
        }"""
        val playlistCalls = ArrayList<String>()
        var seedQuery = ""
        var seedN = ""
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            val p = queryParams(url)
            when (p["__call"]) {
                "search.getResults" -> {
                    if (p["q"] == "Pritam") {
                        seedQuery = p["q"] ?: ""
                        seedN = p["n"] ?: ""
                        FetchResponse(200, saavnResultsBody(*seedRows.toTypedArray()))
                    } else {
                        FetchResponse(200, """{"results":[]}""")
                    }
                }
                "artist.getArtistPageDetails" -> FetchResponse(200, pageBody)
                "playlist.getDetails" -> {
                    val id = p["listid"] ?: ""
                    playlistCalls.add(id)
                    val rows = when (id) {
                        "p1" -> listOf(saavnSongJson("t1", "Top Song", artist = "Pritam"))
                        "p2" -> listOf(
                            saavnSongJson("d1", "Deep One", artist = "Pritam"),
                            saavnSongJson("d2", "Deep Two", artist = "Pritam"),
                        )
                        "p3" -> listOf(saavnSongJson("d3", "Deep Three", artist = "Pritam"))
                        else -> listOf(saavnSongJson("d4", "Deep Four", artist = "Pritam"))
                    }
                    FetchResponse(200, """{"list":[${rows.joinToString(",")}]}""")
                }
                else -> FetchResponse(200, "{}")
            }
        }

        val catalog = getArtistCatalog("Pritam", 60)
        assertEquals("Pritam", seedQuery)
        assertEquals("40", seedN)
        assertEquals("artist-1", catalog.artistId)
        assertEquals(listOf("saavn-t1", "saavn-s1", "saavn-s2"), catalog.tracks.map { it.id })
        assertEquals(12, catalog.albums.size)
        assertEquals("a1", catalog.albums.first().id)

        val deep = catalog.expand()
        assertEquals(6, deep.size)
        assertEquals(listOf("saavn-t1", "saavn-d1", "saavn-d2", "saavn-d3", "saavn-s1", "saavn-s2"), deep.map { it.id })
        assertEquals(listOf("p1", "p2", "p3"), playlistCalls)
        // One-shot: the second expand never re-downloads (and returns []).
        assertEquals(emptyList<Track>(), catalog.expand())
        assertEquals(3, playlistCalls.size)
    }

    @Test
    @DisplayName("A14: no artistId => honest search fallback with clean matched/seed and empty albums")
    fun a14ArtistCatalogFallback() = runBlocking {
        val rows = listOf(
            saavnSongJson("s1", "One", artist = "Pritam"),
            saavnSongJson("s2", "Two", artist = "Pritam"),
            saavnSongJson("s3", "Three", artist = "Other"),
            saavnSongJson("s4", "Four", artist = "Other"),
            saavnSongJson("s5", "Five", artist = "Other"),
        )
        var pageCalls = 0
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            val p = queryParams(url)
            when (p["__call"]) {
                "search.getResults" -> FetchResponse(200, saavnResultsBody(*rows.toTypedArray()))
                "artist.getArtistPageDetails" -> {
                    pageCalls += 1
                    FetchResponse(200, "{}")
                }
                else -> FetchResponse(200, "{}")
            }
        }
        val catalog = getArtistCatalog("Pritam", 60)
        assertNull(catalog.artistId)
        // matched (2) is below the >=3 pool floor -> the clean seed (5) is used.
        assertEquals(5, catalog.tracks.size)
        assertTrue(catalog.albums.isEmpty())
        assertEquals(emptyList<Track>(), catalog.expand())
        assertEquals(0, pageCalls)
    }

    @Test
    @DisplayName("A14: expand never shrinks the quick list (returns [] when the deep pull adds nothing)")
    fun a14ExpandNeverShrinks() = runBlocking {
        val seed = listOf(
            saavnSongJson("s1", "Seed", artist = "Pritam", artistId = "artist-1"),
        )
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            val p = queryParams(url)
            when (p["__call"]) {
                "search.getResults" -> FetchResponse(200, saavnResultsBody(*seed.toTypedArray()))
                "artist.getArtistPageDetails" -> FetchResponse(
                    200,
                    """{"topSongs":[${saavnSongJson("t1", "Top", artist = "Pritam")}],
                        "topAlbums":[],"dedicated_artist_playlist":[{"id":"p1"}]}""",
                )
                "playlist.getDetails" -> FetchResponse(
                    200,
                    """{"list":[${saavnSongJson("t1", "Top", artist = "Pritam")}]}""",
                )
                else -> FetchResponse(200, "{}")
            }
        }
        val catalog = getArtistCatalog("Pritam", 60)
        assertEquals(listOf("saavn-t1", "saavn-s1"), catalog.tracks.map { it.id })
        assertEquals(emptyList<Track>(), catalog.expand())
        assertEquals(emptyList<Track>(), catalog.expand())
        assertNotNull(catalog.artistId)
        assertFalse(catalog.tracks.isEmpty())
    }
}
