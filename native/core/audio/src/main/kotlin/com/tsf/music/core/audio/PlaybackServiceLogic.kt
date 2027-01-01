package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/** Optional dual-player hook used by the Media3 facade (D21). */
interface CrossfadeSurface {
    fun advanceCrossfade(positionMs: Long, durationMs: Long, fadeSeconds: Int)
    fun resetCrossfade()
}

/**
 * Background playback service logic — exact port of `src/player/service.ts`
 * (D16–D19). Runs independently from UI; the Media3 `PlaybackService`
 * forwards MediaSession/Player events into this class.
 */
class PlaybackServiceLogic(
    private val engine: PlaybackEngine,
    private val builder: PlayableBuilder,
    private val resolver: PlaybackStreamResolver,
    private val prewarm: PrewarmManager,
    private val imagePrewarm: ImagePrewarmManager,
    private val smartVolume: SmartVolumeController,
    private val bus: VolumeBus,
    private val crossfade: CrossfadeEngine,
    private val rate: PlaybackRateController,
    private val mindbeat: PlaybackMindbeat,
    private val library: PlaybackLibraryStore,
    private val kv: RawKeyValueStore = MemoryRawKeyValueStore(),
    private val replayGainDsp: ReplayGainDsp? = null,
    private val crossfadeSurface: CrossfadeSurface? = null,
    private val appState: () -> String = { "background" },
    private val awaitHeadlessBoot: suspend () -> Unit = {},
) {
    private var headlessInitDone: Boolean = false
    var headlessInitCalls: Int = 0
        private set
    private var lastTrackId: String = ""
    private var radioServedCount: Int = 0
    private val radioListenRatios = ArrayList<Double>()
    private var refreshing: Boolean = false
    private var extending: Boolean = false

    fun radioServedCountSnapshot(): Int = radioServedCount
    fun radioListenRatiosSnapshot(): List<Double> = radioListenRatios.toList()

    /** Headless persisted prefs: lazy, idempotent, catch-swallowed. */
    suspend fun initHeadless() {
        awaitHeadlessBoot()
        if (headlessInitDone) return
        headlessInitDone = true
        headlessInitCalls += 1
        try {
            // #126: ledger/KV hydrate work must not block the service's Main
            // HandlerDispatcher during headless boot.
            withContext(Dispatchers.IO) {
                mindbeat.init()
                mindbeat.warmHeavyTables()
            }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        try {
            smartVolume.init()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        try {
            val raw = kv.getRaw(CROSSFADE_KEY)
            if (!raw.isNullOrBlank()) {
                val trimmed = raw.trim().trim('"')
                val value: Any? = trimmed.toIntOrNull() ?: trimmed.toDoubleOrNull()
                crossfade.loadPersisted(value)
            }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        try {
            rate.initPlaybackRate()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    // ── Remote controls (D16) ───────────────────────────────────────────
    suspend fun onRemotePlay() {
        initHeadless()
        try {
            engine.play()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    suspend fun onRemotePause() {
        try {
            engine.pause()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    suspend fun onRemoteNext() {
        try {
            mindbeat.markPendingSkip()
            val idx = engine.getActiveIndex()
            if (idx != null) {
                val current = engine.getActiveTrack()
                if (current?.id != null && current.id.isNotEmpty() && current.id != lastTrackId) {
                    lastTrackId = current.id
                }
            }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        try {
            engine.skipToNext()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    suspend fun onRemotePrevious() {
        try {
            engine.skipToPrevious()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    suspend fun onRemoteSeek(positionMs: Long) {
        try {
            engine.seekTo(positionMs)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    suspend fun onRemoteDuck(paused: Boolean) {
        if (!paused) return
        try {
            engine.pause()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    suspend fun onPlaybackActiveTrackChanged() {
        try {
            crossfade.resetRamp()
            crossfadeSurface?.resetCrossfade()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    // ── 1s progress tick (D17) ──────────────────────────────────────────
    suspend fun onTick(positionMs: Long, durationMs: Long) {
        try {
            initHeadless()
            val idx = engine.getActiveIndex()
            if (idx == null) return
            val track = engine.getActiveTrack() ?: return
            if (track.id.isNotEmpty() && track.id != lastTrackId) {
                lastTrackId = track.id
                if (serviceOwnsTransition(appState())) {
                    try {
                        mindbeat.trackFinished(false, "jump")
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                    try {
                        mindbeat.trackStarted(track, if (track.isRecommended) "radio" else "user_queue")
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                    try {
                        smartVolume.applyForTrack(mindbeat.bakedEnergy(track))
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                    try {
                        val f = replayGainFactor(mindbeat.bakedLoudness(track))
                        val dsp = replayGainDsp
                        if (dsp != null) dsp.setReplayGainFactor(f) else bus.setReplayGainFactor(f)
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                    try {
                        rate.initPlaybackRate()
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                    try {
                        val q = engine.getQueue()
                        val qi = q.indexOfFirst { it.id == track.id }
                        if (qi >= 0) {
                            prewarm.primePrewarm(q, qi)
                            imagePrewarm.primeImagePrewarm(q, qi)
                        }
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                }
                if (track.isRecommended) radioServedCount += 1
            }
            if (durationMs > 0L) {
                val ratio = positionMs.toDouble() / max(1L, durationMs).toDouble()
                if (ratio < 1.05) {
                    radioListenRatios.add(min(1.0, ratio))
                    while (radioListenRatios.size > 400) {
                        radioListenRatios.removeAt(0)
                    }
                }
            }
            try {
                // #174: the Media3 dual-deck surface owns the equal-power
                // per-deck ramp; the bus must carry only the base product so
                // the cosine fade is never applied twice.
                val surface = crossfadeSurface
                crossfade.tick(
                    positionMs / 1000.0,
                    durationMs / 1000.0,
                    applyBusFade = surface == null,
                )
                surface?.advanceCrossfade(positionMs, durationMs, crossfade.seconds)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
            try {
                mindbeat.heartbeat(positionMs)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
    }

    // ── Stale-URL recovery (D18) ────────────────────────────────────────
    suspend fun onPlaybackError() {
        if (refreshing) return
        refreshing = true
        try {
            val idx = engine.getActiveIndex() ?: return
            val current = engine.getActiveTrack() ?: return
            if (current.source == TrackSource.ITUNES) return
            val fresh: String? = if (current.source == TrackSource.YOUTUBE) {
                try {
                    resolver.recoverYoutube(current)
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    null
                }
            } else {
                try {
                    resolver.recoverSaavn(current)
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    null
                }
            }
            if (!fresh.isNullOrBlank()) {
                val freshTrack = current.copy(streamUrl = fresh, localUri = null)
                val loaded = try {
                    engine.replaceCurrentAndPlay(freshTrack, fresh)
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    false
                }
                if (!loaded) {
                    try {
                        engine.skipToNext()
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                }
            } else {
                try {
                    engine.skipToNext()
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    Unit
                }
            }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            try {
                engine.skipToNext()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
        } finally {
            refreshing = false
        }
    }

    // ── Queue end + autoplay radio (D19) ────────────────────────────────
    suspend fun onQueueEnded() {
        try {
            crossfade.resetRamp()
            crossfadeSurface?.resetCrossfade()
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        }
        if (extending) return
        extending = true
        try {
            val autoplay = try {
                library.getAutoplay()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                true
            }
            if (!autoplay) return
            val q = try {
                engine.getQueue()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                emptyList()
            }
            val seed = q.asReversed().firstOrNull { !it.isRecommended && it.source == TrackSource.SAAVN }
                ?: q.lastOrNull()
                ?: return
            if (radioServedCount > 0 && radioListenRatios.isNotEmpty()) {
                val avg = radioListenRatios.sum() / radioListenRatios.size
                try {
                    mindbeat.stationEnded(radioServedCount, avg)
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    Unit
                }
                radioServedCount = 0
                radioListenRatios.clear()
            }
            var radioTracks: List<Track> = try {
                mindbeat.radio(seed, 10)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                emptyList()
            }
            if (radioTracks.isEmpty()) {
                radioTracks = try {
                    mindbeat.legacyRadio(seed, 10)
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    emptyList()
                }
            }
            val existing = q.map { it.id }.toSet()
            val fresh = radioTracks
                .filter { it.id !in existing }
                .map { it.copy(isRecommended = true) }
            if (fresh.isEmpty()) return
            val playable = try {
                builder.build(fresh)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                BuildPlayableResult(emptyList(), BuildStats())
            }
            val rows = playable.rows
            if (rows.isEmpty()) return
            var added = false
            for (row in rows) {
                if (engine.addToQueue(row.track.copy(isRecommended = true), -1)) added = true
            }
            if (added) {
                try {
                    engine.play()
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    Unit
                }
            }
        } catch (t: Throwable) {
            rethrowCancellation(t)
            Unit
        } finally {
            extending = false
        }
    }
}
