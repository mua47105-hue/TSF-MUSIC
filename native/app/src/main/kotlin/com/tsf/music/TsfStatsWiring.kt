package com.tsf.music

import com.tsf.music.core.mindbeat.WrappedSummary
import com.tsf.music.core.model.PlayCountEntry
import com.tsf.music.core.model.TopArtist
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.feature.ai.LedgerStatsUi
import com.tsf.music.feature.ai.RadarAxesUi
import com.tsf.music.feature.ai.RewindAuraUi
import com.tsf.music.feature.ai.RewindPersonUi
import com.tsf.music.feature.ai.RewindSummaryUi
import com.tsf.music.feature.ai.RewindTrackUi
import com.tsf.music.feature.ai.RewindUiState
import com.tsf.music.feature.ai.SessionSnapshotUi
import com.tsf.music.feature.ai.StatsMerge
import com.tsf.music.feature.ai.StatsUiState
import com.tsf.music.feature.ai.TimeMachineUi
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt

/**
 * #44 production Stats hydration: projects the real MINDBEAT ledger/mindbeat
 * state (stats, 30-day rewind, six-axis radar, session snapshots and Time
 * Machine day) into the Stats screen state. No zero-filled demo data: an
 * unavailable read falls back to the honest tri-state / null surface.
 */
internal suspend fun loadStatsUiState(
    runtime: TsfContainer.Runtime,
    now: Long = System.currentTimeMillis(),
): StatsUiState {
    val mindbeat = runtime.mindbeat.mindbeat
    mindbeat.ready()
    val legacy = runtime.store.getStats()
    val ledgerStats = try {
        mindbeat.stats()
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("app.stats.load", t)
        null
    }
    val rewind = try {
        val wrapped = mindbeat.wrapped(30)
        if (wrapped == null) RewindUiState.Empty else RewindUiState.Summary(mapRewind(wrapped))
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("app.stats.rewind", t)
        RewindUiState.Unavailable
    }
    val radar = try {
        mindbeat.radarAxes()?.let {
            RadarAxesUi(
                energy = it.energy,
                valence = it.valence,
                diversity = it.diversity,
                discovery = it.discovery,
                loyalty = it.loyalty,
                eraSpread = it.eraSpread,
            )
        }
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("app.stats.radar", t)
        null
    }
    val sessions = try {
        mindbeat.sessionSnapshots()
            .sortedByDescending { it.endedAt }
            .map {
                SessionSnapshotUi(
                    id = it.id,
                    vibeLabel = it.vibeLabel,
                    seedTrackIds = it.seedTrackIds,
                    endedAt = it.endedAt,
                )
            }
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("app.stats.sessions", t)
        emptyList()
    }
    val timeMachine = try {
        mindbeat.thisDayLastYear(now)?.let { day ->
            TimeMachineUi(
                dayStartTs = day.dayStartTs,
                minutes = day.minutes.roundToInt(),
                streams = day.streams,
                topTracks = day.topTracks.map {
                    Track(
                        id = it.id,
                        title = it.title,
                        artist = it.artist,
                        artwork = "",
                        duration = 0.0,
                        source = TrackSource.SAAVN,
                    )
                },
            )
        }
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        NetworkRuntime.bestEffortFailure("app.stats.timemachine", t)
        null
    }
    val merged = StatsMerge.merge(
        ledger = ledgerStats?.let { stats ->
            LedgerStatsUi(
                minutes = stats.minutes,
                streams = stats.streams,
                topArtists = stats.topArtists.map { TopArtist(artist = it.artist, plays = it.plays) },
                topTracks = stats.topTracks.map {
                    PlayCountEntry(track = it.track, count = it.plays, lastAt = 0L)
                },
                byHour = stats.byHour,
                streakDays = stats.streakDays,
                skipRate = stats.skipRate,
                sessions = stats.sessions,
            )
        },
        legacy = legacy,
    )
    return StatsUiState(
        stats = merged.listeningStats(),
        rewind = rewind,
        radar = radar,
        byHour = merged.byHour ?: emptyList(),
        sessions = sessions,
        timeMachine = timeMachine,
        streakDays = merged.streakDays,
        skipRate = merged.skipRate,
        sessionCount = merged.sessions,
    )
}

private fun mapRewind(wrapped: WrappedSummary): RewindSummaryUi = RewindSummaryUi(
    streams = wrapped.streams,
    minutes = wrapped.minutes,
    topArtist = wrapped.topArtist?.let { RewindPersonUi(it.artist, it.plays) },
    topTrack = wrapped.topTrack?.let { RewindTrackUi(it.title, it.artist, it.plays) },
    midnight = wrapped.midnight?.let { RewindTrackUi(it.title, it.artist, it.plays) },
    aura = wrapped.aura?.let { RewindAuraUi(it.label.name, it.energy, it.valence) },
    streakDays = wrapped.streakDays,
    streakEndTs = wrapped.streakEndTs,
    rangeDays = wrapped.rangeDays,
    topArtists = wrapped.topArtists.map { RewindPersonUi(it.artist, it.plays) },
    topTracks = wrapped.topTracks.map { RewindTrackUi(it.title, it.artist, it.plays) },
)
