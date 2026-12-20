package com.tsf.music.feature.ai

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.util.Locale
import kotlin.math.roundToInt

/**
 * CONCERT MODE (F23 / F18) — exact Kotlin port of `src/ai/concert.ts`.
 *
 * A concert code is a base64url UTF-8 JSON envelope carrying a playlist's
 * nameable identifiers and one synchronized start timestamp. Stream
 * handles (`streamUrl` / `encryptedUrl` / `previewUrl`) can never enter
 * the payload: the input shape does not expose them, the encoder strips
 * field-by-field, and decode rejects any forged code that carries one.
 *
 * Decoding is tolerant: corruption, wrong version, forged over-cap fields,
 * handle-poisoned rows and oversized codes all return null — the UI shows
 * the honest failure toast instead of inventing a room.
 */
object ConcertSpec {
    const val VERSION = 1
    const val MAX_TRACKS = 50
    const val CLOCK_DRIFT_MS = 500L
    const val SHARE_LEAD_IN_MS = 30_000L
    const val JOIN_SCHEDULE_THRESHOLD_MS = 1_500L
    const val MAX_CODE_CHARS = 65_536
    const val MAX_TITLE_CHARS = 500
    const val MAX_ARTIST_CHARS = 300
    const val MAX_ID_CHARS = 200
    const val MAX_ARTWORK_CHARS = 1_000

    val SOURCES: Set<String> = setOf("saavn", "itunes", "youtube")
}

data class ConcertInput(
    val id: String,
    val title: String? = null,
    val artist: String? = null,
    val artwork: String? = null,
    val duration: Double? = null,
    val source: String? = null,
    val saavnId: String? = null,
    /** Offered on the way in by legacy callers; stripped by pickConcertTrack. */
    val streamUrl: String? = null,
) {
    companion object {
        fun fromTrack(track: Track): ConcertInput = ConcertInput(
            id = track.id,
            title = track.title,
            artist = track.artist,
            artwork = track.artwork.takeIf { it.isNotEmpty() },
            duration = track.duration,
            source = track.source.wire,
            saavnId = track.saavnId,
            streamUrl = track.streamUrl,
        )
    }
}

data class ConcertTrack(
    val id: String,
    val title: String,
    val artist: String,
    val artwork: String? = null,
    val duration: Int? = null,
    val source: String? = null,
    val saavnId: String? = null,
)

data class ConcertPayload(
    val version: Int,
    val startAt: Long,
    val at: Long,
    val tracks: List<ConcertTrack>,
) {
    /** TypeScript payload spelling (`v`) for parity with the codec shape. */
    val v: Int get() = version
}

data class ConcertStartPlan(val delayMs: Long, val late: Boolean)

private fun sliceCap(value: String, cap: Int): String =
    if (value.length > cap) value.substring(0, cap) else value

/** Field-by-field picker: nameable rows only; no stream handle survives. */
fun pickConcertTrack(input: ConcertInput): ConcertTrack? {
    if (input.id.isEmpty() || input.title.isNullOrEmpty() || input.artist.isNullOrEmpty()) return null
    val source = input.source?.takeIf { it in ConcertSpec.SOURCES }
    // TS keeps `Math.round(duration)` whenever the raw input is > 0
    // (so a sub-half-second value honestly serializes as `duration: 0`).
    val duration = input.duration
        ?.takeIf { it.isFinite() && it > 0.0 }
        ?.roundToInt()
    return ConcertTrack(
        id = sliceCap(input.id, ConcertSpec.MAX_ID_CHARS),
        title = sliceCap(input.title, ConcertSpec.MAX_TITLE_CHARS),
        artist = sliceCap(input.artist, ConcertSpec.MAX_ARTIST_CHARS),
        artwork = input.artwork?.takeIf { it.isNotEmpty() }
            ?.let { sliceCap(it, ConcertSpec.MAX_ARTWORK_CHARS) },
        duration = duration,
        source = source,
        saavnId = if (source == "saavn" && !input.saavnId.isNullOrEmpty()) {
            sliceCap(input.saavnId, ConcertSpec.MAX_ID_CHARS)
        } else {
            null
        },
    )
}

/** Encode from the app's Track rows through the stripping picker. */
@JvmName("encodeConcertTracks")
fun encodeConcert(playlist: List<Track>, startAt: Long, now: Long = todayStartMillis()): String? =
    encodeConcert(playlist.map { ConcertInput.fromTrack(it) }, startAt, now)

/**
 * Encode the room. The row-count cap counts the INPUT (an unnamed row
 * cannot be smuggled past the refusal); the size gate runs on the
 * finished base64url code so sender and receiver share one boundary.
 */
fun encodeConcert(playlist: List<ConcertInput>, startAt: Long, now: Long = todayStartMillis()): String? {
    if (playlist.size > ConcertSpec.MAX_TRACKS) return null
    val tracks = playlist.mapNotNull { pickConcertTrack(it) }
    if (tracks.isEmpty()) return null
    val json = encodeConcertJson(ConcertPayload(ConcertSpec.VERSION, startAt, now, tracks))
    val code = bytesToB64url(utf8Bytes(json))
    if (code.length > ConcertSpec.MAX_CODE_CHARS) return null
    return code
}

fun encodeConcertJson(payload: ConcertPayload): String {
    val sb = StringBuilder(128)
    sb.append('{')
    sb.append("\"v\":").append(payload.version)
    sb.append(",\"startAt\":").append(payload.startAt)
    sb.append(",\"at\":").append(payload.at)
    sb.append(",\"tracks\":[")
    payload.tracks.forEachIndexed { index, track ->
        if (index > 0) sb.append(',')
        sb.append("{")
        sb.append("\"id\":").append(jsonString(track.id))
        sb.append(",\"title\":").append(jsonString(track.title))
        sb.append(",\"artist\":").append(jsonString(track.artist))
        track.artwork?.let { sb.append(",\"artwork\":").append(jsonString(it)) }
        track.duration?.let { sb.append(",\"duration\":").append(it) }
        track.source?.let { sb.append(",\"source\":").append(jsonString(it)) }
        track.saavnId?.let { sb.append(",\"saavnId\":").append(jsonString(it)) }
        sb.append('}')
    }
    sb.append("]}")
    return sb.toString()
}

private fun todayStartMillis(): Long {
    val cal = java.util.Calendar.getInstance()
    cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
    cal.set(java.util.Calendar.MINUTE, 0)
    cal.set(java.util.Calendar.SECOND, 0)
    cal.set(java.util.Calendar.MILLISECOND, 0)
    return cal.timeInMillis
}

private fun JsonElement.stringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Only finite JSON numbers pass — strings/booleans/null do not coerce. */
private fun JsonElement.numberOrNull(): Double? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.doubleOrNull?.takeIf { it.isFinite() }
}

/**
 * Tolerant decoder: refuses oversized input on sight before any
 * base64/JSON work, then validates version, timestamps, row counts,
 * per-field caps, provider identifiers and the no-handle law.
 */
fun decodeConcert(code: String?): ConcertPayload? {
    if (code.isNullOrEmpty()) return null
    if (code.length > ConcertSpec.MAX_CODE_CHARS) return null
    return try {
        val text = bytesToUtf8(b64urlToBytes(code))
        decodeConcertElement(Json.parseToJsonElement(text))
    } catch (_: Exception) {
        null
    }
}

private fun decodeConcertElement(root: JsonElement): ConcertPayload? {
    val obj = root as? JsonObject ?: return null
    val version = obj["v"]?.numberOrNull() ?: return null
    if (version != ConcertSpec.VERSION.toDouble()) return null
    val startAt = obj["startAt"]?.numberOrNull()?.toLong() ?: return null
    // TS tolerates a non-number `at` by treating it as 0 (never rejecting).
    val at = obj["at"]?.numberOrNull()?.toLong() ?: 0L
    val tracksRaw = obj["tracks"] as? JsonArray ?: return null
    if (tracksRaw.isEmpty() || tracksRaw.size > ConcertSpec.MAX_TRACKS) return null
    val tracks = ArrayList<ConcertTrack>(tracksRaw.size)
    for (element in tracksRaw) {
        val trackObj = element as? JsonObject ?: return null
        val id = trackObj["id"]?.stringOrNull() ?: return null
        if (id.isEmpty() || id.length > ConcertSpec.MAX_ID_CHARS) return null
        val title = trackObj["title"]?.stringOrNull() ?: return null
        if (title.isEmpty() || title.length > ConcertSpec.MAX_TITLE_CHARS) return null
        val artist = trackObj["artist"]?.stringOrNull() ?: return null
        if (artist.isEmpty() || artist.length > ConcertSpec.MAX_ARTIST_CHARS) return null
        if (trackObj.containsKey("streamUrl") ||
            trackObj.containsKey("encryptedUrl") ||
            trackObj.containsKey("previewUrl")
        ) {
            return null
        }
        val artwork = if (trackObj.containsKey("artwork")) {
            val value = trackObj["artwork"]?.stringOrNull() ?: return null
            if (value.length > ConcertSpec.MAX_ARTWORK_CHARS) return null
            value
        } else {
            null
        }
        // Non-number duration is ignored by the picker (like TS); numeric
        // values ride raw so pickConcertTrack applies the >0 + Math.round
        // rule exactly (including the 0.4 -> 0 edge).
        val duration = trackObj["duration"]?.numberOrNull()
        val source = if (trackObj.containsKey("source")) {
            val value = trackObj["source"]?.stringOrNull() ?: return null
            if (value !in ConcertSpec.SOURCES) return null
            value
        } else {
            null
        }
        val saavnId = if (trackObj.containsKey("saavnId")) {
            val value = trackObj["saavnId"]?.stringOrNull() ?: return null
            if (value.length > ConcertSpec.MAX_ID_CHARS) return null
            value
        } else {
            null
        }
        val picked = pickConcertTrack(
            ConcertInput(
                id = id,
                title = title,
                artist = artist,
                artwork = artwork,
                duration = duration,
                source = source,
                saavnId = saavnId,
            ),
        ) ?: return null
        tracks.add(picked)
    }
    return ConcertPayload(ConcertSpec.VERSION, startAt, at, tracks)
}

/** Explicit field-by-field mapping to the player's Track shape — no blind cast, no handle. */
fun concertRowToTrack(track: ConcertTrack): Track {
    val source = when (track.source) {
        "itunes" -> TrackSource.ITUNES
        "youtube" -> TrackSource.YOUTUBE
        else -> TrackSource.SAAVN
    }
    return Track(
        id = track.id,
        title = track.title,
        artist = track.artist,
        artwork = track.artwork ?: "",
        duration = track.duration?.takeIf { it > 0 }?.toDouble() ?: 0.0,
        source = source,
        saavnId = if (track.source == "saavn" && !track.saavnId.isNullOrEmpty()) {
            track.saavnId
        } else {
            null
        },
        previewOnly = false,
    )
}

fun concertRowToTracks(payload: ConcertPayload): List<Track> = payload.tracks.map { concertRowToTrack(it) }

/**
 * Receiver start plan: max(now, startAt) is the delay; late only beyond
 * the disclosed ±500ms clock-drift window (never a negative wait).
 */
fun concertStartPlan(payload: ConcertPayload, now: Long): ConcertStartPlan {
    val delayMs = payload.startAt - now
    return ConcertStartPlan(
        delayMs = maxOf(0L, delayMs),
        late = delayMs < -ConcertSpec.CLOCK_DRIFT_MS,
    )
}

// Wire-copy helpers shared by the screen and host callbacks (exact TS strings).
object ConcertMessages {
    const val PARSE_FAILED = "THAT CODE DID NOT PARSE — ASK FOR A FRESH ONE"
    const val RESOLVE_FAILED = "THE ROOM DID NOT RESOLVE — ASK FOR A FRESH CODE"
    const val READING_ROOM = "READING THE ROOM…"

    fun joinedMessage(queued: Int, late: Boolean): String =
        if (late) {
            "JOINED IN PROGRESS · $queued SONGS — THEY ARE AHEAD OF YOU"
        } else {
            "CONCERT QUEUED · $queued SONGS · CLOCKS MAY DRIFT ±${ConcertSpec.CLOCK_DRIFT_MS}MS"
        }

    fun startsInMessage(delayMs: Long): String {
        val seconds = kotlin.math.ceil(delayMs / 1000.0).toLong()
        return "THE ROOM STARTS IN ${seconds}S — KEEP THE APP OPEN"
    }

    fun joinLabel(): String = "JOIN THE ROOM"
    fun foot(): String =
        "NO SERVER — THE CODE IS THE ROOM · EACH PHONE STARTS ON ITS OWN CLOCK (±${ConcertSpec.CLOCK_DRIFT_MS}MS IS REAL)"

    fun upper(value: String): String = value.uppercase(Locale.ROOT)
}
