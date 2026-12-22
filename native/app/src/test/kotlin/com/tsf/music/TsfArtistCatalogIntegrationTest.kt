package com.tsf.music

import android.content.Context
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.resetSaavnMemosForTests
import java.io.File
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #99 — F20 artist collections route through the real `getArtistCatalog`
 * (credit-aware rows, provider topAlbums, one-shot expand) and fall back to
 * the joined-credit-aware search ladder only when the catalog is empty.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfArtistCatalogIntegrationTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val calls = Collections.synchronizedList(ArrayList<String>())
    private val meeraPrimaryCalls = AtomicInteger(0)
    private val nehaCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        resetSaavnMemosForTests()
        TsfContainer.resetForTests()
        calls.clear()
        meeraPrimaryCalls.set(0)
        nehaCalls.set(0)
        clearAppState()
    }

    @After
    fun tearDown() {
        NetworkRuntime.resetForTests()
        resetSaavnMemosForTests()
        TsfContainer.resetForTests()
        clearAppState()
    }

    private fun clearAppState() {
        app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.filesDir, "mindbeat.db").delete()
        File(app.filesDir, "mindbeat.db-wal").delete()
        File(app.filesDir, "mindbeat.db-shm").delete()
    }

    private fun row(id: String, title: String, artists: List<Pair<String, String?>>): String {
        val artistJson = artists.joinToString(",") { (name, idValue) ->
            if (idValue != null) """{"name":"$name","id":"$idValue"}""" else """{"name":"$name"}"""
        }
        return """
            {"id":"$id","title":"$title","image":"https://cdn.test/150x150.jpg",
             "duration":"210","play_count":900000,"explicit_content":"0",
             "more_info":{"encrypted_media_url":"enc-$id",
             "artistMap":{"primary_artists":[$artistJson]},
             "album":"Catalog Album","320kbps":"true"}}
        """.trimIndent()
    }

    private fun results(vararg rows: String): String = """{"results":[${rows.joinToString(",")}]}"""

    private fun installStub() {
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            calls += url
            val decoded = URLDecoder.decode(url, "UTF-8")
            val q = decoded.substringAfter("q=", "").substringBefore("&")
            when {
                decoded.contains("artist.getArtistPageDetails") && decoded.contains("artistId=artist-p") ->
                    FetchResponse(
                        200,
                        """
                        {"topSongs":[${row("t1", "Top Pritam Song", listOf("Pritam" to "artist-p"))}],
                         "topAlbums":[{"id":"alb-p1","title":"Pritam Album",
                           "image":"https://cdn.test/150x150.jpg","subtitle":"Album",
                           "more_info":{"song_count":"8"}}],
                         "dedicated_artist_playlist":[{"id":"dedicated-p"}]}
                        """.trimIndent(),
                    )
                decoded.contains("playlist.getDetails") && decoded.contains("listid=dedicated-p") ->
                    FetchResponse(
                        200,
                        """{"list":[${row("d1", "Deep Pritam Cut", listOf("Pritam" to "artist-p"))}]}""",
                    )
                decoded.contains("__call=search.getResults") -> when (q) {
                    "Pritam" -> if (decoded.contains("n=40")) {
                        FetchResponse(
                            200,
                            results(row("seed-1", "Seed Pritam Song", listOf("Pritam" to "artist-p"))),
                        )
                    } else {
                        FetchResponse(200, """{"results":[]}""")
                    }
                    "Neha Kakkar" -> if (nehaCalls.getAndIncrement() == 0) {
                        FetchResponse(200, """{"results":[]}""")
                    } else {
                        FetchResponse(
                            200,
                            results(row("joined-1", "Joined Credit Song", listOf("Neha Kakkar" to null, "Amit Trivedi" to null))),
                        )
                    }
                    "Meera Rao" -> if (meeraPrimaryCalls.getAndIncrement() == 0) {
                        FetchResponse(200, """{"results":[]}""")
                    } else {
                        FetchResponse(
                            200,
                            results(
                                row("meera-1", "Meera One", listOf("Meera Rao" to null)),
                                row("meera-2", "Meera Two", listOf("Meera Rao" to null)),
                                row("meera-3", "Meera Three", listOf("Meera Rao" to null)),
                            ),
                        )
                    }
                    "Meera Rao, Pritam" -> FetchResponse(200, """{"results":[]}""")
                    else -> FetchResponse(200, """{"results":[]}""")
                }
                else -> FetchResponse(200, "{}")
            }
        }
    }

    private fun repository(): TsfPulseRepository {
        val runtime = TsfContainer.init(app)
        return TsfPulseRepository(runtime.store, runtime.content, runtime.downloads)
    }

    @Test
    fun artistCatalogUsesProviderAlbumsExpandsAndIsolatesArtists() {
        installStub()
        val repo = repository()
        val pritam = Collection(
            id = "artist-pritam",
            title = "Pritam",
            artwork = "",
            subtitle = "Artist",
            kind = CollectionKind.ARTIST,
        )

        val loaded = runBlocking { repo.loadCollectionTracks(pritam) }.orEmpty()
        assertEquals(listOf("saavn-t1", "saavn-d1", "saavn-seed-1"), loaded.map { it.id })
        assertEquals(1, calls.count { it.contains("artist.getArtistPageDetails") })
        assertEquals(1, calls.count { it.contains("listid=dedicated-p") })

        val albums = repo.artistAlbumsFor(pritam)
        assertEquals(1, albums.size)
        assertEquals("alb-p1", albums.single().id)
        assertEquals("Pritam Album", albums.single().title)
        assertTrue(albums.single().artwork.isNotEmpty())
        assertEquals(CollectionKind.ALBUM, albums.single().kind)

        repo.cacheCollectionTracks(pritam, loaded)
        assertEquals(loaded.map { it.id }, repo.tracksForCollection(pritam).map { it.id })

        // F20 isolation: another artist never receives Pritam's albums.
        val neha = Collection(
            id = "artist-neha-kakkar",
            title = "Neha Kakkar",
            artwork = "",
            subtitle = "Artist",
            kind = CollectionKind.ARTIST,
        )
        val nehaTracks = runBlocking { repo.loadCollectionTracks(neha) }.orEmpty()
        assertEquals(listOf("saavn-joined-1"), nehaTracks.map { it.id })
        assertTrue(repo.artistAlbumsFor(neha).isEmpty())
    }

    @Test
    fun artistSearchFallbackKeepsJoinedCreditsAndRetriesPrimaryName() {
        installStub()
        val repo = repository()
        val neha = Collection(
            id = "artist-neha-kakkar",
            title = "Neha Kakkar",
            artwork = "",
            subtitle = "Artist",
            kind = CollectionKind.ARTIST,
        )
        val nehaTracks = runBlocking { repo.loadCollectionTracks(neha) }.orEmpty()
        assertEquals(listOf("saavn-joined-1"), nehaTracks.map { it.id })
        assertEquals("Neha Kakkar, Amit Trivedi", nehaTracks.single().artist)

        val joined = Collection(
            id = "artist-meera-rao-pritam",
            title = "Meera Rao, Pritam",
            artwork = "",
            subtitle = "Artist",
            kind = CollectionKind.ARTIST,
        )
        val recs = runBlocking { repo.loadCollectionTracks(joined) }.orEmpty()
        assertEquals(listOf("saavn-meera-1", "saavn-meera-2", "saavn-meera-3"), recs.map { it.id })
        assertEquals(2, meeraPrimaryCalls.get())
        assertTrue(
            calls.any {
                URLDecoder.decode(it, "UTF-8").contains("q=Meera Rao, Pritam")
            },
        )
    }

    @Test
    fun localArtistLookupIsCreditAwareForJoinedArtistRows() {
        val runtime = TsfContainer.init(app)
        val repo = TsfPulseRepository(runtime.store, runtime.content, runtime.downloads)
        val joinedTrack = Track(
            id = "joined-local",
            title = "Joined Local Song",
            artist = "Arijit Singh, Pritam",
            artwork = "",
            duration = 200.0,
            source = TrackSource.SAAVN,
        )
        runtime.store.toggleFavorite(joinedTrack)
        val artist = Collection(
            id = "artist-arijit-singh",
            title = "Arijit Singh",
            artwork = "",
            subtitle = "Artist",
            kind = CollectionKind.ARTIST,
        )
        assertEquals(listOf("joined-local"), repo.tracksForCollection(artist).map { it.id })
    }
}
