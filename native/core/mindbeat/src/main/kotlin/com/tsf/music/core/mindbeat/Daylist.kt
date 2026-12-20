package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException

import com.tsf.music.core.model.Track
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Daylist — "Now Sound" (§9.4) — time intelligence, surfaced.
 * Ported verbatim from `src/ai/surfaces/daylist.ts`.
 */

data class NowSoundCard(
    val id: String,
    val title: String,
    val subtitle: String,
    val block: BlockName,
    val tracks: List<Track>,
)

private val BLOCK_LABEL: Map<BlockName, String> = mapOf(
    BlockName.MORNING to "Morning",
    BlockName.AFTERNOON to "Afternoon",
    BlockName.EVENING to "Evening",
    BlockName.NIGHT to "Night",
    BlockName.LATE_NIGHT to "Late Night",
)

/** Microgenre name bank (§15) — descriptor × block × language flavor. */
private val NAME_PARTS: Map<BlockName, List<String>> = mapOf(
    BlockName.MORNING to listOf("Riyaz", "Sunrise", "Uthne ka Time", "Fresh Chai"),
    BlockName.AFTERNOON to listOf("Siesta", "Workday", "Daftar Beats", "Afternoon Acoustic"),
    BlockName.EVENING to listOf("Sunset", "Golden Hour", "Shaam-e-"),
    BlockName.NIGHT to listOf("Midnight", "Neon", "Raat Ki"),
    BlockName.LATE_NIGHT to listOf("3 AM", "Moonlight", "Soyi Hui Duniya"),
)

private fun hashLite(s: String): Int {
    var h = 0
    for (ch in s) {
        h = h * 31 + ch.code
    }
    return h
}

internal fun hashLiteForDaylist(s: String): Int = hashLite(s)

fun microgenreName(block: BlockName, moodLabel: String, language: String? = null): String {
    val parts = NAME_PARTS.getValue(block)
    val pick = parts[(kotlin.math.abs(hashLite(moodLabel + block.wire).toLong()) % parts.size).toInt()]
    val lang = if (!language.isNullOrEmpty() && language != "unknown") " ${surfaceTitleCase(language)}" else ""
    return "$pick$lang ${surfaceTitleCase(moodLabel)}"
}

suspend fun buildNowSound(
    ctx: SurfaceCtx,
    count: Int = 12,
    disabled: Boolean = false,
): NowSoundCard? {
    if (disabled) return null
    val api = ctx.api
    val profile = ctx.profile
    val session = ctx.session
    val now = ctx.now
    val dayKind = dayKindOf(now)
    val block = blockOf(now, dayKind, profile.boundaries.toBoundaryOffsets())
    val cell = profile.daypart["${block.wire}|${dayKind.wire}"]

    val daypartArtists = cell?.artistWeights?.entries
        ?.sortedByDescending { it.value }
        ?.take(3)
        ?.map { it.key }
        ?: emptyList()
    val fallbackArtists = profile.artists.entries
        .sortedByDescending { it.value.w }
        .take(2)
        .map { it.key }
    val artists = (daypartArtists + fallbackArtists).distinct().take(3)
    if (artists.isEmpty()) return null

    val trackById = LinkedHashMap<String, Track>()
    val pools = mutableListOf<Candidate>()
    for (a in artists) {
        val tracks = api.artistTracks(a, 8)
        tracks.forEach { trackById[it.id] = it }
        val pool = if (cell != null && daypartArtists.contains(a)) {
            CandidatePool.DAYPART
        } else {
            CandidatePool.AFFINITY
        }
        pools.addAll(tracks.map { surfaceCandidate(it, pool) })
    }
    if (pools.isEmpty()) return null

    val serveRecency = buildServeRecency(ctx.listens)
    val ranked = decide(
        pools,
        DecisionContext(
            surface = com.tsf.music.core.model.SourceSurface.DAYLIST,
            block = block,
            dayKind = dayKind,
            seedTrackIds = emptyList(),
            seedArtists = artists,
            requested = count,
        ),
        EngineDeps(profile = profile, session = session, now = now, banditArms = ctx.banditArms),
        DecideOptions(serveRecency = serveRecency),
    )

    val picks = ranked.mapNotNull { c ->
        val track = trackById[c.trackId] ?: return@mapNotNull null
        track.copy(
            reason = reasonLine(c.reasonCode, track.artist.split(" feat")[0]),
            reasonCode = c.reasonCode.wire,
            exploration = c.explorationSlot,
        )
    }
    if (picks.isEmpty()) return null

    val moodLabel = profile.clusters.moodCells.firstOrNull()?.label ?: "Vibe"
    val topLanguage = profile.languages.entries
        .sortedByDescending { it.value.w }
        .firstOrNull()
        ?.key
    val name = microgenreName(block, moodLabel, topLanguage)
    val dateSlug = SimpleDateFormat("EEE MMM dd yyyy", Locale.US)
        .format(Date(now))
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), "-")
    return NowSoundCard(
        id = "now-sound-${block.wire}-$dateSlug",
        title = name,
        subtitle = "${BLOCK_LABEL.getValue(block)} · updates with your day",
        block = block,
        tracks = picks,
    )
}

/** Hour-invalidated Now Sound cache mirroring `Mindbeat.nowSound` (§9.4). */
class NowSoundCache(
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    data class Entry(val at: Long, val card: NowSoundCard?)

    private var entry: Entry? = null

    fun peek(): Entry? = entry

    fun clear() {
        entry = null
    }

    suspend fun getOrBuild(
        force: Boolean = false,
        build: suspend () -> NowSoundCard?,
    ): NowSoundCard? {
        val now = clock()
        val cached = entry
        val hourChanged = cached != null && localHourOf(cached.at) != localHourOf(now)
        if (!force && cached != null && !hourChanged) return cached.card
        return try {
            val card = build()
            entry = Entry(now, card)
            card
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            entry?.card
        }
    }
}
