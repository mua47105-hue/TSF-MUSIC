package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.PlayCountEntry
import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource

/**
 * SMART AUTO-PLAYLISTS (THE TEN · FEATURE 4) — exact port of
 * `src/ai/smartFolders.ts`. Factual views of the listener's own data
 * (the kill switch never gates them):
 *   Heavy Rotation   — ≥10 clean plays in the last 14 days
 *   Forgotten Gems   — hearted, last play >90d (playCounts lastAt or ledger)
 *   The Graveyard    — skip ratio >0.6 across ≥3 attempts in 90 days
 *   Recently Rescued — played rows that arrived through a SIG rescue rung
 * Credit-reordered re-listings collapse by title bucket + guarded credit
 * nesting, summing evidence.
 */

private const val FOLDERS_DAY_MS: Long = 86_400_000L

private val SKIP_GRADES = setOf(
    ListenGrade.INSTANT_REJECT,
    ListenGrade.EARLY_SKIP,
    ListenGrade.MID_SKIP,
    ListenGrade.LATE_SKIP,
)
private val REJECTION_GRADES = setOf(
    ListenGrade.INSTANT_REJECT,
    ListenGrade.EARLY_SKIP,
    ListenGrade.MID_SKIP,
)

data class SmartFoldersResult(
    val heavyRotation: List<Track>,
    val forgottenGems: List<Track>,
    val graveyard: List<Track>,
    val recentlyRescued: List<Track>,
)

data class SmartFoldersInput(
    val listens: List<ListenRecord>,
    val favorites: List<Track>,
    val playCounts: Map<String, PlayCountEntry>,
    val recents: List<Track>,
    val now: Long,
)

private class RecAgg(
    val key: String,
    val primary: String,
    val credits: Set<String>,
    var playsAll: Int = 0,
    var playsClean: Int = 0,
    var skips: Int = 0,
    var lastTs: Long = 0,
    val sample: ListenRecord,
)

private fun foldByRecording(listens: List<ListenRecord>): List<RecAgg> {
    val buckets = LinkedHashMap<String, MutableList<RecAgg>>()
    for (l in listens) {
        val title = l.title
        val artist = l.artist
        if (title.isNullOrEmpty() || artist.isEmpty()) continue
        val key = recordingTitleKeyOf(title)
        if (key.isEmpty()) continue
        val bucket = buckets.getOrPut(key) { mutableListOf() }
        val credits = recordingCreditSetOf(artist, null)
        val primary = recordingNormSeg(recordingPrimaryArtistOf(artist, null))
        var merged: RecAgg? = null
        for (agg in bucket) {
            if (recordingSameCredits(agg.credits, credits, agg.primary, primary)) {
                merged = agg
                break
            }
        }
        if (merged == null) {
            merged = RecAgg(key = key, primary = primary, credits = credits, sample = l)
            bucket.add(merged)
        }
        merged.playsAll += 1
        if (!REJECTION_GRADES.contains(l.grade)) merged.playsClean += 1
        if (SKIP_GRADES.contains(l.grade)) merged.skips += 1
        if (l.startedTs > merged.lastTs) merged.lastTs = l.startedTs
    }
    val out = mutableListOf<RecAgg>()
    for (bucket in buckets.values) out.addAll(bucket)
    return out
}

private fun listenToTrack(l: ListenRecord): Track = Track(
    id = l.trackId,
    title = l.title ?: "Unknown",
    artist = l.artist,
    artwork = "",
    duration = Math.round(l.durationMs / 1000.0).toDouble(),
    source = TrackSource.SAAVN,
    previewOnly = false,
)

private fun enrichFromLocal(base: Track, fullTracks: List<Track>): Track {
    val byId = fullTracks.firstOrNull { it.id == base.id } ?: return base
    var out = base
    if (byId.artwork.isNotEmpty()) out = out.copy(artwork = byId.artwork)
    if (byId.album != null) out = out.copy(album = byId.album)
    if (byId.saavnId != null) out = out.copy(saavnId = byId.saavnId)
    if (byId.encryptedUrl != null) out = out.copy(encryptedUrl = byId.encryptedUrl)
    if (byId.previewUrl != null) out = out.copy(previewUrl = byId.previewUrl)
    if (byId.has320 != null) out = out.copy(has320 = byId.has320)
    out = out.copy(explicit = byId.explicit)
    return out
}

fun heavyRotation(listens: List<ListenRecord>, fullTracks: List<Track>, now: Long): List<Track> {
    val floorTs = now - SmartFolders.HEAVY_WINDOW_DAYS * FOLDERS_DAY_MS
    val recent = listens.filter { it.startedTs >= floorTs }
    val out = mutableListOf<Track>()
    for (agg in foldByRecording(recent)) {
        if (agg.playsClean < SmartFolders.HEAVY_MIN_PLAYS) continue
        val t = enrichFromLocal(listenToTrack(agg.sample), fullTracks).copy(playCount = agg.playsClean.toLong())
        out.add(t)
    }
    out.sortWith { a, b ->
        val d = (b.playCount ?: 0L) - (a.playCount ?: 0L)
        if (d > 0) 1 else if (d < 0) -1 else a.title.compareTo(b.title)
    }
    return reconcileRecordings(SafetyFilter.filterClean(out))
}

fun theGraveyard(listens: List<ListenRecord>, fullTracks: List<Track>, now: Long): List<Track> {
    val floorTs = now - SmartFolders.GRAVEYARD_WINDOW_DAYS * FOLDERS_DAY_MS
    val recent = listens.filter { it.startedTs >= floorTs }
    val out = mutableListOf<Track>()
    for (agg in foldByRecording(recent)) {
        if (agg.playsAll < SmartFolders.GRAVEYARD_MIN_PLAYS) continue
        val ratio = agg.skips.toDouble() / agg.playsAll
        if (ratio <= SmartFolders.GRAVEYARD_SKIP_RATIO) continue
        val t = enrichFromLocal(listenToTrack(agg.sample), fullTracks).copy(playCount = agg.playsAll.toLong())
        out.add(t)
    }
    out.sortWith { a, b ->
        val d = (b.playCount ?: 0L) - (a.playCount ?: 0L)
        if (d > 0) 1 else if (d < 0) -1 else a.title.compareTo(b.title)
    }
    return reconcileRecordings(SafetyFilter.filterClean(out))
}

fun forgottenGems(
    favorites: List<Track>,
    playCounts: Map<String, PlayCountEntry>,
    listens: List<ListenRecord>,
    now: Long,
): List<Track> {
    val cutoff = now - SmartFolders.FORGOTTEN_DAYS * FOLDERS_DAY_MS
    val fold = foldByRecording(listens)
    fun lastLedgerTsFor(t: Track): Long {
        val key = recordingTitleKeyOf(t.title)
        val credits = recordingCreditSetOf(t)
        val primary = recordingNormSeg(recordingPrimaryArtistOfTrack(t))
        for (agg in fold) {
            if (agg.key == key && recordingSameCredits(agg.credits, credits, agg.primary, primary)) {
                return agg.lastTs
            }
        }
        return 0L
    }
    val kept = mutableListOf<Pair<Track, Long>>()
    for (f in favorites) {
        val lastAt = playCounts[f.id]?.lastAt ?: 0L
        val lastLedger = lastLedgerTsFor(f)
        val lastPlayed = maxOf(lastAt, lastLedger)
        if (lastPlayed <= 0L) continue
        if (lastPlayed >= cutoff) continue
        kept.add(f to lastPlayed)
    }
    kept.sortWith { a, b ->
        val d = a.second - b.second
        if (d < 0) -1 else if (d > 0) 1 else 0
    }
    return reconcileRecordings(SafetyFilter.filterClean(kept.map { it.first }))
}

fun recentlyRescued(recents: List<Track>): List<Track> =
    SafetyFilter.filterClean(recents.filter { it.rescued })

fun buildSmartFolders(input: SmartFoldersInput): SmartFoldersResult {
    val fullTracks = input.recents +
        input.playCounts.values.map { it.track } +
        input.favorites
    return SmartFoldersResult(
        heavyRotation = heavyRotation(input.listens, fullTracks, input.now),
        forgottenGems = forgottenGems(input.favorites, input.playCounts, input.listens, input.now),
        graveyard = theGraveyard(input.listens, fullTracks, input.now),
        recentlyRescued = recentlyRescued(input.recents),
    )
}
