package com.tsf.music.core.audio

import android.content.Context
import androidx.media3.common.PlaybackException
import com.tsf.music.core.model.Track
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #37 — process-wide shared playback engine graph.
 *
 * The shipped app process hosts exactly ONE real [Media3PlaybackEngine]
 * instance. Whoever constructs the playback world first (the app's
 * `TsfAudioGraph` during first composition, or the background
 * [PlaybackService] when the service starts first) acquires the engine
 * here; the other side adopts the same instance instead of building a
 * second ExoPlayer stack. Both sides receive engine events through the
 * [EngineEventHub] (the engine's single `events` slot is installed once at
 * engine creation and fans out to every registered handler), so the
 * in-process controller state mirror and the service-side
 * `PlaybackServiceLogic` (remote commands, queue-end radio, heartbeat tick)
 * observe the same transport without one overwriting the other.
 */
object PlaybackEngineGraph {

    /** Multicast engine event bus installed as the engine's events slot. */
    class EngineEventHub : Media3EngineEvents {
        private val handlers = CopyOnWriteArrayList<Media3EngineEvents>()

        fun add(handler: Media3EngineEvents) {
            handlers.addIfAbsent(handler)
        }

        fun remove(handler: Media3EngineEvents) {
            handlers.remove(handler)
        }

        fun size(): Int = handlers.size

        override fun onPlaybackError(error: PlaybackException) {
            handlers.forEach { it.onPlaybackError(error) }
        }

        override fun onQueueEnded() {
            handlers.forEach { it.onQueueEnded() }
        }

        override fun onActiveTrackChanged(track: Track?) {
            handlers.forEach { it.onActiveTrackChanged(track) }
        }

        override fun onProgress(positionMs: Long, durationMs: Long) {
            handlers.forEach { it.onProgress(positionMs, durationMs) }
        }
    }

    /**
     * #147 — one volume stack per process engine. The app graph, the
     * background service, sleep/focus fades and crossfade must all report
     * through this single [VolumeBus] so the engine receives one composed
     * `smartVolume × replayGain × activeFade` value (D25), with live
     * [SmartVolumeController] and [CrossfadeEngine] state shared both ways.
     */
    class SharedVolumeStack(
        val bus: VolumeBus,
        val smartVolume: SmartVolumeController,
        val crossfade: CrossfadeEngine,
    )

    @Volatile
    private var engineField: Media3PlaybackEngine? = null

    @Volatile
    private var hubField: EngineEventHub? = null

    @Volatile
    private var volumeStackField: SharedVolumeStack? = null

    @Volatile
    private var volumeStackEngine: Media3PlaybackEngine? = null

    /** The one process-wide volume stack, or null before the first owner builds it. */
    val volumeStack: SharedVolumeStack? get() = volumeStackField

    /**
     * Returns the one shared volume stack bound to [engine], creating it on
     * first use from the caller's persistence seam. Both [TsfAudioGraph] and
     * [PlaybackService] acquire the same engine first, so they converge on
     * the same bus/smart-volume/crossfade instances regardless of boot order.
     */
    @Synchronized
    fun acquireVolumeStack(
        engine: Media3PlaybackEngine,
        getSmartVolume: suspend () -> Boolean?,
        persistSmartVolume: suspend (Boolean) -> Unit,
        persistCrossfade: suspend (Int) -> Unit,
    ): SharedVolumeStack {
        val current = volumeStackField
        if (current != null && volumeStackEngine === engine) return current
        val bus = VolumeBus { volume -> engine.applyBusVolume(volume) }
        val stack = SharedVolumeStack(
            bus = bus,
            smartVolume = SmartVolumeController(
                bus = bus,
                getPersisted = getSmartVolume,
                persist = persistSmartVolume,
            ),
            crossfade = CrossfadeEngine(
                bus = bus,
                persist = persistCrossfade,
            ),
        )
        volumeStackEngine = engine
        volumeStackField = stack
        return stack
    }

    /** Live service instance when the MediaSessionService has been started (#37). */
    @Volatile
    var service: PlaybackService? = null
        internal set

    /**
     * #82 — process-wide live app foreground/background state: the ONE
     * source of truth consulted by both the in-process
     * [PlaybackController] ownership gate (`providerOwnsTransition`) and
     * the service-side [PlaybackServiceLogic] ownership gate
     * (`serviceOwnsTransition`), so exactly one side ever instruments a
     * given track transition (G5 single-owner). The app graph writes it
     * from `TsfAudioGraph.onAppState`; a headless service boot (no app
     * graph) defaults it to background so the service owns transitions.
     */
    @Volatile
    var currentAppState: String = "active"
        public set

    val engine: Media3PlaybackEngine? get() = engineField

    val hub: EngineEventHub? get() = hubField

    /**
     * Returns the one shared engine, creating and registering it on first
     * use. The event hub is installed as the engine's events slot exactly
     * once, at creation; later adopters register handlers through
     * [addHandler] instead of overwriting `engine.events`. A released
     * engine (test teardown / service teardown) is transparently replaced.
     */
    @Synchronized
    fun acquireEngine(context: Context): Media3PlaybackEngine {
        engineField?.takeIf { !it.released }?.let { return it }
        engineField?.takeIf { it.released }?.let { stale ->
            // A released engine cannot serve events anymore; drop its hub
            // and its volume stack so the replacement gets a fresh bus.
            if (hubField != null && engineField === stale) hubField = null
            if (volumeStackEngine === stale) {
                volumeStackField = null
                volumeStackEngine = null
            }
            engineField = null
        }
        val hub = EngineEventHub()
        val engine = Media3PlaybackEngine(context.applicationContext, events = hub)
        hubField = hub
        engineField = engine
        return engine
    }

    /** Registers another engine-event consumer; false when no engine exists yet. */
    fun addHandler(handler: Media3EngineEvents): Boolean {
        val hub = hubField ?: return false
        hub.add(handler)
        return true
    }

    /** Removes a previously registered consumer (service teardown). */
    fun removeHandler(handler: Media3EngineEvents) {
        hubField?.remove(handler)
    }

    /**
     * Production teardown: releases the shared engine once its last owner
     * (app graph or service) is gone. Never called from test resets —
     * `ExoPlayer.release()` blocks indefinitely under Robolectric's
     * shadowed loopers, so tests detach via [resetForTests] instead.
     */
    fun releaseEngineIfOrphaned(engine: Media3PlaybackEngine) {
        if (engineField !== engine) return
        if ((hubField?.size() ?: 0) > 0) return
        engineField = null
        hubField = null
        if (volumeStackEngine === engine) {
            volumeStackField = null
            volumeStackEngine = null
        }
        service = null
        engine.release()
    }

    /**
     * Test-only: detach the shared engine so a fresh graph can be built.
     * Detaches WITHOUT calling `ExoPlayer.release()` — under Robolectric the
     * internal playback thread can never acknowledge a release, so the call
     * would deadlock the sandbox main thread. The detached instance dies
     * with the test sandbox's classloader; production teardown releases
     * through [releaseEngineIfOrphaned].
     */
    @Synchronized
    fun resetForTests() {
        engineField = null
        hubField = null
        volumeStackField = null
        volumeStackEngine = null
        service = null
        currentAppState = "active"
    }
}
