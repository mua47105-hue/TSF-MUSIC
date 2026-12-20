package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SourceSurface

/**
 * MINDBEAT type contracts — ported from `src/ai/core/types.ts`.
 * Pure data + enums; no Android/React Native dependencies.
 */

/** Raw ledger event (append-only, 90-day retention). */
data class LedgerEvent(
    /** Monotonic id (timestamp + zero-padded base-36 counter). */
    val id: String,
    /** Epoch ms. */
    val ts: Long,
    val type: EventType,
    val sessionId: String,
    val trackId: String? = null,
    val artistId: String? = null,
    val surface: SourceSurface? = null,
    val payload: Map<String, Any?> = emptyMap(),
)

/** Graded listen outcome (§5.2). */
data class ListenRecord(
    val trackId: String,
    val artistId: String? = null,
    val artist: String,
    val title: String? = null,
    val language: String? = null,
    val genre: String? = null,
    val year: Int? = null,
    /** Proxy feature at listen time. */
    val energy: Double,
    val valence: Double,
    val sessionId: String,
    val surface: SourceSurface,
    val startedTs: Long,
    val listenedMs: Double,
    val durationMs: Double,
    val completionRatio: Double,
    val grade: ListenGrade,
    /** 1..10 decile where the skip happened. */
    val skipBucket: Int? = null,
    val wasRecommended: Boolean,
    val reasonCode: ReasonCode? = null,
    val explorationSlot: Boolean,
)

data class SessionRecord(
    val id: String,
    val startTs: Long,
    val endTs: Long? = null,
    val daypart: BlockName,
    val dayKind: DayKind,
    val trackCount: Int,
    val totalListenMs: Double,
)

/** Input metadata for `EventLedger.trackStarted`. */
data class TrackStartMeta(
    val trackId: String,
    val artist: String,
    val artistId: String? = null,
    val title: String? = null,
    val language: String? = null,
    val genre: String? = null,
    val year: Int? = null,
    val durationMs: Double,
    val energy: Double,
    val valence: Double,
    val wasRecommended: Boolean,
    val reasonCode: ReasonCode? = null,
    val explorationSlot: Boolean? = null,
)

/** Track metadata join source for historical folds (artist NAME lives in listens). */
data class TrackMeta(
    var title: String? = null,
    var artist: String? = null,
)

/** Historical day summary row (Time Machine — F9). */
data class HistoricalTrack(
    val id: String,
    val title: String,
    val artist: String,
    val plays: Int,
)

data class HistoricalArtist(
    val name: String,
    val plays: Int,
)

data class HistoricalDay(
    /** LOCAL calendar day 'YYYY-MM-DD' — the summary's identity. */
    val dayKey: String,
    /** Epoch ms of local midnight (sort key + retention cutoff). */
    val dayStartTs: Long,
    /** Listened minutes that day (sum of per-track maxima — see fold). */
    val minutes: Double,
    /** Streams that day (30-second rule applied). */
    val streams: Int,
    val topTracks: List<HistoricalTrack>,
    val topArtists: List<HistoricalArtist>,
)
