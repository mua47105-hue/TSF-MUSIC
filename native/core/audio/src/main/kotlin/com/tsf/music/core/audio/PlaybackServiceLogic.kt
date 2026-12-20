package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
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
        if (headlessInitDone) return
        headlessInitDone = true
        headlessInitCalls += 1
        try {
            smartVolume.init()
        } catch (_: Throwable) {
            Unit
        }
        try {
            val raw = kv.getRaw(CROSSFADE_KEY)
            if (!raw.isNullOrBlank()) {
                val trimmed = raw.trim().trim('"')
                val value: Any? = trimmed.toIntOrNull() ?: trimmed.toDoubleOrNull()
                crossfade.loadPersisted(value)
            }
        } catch (_: Throwable) {
            Unit
        }
        try {
            rate.initPlaybackRate()
        } catch (_: Throwable) {
            Unit
        }
    }

    // ── Remote controls (D16) ───────────────────────────────────────────
    suspend fun onRemotePlay() {
        initHeadless()
        try {
            engine.play()
        } catch (_: Throwable) {
            Unit
        }
    }

    suspend fun onRemotePause() {
        try {
            engine.pause()
        } catch (_: Throwable) {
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
        } catch (_: Throwable) {
            Unit
        }
        try {
            engine.skipToNext()
        } catch (_: Throwable) {
            Unit
        }
    }

    suspend fun onRemotePrevious() {
        try {
            engine.skipToPrevious()
        } catch (_: Throwable) {
            Unit
        }
    }

    suspend fun onRemoteSeek(positionMs: Long) {
        try {
            engine.seekTo(positionMs)
        } catch (_: Throwable) {
            Unit
        }
    }

    suspend fun onRemoteDuck(paused: Boolean) {
        if (!paused) return
        try {
            engine.pause()
        } catch (_: Throwable) {
            Unit
        }
    }

    suspend fun onPlaybackActiveTrackChanged() {
        try {
            crossfade.resetRamp()
            crossfadeSurface?.resetCrossfade()
        } catch (_: Throwable) {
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
                    } catch (_: Throwable) {
                        Unit
                    }
                    try {
                        mindbeat.trackStarted(track, if (track.isRecommended) "radio" else "user_queue")
                    } catch (_: Throwable) {
                        Unit
                    }
                    try {
                        smartVolume.applyForTrack(mindbeat.bakedEnergy(track))
                    } catch (_: Throwable) {
                        Unit
                    }
                    try {
                        val f = replayGainFactor(mindbeat.bakedLoudness(track))
                        val dsp = replayGainDsp
                        if (dsp != null) dsp.setReplayGainFactor(f) else bus.setReplayGainFactor(f)
                    } catch (_: Throwable) {
                        Unit
                    }
                    try {
                        rate.initPlaybackRate()
                    } catch (_: Throwable) {
                        Unit
                    }
                    try {
                        val q = engine.getQueue()
                        val qi = q.indexOfFirst { it.id == track.id }
                        if (qi >= 0) {
                            prewarm.primePrewarm(q, qi)
                            imagePrewarm.primeImagePrewarm(q, qi)
                        }
                    } catch (_: Throwable) {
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
                crossfade.tick(positionMs / 1000.0, durationMs / 1000.0)
                crossfadeSurface?.advanceCrossfade(positionMs, durationMs, crossfade.seconds)
            } catch (_: Throwable) {
                Unit
            }
            try {
                mindbeat.heartbeat(positionMs)
            } catch (_: Throwable) {
                Unit
            }
        } catch (_: Throwable) {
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
                } catch (_: Throwable) {
                    null
                }
            } else {
                try {
                    resolver.recoverSaavn(current)
                } catch (_: Throwable) {
                    null
                }
            }
            if (!fresh.isNullOrBlank()) {
                val freshTrack = current.copy(streamUrl = fresh, localUri = null)
                val loaded = try {
                    engine.replaceCurrentAndPlay(freshTrack, fresh)
                } catch (_: Throwable) {
                    false
                }
                if (!loaded) {
                    try {
                        engine.skipToNext()
                    } catch (_: Throwable) {
                        Unit
                    }
                }
            } else {
                try {
                    engine.skipToNext()
                } catch (_: Throwable) {
                    Unit
                }
            }
        } catch (_: Throwable) {
            try {
                engine.skipToNext()
            } catch (_: Throwable) {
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
        } catch (_: Throwable) {
            Unit
        }
        if (extending) return
        extending = true
        try {
            val autoplay = try {
                library.getAutoplay()
            } catch (_: Throwable) {
                true
            }
            if (!autoplay) return
            val q = try {
                engine.getQueue()
            } catch (_: Throwable) {
                emptyList()
            }
            val seed = q.asReversed().firstOrNull { !it.isRecommended && it.source == TrackSource.SAAVN }
                ?: q.lastOrNull()
                ?: return
            if (radioServedCount > 0 && radioListenRatios.isNotEmpty()) {
                val avg = radioListenRatios.sum() / radioListenRatios.size
                try {
                    mindbeat.stationEnded(radioServedCount, avg)
                } catch (_: Throwable) {
                    Unit
                }
                radioServedCount = 0
                radioListenRatios.clear()
            }
            var radioTracks: List<Track> = try {
                mindbeat.radio(seed, 10)
            } catch (_: Throwable) {
                emptyList()
            }
            if (radioTracks.isEmpty()) {
                radioTracks = try {
                    mindbeat.legacyRadio(seed, 10)
                } catch (_: Throwable) {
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
            } catch (_: Throwable) {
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
                } catch (_: Throwable) {
                    Unit
                }
            }
        } catch (_: Throwable) {
            Unit
        } finally {
            extending = false
        }
    }
}
