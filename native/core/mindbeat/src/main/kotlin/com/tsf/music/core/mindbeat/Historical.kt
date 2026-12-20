package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.EventType

/**
 * TIME MACHINE (MAGNUM OPUS · F9) — "This Day Last Year", ported from
 * `src/ai/core/historical.ts`.
 *
 * The fold is a PURE function over (events → day summaries): per track the
 * day credits the MAXIMUM listenedMs observed among that day's events
 * (heartbeats are monotonic; TRACK_END/SKIP carries the final value) —
 * never the sum. Minutes = Σ (max ms ≥ 30s ? ms : 0). Streams = #tracks
 * with ≥ 30s. Cross-pass merges SUM (disjoint event sets on the success
 * path); day splits merge by SUM. Missing metadata is the honest
 * 'Unknown' — never fabricated.
 */

private const val STREAM_MIN_MS = 30000.0

fun encodeMinutes(minutes: Double): Double = Math.round(minutes * 100.0) / 100.0

fun encodeTrackList(tracks: List<HistoricalTrack>): List<List<Any>> =
    tracks.map { listOf(it.id, it.title, it.artist, it.plays) }

fun encodeArtistList(artists: List<HistoricalArtist>): List<List<Any>> =
    artists.map { listOf(it.name, it.plays) }

fun foldEventsIntoDays(
    events: List<LedgerEvent>,
    existing: Map<String, HistoricalDay>,
    topN: Int = History.TOP_N,
    meta: Map<String, TrackMeta>? = null,
): Map<String, HistoricalDay> {
    val out = LinkedHashMap<String, HistoricalDay>()
    for ((k, v) in existing) {
        out[k] = v.copy(topTracks = v.topTracks.toList(), topArtists = v.topArtists.toList())
    }

    class TrackFold(var ms: Double, var title: String, var artist: String)
    class DayFold(val dayStartTs: Long, val tracks: LinkedHashMap<String, TrackFold>)

    val days = LinkedHashMap<String, DayFold>()
    fun dayOf(ts: Long): DayFold {
        val key = dayKeyOf(ts)
        return days.getOrPut(key) { DayFold(dayStartOf(ts), LinkedHashMap()) }
    }

    for (e in events) {
        val trackId = e.trackId ?: ""
        if (trackId.isEmpty()) continue
        val day = dayOf(e.ts)
        val p = e.payload
        val m = meta?.get(trackId)
        val t = day.tracks.getOrPut(trackId) { TrackFold(0.0, m?.title ?: "", m?.artist ?: "") }
        when (e.type) {
            EventType.TRACK_START -> {
                val title = p["title"]
                if (title is String) t.title = title
                // the artist NAME arrives via the listen-table join (m) —
                // the event payload never carries one in the producer shape.
                if (t.artist.isEmpty() && !m?.artist.isNullOrEmpty()) t.artist = m!!.artist!!
                if (t.artist.isEmpty()) {
                    val pa = p["artist"]
                    if (pa is String) t.artist = pa // legacy/fallback
                }
            }
            EventType.TRACK_HEARTBEAT, EventType.TRACK_END, EventType.TRACK_SKIP -> {
                val elapsed = numberOrNull(p["elapsedMs"])
                if (elapsed != null && elapsed.isFinite()) t.ms = maxOf(t.ms, elapsed)
                if (t.artist.isEmpty() && !m?.artist.isNullOrEmpty()) t.artist = m!!.artist!!
                if (t.artist.isEmpty()) {
                    val pa = p["artist"]
                    if (pa is String) t.artist = pa
                }
                if (t.title.isEmpty() && !m?.title.isNullOrEmpty()) t.title = m!!.title!!
            }
            else -> Unit
        }
    }

    for ((key, fold) in days) {
        val prev = out[key]
        var minutesFold = 0.0
        var streamsFold = 0
        val tracksFold = mutableListOf<HistoricalTrack>()
        for ((id, t) in fold.tracks) {
            if (t.ms >= STREAM_MIN_MS) {
                minutesFold += t.ms / 60000.0
                streamsFold += 1
                tracksFold.add(
                    HistoricalTrack(
                        id = id,
                        title = t.title.ifEmpty { "Unknown" },
                        artist = t.artist.ifEmpty { "Unknown" },
                        plays = 1,
                    ),
                )
            }
        }
        // Strongest first, then title asc — deterministic tiebreak.
        val sortedTracks = tracksFold.sortedWith(
            compareByDescending<HistoricalTrack> { fold.tracks[it.id]?.ms ?: 0.0 }
                .thenBy { it.title },
        )
        val artistsFold = topArtistsOf(sortedTracks)

        out[key] = HistoricalDay(
            dayKey = key,
            dayStartTs = fold.dayStartTs,
            minutes = encodeMinutes((prev?.minutes ?: 0.0) + minutesFold),
            streams = (prev?.streams ?: 0) + streamsFold,
            topTracks = mergeTracks(prev?.topTracks ?: emptyList(), sortedTracks, topN),
            topArtists = mergeArtists(prev?.topArtists ?: emptyList(), artistsFold, topN),
        )
    }

    return out
}

private fun numberOrNull(v: Any?): Double? = when (v) {
    null -> 0.0 // Number(p.elapsedMs ?? 0)
    is Number -> v.toDouble()
    is String -> v.toDoubleOrNull()
    else -> null
}

/**
 * Merge track lists: same id → bump plays; strongest first; cap topN.
 * Ties keep the CALLER'S order (index tiebreak, never alphabetized).
 */
private fun mergeTracks(a: List<HistoricalTrack>, b: List<HistoricalTrack>, topN: Int): List<HistoricalTrack> {
    val merged = a.map { it.copy() }.toMutableList()
    for (item in b) {
        val idx = merged.indexOfFirst { it.id == item.id }
        if (idx >= 0) {
            merged[idx] = merged[idx].copy(plays = merged[idx].plays + item.plays)
        } else {
            merged.add(item.copy())
        }
    }
    return merged.withIndex()
        .sortedWith(compareByDescending<IndexedValue<HistoricalTrack>> { it.value.plays }.thenBy { it.index })
        .take(topN)
        .map { it.value }
}

private fun topArtistsOf(tracks: List<HistoricalTrack>): List<HistoricalArtist> {
    val agg = LinkedHashMap<String, Int>()
    for (t in tracks) agg[t.artist] = (agg[t.artist] ?: 0) + t.plays
    return agg.map { (name, plays) -> HistoricalArtist(name, plays) }
}

/** Merge artist lists: same name → bump plays; strongest first; cap topN. */
private fun mergeArtists(a: List<HistoricalArtist>, b: List<HistoricalArtist>, topN: Int): List<HistoricalArtist> {
    val merged = a.map { it.copy() }.toMutableList()
    for (item in b) {
        val idx = merged.indexOfFirst { it.name == item.name }
        if (idx >= 0) {
            merged[idx] = merged[idx].copy(plays = merged[idx].plays + item.plays)
        } else {
            merged.add(item.copy())
        }
    }
    return merged.withIndex()
        .sortedWith(compareByDescending<IndexedValue<HistoricalArtist>> { it.value.plays }.thenBy { it.index })
        .take(topN)
        .map { it.value }
}

/**
 * thisDayLastYear — the pure selector over the summary table: most recent
 * prior year with a summary for the same LOCAL month-day; null = honest
 * cold state.
 */
fun pickThisDay(rows: List<HistoricalDay>, now: Long): HistoricalDay? {
    val md = monthDayOf(now)
    val thisYear = localYearOf(now)
    return rows
        .filter { monthDayOf(it.dayStartTs) == md && localYearOf(it.dayStartTs) < thisYear }
        .sortedByDescending { it.dayStartTs }
        .firstOrNull()
}

// ── The on-disk compact encoding ────────────────────────────────────────

fun summarizeStorageBytes(rows: List<HistoricalDay>): Int = rows.sumOf { day ->
    val row = listOf(
        day.dayKey,
        day.dayStartTs,
        encodeMinutes(day.minutes),
        day.streams,
        jsJsonStringify(encodeTrackList(day.topTracks)),
        jsJsonStringify(encodeArtistList(day.topArtists)),
    )
    jsJsonStringify(row).length
}

/** JSON.stringify-compatible encoder (numbers, strings, arrays, objects). */
internal fun jsJsonStringify(value: Any?): String {
    val sb = StringBuilder()
    appendJsonValue(sb, value)
    return sb.toString()
}

private fun jsonNumber(v: Double): String {
    if (!v.isFinite()) return "null"
    if (v == 0.0) return "0"
    if (v == Math.floor(v) && Math.abs(v) < 1e21) return v.toLong().toString()
    val text = v.toString()
    // Kotlin prints exponent as "1.0E-4"; JS prints "0.0001" etc. Compact parity for typical values.
    return if (text.endsWith(".0")) text.dropLast(2) else text
}

private fun appendJsonValue(sb: StringBuilder, value: Any?) {
    when (value) {
        null -> sb.append("null")
        is String -> appendJsonString(sb, value)
        is Boolean -> sb.append(if (value) "true" else "false")
        is Int -> sb.append(value.toString())
        is Long -> sb.append(value.toString())
        is Double -> sb.append(jsonNumber(value))
        is Float -> sb.append(jsonNumber(value.toDouble()))
        is List<*> -> {
            sb.append('[')
            for ((i, item) in value.withIndex()) {
                if (i > 0) sb.append(',')
                appendJsonValue(sb, item)
            }
            sb.append(']')
        }
        is Map<*, *> -> {
            sb.append('{')
            var first = true
            for ((k, v) in value) {
                if (!first) sb.append(',')
                first = false
                appendJsonString(sb, k.toString())
                sb.append(':')
                appendJsonValue(sb, v)
            }
            sb.append('}')
        }
        else -> appendJsonString(sb, value.toString())
    }
}

private fun appendJsonString(sb: StringBuilder, s: String) {
    sb.append('"')
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            else -> if (c.code < 0x20) {
                sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            } else {
                sb.append(c)
            }
        }
    }
    sb.append('"')
}
