package com.tsf.music.feature.core

import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.Track
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Deterministic contract tests for the #34 host repository seam:
 * default in-memory demo persistence, host-catalog resolution, and the
 * download/palette hooks `:app` will adapt to real stores.
 */
class PulseRepositoryTest {
    private val trackA = testTrack(
        id = "host-a",
        title = "Host Signal",
        artist = "Host Band",
        genre = "Lo-Fi",
        album = "Host Album",
    )
    private val trackB = testTrack(
        id = "host-b",
        title = "Recovered Cut",
        artist = "Recovered Band",
        genre = "Sufi",
        album = "Recovered Album",
    )

    private fun hostSnapshot(
        playlists: List<Playlist> = listOf(
            Playlist(
                id = "host-pl",
                name = "Host Crate",
                createdAt = 10L,
                tracks = listOf(trackA, trackB),
            ),
        ),
        downloads: List<Track> = emptyList(),
    ): PulseShellSnapshot = PulseShellSnapshot(
        home = DemoCatalog.homeData.copy(userName = "Host Reader"),
        catalogTracks = listOf(trackA, trackB),
        playlists = playlists,
        favorites = listOf(trackA),
        recents = listOf(trackB),
        downloads = downloads,
        crates = listOf(LibraryCrate("host-smart", "Host Smart", listOf(trackA, trackB))),
        likedCollection = Collection(
            id = "liked",
            title = "Liked Songs",
            artwork = "",
            subtitle = "Your favourites",
            kind = null,
        ),
        artistAlbums = listOf(
            Collection(
                id = "album-host",
                title = "Host Album",
                artwork = "",
                subtitle = "2024",
                kind = CollectionKind.ALBUM,
            ),
        ),
    )

    @Test
    fun demoRepositoryHydratesHostSnapshotAndResolvesHostCatalog() {
        val snapshot = hostSnapshot(downloads = listOf(trackB))
        val repo = DemoPulseAppRepository(snapshot)

        val hydrated = repo.snapshot()
        assertEquals("Host Reader", hydrated.home.userName)
        assertEquals(listOf("host-a", "host-b"), hydrated.catalogTracks.map { it.id })
        assertEquals(listOf("host-pl"), hydrated.playlists.map { it.id })
        assertEquals(listOf("host-a"), hydrated.favorites.map { it.id })
        assertEquals(listOf("host-b"), hydrated.recents.map { it.id })
        assertEquals(listOf("host-b"), hydrated.downloads.map { it.id })
        assertEquals("host-smart", hydrated.crates?.single()?.key)
        assertEquals("Host Album", hydrated.artistAlbums.single().title)

        assertEquals(
            listOf("host-a"),
            repo.favoriteTracks(setOf("host-a")).map { it.id },
        )
        assertEquals(
            listOf("host-a", "host-b"),
            repo.favoriteTracks(setOf("host-a", "host-b")).map { it.id },
        )
        assertTrue(repo.favoriteTracks(emptySet()).isEmpty())

        val artist = Collection(
            id = "artist-host-band",
            title = "Host Band",
            artwork = "",
            subtitle = "Artist",
            kind = CollectionKind.ARTIST,
        )
        val album = Collection(
            id = "album-host-album",
            title = "Host Album",
            artwork = "",
            subtitle = "Album",
            kind = CollectionKind.ALBUM,
        )
        assertEquals(listOf("host-a"), repo.tracksForCollection(artist).map { it.id })
        assertEquals(listOf("host-a"), repo.tracksForCollection(album).map { it.id })
        assertEquals(
            listOf("host-b"),
            repo.tracksForCollection(Collection(id = "chart-monsoon", title = "Monsoon", artwork = "")).map { it.id },
        )
        assertEquals(
            listOf("host-a"),
            repo.tracksForCollection(Collection(id = "mix-lofi", title = "Lo-Fi", artwork = "")).map { it.id },
        )
        assertEquals(
            listOf("host-a", "host-b"),
            repo.tracksForCollection(Collection(id = "generic", title = "All", artwork = "")).map { it.id },
        )
    }

    @Test
    fun playlistMutationsPersistAndRejectInvalidInputs() {
        var now = 5_000L
        val repo = DemoPulseAppRepository(
            hostSnapshot(playlists = emptyList()),
            now = { now },
        )

        assertNull(repo.createPlaylist("   "))
        val first = repo.createPlaylist("  Road Crate  ")
        assertNotEquals(null, first)
        assertEquals("user-1", first?.id)
        assertEquals("Road Crate", first?.name)
        assertEquals(5_000L, first?.createdAt)
        assertTrue(first?.tracks?.isEmpty() == true)
        assertEquals(listOf("user-1"), repo.snapshot().playlists.map { it.id })

        val second = repo.createPlaylist("Second Crate")
        assertEquals("user-2", second?.id)

        assertFalse(repo.renamePlaylist("user-1", "   "))
        assertFalse(repo.renamePlaylist("missing", "Name"))
        assertTrue(repo.renamePlaylist("user-1", "  Night Drive  "))
        assertEquals("Night Drive", repo.snapshot().playlists.first { it.id == "user-1" }.name)

        now = 9_000L
        assertFalse(repo.setPlaylistPinned("missing", true))
        assertTrue(repo.setPlaylistPinned("user-1", true))
        assertEquals(9_000L, repo.snapshot().playlists.first { it.id == "user-1" }.pinnedAt)
        assertTrue(repo.setPlaylistPinned("user-1", false))
        assertNull(repo.snapshot().playlists.first { it.id == "user-1" }.pinnedAt)

        assertFalse(repo.removeTrackFromPlaylist("missing", trackA.id))
        val seeded = DemoPulseAppRepository(hostSnapshot())
        assertTrue(seeded.removeTrackFromPlaylist("host-pl", trackA.id))
        assertEquals(listOf("host-b"), seeded.snapshot().playlists.single().tracks.map { it.id })

        assertTrue(repo.deletePlaylist("user-1"))
        assertEquals(listOf("user-2"), repo.snapshot().playlists.map { it.id })
        assertFalse(repo.deletePlaylist("user-1"))
    }

    @Test
    fun memoryAndBookmarkMutationsReturnUpdatedRows() {
        var now = 10_000L
        val repo = DemoPulseAppRepository(hostSnapshot(), now = { now })

        val added = repo.addMemory(trackA.id, "  first note  ")
        assertEquals(1, added?.size)
        val memory = added!!.single()
        assertEquals("first note", memory.note)
        assertEquals(10_000L, memory.at)
        assertTrue(memory.id.startsWith("mem-"))
        assertEquals(added, repo.memories(trackA.id))
        assertTrue(repo.memories(trackB.id).isEmpty())

        assertNull(repo.addMemory(trackA.id, "   "))
        assertNull(repo.addMemory("  ", "note"))
        val longNote = "x".repeat(PlayerSpec.MEMORY_MAX_NOTE_CHARS + 40)
        val capped = repo.addMemory(trackA.id, longNote)
        assertEquals(2, capped?.size)
        assertEquals(PlayerSpec.MEMORY_MAX_NOTE_CHARS, capped?.last()?.note?.length)

        val remaining = repo.deleteMemory(trackA.id, memory.id)
        assertEquals(1, remaining?.size)
        assertEquals(capped?.last()?.id, remaining?.single()?.id)
        assertEquals(remaining, repo.memories(trackA.id))

        assertNull(repo.saveBookmark(trackA.id, Double.NaN))
        assertNull(repo.saveBookmark(trackA.id, -1.0))
        assertNull(repo.saveBookmark(" ", 3.0))
        assertEquals(listOf(12.0), repo.saveBookmark(trackA.id, 12.4))
        assertEquals(listOf(12.0, 62.0), repo.saveBookmark(trackA.id, 61.6))
        assertEquals(listOf(12.0, 62.0), repo.saveBookmark(trackA.id, 12.0))
        assertTrue(repo.bookmarks(trackB.id).isEmpty())

        assertNull(repo.deleteBookmark(trackA.id, Double.NaN))
        assertEquals(listOf(62.0), repo.deleteBookmark(trackA.id, 12.2))
        assertEquals(listOf(62.0), repo.deleteBookmark(trackA.id, 5.0))
        assertEquals(listOf(62.0), repo.bookmarks(trackA.id))
    }

    @Test
    fun downloadAndPaletteHooksOnlyPersistConfirmedResults() {
        val handled = mutableListOf<Track>()
        val paletteCalls = mutableListOf<Pair<String, String?>>()
        var allow = false
        val extracted = DynamicPalette(
            key = "extracted",
            dominant = "#111111",
            vibrant = "#222222",
            deep = "#333333",
            glow = "#444444",
            wash = "#555555",
        )
        val repo = DemoPulseAppRepository(
            hostSnapshot(downloads = listOf(trackB)),
            downloadHandler = {
                handled += it
                allow
            },
            paletteLoader = { seed, artworkUrl ->
                paletteCalls += seed to artworkUrl
                extracted
            },
        )

        assertFalse(runBlocking { repo.downloadTrack(trackA) })
        assertEquals(listOf(trackA), handled)
        assertEquals(listOf("host-b"), repo.snapshot().downloads.map { it.id })

        allow = true
        assertTrue(runBlocking { repo.downloadTrack(trackA) })
        assertEquals(listOf("host-a", "host-b"), repo.snapshot().downloads.map { it.id })
        assertTrue(runBlocking { repo.downloadTrack(trackB) })
        assertEquals(listOf("host-b", "host-a"), repo.snapshot().downloads.map { it.id })
        assertEquals(3, handled.size)

        val palette = runBlocking { repo.paletteFor("seed-1", "https://cdn.test/art.jpg") }
        assertEquals(extracted, palette)
        assertEquals(listOf("seed-1" to "https://cdn.test/art.jpg"), paletteCalls)

        val plain = DemoPulseAppRepository(hostSnapshot(downloads = listOf(trackB)))
        assertFalse(runBlocking { plain.downloadTrack(trackA) })
        assertEquals(listOf("host-b"), plain.snapshot().downloads.map { it.id })
        val fallback = runBlocking { plain.paletteFor("seed-2", null) }
        assertEquals(PaletteEngine.fallbackPalette("seed-2"), fallback)
    }
}
