package com.tsf.music.feature.ai

import com.tsf.music.core.mindbeat.AffinityEntry
import com.tsf.music.core.mindbeat.BlockName
import com.tsf.music.core.mindbeat.DayKind
import com.tsf.music.core.mindbeat.ListenRecord
import com.tsf.music.core.mindbeat.SessionRecord
import com.tsf.music.core.mindbeat.emptyProfile
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Calendar
import java.util.TimeZone

/**
 * F22 locks — exact port of the wave3 F7 Taste DNA behavior locks
 * (`tests/ai/wave3_wrapped_dna_locks.test.ts`): closed aggregate
 * payload, standard base64url vectors, lossless Hindi round-trip,
 * honest decode failures, deterministic blend, symmetric share floor.
 */
class TasteDnaTest {

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    private fun fixedNow(): Long = Calendar.getInstance(utc).apply {
        set(2026, Calendar.JANUARY, 15, 12, 34, 56)
        set(Calendar.MILLISECOND, 789)
    }.timeInMillis

    private fun mockAggregate(): TasteProfileAggregate = TasteProfileAggregate(
        artists = linkedMapOf(
            "arijit singh" to 4.2,
            "pritam" to 2.0,
            "dua lipa" to 1.1,
            "श्रेया घोषाल" to 0.7,
        ),
        genres = linkedMapOf(
            "bollywood" to 3.0,
            "__mood_calm" to 9.9,
            "pop" to 1.4,
        ),
        energyPrefMean = 0.62,
        valencePrefMean = 0.48,
    )

    private fun dna(
        artists: List<DnaWeight>,
        genres: List<DnaWeight> = emptyList(),
        energy: Double = 0.5,
        valence: Double = 0.5,
        at: Long = 0L,
    ): TasteDna = TasteDna(1, artists, genres, energy, valence, at)

    @Test
    @DisplayName("F22: buildTasteDna excludes __mood buckets, sorts by weight, rounds the centre")
    fun buildExcludesMoodAndSorts() {
        val built = buildTasteDna(mockAggregate(), fixedNow(), utc)
        assertEquals(listOf("bollywood", "pop"), built.genres.map { it.name })
        assertEquals("arijit singh", built.artists.first().name)
        assertEquals(0.62, built.energy, 1e-9)
        assertEquals(0.48, built.valence, 1e-9)
        assertEquals(1, built.version)
        assertEquals(localDayStart(fixedNow(), utc), built.at)
        val cal = Calendar.getInstance(utc).apply { timeInMillis = built.at }
        assertEquals(0, cal.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, cal.get(Calendar.MINUTE))
        assertEquals(0, cal.get(Calendar.SECOND))
        assertEquals(0, cal.get(Calendar.MILLISECOND))
    }

    @Test
    @DisplayName("F22: the payload carries ONLY the closed key set — no raw events, no trackIds")
    fun payloadIsClosedKeySet() {
        val built = buildTasteDna(mockAggregate(), fixedNow(), utc)
        val raw = encodeTasteDnaJson(built)
        val keys = Json.parseToJsonElement(raw).jsonObject.keys.sorted()
        assertEquals(listOf("artists", "at", "energy", "genres", "v", "valence"), keys)
        assertTrue(!raw.contains("trackId"))
        assertTrue(!raw.contains("listenedMs"))
        assertTrue(!raw.contains("sessionCount"))
        assertEquals(listOf("artists", "at", "energy", "genres", "v", "valence"), TasteDnaSpec.PAYLOAD_KEYS.sorted())
    }

    @Test
    @DisplayName("F22: artist and genre lists are bounded (20 artists / 8 genres)")
    fun listsAreBounded() {
        val artists = (0 until 30).associate { "artist $it" to (5.0 - it * 0.1) }
        val genres = (0 until 12).associate { "genre $it" to (3.0 - it * 0.1) }
        val built = buildTasteDna(
            TasteProfileAggregate(artists, genres),
            fixedNow(),
            utc,
        )
        assertTrue(built.artists.size <= 20)
        assertEquals(20, built.artists.size)
        assertEquals(8, built.genres.size)
        assertEquals(TasteDnaSpec.ARTIST_COUNT, 20)
        assertEquals(TasteDnaSpec.GENRE_COUNT, 8)
    }

    @Test
    @DisplayName("F22: standard base64url reference vectors match byte-for-byte")
    fun standardBase64UrlVectors() {
        val empty = dna(emptyList())
        assertEquals(
            "eyJ2IjoxLCJhcnRpc3RzIjpbXSwiZ2VucmVzIjpbXSwiZW5lcmd5IjowLjUsInZhbGVuY2UiOjAuNSwiYXQiOjB9",
            encodeTasteDna(empty),
        )
        val tilde = dna(listOf(DnaWeight("~~~", 1.0)))
        assertEquals(
            "eyJ2IjoxLCJhcnRpc3RzIjpbeyJuIjoifn5-IiwidyI6MX1dLCJnZW5yZXMiOltdLCJlbmVyZ3kiOjAuNSwidmFsZW5jZSI6MC41LCJhdCI6MH0",
            encodeTasteDna(tilde),
        )
    }

    @Test
    @DisplayName("F22: encode/decode round-trips losslessly including Devanagari names")
    fun roundTripsLosslessly() {
        val built = buildTasteDna(mockAggregate(), fixedNow(), utc)
        val code = encodeTasteDna(built)
        assertTrue(!code.contains("="))
        assertTrue(Regex("^[A-Za-z0-9\\-_]+$").matches(code))
        assertEquals(built, decodeTasteDna(code))
        assertNotNull(decodeTasteDna(code))
    }

    @Test
    @DisplayName("F22: corrupt, empty and wrong-version codes decode to null (never a crash)")
    fun corruptCodesReturnNull() {
        assertNull(decodeTasteDna(""))
        assertNull(decodeTasteDna("   "))
        assertNull(decodeTasteDna("not a code at all!!!"))
        assertNull(decodeTasteDna("aGVsbG8gd29ybGQ="))
        val built = buildTasteDna(mockAggregate(), fixedNow(), utc)
        val rogue = encodeTasteDna(built.copy(version = 99))
        assertNull(decodeTasteDna(rogue))
    }

    @Test
    @DisplayName("F22: copy/paste whitespace is tolerated and malformed entries are dropped")
    fun tolerantDecodeDropsMalformed() {
        val built = buildTasteDna(mockAggregate(), fixedNow(), utc)
        val code = encodeTasteDna(built)
        val wrapped = code.chunked(12).joinToString("\n")
        assertEquals(built, decodeTasteDna(wrapped))

        val raw = "{\"v\":1,\"artists\":[{\"n\":\"ok\",\"w\":1},{\"n\":\"\",\"w\":1}," +
            "{\"n\":\"bad weight\",\"w\":\"high\"},{\"n\":\"${"x".repeat(200)}\",\"w\":1}]," +
            "\"genres\":[{\"n\":\"__smuggled\",\"w\":9}],\"energy\":2,\"valence\":-3,\"at\":123}"
        val encoded = bytesToB64url(utf8Bytes(raw))
        val back = decodeTasteDna(encoded)
        assertNotNull(back)
        assertEquals(listOf("ok"), back!!.artists.map { it.name })
        assertEquals(emptyList<String>(), back.genres.map { it.name })
        assertEquals(1.0, back.energy, 1e-9)
        assertEquals(0.0, back.valence, 1e-9)
        assertEquals(123L, back.at)
    }

    @Test
    @DisplayName("F22: computeBlend is deterministic, key-order invariant and truth-conditioned")
    fun computeBlendBehavior() {
        val a = buildTasteDna(mockAggregate(), fixedNow(), utc)
        val b = buildTasteDna(
            TasteProfileAggregate(
                artists = linkedMapOf(
                    "arijit singh" to 2.2,
                    "the weeknd" to 3.0,
                    "dua lipa" to 1.0,
                ),
                genres = linkedMapOf("pop" to 2.0),
                energyPrefMean = 0.62,
                valencePrefMean = 0.48,
            ),
            fixedNow(),
            utc,
        )
        val blend = computeBlend(a, b)
        assertEquals(blend, computeBlend(a, b))
        assertEquals(setOf("arijit singh", "dua lipa"), blend.shared.map { it.name }.toSet())
        val bridgeNames = blend.bridge.map { it.name }
        assertTrue("pritam" in bridgeNames)
        assertTrue("the weeknd" in bridgeNames)
        assertTrue("arijit singh" !in bridgeNames)
        assertTrue(blend.bridge.all { it.from == "mine" || it.from == "theirs" })
        assertEquals((a.energy + b.energy) / 2.0, blend.energy, 1e-9)
        assertEquals((a.valence + b.valence) / 2.0, blend.valence, 1e-9)

        // KEY-ORDER invariance
        val mine = dna(listOf(DnaWeight("arijit singh", 5.0), DnaWeight("shubh", 3.0), DnaWeight("billie eilish", 2.0)))
        val theirs = dna(listOf(DnaWeight("billie eilish", 4.0), DnaWeight("arctic monkeys", 2.0)))
        val expected = computeBlend(mine, theirs)
        assertEquals(expected, computeBlend(mine.copy(artists = mine.artists.reversed()), theirs))
        assertEquals(expected, computeBlend(mine, theirs.copy(artists = theirs.artists.reversed())))
    }

    @Test
    @DisplayName("F22: blend ties break alphabetically and mine wins the cross-side seat")
    fun blendTies() {
        val mine = dna(
            listOf(DnaWeight("zed one", 5.0), DnaWeight("alpha two", 5.0), DnaWeight("mike three", 5.0)),
        )
        val theirs = dna(
            listOf(DnaWeight("zed one", 5.0), DnaWeight("alpha two", 5.0), DnaWeight("mike three", 5.0)),
        )
        val first = computeBlend(mine, theirs)
        assertEquals(listOf("alpha two", "mike three", "zed one"), first.shared.map { it.name })
        repeat(40) { assertEquals(first, computeBlend(mine, theirs)) }

        val mine2 = dna(listOf(DnaWeight("aaa solo", 5.0), DnaWeight("tie band", 5.0)))
        val theirs2 = dna(listOf(DnaWeight("zzz solo", 5.0), DnaWeight("tie band", 5.0)))
        val blend = computeBlend(mine2, theirs2)
        assertEquals(listOf("tie band"), blend.shared.map { it.name })
        assertEquals(listOf("aaa solo:mine", "zzz solo:theirs"), blend.bridge.map { "${it.name}:${it.from}" })
    }

    @Test
    @DisplayName("F22: DNA actions enforce the symmetric 3-artist floor and honest bad-code status")
    fun dnaActionsHonestStatuses() {
        val young = dna(listOf(DnaWeight("only one", 1.0), DnaWeight("only two", 0.5)))
        assertEquals(DnaShareResult.TooYoung, TasteDnaActions.shareCode(young))
        assertEquals(DnaBlendResult.TooYoung, TasteDnaActions.createBlend(young, "whatever"))
        assertEquals(DnaBlendResult.BadCode, TasteDnaActions.createBlend(buildTasteDna(mockAggregate(), fixedNow(), utc), "garbage!!!"))
        val mine = buildTasteDna(mockAggregate(), fixedNow(), utc)
        val share = TasteDnaActions.shareCode(mine)
        assertTrue(share is DnaShareResult.Code)
        val ready = TasteDnaActions.createBlend(mine, (share as DnaShareResult.Code).code)
        assertTrue(ready is DnaBlendResult.Ready)
        ready as DnaBlendResult.Ready
        assertTrue(ready.blend.shared.isNotEmpty())
        assertEquals(mine.artists.size, ready.blend.shared.size)
        assertEquals(
            "BLEND CREATED · 4 SONGS · 4 SHARED",
            TasteDnaActions.blendToastMessage(
                DnaBlendStatus.OK,
                added = 4,
                shared = ready.blend.shared.size,
            ),
        )
    }

    @Test
    @DisplayName("F22: Taste data export matches mindbeat.exportJSON (profile + 180d listens + sessions)")
    fun profileJsonExport() {
        val profile = emptyProfile(1000L).apply {
            sessionCount = 4
            artists["arijit singh"] = AffinityEntry(w = 2.5, lastEventTs = 900L, evidenceCount = 3)
        }
        val listen = ListenRecord(
            trackId = "track-1",
            artistId = "artist-1",
            artist = "Arijit Singh",
            title = "Kesariya",
            language = "hindi",
            genre = "bollywood",
            energy = 0.6,
            valence = 0.5,
            sessionId = "session-1",
            surface = SourceSurface.SEARCH,
            startedTs = 800L,
            listenedMs = 120_000.0,
            durationMs = 180_000.0,
            completionRatio = 0.67,
            grade = ListenGrade.COMPLETED,
            wasRecommended = false,
            explorationSlot = false,
        )
        val session = SessionRecord(
            id = "session-1",
            startTs = 700L,
            endTs = 900L,
            daypart = BlockName.NIGHT,
            dayKind = DayKind.WEEKDAY,
            trackCount = 3,
            totalListenMs = 360_000.0,
        )
        val now = 1234L
        val json = TasteExport.exportJson(profile, listOf(listen), listOf(session), now)
        val root = Json.parseToJsonElement(json).jsonObject
        assertEquals(listOf("exportedAt", "listens", "profile", "sessions"), root.keys.sorted())
        val exportedProfile = root["profile"]!!.jsonObject
        assertEquals(4, exportedProfile["sessionCount"]!!.jsonPrimitive.content.toInt())
        assertEquals(1000L, exportedProfile["builtAt"]!!.jsonPrimitive.content.toLong())
        assertEquals(1, exportedProfile["artists"]!!.jsonObject.size)
        val exportedListen = root["listens"]!!.jsonArray.single().jsonObject
        assertEquals("track-1", exportedListen["trackId"]!!.jsonPrimitive.content)
        assertEquals(120_000.0, exportedListen["listenedMs"]!!.jsonPrimitive.content.toDouble(), 0.0)
        val exportedSession = root["sessions"]!!.jsonArray.single().jsonObject
        assertEquals("session-1", exportedSession["id"]!!.jsonPrimitive.content)
        assertEquals(3, exportedSession["trackCount"]!!.jsonPrimitive.content.toInt())
        assertEquals(Instant.ofEpochMilli(now).toString(), root["exportedAt"]!!.jsonPrimitive.content)
        // Deterministic and private: no raw events, URLs, device ids or handles leak.
        assertEquals(json, TasteExport.exportJson(profile, listOf(listen), listOf(session), now))
        assertTrue(!json.contains("streamUrl"))
        assertTrue(!json.contains("http://"))
        assertTrue(!json.contains("https://"))
        assertTrue(!json.contains("deviceId"))
        assertTrue(json.contains("\n"))
    }
}
