package com.tsf.music.feature.ai

import com.tsf.music.core.mindbeat.ListenRecord
import com.tsf.music.core.mindbeat.SessionRecord
import com.tsf.music.core.mindbeat.TasteProfile
import com.tsf.music.core.mindbeat.exportProfileJson
import com.tsf.music.core.model.ListeningStats
import com.tsf.music.core.model.PlayCountEntry
import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.TopArtist
import com.tsf.music.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

// ── Shared adaptive layout math (F12 + WindowSizeClass) ─────────────────

enum class WindowWidthClass { COMPACT, MEDIUM, EXPANDED }

/** Material3 window width breakpoints: <600 compact, <840 medium, else expanded. */
fun windowWidthClass(widthDp: Float): WindowWidthClass = when {
    !widthDp.isFinite() || widthDp <= 0f -> WindowWidthClass.COMPACT
    widthDp < 600f -> WindowWidthClass.COMPACT
    widthDp < 840f -> WindowWidthClass.MEDIUM
    else -> WindowWidthClass.EXPANDED
}

/** Daypart / card grid columns driven by the window width class. */
fun adaptiveColumns(widthDp: Float): Int = when (windowWidthClass(widthDp)) {
    WindowWidthClass.COMPACT -> 1
    WindowWidthClass.MEDIUM -> 2
    WindowWidthClass.EXPANDED -> 3
}

fun adaptiveFeatureColumns(widthDp: Float): Int =
    if (windowWidthClass(widthDp) == WindowWidthClass.COMPACT) 1 else 2

fun <T> chunkRows(items: List<T>, columns: Int): List<List<T>> {
    val cols = columns.coerceAtLeast(1)
    return items.chunked(cols)
}

// ── MINDBEAT Wire (F23) ─────────────────────────────────────────────────

/**
 * PressableScale micro-interaction ported from
 * `src/components/PressableScale.tsx`: 0.965 press compression over 110ms,
 * bouncy spring release. Pure spec so the constants are unit-lockable.
 */
object PressScaleSpec {
    const val SCALE_TO = 0.965f
    const val PRESS_IN_MS = 110

    fun target(pressed: Boolean, enabled: Boolean = true, scaleTo: Float = SCALE_TO): Float =
        if (pressed && enabled) scaleTo else 1f
}

data class MoodJourneySpec(
    val label: String,
    val fromEnergy: Double,
    val fromValence: Double,
    val toEnergy: Double,
    val toValence: Double,
)

/** Deterministic mood-journey mix returned by the host catalog/engine. */
data class MoodJourneyMix(
    val tracks: List<Track>,
    val skippedSlots: Int = 0,
)

sealed interface MoodJourneyOutcome {
    data object BrainOff : MoodJourneyOutcome
    data object Empty : MoodJourneyOutcome
    data object PlaybackFailed : MoodJourneyOutcome
    data class Queued(val queued: Int, val skippedSlots: Int) : MoodJourneyOutcome
    data object Caught : MoodJourneyOutcome
}

fun moodJourneyToast(outcome: MoodJourneyOutcome): String = when (outcome) {
    MoodJourneyOutcome.BrainOff -> WireSpec.MOOD_JOURNEY_BRAIN_OFF
    MoodJourneyOutcome.Empty -> WireSpec.MOOD_JOURNEY_EMPTY
    MoodJourneyOutcome.PlaybackFailed -> WireSpec.MOOD_JOURNEY_FAILED
    is MoodJourneyOutcome.Queued -> WireSpec.journeySuccessMessage(outcome.queued, outcome.skippedSlots)
    MoodJourneyOutcome.Caught -> WireSpec.MOOD_JOURNEY_FELL_THROUGH
}

/**
 * Host-side async surface for the F23 canned mood-journey flow, mirroring
 * `MindbeatWireScreen.tsx`: kill switch checked fresh at press, moodJourney
 * resolution, then playQueue(rows, 0) returning the RESOLVED row count. The
 * screen owns the busy guard, skipped-slot disclosure and exact toast copy.
 */
interface WireJourneyHost {
    suspend fun isBrainDisabled(): Boolean
    suspend fun moodJourney(journey: MoodJourneySpec): MoodJourneyMix
    suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int
}

/**
 * Exact mood-journey lifecycle (F23): a disabled brain is reported as such
 * before any catalog call; empty tracks => empty catalog toast; zero resolved
 * queue entries => playback-failed toast; positive resolved count preserves the
 * skipped-slot count. Any other failure maps to the fell-through toast;
 * [CancellationException] propagates.
 */
suspend fun resolveMoodJourneyOutcome(
    journey: MoodJourneySpec,
    host: WireJourneyHost,
): MoodJourneyOutcome {
    return try {
        if (host.isBrainDisabled()) {
            MoodJourneyOutcome.BrainOff
        } else {
            val mix = host.moodJourney(journey)
            if (mix.tracks.isEmpty()) {
                MoodJourneyOutcome.Empty
            } else {
                val queued = host.playQueue(mix.tracks, 0)
                if (queued <= 0) {
                    MoodJourneyOutcome.PlaybackFailed
                } else {
                    MoodJourneyOutcome.Queued(queued, mix.skippedSlots)
                }
            }
        }
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        MoodJourneyOutcome.Caught
    }
}

data class GeneratedMixUi(
    val name: String,
    val description: String,
    val tracks: List<Track>,
    val totalTarget: Int = 25,
)

data class SoundAuditUi(
    val minutes: Int = 0,
    val streakDays: Int? = null,
    val skipRate: Double? = null,
    val topArtist: String? = null,
    val topArtistPlays: Int? = null,
    val streams: Int = 0,
)

data class WireUiState(
    val busy: Boolean = false,
    val stage: Int = 5,
    val result: GeneratedMixUi? = null,
    val journeyBusy: String? = null,
    val sound: SoundAuditUi? = null,
    val recsOff: Boolean = false,
    val disabled: Boolean = false,
)

object WireSpec {
    /** 5 pipeline stages; stage == 5 is done. Exact TS strings. */
    val STAGES: List<String> = listOf(
        "Understanding your vibe",
        "Hunting the catalog",
        "Scoring against your taste",
        "Polishing the sequence",
        "Naming the mix",
    )

    /**
     * F4 — each stage's acid highlight holds for the 540 ms design beat
     * (`5 stages × 540ms` from the MINDBEAT pipeline animation).
     */
    const val STAGE_HIGHLIGHT_MS: Int = 540

    /** Phase → stage index, exact `PHASE_TO_STAGE` table. */
    val PHASE_TO_STAGE: Map<String, Int> = mapOf(
        "understanding" to 0,
        "hunting" to 1,
        "searching" to 1,
        "curating" to 2,
        "scoring" to 2,
        "polishing" to 3,
        "narrating" to 4,
        "done" to 5,
    )

    fun stageForPhase(phase: String): Int = PHASE_TO_STAGE[phase] ?: 0

    const val KICKER = "MINDBEAT WIRE SERVICE · ON DEVICE · NEVER UPLOADED"
    const val HERO_LINE_1 = "File a vibe."
    const val HERO_OUTLINE = "Get the mix."
    const val HERO_BODY =
        "The wire desk reads your ledger — every play, skip and save — then files a narrated 25-track dispatch. Computed locally in under 35 ms."
    const val INPUT_PLACEHOLDER = "E.G. PUNJABI GYM BANGERS"
    const val EMPTY_PROMPT_TOAST = "FILE A VIBE FIRST"
    const val NO_SONGS_MATCHED = "NO SONGS MATCHED — TRY DIFFERENT WORDS"
    const val NETWORK_HICCUP = "NETWORK HICCUP — TRY AGAIN"
    const val SAVE_FAILED = "COULD NOT SAVE"
    const val DISPATCH_KICKER = "MINDBEAT DISPATCH · GENERATED ON DEVICE"
    const val DISPATCH_TRACKS_FMT = "%d of %d tracks"
    const val SHUFFLE_LABEL = "SHUFFLE ▸"
    const val SAVE_LABEL = "SAVE TO CRATES"
    const val CONCERT_TITLE = "JOIN A CONCERT"
    const val CONCERT_INPUT_PLACEHOLDER = "PASTE THE CONCERT CODE…"
    val CONCERT_JOIN_LABEL: String = ConcertMessages.joinLabel()
    const val CONCERT_BUSY = ConcertMessages.READING_ROOM
    const val CONCERT_PARSE_FAILED = ConcertMessages.PARSE_FAILED
    const val CONCERT_RESOLVE_FAILED = ConcertMessages.RESOLVE_FAILED
    val CONCERT_DRIFT_MS: Int = ConcertSpec.CLOCK_DRIFT_MS.toInt()
    val CONCERT_FOOT: String = ConcertMessages.foot()
    const val MOOD_JOURNEY_TITLE = "MOOD JOURNEY"
    const val MOOD_JOURNEY_SUB = "A BOUNDED DRIFT · ±15% A SONG"
    const val MOOD_JOURNEY_FOOT = "A SLOT THE CATALOG CANNOT FILL IS SKIPPED — NEVER FAKE-FILLED"
    const val MOOD_JOURNEY_BUSY = "PLOTTING THE DRIFT…"
    const val MOOD_JOURNEY_BRAIN_OFF = "THE BRAIN IS SWITCHED OFF — JOURNEYS NEED IT ON"
    const val MOOD_JOURNEY_EMPTY = "THE CATALOG CANNOT FILL THIS JOURNEY YET"
    const val MOOD_JOURNEY_FAILED = "COULD NOT START PLAYBACK — THE JOURNEY DID NOT RESOLVE"
    const val MOOD_JOURNEY_FELL_THROUGH = "THE JOURNEY FELL THROUGH — TRY AGAIN"
    const val YOUR_SOUND_TITLE = "YOUR SOUND"
    const val YOUR_SOUND_WARMING = "LEDGER WARMING UP"
    const val YOUR_SOUND_WARMING_LONG = "LEDGER WARMING UP — PLAY SOMETHING TO FILE DATA"
    const val YOUR_SOUND_ARTIST_FALLBACK = "The ledger is listening"
    const val YOUR_SOUND_MINUTES = "MINUTES"
    const val YOUR_SOUND_STREAK = "STREAK"
    const val YOUR_SOUND_SKIP_RATE = "SKIP RATE"
    const val YOUR_SOUND_FULL_AUDIT = "plays · full audit inside"

    /** All 10 prompt ideas, exact strings from `PROMPT_IDEAS` (screen shows first 5). */
    val PROMPT_IDEAS: List<String> = listOf(
        "Arijit Singh heartbreak hits",
        "Punjabi gym bangers",
        "Lo-fi beats for late night study",
        "90s Bollywood romantic classics",
        "Eminem angry motivation",
        "Wedding dance party",
        "A R Rahman soulful classics",
        "Rainy day sad Hindi songs",
        "The Weeknd late night drive",
        "Devotional morning mantras",
    )

    val MOOD_JOURNEYS: List<MoodJourneySpec> = listOf(
        MoodJourneySpec("ANXIOUS → CALM", 0.85, 0.25, 0.2, 0.75),
        MoodJourneySpec("FLAT → LIFTED", 0.4, 0.35, 0.85, 0.85),
    )

    fun journeyTestTag(label: String): String =
        "journey-" + label.substringBefore(' ').lowercase(Locale.ROOT)

    fun journeySuccessMessage(queued: Int, skippedSlots: Int): String =
        if (skippedSlots > 0) {
            "JOURNEY · $queued SONGS · $skippedSlots SLOTS SKIPPED HONESTLY"
        } else {
            "JOURNEY · $queued SONGS · ALL SLOTS FILLED"
        }

    fun dispatchFiledMessage(name: String): String =
        "DISPATCH FILED — ${name.uppercase(Locale.ROOT)}"

    fun savedMessage(name: String): String =
        "SAVED — ${name.uppercase(Locale.ROOT)}"

    fun concertJoinedMessage(queued: Int, late: Boolean): String =
        ConcertMessages.joinedMessage(queued, late)

    fun concertStartsInMessage(delayMs: Long): String =
        ConcertMessages.startsInMessage(delayMs)

    fun stageDone(stage: Int, index: Int): Boolean = stage > index
    fun stageActive(stage: Int, index: Int): Boolean = stage == index

    fun fmtMinutes(mins: Int): String {
        if (mins <= 0) return "0"
        if (mins < 60) return mins.toString()
        val h = mins / 60
        val m = mins % 60
        return if (m > 0) "${h}H ${m}M" else "${h}H"
    }

    fun dispatchTracksLabel(tracks: Int, target: Int = 25): String =
        String.format(Locale.US, DISPATCH_TRACKS_FMT, tracks, target)
}

// ── Stats — "The Audit" (F21) ───────────────────────────────────────────

data class RadarAxesUi(
    val energy: Double,
    val valence: Double,
    val diversity: Double,
    val discovery: Double,
    val loyalty: Double,
    val eraSpread: Double,
) {
    /** Deterministic key in RADAR_AXIS_ORDER; all-zero ⇒ empty. */
    fun key(): String = listOf(energy, valence, diversity, discovery, loyalty, eraSpread)
        .joinToString("|") { formatJsNumber(it) }

    fun isEmpty(): Boolean = key() == "0|0|0|0|0|0"

    fun shareText(): String {
        fun pct(v: Double): String = "${Math.round(v * 100)}%"
        return listOf(
            "MY TASTE RADAR — TSF MUSIC",
            "Energy ${pct(energy)} · Vibe ${pct(valence)} · Range ${pct(diversity)}",
            "Finds ${pct(discovery)} · Loyalty ${pct(loyalty)} · Eras ${pct(eraSpread)}",
        ).joinToString("\n")
    }
}

private fun formatJsNumber(v: Double): String =
    if (v.isFinite() && v == v.toLong().toDouble()) v.toLong().toString() else v.toString()

// ── Taste Radar (F21) pure computation, ported from src/ai/radar.ts ─────

data class RadarListenUi(
    val trackId: String,
    val artist: String,
    val energy: Double,
    val valence: Double,
    val listenedMs: Long,
    val year: Int? = null,
)

data class RadarPointUi(val x: Double, val y: Double)

data class RadarEdgeUi(
    val left: Double,
    val top: Double,
    val width: Double,
    val rotate: Double,
)

data class RadarGeometryUi(
    val frame: List<RadarPointUi>,
    val data: List<RadarPointUi>,
    val frameEdges: List<RadarEdgeUi>,
    val dataEdges: List<RadarEdgeUi>,
    val center: RadarPointUi,
    val spokes: List<RadarEdgeUi>,
    val spokeLengths: List<Double>,
)

object RadarSpec {
    const val ARTIST_SATURATION = 25.0
    const val LOYALTY_SATURATION = 0.5
    const val ERA_SATURATION = 6.0
    const val MIN_STREAM_MS = 30_000L
    const val WINDOW_DAYS = 180
    const val CHART_SIZE = 240
    val AXIS_LABELS: List<String> = listOf("ENERGY", "VIBE", "RANGE", "FINDS", "LOYALTY", "ERAS")

    private fun clamp01(value: Double): Double =
        if (value.isFinite()) value.coerceIn(0.0, 1.0) else 0.0

    /** 30-second gate inclusive, clamp01 per axis, cold listens stay zero. */
    fun compute(listens: List<RadarListenUi>, now: Long = 0L): RadarAxesUi {
        val counted = listens.filter { it.listenedMs >= MIN_STREAM_MS }
        if (counted.isEmpty()) return RadarAxesUi(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val energy = counted.sumOf { it.energy } / counted.size
        val valence = counted.sumOf { it.valence } / counted.size
        val artistSet = counted.map { it.artist.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        val diversity = artistSet.size / ARTIST_SATURATION
        val trackPlays = LinkedHashMap<String, Int>()
        collectedTrackPlays(counted, trackPlays)
        val distinct = trackPlays.size
        val singlePlay = trackPlays.values.count { it == 1 }
        val discovery = if (distinct > 0) singlePlay.toDouble() / distinct else 0.0
        val artistPlays = LinkedHashMap<String, Int>()
        for (listen in counted) {
            val key = listen.artist.trim().lowercase()
            if (key.isNotEmpty()) artistPlays[key] = (artistPlays[key] ?: 0) + 1
        }
        var topShare = 0.0
        for (plays in artistPlays.values) topShare = max(topShare, plays.toDouble() / counted.size)
        val loyalty = topShare / LOYALTY_SATURATION
        val decades = HashSet<Int>()
        for (listen in counted) {
            val year = listen.year
            if (year != null && year > 1900) decades.add((floor(year / 10.0) * 10).toInt())
        }
        val eraSpread = decades.size / ERA_SATURATION
        return RadarAxesUi(
            energy = clamp01(energy),
            valence = clamp01(valence),
            diversity = clamp01(diversity),
            discovery = clamp01(discovery),
            loyalty = clamp01(loyalty),
            eraSpread = clamp01(eraSpread),
        )
    }

    private fun collectedTrackPlays(listens: List<RadarListenUi>, out: MutableMap<String, Int>) {
        for (listen in listens) out[listen.trackId] = (out[listen.trackId] ?: 0) + 1
    }

    private fun edgeBetween(a: RadarPointUi, b: RadarPointUi): RadarEdgeUi {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val width = sqrt(dx * dx + dy * dy)
        val rotate = atan2(dy, dx) * 180.0 / PI
        val mx = (a.x + b.x) / 2.0
        val my = (a.y + b.y) / 2.0
        return RadarEdgeUi(
            left = mx - width / 2.0,
            top = my - 1.0,
            width = width,
            rotate = rotate,
        )
    }

    /**
     * Exact port of `radarGeometry(values, size)` from `src/ai/radar.ts`:
     * six vertices clockwise from the top at radius size/2 - 2; zero axes
     * stay visible as a 0.04 pinprick; edge specs are midpoint + rotation.
     */
    fun geometry(axes: RadarAxesUi, size: Double = CHART_SIZE.toDouble()): RadarGeometryUi {
        val cx = size / 2.0
        val cy = size / 2.0
        val maxRadius = size / 2.0 - 2.0
        val values = listOf(
            axes.energy,
            axes.valence,
            axes.diversity,
            axes.discovery,
            axes.loyalty,
            axes.eraSpread,
        )
        fun vertexAt(index: Int, radius: Double): RadarPointUi {
            val angleDeg = -90.0 + (360.0 / 6.0) * index
            val rad = angleDeg * PI / 180.0
            return RadarPointUi(cx + cos(rad) * radius, cy + sin(rad) * radius)
        }
        val frame = ArrayList<RadarPointUi>(6)
        val data = ArrayList<RadarPointUi>(6)
        for (i in 0 until 6) {
            frame.add(vertexAt(i, maxRadius))
            val value = Math.max(0.04, Math.min(1.0, values[i]))
            data.add(vertexAt(i, maxRadius * value))
        }
        val frameEdges = ArrayList<RadarEdgeUi>(6)
        val dataEdges = ArrayList<RadarEdgeUi>(6)
        for (i in 0 until 6) {
            val j = (i + 1) % 6
            frameEdges.add(edgeBetween(frame[i], frame[j]))
            dataEdges.add(edgeBetween(data[i], data[j]))
        }
        val center = RadarPointUi(cx, cy)
        val spokes = frame.map { edgeBetween(center, it) }
        val spokeLengths = frame.map { sqrt((it.x - cx) * (it.x - cx) + (it.y - cy) * (it.y - cy)) }
        return RadarGeometryUi(
            frame = frame,
            data = data,
            frameEdges = frameEdges,
            dataEdges = dataEdges,
            center = center,
            spokes = spokes,
            spokeLengths = spokeLengths,
        )
    }

    /** Exact `RadarChart.tsx` axis-label pin offset from a frame vertex. */
    fun labelPosition(point: RadarPointUi, size: Double = CHART_SIZE.toDouble()): Pair<Double, Double> {
        val half = size / 2.0
        val left = point.x + when {
            point.x < half -> -34.0
            point.x > half -> 10.0
            else -> -14.0
        }
        val top = point.y + when {
            point.y < half -> -16.0
            point.y > half -> 4.0
            else -> -6.0
        }
        return left to top
    }
}

data class RewindPersonUi(val name: String, val plays: Int)
data class RewindTrackUi(val title: String, val artist: String, val plays: Int)
data class RewindAuraUi(val label: String, val energy: Double, val valence: Double)

data class RewindSummaryUi(
    val streams: Int,
    val minutes: Int,
    val topArtist: RewindPersonUi?,
    val topTrack: RewindTrackUi?,
    val midnight: RewindTrackUi?,
    val aura: RewindAuraUi?,
    val streakDays: Int,
    val streakEndTs: Long?,
    val rangeDays: Int = 30,
    val topArtists: List<RewindPersonUi> = emptyList(),
    val topTracks: List<RewindTrackUi> = emptyList(),
)

data class RewindCardSpec(val kicker: String, val title: String, val sub: String)

sealed interface RewindUiState {
    data object Loading : RewindUiState
    data object Empty : RewindUiState
    data object Unavailable : RewindUiState
    data class Summary(val summary: RewindSummaryUi) : RewindUiState
}

data class ClockBar(
    val hour: Int,
    val heightDp: Float,
    val lateNight: Boolean,
    val showLabel: Boolean,
)

data class SessionSnapshotUi(
    val id: String,
    val vibeLabel: String,
    val seedTrackIds: List<String>,
    val endedAt: Long,
)

data class TimeMachineUi(
    val dayStartTs: Long,
    val minutes: Int,
    val streams: Int,
    val topTracks: List<Track>,
)

data class StatsUiState(
    val stats: ListeningStats,
    val rewind: RewindUiState,
    val radar: RadarAxesUi?,
    val byHour: List<Int> = emptyList(),
    val sessions: List<SessionSnapshotUi> = emptyList(),
    val timeMachine: TimeMachineUi? = null,
    val timeMachineLoading: Boolean = false,
    val streakDays: Int? = null,
    val skipRate: Double? = null,
    val sessionCount: Int? = null,
    val resumeBusyId: String? = null,
    val decadeBusy: Boolean = false,
    /** Initial load: shows the honest crunching copy instead of fake zeros. */
    val loading: Boolean = false,
    /** Radar share handoff in flight: label SHARING… and ignore repeat taps. */
    val radarSharing: Boolean = false,
)

// ── F21 "never emptier than before" legacy merge ───────────────────────

data class LedgerStatsUi(
    val minutes: Int,
    val streams: Int,
    val topArtists: List<TopArtist> = emptyList(),
    val topTracks: List<PlayCountEntry> = emptyList(),
    val byHour: List<Int> = emptyList(),
    val streakDays: Int = 0,
    val skipRate: Double = 0.0,
    val sessions: Int = 0,
)

data class MergedStatsUi(
    val minutes: Double,
    val streams: Int,
    val songs: Int,
    val topArtists: List<TopArtist>,
    val topTracks: List<PlayCountEntry>,
    val byHour: List<Int>?,
    val streakDays: Int?,
    val skipRate: Double?,
    val sessions: Int?,
) {
    /** Project the merged numbers back into the core ListeningStats shape. */
    fun listeningStats(): ListeningStats = ListeningStats(
        totalPlays = streams,
        distinctTracks = songs,
        topArtists = topArtists,
        topTracks = topTracks,
        minutesEstimate = minutes,
    )
}

object StatsMerge {
    /**
     * Exact TS ladder rule (§10.4 — never emptier than before): a resolved
     * but empty ledger (fresh install/upgrade) NEVER zeroes out numbers the
     * legacy play-count stats can still provide. Maturity is explicit:
     * ledger streams > 0.
     */
    fun merge(ledger: LedgerStatsUi?, legacy: ListeningStats?): MergedStatsUi {
        // The ledger is authoritative only once it has real streams; a resolved
        // but young ledger must never empty stats the legacy path still has.
        val usableLedger = ledger?.takeIf { it.streams > 0 }
        val minutes = usableLedger?.minutes?.toDouble()
            ?: legacy?.minutesEstimate
            ?: ledger?.minutes?.toDouble()
            ?: 0.0
        val streams = usableLedger?.streams ?: legacy?.totalPlays ?: ledger?.streams ?: 0
        val songs = usableLedger?.topTracks?.size
            ?: legacy?.distinctTracks
            ?: ledger?.topTracks?.size
            ?: 0
        val topArtists = ledger?.topArtists?.takeIf { it.isNotEmpty() }
            ?: legacy?.topArtists
            ?: emptyList()
        val topTracks = ledger?.topTracks?.takeIf { it.isNotEmpty() }
            ?: legacy?.topTracks
            ?: emptyList()
        return MergedStatsUi(
            minutes = minutes,
            streams = streams,
            songs = songs,
            topArtists = topArtists,
            topTracks = topTracks,
            byHour = usableLedger?.byHour,
            streakDays = usableLedger?.streakDays,
            skipRate = usableLedger?.skipRate,
            sessions = usableLedger?.sessions,
        )
    }
}

object StatsSpec {
    const val REWIND_MIN_STREAMS = 10
    const val WINDOW_LABEL = "THE 30-DAY AUDIT"
    const val MASTHEAD = "YOUR SOUND · FROM THE LEDGER"
    const val MAST_TITLE = "The Audit"
    const val REWIND_HEADER = "MONTHLY REWIND · ON THIS DEVICE"
    const val REWIND_EMPTY_HEADER = "MONTHLY REWIND"
    const val REWIND_KICKER = "THE REWIND"
    const val REWIND_EMPTY_TITLE = "NOT ENOUGH LISTENING YET"
    const val REWIND_EMPTY_SUB =
        "PLAY ${REWIND_MIN_STREAMS}+ SONGS PAST THE 30-SECOND MARK AND THE REWIND WRITES ITSELF — LOCALLY, NEVER ON A SERVER"
    const val REWIND_UNAVAILABLE_TITLE = "CAN'T READ THE LEDGER"
    const val REWIND_UNAVAILABLE_SUB =
        "YOUR REWIND IS SAFE ON THIS DEVICE — REOPEN YOUR SOUND TO TRY AGAIN"
    const val AUDIT_WINDOW = "30-DAY WINDOW"
    const val AUDIT_RULE = "30-SECOND RULE"
    const val AUDIT_MINUTES = "MINUTES"
    const val AUDIT_STREAMS = "STREAMS"
    const val AUDIT_SONGS = "SONGS"
    const val RADAR_TITLE = "TASTE RADAR"
    const val RADAR_EMPTY_COLD = "PLAY SOME MUSIC (30 SECONDS +) AND THE RADAR TAKES SHAPE"
    const val RADAR_EMPTY_UNAVAILABLE = "THE LEDGER IS UNAVAILABLE — THE RADAR SITS THIS ONE OUT"
    const val RADAR_SHARE = "SHARE"
    const val RADAR_SHARING = "SHARING…"
    const val RADAR_FOOT_FMT = "ENERGY · VIBE · RANGE · FINDS · LOYALTY · ERAS — FROM %d COUNTED STREAMS"
    const val SESSION_CARD_TITLE = "RESUME A SESSION"
    const val SESSION_MAX_SNAPSHOTS = 3
    const val SESSION_EMPTY = "THAT SESSION LOST ITS SPINE — CANNOT RESUME HONESTLY"
    const val SESSION_FAILED = "COULD NOT START PLAYBACK — THE SESSION DID NOT RESOLVE"
    const val SESSION_RESUME_FAILED = "COULD NOT RESUME — TRY AGAIN"
    const val SESSION_RESUMING = "RESUMING…"
    const val TIME_MACHINE_TITLE = "TIME MACHINE"
    const val TIME_MACHINE_EMPTY = "NOT ENOUGH HISTORY YET — THIS CARD FILLS AS THE DAYS STACK UP"
    const val DECADE_BRAIN_OFF = "THE BRAIN IS SWITCHED OFF — DECADE RADIO NEEDS IT ON"
    const val DECADE_PLAYBACK_FAILED = "COULD NOT START PLAYBACK — THE DECADE DID NOT RESOLVE"
    const val DECADE_BUSY = "DIALING THE DECADE…"
    const val DECADE_FAILED = "THE TIME MACHINE SPUTTERED — TRY AGAIN"
    const val DNA_ENTRY_TITLE = "Taste DNA"
    const val DNA_ENTRY_SUB = "See what MINDBEAT believes — and change it"
    const val TOP_ARTISTS = "TOP ARTISTS"
    const val TOP_SONGS = "TOP SONGS"
    const val TOP_EMPTY = "PLAY SOME MUSIC TO BUILD YOUR TASTE PROFILE"
    const val CLOCK_TITLE = "Listening clock"
    const val CLOCK_SUB = "Streams by hour — 30s+ listens only"
    const val LOADING = "CRUNCHING YOUR LISTENING DATA…"

    fun fmtMinutes(mins: Int): String {
        if (mins < 60) return "$mins min"
        val h = mins / 60
        val m = mins % 60
        return if (m > 0) "${h}h ${m}m" else "${h}h"
    }

    fun fmtMinutes(mins: Double): String = fmtMinutes(mins.roundToInt())

    fun streakLine(streakDays: Int, skipRate: Double?, sessions: Int?): String {
        val skipPct = Math.round((skipRate ?: 0.0) * 100)
        val base = "$streakDays-DAY STREAK · $skipPct% SKIP RATE"
        return if (sessions != null && sessions > 0) "$base · $sessions SESSIONS" else base
    }

    fun sessionResumedMessage(queued: Int): String =
        "RESUMED · $queued SONGS · MOSTLY YOUR SESSION"

    fun decadeThinMessage(exact: String): String =
        "NO RADIO SURVIVED FROM ${exact.uppercase(Locale.ROOT)} — TOO THIN"

    fun decadeSuccessMessage(
        decadeStart: Int,
        queued: Int,
        thin: Boolean,
        undated: Int = 0,
    ): String {
        val bit = if (thin) " · THIN CATALOG" else ""
        val undatedBit = if (undated > 0) " · $undated UNDATED" else ""
        return "THE SOUND OF ${decadeStart}s$bit · $queued SONGS$undatedBit"
    }

    /** Exact per-outcome copy for the session resume flow. */
    fun sessionResumeToast(outcome: SessionResumeOutcome): String = when (outcome) {
        SessionResumeOutcome.LostSpine -> SESSION_EMPTY
        SessionResumeOutcome.PlaybackFailed -> SESSION_FAILED
        is SessionResumeOutcome.Resumed -> sessionResumedMessage(outcome.queued)
        SessionResumeOutcome.Caught -> SESSION_RESUME_FAILED
    }

    /** Exact per-outcome copy for the decade-radio flow. */
    fun decadeRadioToast(outcome: DecadeRadioOutcome): String = when (outcome) {
        DecadeRadioOutcome.BrainOff -> DECADE_BRAIN_OFF
        is DecadeRadioOutcome.Thin -> decadeThinMessage(outcome.exact)
        DecadeRadioOutcome.PlaybackFailed -> DECADE_PLAYBACK_FAILED
        is DecadeRadioOutcome.Queued -> decadeSuccessMessage(
            decadeStart = outcome.decadeStart,
            queued = outcome.queued,
            thin = outcome.thin,
            undated = outcome.undated,
        )
        DecadeRadioOutcome.Caught -> DECADE_FAILED
    }

    /** Exact `wrappedCardLines` port (5 cards). */
    fun rewindCards(s: RewindSummaryUi): List<RewindCardSpec> {
        val n = { x: Int -> NumberFormat.getIntegerInstance(Locale.US).format(x) }
        return listOf(
            RewindCardSpec(
                kicker = "THE HEADLINER",
                title = s.topArtist?.name ?: "—",
                sub = s.topArtist?.let { "${n(it.plays)} streams this month" } ?: "nothing filed yet",
            ),
            RewindCardSpec(
                kicker = "ON REPEAT",
                title = s.topTrack?.title ?: "—",
                sub = s.topTrack?.let { "${it.artist} · ${n(it.plays)} streams" } ?: "nothing filed yet",
            ),
            RewindCardSpec(
                kicker = "MIDNIGHT OBSESSION",
                title = s.midnight?.title ?: "SLEEP IS SACRED",
                sub = s.midnight?.let { "${it.artist} · played after midnight" }
                    ?: "no 12–4am listening on file",
            ),
            RewindCardSpec(
                kicker = "YOUR AURA",
                title = s.aura?.label?.replaceFirst('_', ' ') ?: "—",
                sub = "energy ${Math.round((s.aura?.energy ?: 0.0) * 100)}% · warmth ${Math.round((s.aura?.valence ?: 0.0) * 100)}%",
            ),
            RewindCardSpec(
                kicker = "THE LEDGER",
                title = "${n(s.streams)} STREAMS",
                sub = if (s.streakDays > 0 && s.streakEndTs != null) {
                    "${n(s.minutes)} minutes · ${s.streakDays}-day streak thru ${shortDate(s.streakEndTs)}"
                } else {
                    "${n(s.minutes)} minutes · no active-day streak"
                },
            ),
        )
    }

    /** Exact `wrappedShareText` port. */
    fun rewindShareText(s: RewindSummaryUi): String {
        val bits = ArrayList<String>()
        bits.add("MY MONTH IN MUSIC · TSF REWIND")
        s.topArtist?.let { bits.add("Top artist: ${it.name} (${it.plays} streams)") }
        s.topTrack?.let { bits.add("On repeat: ${it.title}") }
        s.aura?.let { bits.add("Aura: ${it.label.replaceFirst('_', ' ')}") }
        val streak = if (s.streakDays > 0 && s.streakEndTs != null) {
            "${s.streakDays}-day streak thru ${shortDate(s.streakEndTs)}"
        } else {
            "no active-day streak"
        }
        bits.add("${s.streams} streams · ${s.minutes} min · $streak")
        return bits.joinToString("\n")
    }

    fun shortDate(ts: Long): String = SimpleDateFormat("MMM d", Locale.US).format(Date(ts))

    /** 24 listening-clock bars; late night (h≥22 || h<5) is orange. */
    fun clockBars(byHour: List<Int>): List<ClockBar> {
        val maxValue = max(1, byHour.maxOrNull() ?: 1)
        return byHour.mapIndexed { h, n ->
            ClockBar(
                hour = h,
                heightDp = max(3f, (n.toFloat() / maxValue) * 64f),
                lateNight = h >= 22 || h < 5,
                showLabel = h % 6 == 0,
            )
        }
    }

    fun totalStreams(s: ListeningStats): Int = s.totalPlays
}

/** Per-outcome sessions resume status (host resolves queue count honestly). */
sealed interface SessionResumeOutcome {
    data object LostSpine : SessionResumeOutcome
    data object PlaybackFailed : SessionResumeOutcome
    data class Resumed(val queued: Int) : SessionResumeOutcome
    data object Caught : SessionResumeOutcome
}

/** Per-outcome decade-radio status (exact thin/brain-off/undated copy). */
sealed interface DecadeRadioOutcome {
    data object BrainOff : DecadeRadioOutcome
    data class Thin(val exact: String) : DecadeRadioOutcome
    data object PlaybackFailed : DecadeRadioOutcome
    data class Queued(
        val decadeStart: Int,
        val queued: Int,
        val thin: Boolean,
        val undated: Int = 0,
    ) : DecadeRadioOutcome
    data object Caught : DecadeRadioOutcome
}

/** Deterministic decade radio resolution returned by the host catalog ladder. */
data class DecadeRadioMix(
    val decadeStart: Int,
    val exact: String,
    val thin: Boolean,
    val tracks: List<Track>,
)

/**
 * Host-side async surface for the F21 session-resume and decade-radio flows,
 * mirroring the shipped `src/screens/StatsScreen.tsx` call graph. The screen
 * owns the busy guard, playQueue(rows, 0) resolution count, undated-row count
 * and exact per-outcome toast; the host owns session brain + catalog lookups.
 */
interface StatsPlaybackHost {
    suspend fun resumeSession(sessionId: String): List<Track>?
    suspend fun playQueue(tracks: List<Track>, startIndex: Int): Int
    suspend fun isBrainDisabled(): Boolean
    suspend fun decadeRadio(year: Int): DecadeRadioMix
}

/**
 * Exact session-resume lifecycle (F21): null mix = lost spine; zero resolved
 * entries = playback failed; positive resolved count = resumed. Any other
 * failure maps to the honest caught toast; [CancellationException] propagates.
 */
suspend fun resolveSessionResumeOutcome(
    sessionId: String,
    host: StatsPlaybackHost,
): SessionResumeOutcome {
    return try {
        val mix = host.resumeSession(sessionId)
        if (mix == null) {
            SessionResumeOutcome.LostSpine
        } else {
            val queued = host.playQueue(mix, 0)
            if (queued <= 0) SessionResumeOutcome.PlaybackFailed else SessionResumeOutcome.Resumed(queued)
        }
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        SessionResumeOutcome.Caught
    }
}

/**
 * Exact decade-radio lifecycle (F21): the kill switch is checked fresh before
 * dialing; empty tracks = too-thin ladder; zero resolved queue entries = playback
 * failed; otherwise the success copy carries the resolved count, thin flag and
 * undated-track count. [CancellationException] propagates.
 */
suspend fun resolveDecadeRadioOutcome(
    year: Int,
    host: StatsPlaybackHost,
): DecadeRadioOutcome {
    return try {
        if (host.isBrainDisabled()) {
            DecadeRadioOutcome.BrainOff
        } else {
            val mix = host.decadeRadio(year)
            if (mix.tracks.isEmpty()) {
                DecadeRadioOutcome.Thin(mix.exact)
            } else {
                val queued = host.playQueue(mix.tracks, 0)
                if (queued <= 0) {
                    DecadeRadioOutcome.PlaybackFailed
                } else {
                    val undated = mix.tracks.count { track ->
                        val yearOfTrack = track.year
                        yearOfTrack == null || yearOfTrack <= 0
                    }
                    DecadeRadioOutcome.Queued(
                        decadeStart = mix.decadeStart,
                        queued = queued,
                        thin = mix.thin,
                        undated = undated,
                    )
                }
            }
        }
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        DecadeRadioOutcome.Caught
    }
}

// ── Taste DNA screen (F22) ──────────────────────────────────────────────

data class ArtistWeightUi(val artist: String, val weight: Double)
data class WeightPillUi(val label: String, val weight: Double)
data class DaypartCellUi(
    val topArtists: List<String>,
    val energyMean: Double,
    val sessionCount: Int,
)

data class TasteProfileUi(
    val sessionCount: Int,
    val artistCount: Int,
    val epsilon: Double,
    val artists: List<ArtistWeightUi>,
    val genres: List<WeightPillUi>,
    val languages: List<WeightPillUi>,
    val daypart: Map<String, DaypartCellUi>,
    val mutedArtists: Set<String> = emptySet(),
)

data class TasteUiState(
    val profile: TasteProfileUi?,
    val recsOff: Boolean = false,
    val dataSaver: Boolean = false,
    val busy: Boolean = false,
    val blending: Boolean = false,
    val myDna: TasteDna? = null,
    /**
     * The full MINDBEAT profile + 180-day ledger slice supplied by the host
     * so "Export my data" writes the same `{profile, listens, sessions,
     * exportedAt}` JSON as `mindbeat.exportJSON()` (C48).
     */
    val coreProfile: TasteProfile? = null,
    val listens: List<ListenRecord> = emptyList(),
    val sessions: List<SessionRecord> = emptyList(),
)

object TasteSpec {
    const val TITLE = "Taste DNA"
    const val LOADING = "READING YOUR TASTE…"
    const val BLEND_TITLE = "Taste DNA Blend"
    const val BLEND_SUB =
        "Share your DNA code with a friend — the blend is computed on both phones, never on a server"
    const val SHARE_BTN = "SHARE MY DNA CODE"
    const val BLEND_INPUT_PLACEHOLDER = "Paste a friend's DNA code"
    const val BLEND_BTN = "CREATE BLEND PLAYLIST"
    const val BLENDING = "BLENDING…"
    const val GLANCE_TITLE = "What TSF AI believes about you"
    const val EXPLORATION_FMT = "Exploration %d%% — how often the engine risks a fresh find for you"
    const val ARTISTS_TITLE = "Artists"
    const val ARTISTS_EMPTY = "Play a few songs — the model builds itself from your listens."
    const val MUTED_TAG = "MUTED"
    const val GENRES_TITLE = "Moods & genres"
    const val LANGUAGES_TITLE = "Languages"
    const val DAY_TITLE = "Your day, by sound"
    const val DAY_EMPTY = "Not learned yet"
    const val REASONS_TITLE = "How TSF AI explains picks"
    const val REASONS_FOOT =
        "Every line is backed by evidence the app actually has. No \"fans also like\" — there are no other fans, and fake social proof is banned."
    const val CONTROLS_TITLE = "Controls"
    const val KILL_TITLE = "Disable all recommendations"
    const val KILL_SUB =
        "Classic shuffle + your own music only. Nothing changes until you turn it back on."
    const val KILL_ON_MSG = "Recommendations back on"
    const val KILL_OFF_MSG = "Recommendations off — your music only"
    const val EXPORT_TITLE = "Export my data"
    const val EXPORT_SUB = "Full taste profile + listening ledger as JSON — your data, literally."
    const val EXPORT_DONE_MSG = "Exported to tsf-taste-profile.json (in app storage)"
    const val EXPORT_FAIL_MSG = "Export failed"
    const val DATA_SAVER_TITLE = "Data saver"
    const val DATA_SAVER_ON_SUB =
        "Streaming at the catalog's native 96/160 kbps. Your mobile data says thanks."
    const val DATA_SAVER_OFF_SUB =
        "Streaming at full 320 kbps. Turn on to use about a third of the data."
    const val DATA_SAVER_ON_MSG = "Data saver on — about a third of the data per song"
    const val DATA_SAVER_OFF_MSG = "Full quality restored — 320 kbps"
    const val RESET_TITLE = "Reset taste model"
    const val RESET_SUB = "Forgets everything learned. Playlists, likes and downloads stay."
    const val RESET_ALERT_TITLE = "Reset taste model?"
    const val RESET_ALERT_BODY =
        "TSF AI forgets every artist, mood and daypart it learned. Your downloads, playlists and liked songs stay. Onboarding runs again on next launch."
    const val RESET_DONE_MSG = "Taste model reset — starting fresh"

    val BLOCK_LABELS: List<Pair<String, String>> = listOf(
        "morning" to "Morning",
        "afternoon" to "Afternoon",
        "evening" to "Evening",
        "night" to "Night",
        "lateNight" to "Late night",
    )

    /** The 7-code reason vocabulary shown on the Taste surface. */
    val REASON_CODES: List<ReasonCode> = listOf(
        ReasonCode.BECAUSE_PLAYED,
        ReasonCode.BECAUSE_HEARTED,
        ReasonCode.NEIGHBOR,
        ReasonCode.FITS_BLOCK,
        ReasonCode.SESSION_CONTINUITY,
        ReasonCode.FRESH_FIND,
        ReasonCode.BACK_FOR_MORE,
    )

    fun titleCase(s: String): String = Regex("\\b\\w").replace(s) { it.value.uppercase(Locale.ROOT) }

    fun daypartKey(block: String): String = "$block|weekday"

    fun explorationLabel(epsilon: Double): String =
        String.format(Locale.US, EXPLORATION_FMT, Math.round(epsilon * 100))

    /** TS screen lists the top 8 artists, top 5 non-internal genres and top 4 languages. */
    fun visibleArtists(artists: List<ArtistWeightUi>): List<ArtistWeightUi> =
        artists.sortedByDescending { it.weight }.take(8)

    fun visibleGenres(genres: List<WeightPillUi>): List<WeightPillUi> =
        genres.filter { !it.label.startsWith("__") }
            .sortedByDescending { it.weight }
            .take(5)

    fun visibleLanguages(languages: List<WeightPillUi>): List<WeightPillUi> =
        languages.sortedByDescending { it.weight }.take(4)

    fun boostMessage(artist: String): String = "${titleCase(artist)} boosted"

    fun muteMessage(artist: String, wasMuted: Boolean): String =
        if (wasMuted) "${titleCase(artist)} un-muted" else "${titleCase(artist)} muted"
}

/**
 * Taste data JSON export — the exact `mindbeat.exportJSON()` contract
 * (profile + 180-day listens + sessions + exportedAt; aggregates only, no
 * raw events, URLs or device ids). The screen passes the result to the
 * host's file/share writer; this function is pure.
 */
object TasteExport {
    /**
     * Exact TS `mindbeat.exportJSON()` payload: pretty-printed
     * `{profile, listens, sessions, exportedAt}`. Delegates to the shipped
     * L6 encoder (C48) so privacy and field names cannot drift.
     */
    fun exportJson(
        profile: TasteProfile,
        listens: List<ListenRecord> = emptyList(),
        sessions: List<SessionRecord> = emptyList(),
        nowMillis: Long = System.currentTimeMillis(),
    ): String = exportProfileJson(profile, listens, sessions, nowMillis)
}

// ── Premium (F28) ───────────────────────────────────────────────────────

object PremiumSpec {
    const val EDITION = "THE SUBSCRIPTION DESK"
    const val TITLE = "Premium"
    const val HONEST_COPY = "EVERYTHING UNLOCKED. NOTHING TO PAY — TSF MUSIC IS FREE."
    const val INCLUDED_LABEL = "INCLUDED IN TSF MUSIC"
    val FEATURES: List<String> = listOf(
        "Ad-free music, forever",
        "Unlimited skips and replays",
        "Offline downloads for any song",
        "AI playlists, radios and Daily Mixes",
        "Full 320 kbps audio on every track",
    )
    const val CTA_LABEL = "GET PREMIUM ▸"
    const val CTA_TOAST = "PREMIUM — 1 MONTH FREE UNLOCKED"
    const val FINE_PRINT =
        "TERMS APPLY. TSF MUSIC STREAMS VIA PUBLIC CATALOGS AND PERSONALIZES ENTIRELY ON YOUR DEVICE."
    const val SOUND_LABEL = "SEE YOUR SOUND — THE AUDIT"
}

// ── AI deep-link wrapper (F9) ───────────────────────────────────────────

object AiSpec {
    const val BACK_LABEL = "Back"
    /** AIScreen is a thin deep-link to the lazy Wire surface — no duplicate body. */
    const val DELEGATES_TO_WIRE = true
    const val WIRE_TITLE = WireSpec.KICKER
}
