package com.tsf.music.core.network

import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Endless home feed pager locks (A35) against `src/api/feed.ts`:
 * alternation songs(14)/albums(12), depth-first cursor, 3-pass ladder
 * budget, throwing fetch = retry without cursor/budget burn, one clean
 * songs batch, id-only albums, recording-ledger dedupe and prime().
 */
class EndlessFeedPagerTest {

    private fun song(
        id: String,
        title: String = "Song $id",
        artist: String = "Artist A",
        playCount: Long? = null,
        artistsFull: List<String>? = null,
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 200.0,
        source = TrackSource.SAAVN,
        playCount = playCount,
        artistsFull = artistsFull,
    )

    private fun album(id: String, title: String = "Album $id"): Collection = Collection(
        id = id,
        title = title,
        artwork = "",
        subtitle = "Album",
        kind = CollectionKind.ALBUM,
    )

    @Test
    @DisplayName("A35: alternates songs(14)/albums(12) batches and walks page 2+ of the same query")
    fun a35AlternationAndDepth() = runBlocking {
        val calls = ArrayList<String>()
        val fetchers = FeedFetchers(
            searchSongs = { q, p, _ ->
                calls.add("s:$q:$p")
                if (p <= 3) (0 until 30).map { i ->
                    song("s-$q-$p-$i", "Song $q $p $i", "Artist $q $p $i")
                } else emptyList()
            },
            searchAlbums = { q, p, _ ->
                calls.add("a:$q:$p")
                if (p <= 3) (0 until 20).map { i -> album("a-$q-$p-$i", "Album $q $p $i") } else emptyList()
            },
        )
        val pager = EndlessFeedPager(fetchers)

        val b1 = pager.next() as FeedBatch.Songs
        assertEquals("songs", b1.kind)
        assertEquals("Top Songs", b1.title)
        assertEquals(14, b1.songs.size, "SONGS_PER_BATCH=14")
        assertEquals((0 until 14).map { "s-top songs-1-$it" }, b1.songs.map { it.id })

        val b2 = pager.next() as FeedBatch.Albums
        assertEquals("albums", b2.kind)
        assertEquals("More albums to explore", b2.title)
        assertEquals(12, b2.albums.size, "ALBUMS_PER_BATCH=12")
        assertEquals((0 until 12).map { "a-hits-1-$it" }, b2.albums.map { it.id })

        val b3 = pager.next() as FeedBatch.Songs
        assertEquals("songs", b3.kind)
        assertEquals((0 until 14).map { "s-top songs-2-$it" }, b3.songs.map { it.id }, "songs went deeper: page 2")
        assertTrue(calls.contains("s:top songs:2"), calls.toString())

        val b4 = pager.next() as FeedBatch.Albums
        assertEquals("albums", b4.kind)
        assertEquals((0 until 12).map { "a-hits-2-$it" }, b4.albums.map { it.id }, "albums went deeper: page 2")
        assertTrue(calls.contains("a:hits:2"), calls.toString())

        assertEquals(
            listOf("s:top songs:1", "a:hits:1", "s:top songs:2", "a:hits:2"),
            calls.take(4),
        )
    }

    @Test
    @DisplayName("A35: ladder budget is exactly 3 passes; both ladders exhausted => null forever")
    fun a35ThreePassLadderExhaustion() = runBlocking {
        val songCalls = ArrayList<String>()
        val albumCalls = ArrayList<String>()
        val pager = EndlessFeedPager(
            FeedFetchers(
                searchSongs = { q, _, _ -> songCalls.add(q); emptyList() },
                searchAlbums = { q, _, _ -> albumCalls.add(q); emptyList() },
            ),
            FeedOptions(songQueries = listOf("q1", "q2"), albumQueries = listOf("q1", "q2")),
        )
        assertFalse(pager.isExhausted)

        assertTrue(pager.next() is FeedBatch.Retry, "one dry round is a retry, not exhaustion")
        assertTrue(pager.next() is FeedBatch.Retry, "failures >= 2 surfaces a retry row")
        assertNull(pager.next(), "third pass walks both ladders out => honest end")
        assertTrue(pager.isExhausted)

        // Every query visited exactly 3 times (MAX_LADDER_PASSES = 3), no more.
        assertEquals(listOf("q1", "q2", "q1", "q2", "q1", "q2"), songCalls)
        assertEquals(listOf("q1", "q2", "q1", "q2", "q1", "q2"), albumCalls)

        // Exhaustion is forever: no further fetches, always null.
        assertNull(pager.next())
        assertNull(pager.next())
        assertEquals(6, songCalls.size)
        assertEquals(6, albumCalls.size)
    }

    @Test
    @DisplayName("A35: a throwing fetch returns retry, never advances the cursor, never burns the ladder budget")
    fun a35ThrowingFetchNeverAdvancesOrBurnsBudget() = runBlocking {
        var mode = "throw"
        val songCalls = ArrayList<Pair<String, Int>>()
        val albumCalls = ArrayList<Pair<String, Int>>()
        val pager = EndlessFeedPager(
            FeedFetchers(
                searchSongs = { q, p, _ ->
                    songCalls.add(q to p)
                    when (mode) {
                        "throw" -> throw FetchException("network down")
                        "data" -> (0 until 30).map { i -> song("fresh-$i", "Fresh $i", "Fresh Artist $i") }
                        else -> emptyList()
                    }
                },
                searchAlbums = { q, p, _ ->
                    albumCalls.add(q to p)
                    when (mode) {
                        "throw" -> throw FetchException("network down")
                        "data" -> (0 until 20).map { i -> album("fresh-album-$i") }
                        else -> emptyList()
                    }
                },
            ),
            FeedOptions(songQueries = listOf("s1"), albumQueries = listOf("a1")),
        )

        // Persistent failure: every next() is an honest retry, never null/exhausted.
        repeat(5) {
            assertEquals("retry", pager.next()?.kind)
        }
        assertFalse(pager.isExhausted)
        assertEquals(List(5) { "s1" to 1 }, songCalls, "throw never advances cursor")
        assertEquals(List(5) { "a1" to 1 }, albumCalls, "throw never advances cursor")

        // Recovery starts from the SAME cursor (query s1, page 1), never a skipped page/query.
        songCalls.clear()
        albumCalls.clear()
        mode = "data"
        val recovered = pager.next() as FeedBatch.Songs
        assertEquals(14, recovered.songs.size)
        assertEquals(listOf("s1" to 1), songCalls)
        assertTrue(albumCalls.isEmpty(), "productive songs batch does not pull albums")

        // Failures consumed ZERO ladder budget. The recovered productive songs
        // batch legitimately consumed one of the 3 song passes, leaving 2; the
        // album ladder is untouched and still gets all 3 passes before null.
        songCalls.clear()
        albumCalls.clear()
        mode = "empty"
        assertEquals("retry", pager.next()?.kind)
        assertEquals("retry", pager.next()?.kind)
        assertNull(pager.next())
        assertTrue(pager.isExhausted)
        assertEquals(2, songCalls.size, "throws kept the remaining 2 song passes after 1 productive pass")
        assertEquals(3, albumCalls.size, "album ladder kept its full 3-pass budget after throws")
    }

    @Test
    @DisplayName("A35: songs deduped by id + recordingKey + title-bucket ledger, filterClean applied, albums id-only")
    fun a35LedgerDedupeAndSafety() = runBlocking {
        val calls = ArrayList<String>()
        val page1 = listOf(
            song("a1", "Tum Hi Ho", "Arijit Singh, Mithoon", playCount = 1000),
            song("a1", "Duplicate Id", "Other"), // duplicate id
            song(
                "a2",
                "Tum Hi Ho",
                "Mithoon, Arijit Singh",
                artistsFull = listOf("Mithoon", "Arijit Singh"),
            ), // flipped credit order => same credits => dropped
            song(
                "a3",
                "Tum Hi Ho",
                "Arijit Singh",
                artistsFull = listOf("Arijit Singh"),
            ), // truncated credit whose solo artist IS the seen primary => dropped
            song(
                "a4",
                "Tum Hi Ho",
                "Mithoon",
                artistsFull = listOf("Mithoon"),
                playCount = 10,
            ), // singleton not the primary credit => kept (featured-artist guard)
            song("dirty", "sexy moaning fuck", "Artist D"), // filterClean drops
        ) + (1..7).map { i -> song("u$i", "Unique $i", "Artist U$i") }

        val albumPage1 = buildList {
            add(album("alb1", "Same Title"))
            add(album("alb1", "Same Title")) // duplicate album id
            add(album("alb2", "Same Title")) // same title, different id => kept (id-only)
            for (i in 3..13) add(album("alb$i", "Album $i"))
        }

        val page2 = listOf(
            song("b1", "Tum Hi Ho", "Mithoon, Arijit Singh", artistsFull = listOf("Mithoon", "Arijit Singh")),
            song("b2", "Unique 1", "Artist U1"), // same recordingKey as u1
            song("b3", "Unique 2", "Someone Else"), // same title, disjoint credits => kept
        ) + (1..7).map { i -> song("f$i", "Fresh $i", "Fresh Artist $i") }

        var songPage = 0
        var albumPage = 0
        val pager = EndlessFeedPager(
            FeedFetchers(
                searchSongs = { q, p, _ ->
                    calls.add("s:$q:$p")
                    songPage += 1
                    if (songPage == 1) page1 else page2
                },
                searchAlbums = { q, p, _ ->
                    calls.add("a:$q:$p")
                    albumPage += 1
                    if (albumPage == 1) albumPage1 else emptyList()
                },
            ),
        )

        val songsBatch = pager.next() as FeedBatch.Songs
        assertEquals(
            listOf("a1", "a4", "u1", "u2", "u3", "u4", "u5", "u6", "u7"),
            songsBatch.songs.map { it.id },
            "ledger drops dupes/flipped/truncated credits and filterClean drops explicit rows",
        )
        assertTrue(songsBatch.songs.none { it.id == "dirty" })

        val albumsBatch = pager.next() as FeedBatch.Albums
        assertEquals(12, albumsBatch.albums.size)
        assertEquals((1..12).map { "alb$it" }, albumsBatch.albums.map { it.id })
        assertEquals("Same Title", albumsBatch.albums[0].title)
        assertEquals("Same Title", albumsBatch.albums[1].title, "albums dedupe by id only")

        val songsBatch2 = pager.next() as FeedBatch.Songs
        assertEquals(
            listOf("b3", "f1", "f2", "f3", "f4", "f5", "f6", "f7"),
            songsBatch2.songs.map { it.id },
            "title-bucket ledger persists across batches; disjoint credits survive",
        )
        assertEquals(
            listOf("s:top songs:1", "a:hits:1", "s:top songs:2"),
            calls,
            "productive pages advance the page cursor; same query goes deeper",
        )
    }

    @Test
    @DisplayName("A35: productive pages consume the bounded ladder budget instead of paging forever")
    fun a35ProductivePagesConsumeBoundedLadderBudget() = runBlocking {
        var songCalls = 0
        var albumCalls = 0
        val pager = EndlessFeedPager(
            FeedFetchers(
                searchSongs = { _, page, _ ->
                    songCalls += 1
                    (0 until 8).map { i -> song("fresh-s-$page-$i", "Fresh S $page $i", "Artist S $page-$i") }
                },
                searchAlbums = { _, page, _ ->
                    albumCalls += 1
                    (0 until 5).map { i -> album("fresh-a-$page-$i", "Fresh A $page $i") }
                },
            ),
            FeedOptions(songQueries = listOf("s1"), albumQueries = listOf("a1")),
        )
        val batches = mutableListOf<FeedBatch>()
        while (true) {
            val next = pager.next() ?: break
            if (next == FeedBatch.Retry) break
            batches += next
        }
        assertEquals(3, batches.count { it is FeedBatch.Songs }, "song ladder budget = 1 query × 3 passes")
        assertEquals(3, batches.count { it is FeedBatch.Albums }, "album ladder budget = 1 query × 3 passes")
        assertEquals(3, songCalls)
        assertEquals(3, albumCalls)
        assertTrue(pager.isExhausted)
        assertNull(pager.next(), "exhausted productive pager stays terminal")
    }

    @Test
    @DisplayName("A35: prime() seeds ids and recording ledger so fixed-shelf rows never repeat in the feed")
    fun a35PrimeSeedsLedger() = runBlocking {
        val shelfSong = song(
            "shelf-1",
            "Tum Hi Ho",
            "Arijit Singh, Mithoon",
            artistsFull = listOf("Arijit Singh", "Mithoon"),
        )
        val pager = EndlessFeedPager(
            FeedFetchers(
                searchSongs = { _, _, _ ->
                    listOf(
                        song("feed-same-id", "Other", "X").copy(id = "shelf-1"),
                        song(
                            "feed-flipped",
                            "Tum Hi Ho",
                            "Mithoon, Arijit Singh",
                            artistsFull = listOf("Mithoon", "Arijit Singh"),
                        ),
                        song("feed-1", "New One", "Artist 1"),
                        song("feed-2", "New Two", "Artist 2"),
                        song("feed-3", "New Three", "Artist 3"),
                        song("feed-4", "New Four", "Artist 4"),
                        song("feed-5", "New Five", "Artist 5"),
                        song("feed-6", "New Six", "Artist 6"),
                    )
                },
                searchAlbums = { _, _, _ -> listOf(album("shelf-album"), album("new-album-1"), album("new-album-2"), album("new-album-3"), album("new-album-4")) },
            ),
        )
        pager.prime(songs = listOf(shelfSong), albums = listOf(album("shelf-album")))

        val songsBatch = pager.next() as FeedBatch.Songs
        assertEquals(
            listOf("feed-1", "feed-2", "feed-3", "feed-4", "feed-5", "feed-6"),
            songsBatch.songs.map { it.id },
            "primed id + flipped-credit re-list of a shelf song are suppressed",
        )

        val albumsBatch = pager.next() as FeedBatch.Albums
        assertEquals(
            listOf("new-album-1", "new-album-2", "new-album-3", "new-album-4"),
            albumsBatch.albums.map { it.id },
            "primed album id is suppressed",
        )
    }
}
