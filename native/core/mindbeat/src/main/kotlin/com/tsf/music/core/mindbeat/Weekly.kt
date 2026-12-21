package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.WeeklyCrate
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.ceil

/**
 * THE WEEKLY CRATE (§9.7) — the Discover Weekly surface, done honestly.
 * Ported verbatim from `src/ai/surfaces/weekly.ts`.
 */

private const val WEEK_DAY_MS: Long = 86_400_000L
private val WEEK_MONTHS: List<String> = listOf(
    "Jan", "Feb", "Mar", "Apr", "May", "Jun",
    "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
)

private fun localCalendarDateAsUtcMidnight(now: Long): Long {
    val local = Calendar.getInstance().apply { timeInMillis = now }
    val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        clear()
        set(
            local.get(Calendar.YEAR),
            local.get(Calendar.MONTH),
            local.get(Calendar.DAY_OF_MONTH),
            0,
            0,
            0,
        )
    }
    return utc.timeInMillis
}

private fun isoDayNum(cal: Calendar): Int =
    if (cal.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY) 7 else cal.get(Calendar.DAY_OF_WEEK) - 1

/** ISO-8601 week key ('2026-W40'): Monday is day 1; W1 contains the first Thursday. */
fun weekKeyOf(now: Long): String {
    val t = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        timeInMillis = localCalendarDateAsUtcMidnight(now)
    }
    val dayNum = isoDayNum(t)
    t.add(Calendar.DAY_OF_MONTH, 4 - dayNum) // land on this week's Thursday
    val year = t.get(Calendar.YEAR)
    val yearStart = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        clear()
        set(year, Calendar.JANUARY, 1, 0, 0, 0)
    }.timeInMillis
    val diffDays = (t.timeInMillis - yearStart) / WEEK_DAY_MS
    val week = ceil((diffDays + 1).toDouble() / 7.0).toInt()
    return "$year-W${week.toString().padStart(2, '0')}"
}

/** The Monday that opens the ISO week containing `now` (epoch ms). */
fun weekMonday(now: Long): Long {
    val t = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        timeInMillis = localCalendarDateAsUtcMidnight(now)
    }
    val dayNum = isoDayNum(t)
    t.add(Calendar.DAY_OF_MONTH, -(dayNum - 1))
    return t.timeInMillis
}

/** 'W40' → 'Week of Sep 28' — the shelf subtitle voice. */
fun weekLabel(now: Long): String {
    val monday = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        timeInMillis = weekMonday(now)
    }
    return "Week of ${WEEK_MONTHS[monday.get(Calendar.MONTH)]} ${monday.get(Calendar.DAY_OF_MONTH)}"
}

internal fun sortUnheardForDiscovery(
    tracks: List<Track>,
    knownArtists: Set<String>,
    topLang: String?,
): List<Track> = tracks.sortedWith { x, y ->
    val xNew = if (knownArtists.contains(x.artist.trim().lowercase())) 1 else 0
    val yNew = if (knownArtists.contains(y.artist.trim().lowercase())) 1 else 0
    if (xNew != yNew) {
        xNew - yNew // unknown artists first
    } else if (topLang != null) {
        val xLang = if (x.language == topLang) 0 else 1
        val yLang = if (y.language == topLang) 0 else 1
        xLang - yLang // the ear it knows next
    } else {
        0
    }
}

suspend fun buildWeeklyCrate(
    ctx: SurfaceCtx,
    prevWeekIds: Set<String>,
    disabled: Boolean = false,
): WeeklyCrate? {
    if (disabled) return null
    val api = ctx.api
    val profile = ctx.profile
    val now = ctx.now
    val axes = mixAxes(profile)
    if (axes.isEmpty()) return null

    val serveRecency = buildServeRecency(ctx.listens)
    // "Unheard" means never-listened, not merely unserved this week.
    val heardIds = ctx.listens.map { it.trackId }.toSet()
    val topLang = profile.languages.entries
        .sortedByDescending { it.value.w }
        .firstOrNull()
        ?.key
    val dayKind = dayKindOf(now)
    val block = blockOf(now, dayKind, profile.boundaries.toBoundaryOffsets())
    val weekKey = weekKeyOf(now)

    // Anchors: the top two cluster×mood axes, deduped, keep order.
    val anchors = mutableListOf<String>()
    for (axis in axes.take(2)) {
        for (a in axis.clusterArtists.take(3)) {
            if (!anchors.contains(a)) anchors.add(a)
        }
    }
    if (anchors.isEmpty()) return null

    val trackById = LinkedHashMap<String, Track>()

    // Core pool (35%): the anchors' own catalogs.
    val coreCandidates = mutableListOf<Candidate>()
    for (a in anchors.take(4)) {
        runCatchingCancellable { api.artistTracks(a, 10) }.getOrNull()?.let { tracks ->
            tracks.forEach { trackById[it.id] = it }
            coreCandidates.addAll(tracks.map { surfaceCandidate(it, CandidatePool.AFFINITY) })
        }
    }

    // Neighborhood pool (40%): co-play neighbors, deeper than daily mixes.
    val bridgeCandidates = mutableListOf<Candidate>()
    val neighborArtists = mutableListOf<String>()
    for (a in anchors.take(2)) {
        val neighbors = profile.coplayArtists[a]?.entries
            ?.sortedByDescending { it.value }
            ?.take(4)
            ?: emptyList()
        for ((n, _) in neighbors) {
            if (!neighborArtists.contains(n) && !anchors.contains(n)) neighborArtists.add(n)
        }
    }
    for (a in neighborArtists.take(5)) {
        runCatchingCancellable { api.artistTracks(a, 8) }.getOrNull()?.let { tracks ->
            tracks.forEach { trackById[it.id] = it }
            bridgeCandidates.addAll(tracks.map { surfaceCandidate(it, CandidatePool.NEIGHBORHOOD) })
        }
    }

    // Discovery pool (25%): unheard finds around the anchors. Unknown artists first.
    val freshCandidates = mutableListOf<Candidate>()
    val knownArtists = profile.artists.keys.map { it.lowercase() }.toSet()
    for (a in anchors.take(2)) {
        runCatchingCancellable { api.search("$a songs", 12) }.getOrNull()?.let { tracks ->
            tracks.forEach { trackById[it.id] = it }
            val unheard = tracks.filter {
                !heardIds.contains(it.id) && !serveRecency.containsKey(it.id)
            }
            val sorted = sortUnheardForDiscovery(unheard, knownArtists, topLang)
            freshCandidates.addAll(sorted.map { surfaceCandidate(it, CandidatePool.DISCOVERY) })
        }
    }

    val all = coreCandidates + bridgeCandidates + freshCandidates
    val ranked = decide(
        all,
        DecisionContext(
            surface = SourceSurface.WEEKLY_CRATE,
            block = block,
            dayKind = dayKind,
            seedTrackIds = emptyList(),
            seedArtists = anchors,
            requested = Cadence.WEEKLY_SIZE,
        ),
        EngineDeps(profile = profile, session = ctx.session, now = now, banditArms = ctx.banditArms),
        DecideOptions(serveRecency = serveRecency),
    )
    if (ranked.size < Cadence.WEEKLY_MIN_TRACKS) return null

    // Assemble with RESERVED lanes: core 35% → bridge 40% → reserved discovery 25%.
    val coreShare = Cadence.WEEKLY_CORE_BRIDGE_FRESH[0]
    val bridgeShare = Cadence.WEEKLY_CORE_BRIDGE_FRESH[1]
    val discShare = Cadence.WEEKLY_CORE_BRIDGE_FRESH[2]
    val total = minOf(Cadence.WEEKLY_SIZE, ranked.size)
    val coreN = Math.round(total * coreShare).toInt()
    val bridgeN = Math.round(total * bridgeShare).toInt()
    val discN = Math.round(total * discShare).toInt()

    val picks = mutableListOf<Track>()
    var prevCount = 0
    val maxPrev = ceil(total * Cadence.WEEKLY_MAX_PREV_REPEAT).toInt()

    suspend fun take(n: Int, pools: List<CandidatePool>) {
        var remaining = n
        for (c in ranked) {
            if (remaining <= 0 || picks.size >= total) break
            if (picks.any { it.id == c.trackId }) continue
            if (c.pool !in pools) continue
            val track = trackById[c.trackId] ?: continue
            val isPrev = prevWeekIds.contains(c.trackId)
            if (isPrev && prevCount >= maxPrev) continue
            if (isPrev) prevCount += 1
            picks.add(
                track.copy(
                    isRecommended = true,
                    reason = reasonLine(c.reasonCode, track.artist.split(" feat")[0]),
                    reasonCode = c.reasonCode.wire,
                    exploration = c.explorationSlot,
                ),
            )
            ctx.onExposure?.invoke(
                c.trackId,
                SourceSurface.WEEKLY_CRATE,
                picks.size,
                c.explorationSlot,
            )
            remaining -= 1
        }
    }

    take(coreN, listOf(CandidatePool.AFFINITY))
    take(bridgeN, listOf(CandidatePool.NEIGHBORHOOD))
    take(discN, listOf(CandidatePool.DISCOVERY)) // reserved — the soul is not a leftover
    take(
        total - picks.size,
        listOf(CandidatePool.AFFINITY, CandidatePool.NEIGHBORHOOD, CandidatePool.DISCOVERY),
    )

    // Defense in depth: the crate owns its own safety contract.
    val clean = SafetyFilter.filterClean(picks)
    if (clean.size < Cadence.WEEKLY_MIN_TRACKS) return null

    return WeeklyCrate(
        id = "weekly-crate-${weekKey.lowercase()}",
        title = "The Weekly Crate",
        subtitle = "${weekLabel(now)} · ${clean.size} tracks",
        artwork = clean[0].artwork,
        tracks = clean,
        weekKey = weekKey,
    )
}
