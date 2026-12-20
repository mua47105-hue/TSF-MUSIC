package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.Locale

/**
 * Wave 4 L5c lock tests — C15 corrections gate end-to-end and C46 Focus
 * picks (ported from `tests/ai/hygiene_behavioral_locks.test.ts` +
 * `src/ai/focusPicks.ts`).
 */
class MindbeatSurfacesFocusTest {
    private val now = 1_750_000_000_000L

    @AfterEach
    fun tearDown() {
        resetFeatureTableForTests()
    }

    private fun track(
        id: String,
        title: String,
        artist: String,
        explicit: Boolean = false,
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 210.0,
        source = TrackSource.SAAVN,
        album = "$artist Album",
        language = "hindi",
        year = 2024,
        explicit = explicit,
    )

    private fun profiled(
        boost: Double? = null,
        mutedArtists: List<String> = emptyList(),
        mutedTracks: List<String> = emptyList(),
    ): TasteProfile {
        val p = emptyProfile(now)
        p.artists["arijit singh"] = AffinityEntry(1.0, now, 10, AffinitySource.HEART)
        p.artists["diljit dosanjh"] = AffinityEntry(0.81, now, 10, AffinitySource.HEART)
        for (m in mutedArtists) p.corrections.mutedArtists.add(m)
        for (m in mutedTracks) p.corrections.mutedTracks.add(m)
        if (boost != null) p.corrections.boosts["arijit singh"] = boost
        return p
    }

    private fun candidate(trackId: String, artist: String) = Candidate(
        trackId = trackId,
        artist = artist,
        language = "hindi",
        features = TrackFeatures(
            energy = 0.5,
            valence = 0.5,
            tempoClass = TempoClass.MID,
            confidence = 0.6,
            source = FeatureSource.PRIOR,
        ),
        pool = CandidatePool.AFFINITY,
    )

    private fun decideCtx() = DecisionContext(
        surface = SourceSurface.USER_QUEUE,
        block = blockOf(now),
        dayKind = dayKindOf(now),
        seedTrackIds = listOf("seed"),
        seedArtists = listOf("arijit singh"),
        requested = 10,
    )

    private fun listen(
        id: String,
        artist: String,
        startedTs: Long,
        ratio: Double = 1.0,
    ): ListenRecord {
        val durationMs = 210_000.0
        return ListenRecord(
            trackId = id,
            artist = artist,
            title = "Song $id",
            energy = 0.5,
            valence = 0.5,
            sessionId = "s-focus",
            surface = SourceSurface.USER_QUEUE,
            startedTs = startedTs,
            listenedMs = Math.round(durationMs * ratio).toDouble(),
            durationMs = durationMs,
            completionRatio = ratio,
            grade = if (ratio >= 0.95) ListenGrade.COMPLETED else ListenGrade.EARLY_SKIP,
            wasRecommended = false,
            explorationSlot = false,
        )
    }

    @Test
    @DisplayName("C15: boost ×2 in artistAffinity; mute blocks decide + shuffle + focus; NOT_FOR_ME −1.0 artist + mutedTracks immediate block")
    fun c15CorrectionsGate() = runBlocking {
        val base = profiled()
        val boosted = profiled(boost = 2.0)
        val baseAffinity = artistAffinity(base, "arijit singh", now)
        assertTrue(baseAffinity > 0.0)
        assertEquals(baseAffinity * 2.0, artistAffinity(boosted, "arijit singh", now), 1e-12)

        // ── decide: muted artist and muted track are hygiene-excluded ──
        val muted = profiled(boost = 2.0, mutedArtists = listOf("arijit singh"), mutedTracks = listOf("banned-track"))
        val ranked = decide(
            listOf(
                candidate("ari-muted", "arijit singh"),
                candidate("dil-ok", "diljit dosanjh"),
                candidate("banned-track", "diljit dosanjh"),
            ),
            decideCtx(),
            EngineDeps(profile = muted, session = SessionBrain(now).state, now = now),
        )
        val ids = ranked.map { it.trackId }
        assertFalse(ids.contains("ari-muted"), "muted artist leaked into decide: $ids")
        assertFalse(ids.contains("banned-track"), "muted track leaked into decide: $ids")
        assertTrue(ids.contains("dil-ok"), "unmuted candidate missing: $ids")

        // ── shuffle: muted artist rows never surface as recs ──
        val catalog = object : CatalogApi {
            override suspend fun search(query: String, limit: Int): List<Track> = emptyList()
            override suspend fun artistTracks(artist: String, limit: Int): List<Track> = when (artist.lowercase(Locale.ROOT)) {
                "diljit dosanjh" -> (0 until 8).map { track("dil-shuffle-$it", "Dil $it", "diljit dosanjh") }
                "arijit singh" -> (0 until 8).map { track("ari-shuffle-$it", "Ari $it", "arijit singh") }
                else -> emptyList()
            }
            override suspend fun trending(limit: Int): List<Track> = emptyList()
        }
        val upcoming = (0 until 16).map { track("up-$it", "Queue $it", "queue artist") }
        val recs = buildShuffleRecs(
            SurfaceCtx(
                api = catalog,
                profile = muted,
                session = SessionBrain(now).state,
                now = now,
            ),
            upcoming,
        )
        assertTrue(recs.isNotEmpty(), "shuffle produced nothing for the unmuted candidate pool")
        assertTrue(recs.all { it.artist == "diljit dosanjh" }, "muted artist leaked into shuffle: ${recs.map { it.artist }}")

        // ── focus: seed artist muted + top artist muted => pool only has unmuted ──
        val focusCalls = mutableListOf<String>()
        val focusCatalog = object : CatalogApi {
            override suspend fun search(query: String, limit: Int): List<Track> = emptyList()
            override suspend fun artistTracks(artist: String, limit: Int): List<Track> {
                focusCalls.add(artist)
                return when (artist.lowercase(Locale.ROOT)) {
                    "diljit dosanjh" -> listOf(
                        track("dil-calm", "Calm Diljit", "diljit dosanjh"),
                        track("muted-sneak", "Muted Sneak", "arijit singh"),
                    )
                    "arijit singh" -> listOf(track("ari-calm", "Calm Arijit", "arijit singh"))
                    else -> emptyList()
                }
            }
            override suspend fun trending(limit: Int): List<Track> = emptyList()
        }
        val focusSeed = track("seed-muted", "Seed", "arijit singh")
        val picks = focusPicks(
            api = focusCatalog,
            profile = muted,
            now = now,
            seed = focusSeed,
            bakedLookup = { _, _ -> BakedFeatures(e = 0.2, v = 0.5, d = 0.3) },
        )
        assertEquals(listOf("dil-calm"), picks.map { it.id })
        assertTrue(focusCalls.none { it.equals("arijit singh", true) }, "muted artist entered focus pool: $focusCalls")
        assertFalse(picks.any { it.artist == "arijit singh" })

        // ── NOT_FOR_ME: mutedTracks immediate block + −1.0 artist bump ──
        val listens = (0 until 6).map { i ->
            listen("nfm-l$i", "arijit singh", now - 3_600_000L + i * 60_000L)
        }
        val sessions = listOf(
            SessionRecord(
                id = "s-focus",
                startTs = now - 3_600_000L,
                endTs = now - 1000L,
                daypart = BlockName.EVENING,
                dayKind = DayKind.WEEKDAY,
                trackCount = listens.size,
                totalListenMs = listens.sumOf { it.listenedMs },
            ),
        )
        val clean = buildProfile(listens, emptyList(), sessions, BuildOptions(now = now))
        val nfm = LedgerEvent(
            id = "e-nfm",
            ts = now - 1000L,
            type = EventType.NOT_FOR_ME,
            sessionId = "s-focus",
            trackId = "t-hate",
            payload = mapOf("artist" to "arijit singh"),
        )
        val withNfm = buildProfile(listens, listOf(nfm), sessions, BuildOptions(now = now))
        assertTrue(withNfm.corrections.mutedTracks.contains("t-hate"))
        assertNotNull(clean.artists["arijit singh"])
        assertNotNull(withNfm.artists["arijit singh"])
        assertEquals(
            clean.artists["arijit singh"]!!.w - 1.0,
            withNfm.artists["arijit singh"]!!.w,
            1e-12,
        )
        val nfmRanked = decide(
            listOf(
                candidate("t-hate", "someone else"),
                candidate("ok-track", "diljit dosanjh"),
            ),
            decideCtx(),
            EngineDeps(profile = withNfm, session = SessionBrain(now).state, now = now),
        )
        val nfmIds = nfmRanked.map { it.trackId }
        assertFalse(nfmIds.contains("t-hate"), "NOT_FOR_ME muted track must block immediately: $nfmIds")
        assertTrue(nfmIds.contains("ok-track"))
    }

    @Test
    @DisplayName("C46: focus pool is seed-first, profile-second, case-insensitive dedup, muted removed; row muting uses primary artist")
    fun c46PoolHelpers() {
        val pool = buildFocusArtistPool(
            FocusArtistInput(
                seedArtist = "Arijit Singh",
                topArtists = listOf("arijit singh", "Diljit Dosanjh", "diljit dosanjh", "Muted Act"),
                mutedArtists = listOf(" muted act "),
            ),
        )
        assertEquals(listOf("Arijit Singh", "Diljit Dosanjh"), pool)
        assertEquals("A", primaryArtistOfRow("A, B & C"))
        assertEquals("A", primaryArtistOfRow(" A & B "))
        assertEquals("Solo", primaryArtistOfRow("Solo"))

        assertTrue(isMutedRow("Muted Act, Other", listOf("muted act")))
        assertTrue(isMutedRow("MUTED ACT & Other", listOf("Muted Act")))
        assertFalse(isMutedRow("Other, Muted Act", listOf("muted act")))
        assertFalse(isMutedRow("Clean Act", listOf("muted act")))
    }

    @Test
    @DisplayName("C46: baked-gated pool (e≤0.45) drops bangers and unverified rows; filterClean drops explicit; dedup by recordingKey")
    fun c46BakedGate() {
        assertEquals(0.45, Focus.MAX_ENERGY, 1e-12)
        assertEquals(12, Focus.PICKS_COUNT)
        setFeatureTableForTests(
            MapFeatureTable(
                version = "t",
                bakedAt = "t",
                rows = mapOf(
                    recordingKeyOf("calm one", "billie eilish") to BakedFeatures(0.23, 0.5, 0.3),
                    recordingKeyOf("hidden gem", "billie eilish") to BakedFeatures(0.42, 0.4, 0.3),
                    // Explicit row is ALSO a real baked low-energy candidate — only
                    // filterClean stands between it and the queue.
                    recordingKeyOf("explicit calm", "billie eilish") to BakedFeatures(0.42, 0.5, 0.3),
                    recordingKeyOf("too hot", "billie eilish") to BakedFeatures(0.8, 0.5, 0.3),
                ),
            ),
        )
        val profile = emptyProfile(now).apply {
            artists["billie eilish"] = AffinityEntry(1.0, now, 5, AffinitySource.HEART)
        }
        val catalog = object : CatalogApi {
            override suspend fun search(query: String, limit: Int): List<Track> = emptyList()
            override suspend fun artistTracks(artist: String, limit: Int): List<Track> = listOf(
                track("explicit-calm", "explicit calm", artist, explicit = true),
                track("hot", "too hot", artist),
                track("nobaked", "mystery no row", artist),
                track("calm1", "calm one", artist),
                track("calm1-dup", "calm one", artist),
                track("calm2", "hidden gem", artist),
            )
            override suspend fun trending(limit: Int): List<Track> = emptyList()
        }
        val picks = runBlocking { focusPicks(catalog, profile, now, seed = null) }
        val ids = picks.map { it.id }
        assertTrue(ids.contains("calm1"), "baked low-energy row missing: $ids")
        assertTrue(ids.contains("calm2"), "second baked low-energy row missing: $ids")
        assertFalse(ids.contains("explicit-calm"), "explicit row leaked: $ids")
        assertFalse(ids.contains("hot"), "energy > 0.45 row leaked: $ids")
        assertFalse(ids.contains("nobaked"), "no-baked row smuggled into pool pass: $ids")
        assertEquals(ids.distinct().size, ids.size)
        assertTrue(picks.size <= Focus.PICKS_COUNT)
        // calm1-dup shares recordingKey with calm1 -> only one survives.
        assertEquals(1, picks.count { it.title.equals("calm one", true) })
    }

    @Test
    @DisplayName("C46: dry affinity pool falls back to 'lofi focus study instrumental' search (requireBaked=false), clean + dedup + cap 12; kill switch/ledger gate empty")
    fun c46SearchFallbackAndGates() = runBlocking {
        setFeatureTableForTests(
            MapFeatureTable(
                version = "t",
                bakedAt = "t",
                rows = mapOf(
                    recordingKeyOf("too hot", "noise act") to BakedFeatures(0.9, 0.5, 0.3),
                ),
            ),
        )
        val searchCalls = mutableListOf<Pair<String, Int>>()
        val rows = mutableListOf(
            track("explicit-row", "explicit calm", "lofi act", explicit = true),
            track("hot-row", "too hot", "noise act"),
        ) + (0 until 15).map { i -> track("fallback-$i", "ambient piece $i", "lofi act $i") }
        val catalog = object : CatalogApi {
            override suspend fun search(query: String, limit: Int): List<Track> {
                searchCalls.add(query to limit)
                return rows.take(limit)
            }
            override suspend fun artistTracks(artist: String, limit: Int): List<Track> = emptyList()
            override suspend fun trending(limit: Int): List<Track> = emptyList()
        }
        val empty = emptyProfile(now)
        val picks = focusPicks(catalog, empty, now, seed = null)
        assertEquals(listOf("lofi focus study instrumental" to Focus.PICKS_COUNT), searchCalls)
        // The search returns 12 rows; two are hygiene/baked drops, leaving 10.
        assertEquals(10, picks.size)
        assertFalse(picks.any { it.id == "explicit-row" }, "explicit row leaked from fallback")
        assertFalse(picks.any { it.id == "hot-row" }, "high-energy baked row leaked from fallback")
        assertEquals(picks.map { it.id }.distinct().size, picks.size)

        searchCalls.clear()
        assertTrue(focusPicks(catalog, empty, now, seed = null, disabled = true).isEmpty())
        assertTrue(focusPicks(catalog, empty, now, seed = null, ledgerAvailable = false).isEmpty())
        assertTrue(searchCalls.isEmpty(), "gated calls must not touch the catalog")
    }
}
