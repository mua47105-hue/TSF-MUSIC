package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade

/**
 * L3 — THE SESSION BRAIN (§7, "modeling the now"), ported from
 * `src/ai/core/session.ts`.
 *
 * While the ledger remembers across time, the Session Brain models THIS
 * listening run:
 *
 *   • a 12-track sliding window with recency tiers (§7.1)
 *   • the vibe state machine — WARMUP / FLOW / PEAK / WIND_DOWN /
 *     SKIP_STORM / EXPLORING — recomputed on every track transition (§7.2)
 *   • the SKIP_STORM emergency protocol ("it's listening back")
 *   • cross-session dedup memory (last 100 radio/shuffle serves, 7-day TTL)
 */

enum class VibeState(val wire: String) {
    WARMUP("WARMUP"),
    FLOW("FLOW"),
    PEAK("PEAK"),
    WIND_DOWN("WIND_DOWN"),
    SKIP_STORM("SKIP_STORM"),
    EXPLORING("EXPLORING"),
}

enum class EnergyDirection(val wire: String) {
    UP("up"),
    DOWN("down"),
    HOLD("hold"),
}

data class SessionState(
    val id: String,
    val startTs: Long,
    val daypart: BlockName,
    val dayKind: DayKind,
    /** Ordered recent listens (bounded window). */
    val window: MutableList<ListenRecord>,
    val sessionArtists: MutableMap<String, Double>,
    val sessionGenres: MutableMap<String, Double>,
    val energyTrajectory: MutableList<Double>,
    /** ts of instant-rejects in window. */
    val instantRejects: MutableList<Long>,
    var completionRate: Double,
    /** trackId → ts served. */
    var dedupSet: MutableMap<String, Long>,
    var vibe: VibeState,
)

/** Player vibe-chip readout (TS `mindbeat.sessionReadout`); cold is honest 0/0. */
data class SessionReadout(
    val vibe: String,
    val energy: Double,
    val listens: Int,
)

data class StormProtocol(
    val active: Boolean,
    val avoidArtists: Set<String>,
    val energyDirection: EnergyDirection,
)

class SessionBrain(startTs: Long, id: String = "s-live") {
    val state: SessionState = SessionState(
        id = id,
        startTs = startTs,
        daypart = blockOf(startTs),
        dayKind = dayKindOf(startTs),
        window = mutableListOf(),
        sessionArtists = LinkedHashMap(),
        sessionGenres = LinkedHashMap(),
        energyTrajectory = mutableListOf(),
        instantRejects = mutableListOf(),
        completionRate = 0.0,
        dedupSet = LinkedHashMap(),
        vibe = VibeState.WARMUP,
    )

    /** Feed a finalized listen; recomputes the vibe. */
    fun push(listen: ListenRecord): VibeState {
        val s = state
        s.window.add(listen)
        if (s.window.size > SessionConfig.WINDOW_TRACKS) s.window.removeAt(0)

        val tier = tierOf(s.window.size - 1, s.window.size)
        s.sessionArtists[listen.artist] = (s.sessionArtists[listen.artist] ?: 0.0) + tier
        if (!listen.genre.isNullOrEmpty()) {
            val genre = listen.genre
            s.sessionGenres[genre] = (s.sessionGenres[genre] ?: 0.0) + tier
        }
        s.energyTrajectory.add(listen.energy)
        if (s.energyTrajectory.size > SessionConfig.WINDOW_TRACKS) s.energyTrajectory.removeAt(0)
        if (listen.grade == ListenGrade.INSTANT_REJECT) {
            s.instantRejects.add(listen.startedTs)
            if (s.instantRejects.size > SessionConfig.STORM_WINDOW) s.instantRejects.removeAt(0)
        }

        val completed = s.window.count { it.completionRatio >= 0.95 }
        s.completionRate = if (s.window.isNotEmpty()) completed.toDouble() / s.window.size else 0.0

        s.vibe = computeVibe()
        return s.vibe
    }

    /** Instant-rejects INSIDE the last `stormWindow` tracks of the window. */
    val rejectsInWindow: List<ListenRecord>
        get() {
            val w = state.window
            val from = maxOf(0, w.size - SessionConfig.STORM_WINDOW)
            return w.subList(from, w.size).filter { it.grade == ListenGrade.INSTANT_REJECT }
        }

    /** A track was served to the user (dedup memory, §7.1). */
    fun served(trackId: String, ts: Long) {
        state.dedupSet[trackId] = ts
        if (state.dedupSet.size > SessionConfig.WINDOW_TRACKS * 12) {
            // Keep the freshest 100-ish entries.
            val entries = state.dedupSet.entries
                .sortedByDescending { it.value }
                .take(100)
            state.dedupSet = LinkedHashMap<String, Long>().apply {
                for (e in entries) put(e.key, e.value)
            }
        }
    }

    /** True when the track was served within the 7-day dedup window. */
    fun isDuplicate(trackId: String, now: Long): Boolean {
        val ts = state.dedupSet[trackId] ?: return false
        return now - ts < 7 * 86_400_000L
    }

    /**
     * The vibe state machine (§7.2). Evaluation order matters:
     * SKIP_STORM (emergency) → PEAK → WIND_DOWN → FLOW → EXPLORING → WARMUP.
     * The storm heals: rejects scroll OUT of the last-6 window as healthy
     * listens arrive — 3 rejects followed by completions is NOT a storm.
     */
    fun computeVibe(isExploring: Boolean = false): VibeState {
        val s = state

        // SKIP_STORM: ≥3 instant-rejects within the last 6 TRACKS (not the
        // last 6 rejects — healthy listens push rejects out and heal the storm).
        if (rejectsInWindow.size >= SessionConfig.STORM_THRESHOLD) {
            return VibeState.SKIP_STORM
        }

        // PEAK: energy ≥0.8 sustained 3+ tracks while in FLOW-like conditions.
        val last3 = s.energyTrajectory.takeLast(3)
        if (last3.size >= 3 && last3.all { it >= 0.8 }) return VibeState.PEAK

        // WIND_DOWN: declining energy 3+ tracks in a row, or lateNight block.
        val last3d = s.energyTrajectory.takeLast(3)
        if (last3d.size >= 3 &&
            last3d[0] > last3d[1] && last3d[1] > last3d[2] &&
            last3d[0] - last3d[2] >= 0.15
        ) {
            return VibeState.WIND_DOWN
        }
        if (s.daypart == BlockName.LATE_NIGHT && s.energyTrajectory.size >= 3) {
            val recent = s.energyTrajectory.takeLast(3)
            val older = if (s.energyTrajectory.size > 3) {
                s.energyTrajectory.subList(maxOf(0, s.energyTrajectory.size - 6), s.energyTrajectory.size - 3)
            } else {
                emptyList()
            }
            if (older.isEmpty() || mean(recent) < mean(older)) return VibeState.WIND_DOWN
        }

        // FLOW: completion ≥70% over the last 4 tracks.
        val last4 = s.window.takeLast(4)
        if (last4.size >= 4) {
            val done = last4.count { it.completionRatio >= 0.95 }
            if (done.toDouble() / last4.size >= 0.7) return VibeState.FLOW
        }

        if (isExploring) return VibeState.EXPLORING

        // Long pause / tiny window → WARMUP (gentle continuity).
        if (s.window.size < 4) return VibeState.WARMUP

        return if (s.completionRate >= 0.5) VibeState.FLOW else VibeState.WARMUP
    }

    /** Current session energy (recency-tiered mean of the window). */
    val sessionEnergy: Double
        get() {
            val t = state.energyTrajectory
            if (t.isEmpty()) return 0.5
            val n = t.size
            val third = maxOf(1, n / 3)
            val recent = t.takeLast(third)
            val mid = if (n > third) t.subList(maxOf(0, n - 2 * third), n - third) else emptyList()
            val old = if (n > 2 * third) t.subList(0, n - 2 * third) else emptyList()
            val wSum = (recent.size * 3 + mid.size * 2 + old.size).toDouble().let { if (it == 0.0) 1.0 else it }
            return (sum(recent) * 3 + sum(mid) * 2 + sum(old)) / wSum
        }

    /** Recency-weighted session artist map (the "what room are we in" answer). */
    val sessionArtistList: List<ArtistRank>
        get() = state.sessionArtists.entries
            .map { ArtistRank(it.key, it.value) }
            .sortedByDescending { it.w }

    /**
     * SKIP_STORM emergency protocol data (§7.2): the artists to avoid and
     * the energy direction to move away from.
     */
    val stormProtocol: StormProtocol
        get() {
            val stormTracks = rejectsInWindow
            val active = stormTracks.size >= SessionConfig.STORM_THRESHOLD
            if (!active) return StormProtocol(false, emptySet(), EnergyDirection.HOLD)
            val stormSet = LinkedHashSet<String>()
            for (l in stormTracks) stormSet.add(l.artist)
            // Move AWAY from the storm's energy: if storm was high-energy, go down.
            val stormEnergy = if (stormTracks.isNotEmpty()) mean(stormTracks.map { it.energy }) else 0.5
            val direction = when {
                stormEnergy >= 0.6 -> EnergyDirection.DOWN
                stormEnergy <= 0.35 -> EnergyDirection.UP
                else -> EnergyDirection.HOLD
            }
            return StormProtocol(true, stormSet, direction)
        }

    /** Same-artist horizon check (≤2 per 6-slot window, Appendix C). */
    fun artistRecentlyPlayed(artist: String, horizon: Int = SessionConfig.MAX_SAME_ARTIST_PER6): Boolean {
        val last6 = state.window.takeLast(6)
        val count = last6.count { it.artist == artist }
        return count >= horizon
    }
}

/** newest third ×3, middle ×2, oldest ×1 (§7.1 recency tiers). */
internal fun tierOf(indexInWindow: Int, windowLength: Int): Int {
    val third = maxOf(1, windowLength / 3)
    val fromEnd = windowLength - 1 - indexInWindow
    if (fromEnd < third) return 3
    if (fromEnd < 2 * third) return 2
    return 1
}

private fun mean(xs: List<Double>): Double =
    if (xs.isNotEmpty()) xs.sum() / xs.size else 0.0

private fun sum(xs: List<Double>): Double = xs.sum()
