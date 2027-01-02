package com.tsf.music.core.audio

import android.content.Context
import com.tsf.music.core.mindbeat.Mindbeat
import com.tsf.music.core.mindbeat.TrackBrief
import com.tsf.music.core.mindbeat.loadFeatureTable
import com.tsf.music.core.mindbeat.lookupBakedFeatures
import com.tsf.music.core.model.SourceSurface
import com.tsf.music.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    /** #71 — the boot dispatcher for the deferred warm/rebuild pass (default IO). */
    private val warmDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO,
    /** #71 — first-paint deferral before the 7 MB feature-table parse (TS: 300 ms). */
    private val warmDelayMs: Long = 300L,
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

    override suspend fun init() {
        // C49: cold-start snapshot serves immediately; the deferred rebuild
        // runs once, behind first frame, off the boot critical path (#71).
        mindbeat.init()
    }

    override suspend fun warmHeavyTables() {
        // C31 (TS `setTimeout(..., 300)`): the 7 MB parse + bandit hydrate +
        // deferred profile rebuild never run on the boot critical path.
        kotlinx.coroutines.withContext(warmDispatcher) {
            kotlinx.coroutines.delay(warmDelayMs)
            try {
                loadFeatureTable()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
            mindbeat.warmHeavyTables()
        }
    }

    override suspend fun appActive() {
        mindbeat.ledger?.onAppActive()
    }

    override suspend fun appBackground() {
        mindbeat.ledger?.onAppBackground()
    }

    override suspend fun trackStarted(track: Track, surface: String) {
        // #73: the persisted kill switch gates every learning write (TS
        // `if (!this.ledger || this.disabled) return`).
        if (mindbeat.isDisabled()) return
        // #72: duration-0 tracks keep the TS (track.duration || 210) fallback,
        // calibrate applies, REC_EXPOSURE + favorite-genre backfill included.
        mindbeat.trackStarted(track, surfaceOf(surface))
    }

    override suspend fun trackFinished(skip: Boolean, cause: String) {
        // TS parity: no disabled check — a disabled trackStarted never
        // creates an in-flight listen, so the facade finalize returns null
        // and nothing is learned (brain/bandit/profile all no-op).
        mindbeat.trackFinished(skip, cause)
    }

    override fun markPendingSkip() {
        if (mindbeat.recsDisabled()) return
        mindbeat.ledger?.markPendingSkip()
    }

    override suspend fun seek(fromMs: Long, toMs: Long) {
        if (mindbeat.recsDisabled()) return
        mindbeat.ledger?.seek(fromMs.toDouble(), toMs.toDouble())
    }

    override suspend fun liked(track: Track, surface: String) {
        if (mindbeat.recsDisabled()) return
        mindbeat.ledger?.liked(TrackBrief(track.id, track.artist, track.artistId), surfaceOf(surface))
        refreshProfile("mindbeat.adapter.liked.profile")
    }

    override suspend fun unliked(track: Track) {
        if (mindbeat.recsDisabled()) return
        mindbeat.ledger?.unliked(TrackBrief(track.id, track.artist, track.artistId))
        refreshProfile("mindbeat.adapter.unliked.profile")
    }

    override suspend fun queueAdded(track: Track, surface: String) {
        if (mindbeat.recsDisabled()) return
        mindbeat.ledger?.queueAdded(TrackBrief(track.id, track.artist, track.artistId), surfaceOf(surface))
    }

    override suspend fun queueRemoved(trackId: String, wasRecommended: Boolean) {
        if (mindbeat.recsDisabled()) return
        mindbeat.ledger?.queueRemoved(trackId, wasRecommended)
    }

    override suspend fun heartbeat(positionMs: Long) {
        if (mindbeat.recsDisabled()) return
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

/**
 * #126: resolves the app-installed MINDBEAT provider off the Main looper.
 * Android service lifecycle runs on Main, and building the real runtime opens
 * `mindbeat.db` and executes schema/migration SQL synchronously. The provider
 * is therefore invoked once on IO; suspend calls await that single result and
 * `markPendingSkip()` (the only non-suspend hook) is applied on resolution.
 */
internal class OffMainPlaybackMindbeat(
    scope: CoroutineScope,
    private val resolve: () -> PlaybackMindbeat,
) : PlaybackMindbeat {
    private val ready = CompletableDeferred<PlaybackMindbeat>()
    private val lock = Any()
    private var target: PlaybackMindbeat? = null
    private var pendingSkip: Boolean = false

    init {
        scope.launch {
            try {
                val built = withContext(Dispatchers.IO) { resolve() }
                val skip = synchronized(lock) {
                    target = built
                    val pending = pendingSkip
                    pendingSkip = false
                    pending
                }
                if (skip) built.markPendingSkip()
                ready.complete(built)
            } catch (c: CancellationException) {
                ready.completeExceptionally(c)
                throw c
            } catch (t: Throwable) {
                ready.completeExceptionally(t)
            }
        }
    }

    private suspend fun delegate(): PlaybackMindbeat {
        val built = ready.await()
        val skip = synchronized(lock) {
            val pending = pendingSkip
            pendingSkip = false
            pending
        }
        if (skip) built.markPendingSkip()
        return built
    }

    override suspend fun init() = delegate().init()

    override suspend fun warmHeavyTables() = delegate().warmHeavyTables()

    override suspend fun appActive() = delegate().appActive()

    override suspend fun appBackground() = delegate().appBackground()

    override suspend fun trackStarted(track: Track, surface: String) =
        delegate().trackStarted(track, surface)

    override suspend fun trackFinished(skip: Boolean, cause: String) =
        delegate().trackFinished(skip, cause)

    override fun markPendingSkip() {
        val direct = synchronized(lock) {
            val built = target
            if (built == null) {
                pendingSkip = true
                null
            } else {
                built
            }
        }
        direct?.markPendingSkip()
    }

    override suspend fun seek(fromMs: Long, toMs: Long) = delegate().seek(fromMs, toMs)

    override suspend fun liked(track: Track, surface: String) = delegate().liked(track, surface)

    override suspend fun unliked(track: Track) = delegate().unliked(track)

    override suspend fun queueAdded(track: Track, surface: String) =
        delegate().queueAdded(track, surface)

    override suspend fun queueRemoved(trackId: String, wasRecommended: Boolean) =
        delegate().queueRemoved(trackId, wasRecommended)

    override suspend fun heartbeat(positionMs: Long) = delegate().heartbeat(positionMs)

    override suspend fun bakedEnergy(track: Track): Double? = delegate().bakedEnergy(track)

    override suspend fun bakedLoudness(track: Track): Double? = delegate().bakedLoudness(track)

    override suspend fun featuresEnergy(track: Track): Double = delegate().featuresEnergy(track)

    override suspend fun shuffleRecs(upcoming: List<Track>, healFrom: Track?): List<Track> =
        delegate().shuffleRecs(upcoming, healFrom)

    override suspend fun recommendations(seeds: List<Track>, limit: Int): List<Track> =
        delegate().recommendations(seeds, limit)

    override suspend fun radio(seed: Track, count: Int): List<Track> = delegate().radio(seed, count)

    override suspend fun legacyRadio(seed: Track, count: Int): List<Track> =
        delegate().legacyRadio(seed, count)

    override suspend fun stationEnded(count: Int, avgRatio: Double) =
        delegate().stationEnded(count, avgRatio)

    override suspend fun sessionVibe(): String = delegate().sessionVibe()

    override suspend fun saveSession(
        vibe: String,
        seedIds: List<String>,
        startedAt: Long,
        endedAt: Long,
    ) = delegate().saveSession(vibe, seedIds, startedAt, endedAt)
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
