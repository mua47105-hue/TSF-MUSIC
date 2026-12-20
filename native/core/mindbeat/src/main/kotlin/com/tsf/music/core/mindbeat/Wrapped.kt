package com.tsf.music.core.mindbeat

import java.util.Calendar
import java.util.Date

/**
 * LOCAL WRAPPED / MONTHLY REWIND (THE TEN · FEATURE 6) — exact port of
 * `src/ai/wrapped.ts`. Every stat is a pure function of the listens;
 * the 30-second rule is shared with `stats()`; low-data listeners get
 * an honest null. Aura is truth-conditioned from finite feature rows.
 */

private const val WRAPPED_DAY_MS: Long = 86_400_000L

enum class AuraLabel {
    GOLDEN_HOUR,
    RED_LINE,
    SOFT_LANDING,
    DEEP_FOG,
}

data class WrappedArtist(val artist: String, val plays: Int)

data class WrappedTrack(val title: String, val artist: String, val plays: Int)

data class WrappedAura(
    val label: AuraLabel,
    val energy: Double,
    val valence: Double,
)

data class WrappedSummary(
    val rangeDays: Int,
    val streams: Int,
    val minutes: Int,
    val topArtist: WrappedArtist?,
    val topTrack: WrappedTrack?,
    val midnight: WrappedTrack?,
    val aura: WrappedAura?,
    val streakDays: Int,
    val streakEndTs: Long?,
    val topArtists: List<WrappedArtist>,
    val topTracks: List<WrappedTrack>,
)

fun auraFor(energy: Double, valence: Double): AuraLabel {
    val s = Wrapped.AURA_SPLIT
    val e = if (energy.isFinite()) energy else s
    val v = if (valence.isFinite()) valence else s
    if (e >= s) return if (v >= s) AuraLabel.GOLDEN_HOUR else AuraLabel.RED_LINE
    return if (v >= s) AuraLabel.SOFT_LANDING else AuraLabel.DEEP_FOG
}

private fun localDayKey(ts: Long): Int {
    val cal = Calendar.getInstance().apply { timeInMillis = ts }
    return cal.get(Calendar.YEAR) * 10000 +
        (cal.get(Calendar.MONTH) + 1) * 100 +
        cal.get(Calendar.DAY_OF_MONTH)
}

private fun cmpUtf16(a: String, b: String): Int = a.compareTo(b)

fun buildWrapped(listens: List<ListenRecord>, rangeDays: Int, now: Long): WrappedSummary? {
    val floorTs = now - rangeDays * WRAPPED_DAY_MS
    val window = listens.filter { it.startedTs >= floorTs }

    var streams = 0
    var minutes = 0.0
    val artistAgg = LinkedHashMap<String, WrappedArtist>()
    val trackAgg = LinkedHashMap<String, WrappedTrack>()
    val midnightAgg = LinkedHashMap<String, WrappedTrack>()
    val daySet = HashSet<Int>()
    var energySum = 0.0
    var valenceSum = 0.0
    var featureRows = 0

    for (l in window) {
        if (l.listenedMs < STREAM_COUNT_SECONDS * 1000) continue
        streams += 1
        minutes += l.listenedMs / 60000.0
        val cal = Calendar.getInstance().apply { timeInMillis = l.startedTs }
        daySet.add(localDayKey(l.startedTs))
        val a = artistAgg[l.artist]
        artistAgg[l.artist] = (a ?: WrappedArtist(l.artist, 0)).copy(plays = (a?.plays ?: 0) + 1)
        val title = l.title
        if (!title.isNullOrEmpty()) {
            val t = trackAgg[l.trackId]
            trackAgg[l.trackId] = (t ?: WrappedTrack(title, l.artist, 0)).copy(plays = (t?.plays ?: 0) + 1)
            val hour = cal.get(Calendar.HOUR_OF_DAY)
            if (hour >= Wrapped.MIDNIGHT_FROM_HOUR && hour < Wrapped.MIDNIGHT_TO_HOUR) {
                val m = midnightAgg[l.trackId]
                midnightAgg[l.trackId] =
                    (m ?: WrappedTrack(title, l.artist, 0)).copy(plays = (m?.plays ?: 0) + 1)
            }
        }
        if (l.energy.isFinite() && l.valence.isFinite()) {
            energySum += l.energy
            valenceSum += l.valence
            featureRows += 1
        }
    }

    if (streams < Wrapped.MIN_STREAMS) return null

    val topArtists = artistAgg.values
        .sortedWith { x, y ->
            val d = y.plays - x.plays
            if (d != 0) d else cmpUtf16(x.artist, y.artist)
        }
        .take(Wrapped.TOP_ARTIST_COUNT)
    val topTracks = trackAgg.values
        .sortedWith { x, y ->
            val d = y.plays - x.plays
            if (d != 0) d else cmpUtf16(x.title, y.title)
        }
        .take(Wrapped.TOP_TRACK_COUNT)
    val midnight = midnightAgg.values
        .sortedWith { x, y ->
            val d = y.plays - x.plays
            if (d != 0) d else cmpUtf16(x.title, y.title)
        }
        .firstOrNull()

    var streakDays = 0
    var streakEndTs: Long? = null
    if (daySet.isNotEmpty()) {
        val lastActive = daySet.max()
        val ky = lastActive / 10000
        val km = (lastActive % 10000) / 100
        val kd = lastActive % 100
        val cursor = Calendar.getInstance().apply {
            clear()
            set(ky, km - 1, kd, 12, 0, 0)
        }
        for (i in 0 until 365) {
            if (!daySet.contains(localDayKey(cursor.timeInMillis))) break
            streakDays += 1
            if (streakDays == 1) streakEndTs = cursor.timeInMillis
            cursor.add(Calendar.DAY_OF_MONTH, -1)
        }
    }

    val energy = if (featureRows > 0) energySum / featureRows else 0.0
    val valence = if (featureRows > 0) valenceSum / featureRows else 0.0

    return WrappedSummary(
        rangeDays = rangeDays,
        streams = streams,
        minutes = Math.round(minutes).toInt(),
        topArtist = topArtists.firstOrNull(),
        topTrack = topTracks.firstOrNull(),
        midnight = midnight,
        aura = WrappedAura(auraFor(energy, valence), energy, valence),
        streakDays = streakDays,
        streakEndTs = streakEndTs,
        topArtists = topArtists,
        topTracks = topTracks,
    )
}
