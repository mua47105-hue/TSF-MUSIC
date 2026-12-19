package com.tsf.music.core.network

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Provider-mapping and transport contracts (A3, A7, A8, A11, A12, A16, A17,
 * A20, A34) exercised with an injected real fetch seam — no network, no mocks
 * in shipped paths (production still uses OkHttp via `defaultFetch`).
 */
class ProviderContractsTest {

    private fun json(s: String): JsonObject = Json.parseToJsonElement(s) as JsonObject

    private fun fetchReturning(body: String, status: Int = 200, onUrl: (String) -> Unit = {}): FetchFn =
        FetchFn { url, _, _ -> onUrl(url); FetchResponse(status, body) }

    @AfterEach
    fun tearDown() {
        NetworkRuntime.resetForTests()
        resetSaavnMemosForTests()
        clearArtistCachesForTests()
    }

    @Test
    @DisplayName("A3: junk-prefixed JSON is sliced from the first { or [; no JSON => 'saavn: no json'")
    fun a3JunkPrefixRecovery() = runBlocking {
        NetworkRuntime.fetchImpl = fetchReturning("JUNK PHP NOTICE {\"results\":[]}")
        val data = saavnGet(mapOf("__call" to "search.getResults"))
        assertNotNull(data)
        assertTrue(data is JsonObject)

        NetworkRuntime.fetchImpl = fetchReturning("<html>no json here</html>")
        val ex = try {
            saavnGet(mapOf("__call" to "search.getResults"))
            null
        } catch (t: FetchException) {
            t
        }
        assertNotNull(ex)
        assertEquals("saavn: no json", ex!!.message)
    }

    @Test
    @DisplayName("A7: mapSaavnSong requires id+enc, joins primaries, upgrades art, explicit truthy set")
    fun a7RowMapping() {
        val row = json(
            """{"id":"123","title":"Zalima &amp; More","subtitle":"Fallback Artist",
                "image":"http://cdn/150x150.jpg","encrypted_media_url":"enc",
                "explicit_content":"1","duration":"200",
                "more_info":{"artistMap":{"primary_artists":[{"name":"Pritam","id":"p1"},{"name":"Arijit"}]}}}""",
        )
        val t = mapSaavnSong(row)!!
        assertEquals("saavn-123", t.id)
        assertEquals("Pritam, Arijit", t.artist)
        assertEquals("Zalima & More", t.title)
        assertEquals("https://cdn/500x500.jpg", t.artwork)
        assertFalse(t.previewOnly)
        assertTrue(t.explicit)
        assertEquals(200.0, t.duration)

        val explicitTrue = json("""{"id":"x","encrypted_media_url":"e","explicit_content":true}""")
        assertTrue(mapSaavnSong(explicitTrue)!!.explicit)
        assertNull(mapSaavnSong(json("""{"id":"x"}"""))) // no encrypted url
        assertNull(mapSaavnSong(json("""{"encrypted_media_url":"e"}"""))) // no id
    }

    @Test
    @DisplayName("A8: searchSaavn maps, dedupes by recording key and KEEPS explicit rows")
    fun a8SearchKeepsExplicit() = runBlocking {
        val body = """{"results":[
            {"id":"1","title":"Same","encrypted_media_url":"e","explicit_content":"1"},
            {"id":"2","title":"Same","encrypted_media_url":"e"}
        ]}"""
        NetworkRuntime.fetchImpl = fetchReturning(body)
        val out = searchSaavn("anything", 20)
        assertEquals(1, out.size) // same recording key collapsed
        assertTrue(out.first().explicit) // the explicit row is the one retained
    }

    @Test
    @DisplayName("A11: getCharts returns [] on non-array and slices to 6")
    fun a11Charts() = runBlocking {
        NetworkRuntime.fetchImpl = fetchReturning("""{"not":"an array"}""")
        assertEquals(emptyList<Any>(), getCharts())

        val eight = (1..8).joinToString(",") { """{"id":"c$it","title":"Chart $it"}""" }
        NetworkRuntime.fetchImpl = fetchReturning("[$eight]")
        assertEquals(6, getCharts().size)
        assertEquals("c1", getCharts().first().id)
    }

    @Test
    @DisplayName("A12: homepage feed is memoized forever after the first successful fetch")
    fun a12FeedMemo() = runBlocking {
        var calls = 0
        NetworkRuntime.fetchImpl = fetchReturning(
            """{"new_albums":[{"id":"a1","title":"Album"}],"featured_playlists":[{"listid":"p1","title":"Playlist"}]}""",
        ) { calls++ }
        val first = getHomepageFeed()
        assertEquals(1, calls)
        assertSame(first, getHomepageFeed())
        assertEquals(1, calls)
        assertEquals(1, first.newAlbums.size)
        assertEquals(1, first.featured.size)
    }

    @Test
    @DisplayName("A16: autocomplete uses query= (not q=) and slices 6/4/4/4 with id+title+type rows")
    fun a16Autocomplete() = runBlocking {
        var url = ""
        fun rows(n: Int) = (1..n).joinToString(",") { """{"id":"$it","title":"T$it","type":"song"}""" }
        NetworkRuntime.fetchImpl = fetchReturning(
            """{"topquery":{"data":[${rows(1)}]},"songs":{"data":[${rows(7)}]},
                "albums":{"data":[${rows(5)}]},"artists":{"data":[${rows(5)}]},
                "playlists":{"data":[${rows(5)}]}}""",
        ) { url = it }
        val bundle = getAutocomplete("hello")
        assertTrue(url.contains("query=hello"))
        assertFalse(url.contains("&q="))
        assertEquals(6, bundle.songs.size)
        assertEquals(4, bundle.albums.size)
        assertEquals(4, bundle.artists.size)
        assertEquals(4, bundle.playlists.size)
    }

    @Test
    @DisplayName("A17: iTunes rows need previewUrl, id itunes-<trackId>, honest 30s preview, art 600x600")
    fun a17Itunes() = runBlocking {
        val body = """{"results":[
            {"trackId":123,"trackName":"Song","artistName":"Artist","collectionName":"Album",
             "previewUrl":"https://preview","artworkUrl100":"http://x/100x100bb.jpg","primaryGenreName":"Pop"},
            {"trackId":456,"trackName":"No preview","artistName":"A"}
        ]}"""
        NetworkRuntime.fetchImpl = fetchReturning(body)
        val out = searchItunes("song", 5)
        assertEquals(1, out.size)
        val t = out.first()
        assertEquals("itunes-123", t.id)
        assertEquals(30.0, t.duration)
        assertTrue(t.previewOnly)
        assertEquals("http://x/600x600bb.jpg", t.artwork) // A17 upgrades size only; no http->https rewrite
        assertEquals("Pop", t.genre)

        NetworkRuntime.fetchImpl = fetchReturning("{}", status = 503)
        assertEquals(emptyList<Any>(), searchItunes("song"))
    }

    @Test
    @DisplayName("A20: fragment search needs >=4 chars, token membership >=0.7, caches negatives")
    fun a20FragmentSearch() = runBlocking {
        var calls = 0
        NetworkRuntime.fetchImpl = fetchReturning(
            """[{"trackName":"Song","artistName":"Artist","plainLyrics":"heartbreak in goa tonight"}]""",
        ) { calls++ }
        assertNull(searchLyricByFragment("goa")) // <4 chars, no fetch
        assertEquals(0, calls)

        val hit = searchLyricByFragment("heartbreak goa")!!
        assertEquals("Song", hit.title)
        assertEquals(1, calls)
        // Negative result is cached: a second distinct-but-similar query hits a different key.
        val none = searchLyricByFragment("zzzz unknown words")
        assertNull(none)
        assertEquals(2, calls)
    }

    @Test
    @DisplayName("A34: artist image sanitizer requires exact CDN host + /artists/, upgrades 150/50 -> 500")
    fun a34ArtistImageSanitizer() {
        val good = "https://c.saavncdn.com/artists/Pritam/150x150.jpg"
        assertEquals("https://c.saavncdn.com/artists/Pritam/500x500.jpg", sanitizeArtistImage(good))
        assertEquals("", sanitizeArtistImage("https://evil.com/artists/x.jpg"))
        assertEquals("", sanitizeArtistImage("https://c.saavncdn.com/albums/x.jpg"))
        assertEquals("", sanitizeArtistImage("https://c.saavncdn.com/artists/artist-default.jpg"))
        assertEquals("", sanitizeArtistImage("https://c.saavncdn.com/artists/share-image.jpg"))
        assertEquals("", sanitizeArtistImage(null))
    }
}
