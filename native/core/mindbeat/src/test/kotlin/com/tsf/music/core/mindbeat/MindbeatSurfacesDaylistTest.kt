package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Wave 4 L5b lock tests — C39 Daylist "Now Sound" (ported from
 * `tests/fix_v521_waveC_locks.test.ts` FIX-C1 and invariant clause).
 */
class MindbeatSurfacesDaylistTest {
    private val now = localTime(2025, 5, 16, 14, 0) // Mon Jun 16 2025, afternoon

    private fun track(id: String, artist: String, title: String = "Song $id"): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "https://art/$id",
        duration = 210.0,
        source = TrackSource.SAAVN,
        album = "$artist Album",
        language = "hindi",
        year = 2024,
    )

    private class FakeCatalog(
        val artistFn: suspend (String, Int) -> List<Track>,
    ) : CatalogApi {
        val calls = mutableListOf<Pair<String, Int>>()
        override suspend fun search(query: String, limit: Int): List<Track> = emptyList()
        override suspend fun artistTracks(artist: String, limit: Int): List<Track> {
            calls.add(artist to limit)
            return artistFn(artist, limit)
        }
        override suspend fun trending(limit: Int): List<Track> = emptyList()
    }

    private fun baseCatalog(): FakeCatalog = FakeCatalog { artist, limit ->
        (0 until limit).map { track("${artist.replace(" ", "-")}-$it", artist) }
    }

    private fun daypartProfile(): TasteProfile {
        val p = emptyProfile(now)
        val dayKind = dayKindOf(now)
        val block = blockOf(now, dayKind, p.boundaries.toBoundaryOffsets())
        p.daypart["${block.wire}|${dayKind.wire}"] = BlockCell(
            artistWeights = linkedMapOf("da2" to 3.0, "da1" to 2.0, "da3" to 1.0, "da4" to 0.5),
            genreWeights = linkedMapOf(),
            energyMean = 0.5,
            energyStd = 0.15,
            valenceMean = 0.5,
            valenceStd = 0.15,
            sessionCount = 4,
        )
        p.artists["fb1"] = AffinityEntry(w = 5.0, lastEventTs = now, evidenceCount = 4)
        p.artists["fb2"] = AffinityEntry(w = 4.0, lastEventTs = now, evidenceCount = 4)
        p.artists["fb3"] = AffinityEntry(w = 3.0, lastEventTs = now, evidenceCount = 4)
        p.languages["english"] = AffinityEntry(w = 1.0, lastEventTs = now, evidenceCount = 2)
        p.languages["hindi"] = AffinityEntry(w = 2.0, lastEventTs = now, evidenceCount = 2)
        p.clusters = Clusters(
            artistClusters = mutableListOf(),
            moodCells = mutableListOf(MoodCell("m1", "Sunny", 0.6, 0.6, emptyList())),
        )
        return p
    }

    @Test
    @DisplayName("C39: daylist uses current block cell top-3 artists, 8 rows/artist, decide 12 and microgenre name")
    fun c39BlockCellAndName() = runBlocking {
        val profile = daypartProfile()
        val catalog = baseCatalog()
        val card = buildNowSound(
            SurfaceCtx(
                api = catalog,
                profile = profile,
                session = SessionBrain(now).state,
                now = now,
            ),
            12,
        )
        assertNotNull(card)
        val c = card!!
        assertEquals(BlockName.AFTERNOON, c.block)
        assertEquals("Afternoon · updates with your day", c.subtitle)
        assertEquals("now-sound-afternoon-mon-jun-16-2025", c.id)
        assertEquals(microgenreName(BlockName.AFTERNOON, "Sunny", "hindi"), c.title)
        assertTrue(c.title.endsWith(" Hindi Sunny"))
        assertTrue(c.tracks.isNotEmpty())
        for (t in c.tracks) {
            assertTrue(t.reason?.isNotEmpty() == true)
            assertTrue(t.reasonCode?.isNotEmpty() == true)
            assertEquals(null, t.id.takeIf { it.startsWith("fb") })
        }
        // Current block cell top-3 artists sorted desc; fallback never reached.
        assertEquals(
            listOf("da2" to 8, "da1" to 8, "da3" to 8),
            catalog.calls.toList(),
        )
        assertFalse(catalog.calls.any { it.first == "da4" || it.first == "fb1" })

        // Stable for the same ctx (no per-call randomness).
        val again = buildNowSound(
            SurfaceCtx(
                api = baseCatalog(),
                profile = profile,
                session = SessionBrain(now).state,
                now = now,
            ),
            6,
        )
        val again2 = buildNowSound(
            SurfaceCtx(
                api = baseCatalog(),
                profile = profile,
                session = SessionBrain(now).state,
                now = now,
            ),
            6,
        )
        assertNotNull(again)
        assertEquals(again!!.title, again2!!.title)
        assertEquals(again.tracks.map { it.id }, again2.tracks.map { it.id })
    }

    @Test
    @DisplayName("C39: profile top-2 fallback, null when no artists, and microgenre naming bank")
    fun c39FallbackAndNoArtists() = runBlocking {
        // No daypart cell → profile top-2 artists fallback.
        val p = emptyProfile(now)
        p.artists["fb1"] = AffinityEntry(w = 5.0, lastEventTs = now, evidenceCount = 4)
        p.artists["fb2"] = AffinityEntry(w = 4.0, lastEventTs = now, evidenceCount = 4)
        p.artists["fb3"] = AffinityEntry(w = 3.0, lastEventTs = now, evidenceCount = 4)
        val catalog = baseCatalog()
        val card = buildNowSound(
            SurfaceCtx(
                api = catalog,
                profile = p,
                session = SessionBrain(now).state,
                now = now,
            ),
        )
        assertNotNull(card)
        assertEquals(listOf("fb1" to 8, "fb2" to 8), catalog.calls.toList())
        assertTrue(card!!.tracks.all { it.id.startsWith("fb1-") || it.id.startsWith("fb2-") })
        assertEquals(microgenreName(BlockName.AFTERNOON, "Vibe", null), card.title)

        // No artists at all → honest null, zero catalog calls.
        val coldCatalog = baseCatalog()
        assertNull(
            buildNowSound(
                SurfaceCtx(
                    api = coldCatalog,
                    profile = emptyProfile(now),
                    session = SessionBrain(now).state,
                    now = now,
                ),
            ),
        )
        assertTrue(coldCatalog.calls.isEmpty())

        // Naming bank: block descriptor + optional language flavor + title-cased mood.
        val bank = mapOf(
            BlockName.MORNING to listOf("Riyaz", "Sunrise", "Uthne ka Time", "Fresh Chai"),
            BlockName.AFTERNOON to listOf("Siesta", "Workday", "Daftar Beats", "Afternoon Acoustic"),
            BlockName.EVENING to listOf("Sunset", "Golden Hour", "Shaam-e-"),
            BlockName.NIGHT to listOf("Midnight", "Neon", "Raat Ki"),
            BlockName.LATE_NIGHT to listOf("3 AM", "Moonlight", "Soyi Hui Duniya"),
        )
        for ((block, parts) in bank) {
            val name = microgenreName(block, "late night mood", "hindi")
            assertTrue(parts.any { name.startsWith(it) }, "unknown microgenre $name for $block")
            assertTrue(name.endsWith(" Hindi Late Night Mood"))
            val noLang = microgenreName(block, "Calm", "unknown")
            assertFalse(noLang.contains("Unknown"))
            assertTrue(noLang.endsWith(" Calm"))
        }
    }

    @Test
    @DisplayName("C39: hour-invalidated Now Sound cache serves the same card within the hour")
    fun c39HourCache() = runBlocking {
        var clock = localTime(2025, 5, 16, 14, 10)
        val cache = NowSoundCache { clock }
        var builds = 0
        val cardA = NowSoundCard(
            id = "now-sound-afternoon-mon-jun-16-2025",
            title = "Siesta Hindi Sunny",
            subtitle = "Afternoon · updates with your day",
            block = BlockName.AFTERNOON,
            tracks = listOf(track("a", "da2")),
        )
        val build: suspend () -> NowSoundCard? = {
            builds += 1
            cardA
        }
        val first = cache.getOrBuild(build = build)
        clock = localTime(2025, 5, 16, 14, 55)
        val second = cache.getOrBuild(build = build)
        assertSame(first, second)
        assertEquals(1, builds)

        clock = localTime(2025, 5, 16, 15, 0)
        cache.getOrBuild(build = build)
        assertEquals(2, builds)

        // Force and failure path keep the last honest card.
        cache.getOrBuild(force = true, build = { throw IllegalStateException("offline") })
        assertSame(cardA, cache.peek()?.card)
        cache.clear()
        assertNull(cache.peek())
    }
}
