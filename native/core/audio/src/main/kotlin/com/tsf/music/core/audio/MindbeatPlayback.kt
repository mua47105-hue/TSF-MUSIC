package com.tsf.music.core.audio

import android.content.Context
import com.tsf.music.core.mindbeat.Mindbeat
import com.tsf.music.core.mindbeat.TrackBrief
import com.tsf.music.core.mindbeat.TrackStartMeta
import com.tsf.music.core.mindbeat.bakedToTrackFeatures
import com.tsf.music.core.mindbeat.loadFeatureTable
import com.tsf.music.core.mindbeat.lookupBakedFeatures
import com.tsf.music.core.model.ReasonCode
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track

/**
 * Playback → MINDBEAT seam. The production adapter below calls the real
 * Mindbeat facade + EventLedger; tests inject a recording fake.
 */
interface PlaybackMindbeat {
    suspend fun init()
    suspend fun warmHeavyTables()
    suspend fun appActive()
    suspend fun appBackground()
    suspend fun trackStarted(track: Track, surface: String)
    suspend fun trackFinished(skip: Boolean, cause: String)
    fun markPendingSkip()
    suspend fun seek(fromMs: Long, toMs: Long)
    suspend fun liked(track: Track, surface: String)
    suspend fun unliked(track: Track)
    suspend fun queueAdded(track: Track, surface: String)
    suspend fun queueRemoved(trackId: String, wasRecommended: Boolean)
    suspend fun heartbeat(positionMs: Long)
    suspend fun bakedEnergy(track: Track): Double?
    suspend fun bakedLoudness(track: Track): Double?
    suspend fun featuresEnergy(track: Track): Double
    suspend fun shuffleRecs(upcoming: List<Track>, healFrom: Track?): List<Track>
    suspend fun recommendations(seeds: List<Track>, limit: Int): List<Track>
    suspend fun radio(seed: Track, count: Int): List<Track>
    suspend fun legacyRadio(seed: Track, count: Int): List<Track>
    suspend fun stationEnded(count: Int, avgRatio: Double)
    suspend fun sessionVibe(): String
    suspend fun saveSession(vibe: String, seedIds: List<String>, startedAt: Long, endedAt: Long)
}

/** Real adapter over the Wave-4 Mindbeat facade + ledger. */
class MindbeatPlaybackAdapter(
    private val mindbeat: Mindbeat,
    private val legacyRadioFallback: suspend (Track, Int) -> List<Track> = { _, _ -> emptyList() },
    private val onFailure: (String, Throwable) -> Unit = { _, _ -> },
) : PlaybackMindbeat {
    private suspend fun refreshProfile(stage: String) {
        try {
            mindbeat.rebuildProfile()
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            onFailure(stage, t)
        }
    }

    private fun surfaceOf(raw: String?): SourceSurface =
        SourceSurface.entries.firstOrNull { it.wire == raw } ?: SourceSurface.USER_QUEUE

    private fun reasonOf(track: Track): ReasonCode? =
        ReasonCode.entries.firstOrNull { it.wire == track.reasonCode }

    override suspend fun init() {
        mindbeat.init()
        refreshProfile("mindbeat.adapter.init.profile")
    }

    override suspend fun warmHeavyTables() {
        mindbeat.ledger
        try {
            loadFeatureTable()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    override suspend fun appActive() {
        mindbeat.ledger?.onAppActive()
    }

    override suspend fun appBackground() {
        mindbeat.ledger?.onAppBackground()
    }

    override suspend fun trackStarted(track: Track, surface: String) {
        val ledger = mindbeat.ledger ?: return
        val baked = lookupBakedFeatures(track.title, track.artist)
        val features = if (baked != null) {
            bakedToTrackFeatures(baked)
        } else {
            mindbeat.featuresForTrack(track.artist, track.title, track.album)
        }
        val meta = TrackStartMeta(
            trackId = track.id,
            artist = track.artist,
            artistId = track.artistId,
            title = track.title,
            language = track.language,
            genre = track.genre,
            year = track.year,
            durationMs = track.duration * 1000.0,
            energy = features.energy,
            valence = features.valence,
            wasRecommended = track.isRecommended,
            reasonCode = reasonOf(track),
            explorationSlot = track.exploration,
        )
        ledger.trackStarted(meta, surfaceOf(surface))
    }

    override suspend fun trackFinished(skip: Boolean, cause: String) {
        if (mindbeat.ledger?.finalizeTrack(skip, cause) != null) {
            refreshProfile("mindbeat.adapter.trackFinished.profile")
        }
    }

    override fun markPendingSkip() {
        mindbeat.ledger?.markPendingSkip()
    }

    override suspend fun seek(fromMs: Long, toMs: Long) {
        mindbeat.ledger?.seek(fromMs.toDouble(), toMs.toDouble())
    }

    override suspend fun liked(track: Track, surface: String) {
        mindbeat.ledger?.liked(TrackBrief(track.id, track.artist, track.artistId), surfaceOf(surface))
        refreshProfile("mindbeat.adapter.liked.profile")
    }

    override suspend fun unliked(track: Track) {
        mindbeat.ledger?.unliked(TrackBrief(track.id, track.artist, track.artistId))
        refreshProfile("mindbeat.adapter.unliked.profile")
    }

    override suspend fun queueAdded(track: Track, surface: String) {
        mindbeat.ledger?.queueAdded(TrackBrief(track.id, track.artist, track.artistId), surfaceOf(surface))
    }

    override suspend fun queueRemoved(trackId: String, wasRecommended: Boolean) {
        mindbeat.ledger?.queueRemoved(trackId, wasRecommended)
    }

    override suspend fun heartbeat(positionMs: Long) {
        mindbeat.ledger?.heartbeat(positionMs.toDouble())
    }

    override suspend fun bakedEnergy(track: Track): Double? =
        lookupBakedFeatures(track.title, track.artist)?.e

    override suspend fun bakedLoudness(track: Track): Double? =
        lookupBakedFeatures(track.title, track.artist)?.l

    override suspend fun featuresEnergy(track: Track): Double {
        val baked = lookupBakedFeatures(track.title, track.artist)
        if (baked != null) return baked.e
        return mindbeat.featuresForTrack(track.artist, track.title, track.album).energy
    }

    override suspend fun shuffleRecs(upcoming: List<Track>, healFrom: Track?): List<Track> =
        mindbeat.shuffleRecs(upcoming, healFrom)

    override suspend fun recommendations(seeds: List<Track>, limit: Int): List<Track> =
        mindbeat.shuffleRecs(seeds, null).take(limit)

    override suspend fun radio(seed: Track, count: Int): List<Track> = mindbeat.radio(seed, count)

    override suspend fun legacyRadio(seed: Track, count: Int): List<Track> =
        legacyRadioFallback(seed, count)

    override suspend fun stationEnded(count: Int, avgRatio: Double) {
        mindbeat.ledger?.stationEnded(count, avgRatio)
    }

    override suspend fun sessionVibe(): String = mindbeat.brain.state.vibe.wire

    override suspend fun saveSession(vibe: String, seedIds: List<String>, startedAt: Long, endedAt: Long) {
        mindbeat.saveSessionSnapshot(vibe, seedIds, startedAt, endedAt)
    }
}

/** Production seam installed by the app process so PlaybackService resolves the real MINDBEAT graph (#32). */
object PlaybackMindbeatProvider {
    @Volatile
    private var factory: ((Context) -> PlaybackMindbeat)? = null

    fun install(factory: (Context) -> PlaybackMindbeat) {
        this.factory = factory
    }

    fun create(context: Context): PlaybackMindbeat =
        factory?.invoke(context)
            ?: throw IllegalStateException("PlaybackMindbeatProvider not installed by app process")
}

/** No-op implementation for headless previews where MINDBEAT is absent. */
object NullPlaybackMindbeat : PlaybackMindbeat {
    override suspend fun init() = Unit
    override suspend fun warmHeavyTables() = Unit
    override suspend fun appActive() = Unit
    override suspend fun appBackground() = Unit
    override suspend fun trackStarted(track: Track, surface: String) = Unit
    override suspend fun trackFinished(skip: Boolean, cause: String) = Unit
    override fun markPendingSkip() = Unit
    override suspend fun seek(fromMs: Long, toMs: Long) = Unit
    override suspend fun liked(track: Track, surface: String) = Unit
    override suspend fun unliked(track: Track) = Unit
    override suspend fun queueAdded(track: Track, surface: String) = Unit
    override suspend fun queueRemoved(trackId: String, wasRecommended: Boolean) = Unit
    override suspend fun heartbeat(positionMs: Long) = Unit
    override suspend fun bakedEnergy(track: Track): Double? = null
    override suspend fun bakedLoudness(track: Track): Double? = null
    override suspend fun featuresEnergy(track: Track): Double = 0.5
    override suspend fun shuffleRecs(upcoming: List<Track>, healFrom: Track?): List<Track> = emptyList()
    override suspend fun recommendations(seeds: List<Track>, limit: Int): List<Track> = emptyList()
    override suspend fun radio(seed: Track, count: Int): List<Track> = emptyList()
    override suspend fun legacyRadio(seed: Track, count: Int): List<Track> = emptyList()
    override suspend fun stationEnded(count: Int, avgRatio: Double) = Unit
    override suspend fun sessionVibe(): String = "WARMUP"
    override suspend fun saveSession(vibe: String, seedIds: List<String>, startedAt: Long, endedAt: Long) = Unit
}
