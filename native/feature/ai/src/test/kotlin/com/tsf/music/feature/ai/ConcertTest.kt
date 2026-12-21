package com.tsf.music.feature.ai

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * F23 locks — exact Kotlin port of `tests/wave5_concert_locks.test.ts`
 * and `tests/fix_b1_b2_locks.test.ts` for the Concert Mode codec, the
 * resolvable row map, the ±500ms start plan and the exact Wire copy.
 *
 * The shipped TS test file labels Concert Mode as "F18", but the canonical
 * native invariant F18 is Search (owned by the search/integration lane).
 * Native Concert Mode is part of F23 Wire, so these locks use F23 IDs and
 * never claim the excluded F18 search invariant.
 */
class ConcertTest {

    private val now = 1_756_400_000_000L
    private val start = now + 30_000L

    private fun fixture(): List<ConcertInput> = listOf(
        ConcertInput(
            id = "a1",
            title = "Tum Hi Ho",
            artist = "Arijit Singh",
            duration = 261.2,
            streamUrl = "http://x/leak-me",
        ),
        ConcertInput(id = "b2", title = "Apna Bana Le", artist = "Sachin-Jigar"),
        ConcertInput(
            id = "c3",
            title = "कल हो ना हो",
            artist = "Sonu Nigam",
            artwork = "http://art/c3",
        ),
    )

    private fun b64(rawJson: String): String = bytesToB64url(utf8Bytes(rawJson))

    @Test
    @DisplayName("F23: concert codec round-trips losslessly in order with version and timestamps")
    fun codecRoundTrip() {
        val code = encodeConcert(fixture(), start, now)
        assertNotNull(code)
        val payload = decodeConcert(code)
        assertNotNull(payload)
        payload!!
        assertEquals(1, payload.v)
        assertEquals(1, payload.version)
        assertEquals(start, payload.startAt)
        assertEquals(now, payload.at)
        assertEquals(listOf("a1", "b2", "c3"), payload.tracks.map { it.id })
        assertEquals("Tum Hi Ho", payload.tracks[0].title)
        assertEquals("Arijit Singh", payload.tracks[0].artist)
        assertEquals("कल हो ना हो", payload.tracks[2].title)
        assertEquals("http://art/c3", payload.tracks[2].artwork)
        assertEquals(261, payload.tracks[0].duration)
        assertNull(payload.tracks[1].artwork)
        assertNull(payload.tracks[1].duration)
        assertEquals(code, encodeConcert(fixture(), start, now))
    }

    @Test
    @DisplayName("F23: encode strips streamUrl and decoder rejects every handle-poisoned payload")
    fun handleLaw() {
        val code = encodeConcert(fixture(), start, now)!!
        val payload = decodeConcert(code)!!
        for (track in payload.tracks) {
            assertFalse(encodeConcertJson(payload).contains("streamUrl"))
            assertFalse(encodeConcertJson(payload).contains("leak-me"))
            assertNotNull(track.id)
        }
        for (handle in listOf("streamUrl", "encryptedUrl", "previewUrl")) {
            val forged = b64(
                """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"t","artist":"a","$handle":"http://x/handle"}]}""",
            )
            assertNull(decodeConcert(forged), "handle $handle must be rejected")
        }
    }

    @Test
    @DisplayName("F23: decoder is tolerant of corruption/version/type errors and never fabricates a room")
    fun decoderTolerant() {
        assertNull(decodeConcert("!!!not-base64url!!!"))
        assertNull(decodeConcert("aGVsbG8gd29ybGQ="))
        assertNull(decodeConcert(""))
        assertNull(decodeConcert(null))
        assertNull(decodeConcert("   "))
        val wrongVersion = b64(
            """{"v":999,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"t","artist":"a"}]}""",
        )
        assertNull(decodeConcert(wrongVersion))
        val stringVersion = b64(
            """{"v":"1","startAt":$start,"at":$now,"tracks":[{"id":"x","title":"t","artist":"a"}]}""",
        )
        assertNull(decodeConcert(stringVersion))
        val stringStart = b64(
            """{"v":1,"startAt":"$start","at":$now,"tracks":[{"id":"x","title":"t","artist":"a"}]}""",
        )
        assertNull(decodeConcert(stringStart))
        val badSource = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"t","artist":"a","source":"napster"}]}""",
        )
        assertNull(decodeConcert(badSource))
        val nullSource = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"t","artist":"a","source":null}]}""",
        )
        assertNull(decodeConcert(nullSource))
        val badArtwork = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"t","artist":"a","artwork":42}]}""",
        )
        assertNull(decodeConcert(badArtwork))
        val badSaavnId = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"t","artist":"a","source":"saavn","saavnId":42}]}""",
        )
        assertNull(decodeConcert(badSaavnId))
        val unnamed = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"","artist":"a"}]}""",
        )
        assertNull(decodeConcert(unnamed))
        val emptyTracks = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[]}""",
        )
        assertNull(decodeConcert(emptyTracks))
        val nullArtwork = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"t","artist":"a","artwork":null}]}""",
        )
        assertNull(decodeConcert(nullArtwork))
        val nonArrayTracks = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":{}}""",
        )
        assertNull(decodeConcert(nonArrayTracks))
    }

    @Test
    @DisplayName("F23: non-number at becomes 0, non-number duration is ignored, duration rounds with 0.4 -> 0")
    fun tolerantFieldsAndRounding() {
        val nonNumberAt = decodeConcert(
            b64(
                """{"v":1,"startAt":$start,"at":"today","tracks":[{"id":"x","title":"t","artist":"a","duration":"120"}]}""",
            ),
        )
        assertNotNull(nonNumberAt)
        assertEquals(0L, nonNumberAt!!.at)
        assertNull(nonNumberAt.tracks[0].duration)

        val subHalf = pickConcertTrack(
            ConcertInput(id = "x", title = "t", artist = "a", duration = 0.4),
        )
        assertNotNull(subHalf)
        assertEquals(0, subHalf!!.duration!!)
        val rawJson = encodeConcertJson(
            ConcertPayload(1, start, now, listOf(subHalf)),
        )
        assertTrue(rawJson.contains("\"duration\":0"))
        // Decoding a 0 duration runs the picker again -> omitted like TS.
        assertNull(decodeConcert(encodeConcert(listOf(ConcertInput(id = "x", title = "t", artist = "a", duration = 0.4)), start, now)!!)!!.tracks[0].duration)

        assertNull(pickConcertTrack(ConcertInput(id = "x", title = "t", artist = "a", duration = 0.0))!!.duration)
        assertNull(pickConcertTrack(ConcertInput(id = "x", title = "t")))
        assertNull(pickConcertTrack(ConcertInput(id = "x", title = "t", artist = "a", duration = Double.NaN))?.duration)
    }

    @Test
    @DisplayName("F23: row caps reject forged over-cap fields and accept exactly 50 rows")
    fun rowCapsAndSlicing() {
        val picked = pickConcertTrack(
            ConcertInput(
                id = "i".repeat(250),
                title = "t".repeat(600),
                artist = "a".repeat(400),
                artwork = "r".repeat(1200),
                source = "saavn",
                saavnId = "s".repeat(250),
            ),
        )!!
        assertEquals(ConcertSpec.MAX_ID_CHARS, picked.id.length)
        assertEquals(ConcertSpec.MAX_TITLE_CHARS, picked.title.length)
        assertEquals(ConcertSpec.MAX_ARTIST_CHARS, picked.artist.length)
        assertEquals(ConcertSpec.MAX_ARTWORK_CHARS, picked.artwork!!.length)
        assertEquals(ConcertSpec.MAX_ID_CHARS, picked.saavnId!!.length)

        val big = List(51) { ConcertInput(id = "t$it", title = "s$it", artist = "a") }
        assertNull(encodeConcert(big, start, now))
        val exact50 = encodeConcert(big.take(50), start, now)
        assertNotNull(exact50)
        assertEquals(50, decodeConcert(exact50)!!.tracks.size)
        assertNull(encodeConcert(emptyList<ConcertInput>(), start, now))
        val allUnnamed = listOf(ConcertInput(id = "x"))
        assertNull(encodeConcert(allUnnamed, start, now))
        val mixedOversized = List(51) { i ->
            if (i == 7) ConcertInput(id = "t$i") else ConcertInput(id = "t$i", title = "s$i", artist = "a")
        }
        assertNull(encodeConcert(mixedOversized, start, now))
        val forged51 = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[""" +
                (0 until 51).joinToString(",") { """{"id":"t$it","title":"s$it","artist":"a"}""" } +
                "]}",
        )
        assertNull(decodeConcert(forged51))
        val overCapTitle = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"${"t".repeat(501)}","artist":"a"}]}""",
        )
        assertNull(decodeConcert(overCapTitle))
        val overCapArtist = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"t","artist":"${"a".repeat(301)}"}]}""",
        )
        assertNull(decodeConcert(overCapArtist))
        val overCapId = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"${"i".repeat(201)}","title":"t","artist":"a"}]}""",
        )
        assertNull(decodeConcert(overCapId))
        val overCapArtwork = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"t","artist":"a","artwork":"${"r".repeat(1001)}"}]}""",
        )
        assertNull(decodeConcert(overCapArtwork))
        val overCapSaavnId = b64(
            """{"v":1,"startAt":$start,"at":$now,"tracks":[{"id":"x","title":"t","artist":"a","source":"saavn","saavnId":"${"s".repeat(201)}"}]}""",
        )
        assertNull(decodeConcert(overCapSaavnId))
    }

    @Test
    @DisplayName("F23: code-length cap is enforced on sight before decode and symmetrically on encode")
    fun codeLengthCap() {
        assertNull(decodeConcert("A".repeat(ConcertSpec.MAX_CODE_CHARS + 1)))
        val hugeTitle = listOf(ConcertInput(id = "t0", title = "x".repeat(262_144), artist = "a"))
        val code = encodeConcert(hugeTitle, start, now)
        assertNotNull(code)
        assertTrue(code!!.length < 2000)
        assertTrue(code.length <= ConcertSpec.MAX_CODE_CHARS)
        val payload = decodeConcert(code)!!
        assertEquals(ConcertSpec.MAX_TITLE_CHARS, payload.tracks[0].title.length)
        assertEquals(utf8Bytes("ok").size, 2)
        assertEquals(65_536, ConcertSpec.MAX_CODE_CHARS)
        assertEquals(500, ConcertSpec.MAX_TITLE_CHARS)
        assertEquals(300, ConcertSpec.MAX_ARTIST_CHARS)

        // 50 max-length name/artist rows still encode (the cap leaves real rooms alone).
        val maxNames = List(50) { i ->
            ConcertInput(id = "t$i", title = "T".repeat(500), artist = "A".repeat(300))
        }
        val maxNamesCode = encodeConcert(maxNames, start, now)
        assertNotNull(maxNamesCode)
        val maxNamesPayload = decodeConcert(maxNamesCode)
        assertEquals(50, maxNamesPayload!!.tracks.size)
        assertEquals(500, maxNamesPayload.tracks[0].title.length)

        // 50 fat rows trip the CODE cap (never a silently trimmed room).
        val fat = List(50) { i ->
            ConcertInput(
                id = "t$i",
                title = "T".repeat(500),
                artist = "A".repeat(300),
                artwork = "h".repeat(1000),
            )
        }
        assertNull(encodeConcert(fat, start, now))
        // dead band: legal fields whose JSON fits but whose base64url code exceeds the cap.
        val deadBand = List(50) { i ->
            ConcertInput(
                id = "t$i",
                title = "T".repeat(500),
                artist = "A".repeat(300),
                artwork = "h".repeat(300),
            )
        }
        assertNull(encodeConcert(deadBand, start, now))
        // just under the code cap round-trips end-to-end.
        val nearCap = List(50) { i ->
            ConcertInput(
                id = "t$i",
                title = "T".repeat(500),
                artist = "A".repeat(300),
                artwork = "h".repeat(60),
            )
        }
        val nearCode = encodeConcert(nearCap, start, now)
        assertNotNull(nearCode)
        assertTrue(nearCode!!.length <= ConcertSpec.MAX_CODE_CHARS)
        assertEquals(50, decodeConcert(nearCode)!!.tracks.size)

        // A valid payload whose code exceeds the cap is refused ON SIGHT by decode.
        val validButHuge = bytesToB64url(
            utf8Bytes(
                "{\"v\":1,\"startAt\":$start,\"at\":$now,\"tracks\":[" +
                    (0 until 50).joinToString(",") { i ->
                        "{\"id\":\"t$i\",\"title\":\"${"T".repeat(500)}\",\"artist\":\"${"A".repeat(300)}\",\"artwork\":\"${"h".repeat(1000)}\"}"
                    } +
                    "]}",
            ),
        )
        assertTrue(validButHuge.length > ConcertSpec.MAX_CODE_CHARS)
        assertNull(decodeConcert(validButHuge))
    }

    @Test
    @DisplayName("F23: start plan respects the exact ±500ms drift boundary and never waits negative")
    fun startPlanBoundary() {
        val payload = ConcertPayload(1, start, now, listOf(ConcertTrack("x", "t", "a")))
        val early = concertStartPlan(payload, now)
        assertEquals(30_000L, early.delayMs)
        assertFalse(early.late)
        val onTime = concertStartPlan(payload, start)
        assertEquals(0L, onTime.delayMs)
        assertFalse(onTime.late)
        val driftEdge = concertStartPlan(payload, start + ConcertSpec.CLOCK_DRIFT_MS)
        assertEquals(0L, driftEdge.delayMs)
        assertFalse(driftEdge.late)
        val late = concertStartPlan(payload, start + ConcertSpec.CLOCK_DRIFT_MS + 1)
        assertEquals(0L, late.delayMs)
        assertTrue(late.late)
    }

    @Test
    @DisplayName("F23: concertRowToTrack maps explicitly and carries only rescue identifiers, never handles")
    fun rowToTrackMapping() {
        val saavn = concertRowToTrack(
            ConcertTrack("saavn-abc", "T", "A", source = "saavn", saavnId = "abc"),
        )
        assertEquals("saavn-abc", saavn.id)
        assertEquals(TrackSource.SAAVN, saavn.source)
        assertEquals("abc", saavn.saavnId)
        assertFalse(saavn.previewOnly)
        assertNull(saavn.encryptedUrl)
        assertNull(saavn.previewUrl)

        val legacy = concertRowToTrack(ConcertTrack("x", "T", "A"))
        assertEquals(TrackSource.SAAVN, legacy.source)
        assertNull(legacy.saavnId)
        assertEquals("", legacy.artwork)
        assertEquals(0.0, legacy.duration, 0.0)
        assertNull(legacy.encryptedUrl)
        assertNull(legacy.previewUrl)

        val itunes = concertRowToTrack(
            ConcertTrack("i1", "T", "A", artwork = "art", duration = 30, source = "itunes", saavnId = "ignored"),
        )
        assertEquals(TrackSource.ITUNES, itunes.source)
        assertNull(itunes.saavnId)
        assertEquals("art", itunes.artwork)
        assertEquals(30.0, itunes.duration, 0.0)

        val youtube = concertRowToTrack(ConcertTrack("y1", "T", "A", source = "youtube"))
        assertEquals(TrackSource.YOUTUBE, youtube.source)

        val zeroDuration = concertRowToTrack(ConcertTrack("z", "T", "A", duration = 0))
        assertEquals(0.0, zeroDuration.duration, 0.0)

        val fromTrack = encodeConcert(
            listOf(
                Track(
                    id = "tr1",
                    title = "T",
                    artist = "A",
                    artwork = "",
                    duration = 200.4,
                    source = TrackSource.SAAVN,
                    saavnId = "sid",
                    encryptedUrl = "http://secret",
                ),
            ),
            start,
            now,
        )
        val decoded = decodeConcert(fromTrack)!!
        assertEquals(200, decoded.tracks[0].duration!!)
        assertEquals("saavn", decoded.tracks[0].source)
        assertEquals("sid", decoded.tracks[0].saavnId)
        assertFalse(encodeConcertJson(decoded).contains("secret"))
        assertEquals(1, concertRowToTracks(decoded).size)
    }

    @Test
    @DisplayName("F23: concert toast copy pins the exact start/join/footer strings")
    fun concertMessagesExact() {
        assertEquals("JOIN THE ROOM", ConcertMessages.joinLabel())
        assertEquals("READING THE ROOM…", ConcertMessages.READING_ROOM)
        assertEquals("THAT CODE DID NOT PARSE — ASK FOR A FRESH ONE", ConcertMessages.PARSE_FAILED)
        assertEquals("THE ROOM DID NOT RESOLVE — ASK FOR A FRESH CODE", ConcertMessages.RESOLVE_FAILED)
        assertEquals(
            "NO SERVER — THE CODE IS THE ROOM · EACH PHONE STARTS ON ITS OWN CLOCK (±500MS IS REAL)",
            ConcertMessages.foot(),
        )
        assertEquals(
            "CONCERT QUEUED · 12 SONGS · CLOCKS MAY DRIFT ±500MS",
            ConcertMessages.joinedMessage(12, late = false),
        )
        assertEquals(
            "JOINED IN PROGRESS · 8 SONGS — THEY ARE AHEAD OF YOU",
            ConcertMessages.joinedMessage(8, late = true),
        )
        assertEquals(
            "THE ROOM STARTS IN 2S — KEEP THE APP OPEN",
            ConcertMessages.startsInMessage(1_501L),
        )
        assertEquals(
            "THE ROOM STARTS IN 1S — KEEP THE APP OPEN",
            ConcertMessages.startsInMessage(1_000L),
        )
        assertEquals(
            "THE ROOM STARTS IN 3S — KEEP THE APP OPEN",
            ConcertMessages.startsInMessage(2_001L),
        )
        assertEquals("LATE NIGHT", ConcertMessages.upper("late night"))
    }
}
