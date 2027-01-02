package com.tsf.music.core.audio

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.clearYtCaches
import com.tsf.music.core.network.getSongById
import com.tsf.music.core.network.refreshNetworkKind
import com.tsf.music.core.network.refreshStreamUrl
import com.tsf.music.core.network.resolveStreamUrl
import com.tsf.music.core.network.ytRefreshStream
import com.tsf.music.core.network.ytStreamUrlForTrack
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL

/** SharedPreferences-backed raw KV for the audio service. */
class PrefsRawKeyValueStore(private val prefs: SharedPreferences) : RawKeyValueStore {
    // #126: SharedPreferences first access and disk reads run off Main so the
    // service/graph boot and queue persistence never block the main looper.
    override suspend fun getRaw(key: String): String? = withContext(Dispatchers.IO) {
        prefs.tsfStringValue(key)
    }

    override suspend fun setRaw(key: String, value: String) {
        withContext(Dispatchers.IO) {
            prefs.edit().putString(key, value).apply()
        }
    }
}

/**
 * Type-safe SharedPreferences reads over the JSON-encoded `tsf.store.v1`
 * file shared with `:core:database`'s `TsfStore`. `getBoolean` here would
 * throw ClassCastException because TsfStore writes JSON strings ("true"),
 * so reads go through `all` and accept both JSON and legacy literals.
 */
internal fun SharedPreferences.tsfStringValue(key: String): String? =
    when (val value = all[key]) {
        null -> null
        is String -> value
        else -> value.toString()
    }

internal fun parseStoredBoolean(value: Any?, fallback: Boolean): Boolean =
    when (value) {
        null -> fallback
        is Boolean -> value
        is String -> value.trim().trim('"').toBooleanStrictOrNull() ?: fallback
        else -> fallback
    }

internal fun SharedPreferences.tsfBooleanValue(key: String, fallback: Boolean): Boolean =
    parseStoredBoolean(all[key], fallback)

/** Persisted Data Saver key shared with `:core:database` `StoreKeys.DATA_SAVER`. */
internal const val DATA_SAVER_KEY: String = "tsf.dataSaver.v1"

/**
 * #171: hydrate the process-wide Data Saver cache from the persisted raw KV
 * off-Main. Headless service boots do not run `TsfContainer.init`, so the
 * service must restore the user's persisted gate itself.
 */
suspend fun hydrateDataSaverCache(kv: RawKeyValueStore) {
    val raw = kv.getRaw(DATA_SAVER_KEY)
    NetworkRuntime.completeDataSaverHydration(parseStoredBoolean(raw, false))
}

/**
 * Real network ladder adapter over `:core:network` (D5/D18): Saavn sync
 * decrypt/320-upgrade, one by-id rescue, YouTube pool resolves and stale
 * URL recovery with cache invalidation.
 */
class NetworkPlaybackResolver(
    fetchSongById: suspend (String) -> Track? = { id -> getSongById(id) },
    private val resolveSyncUrl: (Track) -> String? = { track -> resolveStreamUrl(track) },
) : PlaybackStreamResolver {
    private val saavnRescue = SaavnRescue(fetchSongById)

    override suspend fun resolveSync(track: Track): String? = when (track.source) {
        TrackSource.SAAVN -> resolveSyncUrl(track)
        TrackSource.ITUNES -> track.localUri?.takeIf { it.isNotBlank() }
            ?: track.streamUrl?.takeIf { it.isNotBlank() }
            ?: track.previewUrl?.takeIf { it.isNotBlank() }
        TrackSource.YOUTUBE -> null
    }

    override suspend fun rescueSaavn(track: Track): Track? {
        val fresh = saavnRescue.resolveSaavnRow(track) ?: return null
        val url = resolveSyncUrl(fresh)?.takeIf { it.isNotBlank() } ?: return null
        return fresh.copy(streamUrl = url)
    }

    override suspend fun resolveFresh(track: Track): String? = when (track.source) {
        TrackSource.SAAVN -> refreshStreamUrl(track.copy(saavnId = track.saavnId ?: saavnRescueId(track)))
        TrackSource.ITUNES -> track.previewUrl?.takeIf { it.isNotBlank() }
        TrackSource.YOUTUBE -> null
    }

    override suspend fun resolveYoutube(track: Track): String? = ytStreamUrlForTrack(track)

    override fun invalidateYoutubeCache() {
        clearYtCaches()
    }

    override suspend fun recoverYoutube(track: Track): String? = ytRefreshStream(track)

    override suspend fun recoverSaavn(track: Track): String? =
        refreshStreamUrl(track.copy(saavnId = track.saavnId ?: saavnRescueId(track)))
}

/** Production pre-warm ladder: YT stream resolve, saavn by-id rescue + URL, iTunes sync. */
fun networkPrewarmResolver(resolver: PlaybackStreamResolver): PrewarmResolver = PrewarmResolver { track ->
    when (track.source) {
        TrackSource.YOUTUBE -> resolver.resolveYoutube(track)
            ?.takeIf { it.isNotBlank() }
            ?.let { PrewarmResult(it) }
        TrackSource.SAAVN -> resolver.rescueSaavn(track)
            ?.let { fresh ->
                fresh.streamUrl?.takeIf { it.isNotBlank() }?.let { PrewarmResult(it, fresh) }
            }
        TrackSource.ITUNES -> resolver.resolveSync(track)
            ?.takeIf { it.isNotBlank() }
            ?.let { PrewarmResult(it) }
    }
}

/** Download index read from the persisted `tsf.downloads.v1` store. */
class PrefsDownloadIndex(private val prefs: SharedPreferences) : DownloadIndex {
    private val json = Json { ignoreUnknownKeys = true }

    private fun decode(): List<Track> {
        val raw = prefs.getString("tsf.downloads.v1", null) ?: return emptyList()
        return try {
            json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(Track.serializer()), raw)
        } catch (t: Throwable) {
            rethrowCancellation(t)
            emptyList()
        }
    }

    override suspend fun localUriFor(id: String): String? = withContext(Dispatchers.IO) {
        decode().firstOrNull { it.id == id }?.localUri?.takeIf { it.isNotBlank() }
    }
}

/** Real image prefetch: opens the artwork URI and closes it without buffering a body. */
object HttpImagePrefetcher : ImagePrefetcher {
    override suspend fun prefetch(uri: String): Boolean {
        if (!uri.startsWith("http://") && !uri.startsWith("https://")) return false
        return withContext(Dispatchers.IO) {
            val conn = URL(uri).openConnection() as? HttpURLConnection ?: return@withContext false
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 5_000
                conn.readTimeout = 5_000
                conn.responseCode in 200..399
            } catch (t: Throwable) {
                rethrowCancellation(t)
                NetworkRuntime.bestEffortFailure("audio.imagePrewarm.fetch", t)
                false
            } finally {
                runCatching { conn.disconnect() }
            }
        }
    }
}

private class LogicPlayer(
    player: Player,
    private val logic: PlaybackServiceLogic,
    private val scope: CoroutineScope,
) : ForwardingPlayer(player) {
    private fun launch(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
        }
    }

    override fun play() = launch { logic.onRemotePlay() }
    override fun pause() = launch { logic.onRemotePause() }
    override fun seekToNext() = launch { logic.onRemoteNext() }
    override fun seekToPrevious() = launch { logic.onRemotePrevious() }
    override fun seekTo(positionMs: Long) = launch { logic.onRemoteSeek(positionMs) }
    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) play() else pause()
    }
}

/**
 * Production Media3 background service (D16–D19, D21): owns the dual
 * ExoPlayer engine, the stable MediaSession facade and the exact
 * PlaybackServiceLogic port. Remote transport commands route through the
 * logic (user-skip marking, headless prefs restore); the 1s tick loop
 * drives listen ratios, crossfade feed and MINDBEAT heartbeat.
 */
class PlaybackService : MediaSessionService() {
    private lateinit var engine: Media3PlaybackEngine
    private lateinit var facade: CrossfadePlayerFacade
    private lateinit var session: MediaSession
    private lateinit var logic: PlaybackServiceLogic
    private lateinit var scope: CoroutineScope
    private lateinit var rawKv: RawKeyValueStore
    private lateinit var prewarm: PrewarmManager
    private lateinit var imagePrewarm: ImagePrewarmManager
    private lateinit var bus: VolumeBus
    private lateinit var dataSaverHydration: CompletableDeferred<Unit>

    /** True when this service adopted the app graph's shared engine (#37). */
    private var adoptedEngine: Boolean = false

    /**
     * Live foreground/background state (#37/#82). Aliases the ONE
     * process-wide [PlaybackEngineGraph.currentAppState] holder that both
     * ownership gates read, so the controller and this service agree on
     * exactly one instrumentation owner per track transition (G5).
     */
    var currentAppState: String
        get() = PlaybackEngineGraph.currentAppState
        set(value) {
            PlaybackEngineGraph.currentAppState = value
        }

    /** Service-side engine event handlers, removable on destroy (#37). */
    private lateinit var engineEvents: Media3EngineEvents

    /** Overridable intelligence seam; production resolves the app-installed MINDBEAT runtime (#32). */
    var mindbeatProvider: (Context) -> PlaybackMindbeat = { context -> PlaybackMindbeatProvider.create(context) }

    override fun onCreate() {
        super.onCreate()
        val app = applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        scope = CoroutineScope(SupervisorJob() + HandlerDispatcher(mainHandler))
        // #132: fire-and-forget prewarm/range work is IO-bound; never run it on
        // the service's Main HandlerDispatcher.
        val prewarmScope = CoroutineScope(scope.coroutineContext + Dispatchers.IO)
        // #37 — the service and the in-app playback graph share ONE engine:
        // adopt the app's engine when it exists, otherwise create it here and
        // let the app graph adopt this one. Either order converges on the
        // same instance so the MediaSession, the foreground notification and
        // the lock-screen controls reflect the real transport state.
        val preExisting = PlaybackEngineGraph.engine
        engine = PlaybackEngineGraph.acquireEngine(app)
        adoptedEngine = preExisting != null && preExisting === engine
        PlaybackEngineGraph.service = this
        // #82 — a headless boot (the service created the engine because no
        // app graph existed) means the service owns instrumentation until
        // an app graph appears and reports otherwise.
        if (!adoptedEngine) PlaybackEngineGraph.currentAppState = "background"
        facade = CrossfadePlayerFacade(engine)

        val prefs = app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
        rawKv = PrefsRawKeyValueStore(prefs)
        // #171: a headless service boot never runs TsfContainer.init, so the
        // process-wide Data Saver cache would stay at its default false and
        // ignore the user's persisted setting. Hydrate it off-Main; until the
        // read settles (or if the app already hydrated it) keep the gate
        // conservatively closed so a cellular boot can never leak prewarm or
        // 320-quality resolution.
        NetworkRuntime.beginDataSaverHydration()
        val hydration = CompletableDeferred<Unit>()
        dataSaverHydration = hydration
        val hydrationJob = prewarmScope.launch {
            try {
                hydrateDataSaverCache(rawKv)
            } catch (t: Throwable) {
                rethrowCancellation(t)
                NetworkRuntime.bestEffortFailure("audio.service.dataSaverHydrate", t)
            } finally {
                hydration.complete(Unit)
            }
        }
        hydrationJob.invokeOnCompletion { hydration.complete(Unit) }
        val library = KvPlaybackLibraryStore(rawKv)
        val resolver = NetworkPlaybackResolver()
        val downloadIndex = PrefsDownloadIndex(prefs)

        prewarm = PrewarmManager(
            defaultResolver = networkPrewarmResolver(resolver),
            // #126: share the in-memory cache hydrated off-Main at boot; the
            // service tick loop must not hit SharedPreferences on Main.
            dataSaverActive = { NetworkRuntime.dataSaverActive },
            networkKind = { freshNetworkKind() },
            rangeFetcher = HttpRangeFetcher,
            scope = prewarmScope,
        )
        val networkState = NetworkKindState(
            fetch = {
                refreshNetworkKind(force = false)
                freshNetworkKind()
            },
            fresh = { freshNetworkKind() },
        )
        imagePrewarm = ImagePrewarmManager(
            dataSaverActive = { NetworkRuntime.dataSaverActive },
            networkState = networkState,
            prefetcher = HttpImagePrefetcher,
            scope = prewarmScope,
        )
        // #147: adopt the process-wide shared volume stack (D25 single
        // writer). Whichever owner boots first creates it; the other adopts
        // the same bus/smart-volume/crossfade instances over the shared engine.
        val stack = PlaybackEngineGraph.acquireVolumeStack(
            engine = engine,
            getSmartVolume = {
                rawKv.getRaw("tsf.smartVolume.v1")?.let { parseStoredBoolean(it, true) }
            },
            persistSmartVolume = { on -> rawKv.setRaw("tsf.smartVolume.v1", on.toString()) },
            persistCrossfade = { seconds -> rawKv.setRaw(CROSSFADE_KEY, seconds.toString()) },
        )
        bus = stack.bus
        val smartVolume = stack.smartVolume
        val crossfade = stack.crossfade
        val rate = PlaybackRateController(
            store = rawKv,
            applyRate = { r -> engine.setRate(r) },
        )
        val builder = PlayableBuilder(resolver, prewarm, downloadIndex)
        logic = PlaybackServiceLogic(
            engine = engine,
            builder = builder,
            resolver = resolver,
            prewarm = prewarm,
            imagePrewarm = imagePrewarm,
            smartVolume = smartVolume,
            bus = bus,
            crossfade = crossfade,
            rate = rate,
            // #126: build the real MINDBEAT runtime off Main (headless boot
            // opens mindbeat.db + schema SQL); suspend calls await it once.
            mindbeat = OffMainPlaybackMindbeat(prewarmScope) { mindbeatProvider(app) },
            library = library,
            kv = rawKv,
            replayGainDsp = engine,
            crossfadeSurface = engine,
            appState = { currentAppState },
            awaitHeadlessBoot = { dataSaverHydration.await() },
        )

        // #37 — service handlers join the shared event hub instead of
        // claiming the engine's single events slot. The app graph's state
        // mirror stays installed alongside the service-side logic.
        engineEvents = object : Media3EngineEvents {
            override fun onPlaybackError(error: androidx.media3.common.PlaybackException) {
                scope.launch {
                    try {
                        logic.onPlaybackError()
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                }
            }

            override fun onQueueEnded() {
                scope.launch {
                    try {
                        logic.onQueueEnded()
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                }
            }

            override fun onActiveTrackChanged(track: Track?) {
                scope.launch {
                    try {
                        logic.onPlaybackActiveTrackChanged()
                    } catch (t: Throwable) {
                        rethrowCancellation(t)
                        Unit
                    }
                }
            }

            override fun onProgress(positionMs: Long, durationMs: Long) {
                // Progress is consumed by the 1s tick loop.
            }
        }
        PlaybackEngineGraph.addHandler(engineEvents)

        val sessionPlayer = LogicPlayer(facade, logic, scope)
        val builderSession = MediaSession.Builder(app, sessionPlayer)
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)
        if (launch != null) {
            val pi = PendingIntent.getActivity(
                app,
                0,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builderSession.setSessionActivity(pi)
        }
        session = builderSession.build()
        addSession(session)

        scope.launch {
            try {
                // #37 — when the service adopted the app graph's engine the
                // in-app controller already boots its own persisted queue;
                // the headless restore only runs when the service owns the
                // engine outright (fresh boot / service restart).
                if (!adoptedEngine) logic.initHeadless()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            }
            while (isActive) {
                delay(1_000L)
                try {
                    if (engine.state.value.isPlaying) {
                        val (pos, dur) = engine.pollProgress()
                        logic.onTick(pos, dur)
                    }
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    Unit
                }
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    /**
     * #37 — music-player task-removed policy. Media3's DEFAULT
     * `onTaskRemoved` calls `pauseAllPlayersAndStopSelf()`, which kills the
     * session mid-song the moment the user swipes the task away — and it
     * leaves a released-session zombie that a quick relaunch can bind to
     * (API-36 emulator evidence: `MSessionService: Failed to add a session —
     * session is already released` after re-launch, and the plain
     * `startService` re-start raced with the pending destroy).
     *
     * The shipped app keeps the service alive: playback, the media
     * notification and lock-screen transport continue when the task is
     * swiped (standard music-app UX; the foreground promotion/demotion is
     * owned by playback state, never by task presence). Shutdown stays
     * owned by the system (process death) and explicit service control.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // Deliberately NOT calling pauseAllPlayersAndStopSelf() here — see
        // the KDoc above. No playback pause, no stopSelf, no session change.
    }

    override fun onDestroy() {
        if (::scope.isInitialized) scope.cancel()
        if (PlaybackEngineGraph.service === this) PlaybackEngineGraph.service = null
        if (::engineEvents.isInitialized) PlaybackEngineGraph.removeHandler(engineEvents)
        if (::session.isInitialized) session.release()
        // The shared engine is released only when this service was its last
        // owner (the app graph keeps it alive otherwise). Robolectric tests
        // never reach the release: the app graph's hub handler stays
        // registered through resetForTests.
        if (::engine.isInitialized) {
            PlaybackEngineGraph.releaseEngineIfOrphaned(engine)
        }
        super.onDestroy()
    }
}
