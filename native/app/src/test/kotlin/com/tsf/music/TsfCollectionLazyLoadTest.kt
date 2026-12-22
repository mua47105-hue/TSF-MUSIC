package com.tsf.music

import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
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
import java.util.Collections

/**
 * #94 — the shipped repository lazily resolves album/chart/artist collection
 * rows from the real JioSaavn transport by kind and caches them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TsfCollectionLazyLoadTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val calls = Collections.synchronizedList(ArrayList<String>())

    @Before
    fun setUp() {
        TsfContainer.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            calls += url
            when {
                url.contains("content.getAlbumDetails") && url.contains("albumid=alb-99") ->
                    FetchResponse(
                        200,
                        """
                        {"list":[{
                          "id":"album-song-1",
                          "title":"Album Song One",
                          "image":"https://cdn.test/150x150.jpg",
                          "duration":"210",
                          "more_info":{
                            "encrypted_media_url":"enc-album-song",
                            "artistMap":{"primary_artists":[{"name":"Noor Ali"}]},
                            "album":"Lazy Album"
                          }
                        }]}
                        """.trimIndent(),
                    )
                url.contains("content.getAlbumDetails") ->
                    FetchResponse(500, "{}")
                url.contains("playlist.getDetails") && url.contains("listid=chart-7") ->
                    FetchResponse(
                        200,
                        """
                        {"list":[{
                          "id":"chart-song-1",
                          "title":"Chart Song One",
                          "duration":"180",
                          "more_info":{
                            "encrypted_media_url":"enc-chart-song",
                            "artistMap":{"primary_artists":[{"name":"Chart Artist"}]}
                          }
                        }]}
                        """.trimIndent(),
                    )
                url.contains("search.getResults") ->
                    FetchResponse(
                        200,
                        """
                        {"results":[{
                          "id":"artist-song-1",
                          "title":"Artist Song One",
                          "duration":"200",
                          "more_info":{
                            "encrypted_media_url":"enc-artist-song",
                            "artistMap":{"primary_artists":[{"name":"Noor Ali"}]}
                          }
                        }]}
                        """.trimIndent(),
                    )
                else -> FetchResponse(200, "{}")
            }
        }
    }

    @After
    fun tearDown() {
        NetworkRuntime.fetchImpl = null
        TsfContainer.resetForTests()
    }

    private fun repository(): TsfPulseRepository {
        val runtime = TsfContainer.init(app)
        return TsfPulseRepository(runtime.store, runtime.content, runtime.downloads)
    }

    @Test
    fun albumCollectionLazyLoadsThroughAlbumDetailsAndCachesForReopen() {
        val repo = repository()
        val album = Collection(
            id = "alb-99",
            title = "Lazy Album",
            artwork = "",
            subtitle = "Album",
            kind = CollectionKind.ALBUM,
        )
        assertTrue(repo.tracksForCollection(album).isEmpty())

        val loaded = runBlocking { repo.loadCollectionTracks(album) }.orEmpty()
        assertEquals(listOf("saavn-album-song-1"), loaded.map { it.id })
        assertEquals("Album Song One", loaded.single().title)
        assertEquals("Noor Ali", loaded.single().artist)
        val albumCalls = calls.count { it.contains("content.getAlbumDetails") }
        assertEquals(1, albumCalls)

        repo.cacheCollectionTracks(album, loaded)
        assertEquals(listOf("saavn-album-song-1"), repo.tracksForCollection(album).map { it.id })
        assertEquals(albumCalls, calls.count { it.contains("content.getAlbumDetails") })
    }

    @Test
    fun chartAndArtistKindsDispatchToTheirOwnLoaders() {
        val repo = repository()
        val chart = Collection(
            id = "chart-7",
            title = "Top Charts",
            artwork = "",
            kind = CollectionKind.CHART,
        )
        val chartTracks = runBlocking { repo.loadCollectionTracks(chart) }.orEmpty()
        assertEquals(listOf("saavn-chart-song-1"), chartTracks.map { it.id })
        assertTrue(calls.any { it.contains("playlist.getDetails") && it.contains("listid=chart-7") })

        val artist = Collection(
            id = "artist-noor-ali",
            title = "Noor Ali",
            artwork = "",
            kind = CollectionKind.ARTIST,
        )
        val artistTracks = runBlocking { repo.loadCollectionTracks(artist) }.orEmpty()
        assertEquals(listOf("saavn-artist-song-1"), artistTracks.map { it.id })
        assertTrue(calls.any { it.contains("search.getResults") })
    }

    @Test
    fun failingAlbumFetchReturnsHonestEmptyList() {
        val repo = repository()
        val missing = Collection(
            id = "alb-missing",
            title = "Missing Album",
            artwork = "",
            kind = CollectionKind.ALBUM,
        )
        val loaded = runBlocking { repo.loadCollectionTracks(missing) }
        assertTrue(loaded == null || loaded.isEmpty())
    }
}
