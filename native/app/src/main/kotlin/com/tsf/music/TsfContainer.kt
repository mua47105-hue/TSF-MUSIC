package com.tsf.music

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.tsf.music.core.audio.HapticAction
import com.tsf.music.core.audio.HapticSink
import com.tsf.music.core.audio.HapticsRuntime
import com.tsf.music.core.audio.LibraryKeys
import com.tsf.music.core.audio.PlaybackEngineGraph
import com.tsf.music.core.audio.TempoClass
import com.tsf.music.core.database.AndroidSqliteDriver
import com.tsf.music.core.database.AppContentDb
import com.tsf.music.core.database.ContentStore
import com.tsf.music.core.database.ContentStoreImpl
import com.tsf.music.core.database.DownloadHttp
import com.tsf.music.core.database.DownloadManager
import com.tsf.music.core.database.Downloads
import com.tsf.music.core.database.KeyValueStore
import com.tsf.music.core.database.MetaOverrides
import com.tsf.music.core.database.OkHttpDownloadHttp
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.model.DailyMix
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.NetworkState
import com.tsf.music.core.network.networkStateProvider
import com.tsf.music.core.network.refreshNetworkKind
import com.tsf.music.core.network.refreshNetworkKindNow
import com.tsf.music.core.network.resolveStreamUrl
import com.tsf.music.feature.core.OnboardingSpec
import com.tsf.music.feature.core.PlayerController
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext

/** Real Android KV backend — SharedPreferences, not a test double. */
class AndroidKeyValueStore(context: Context) : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
    @Synchronized override fun get(key: String): String? = prefs.getString(key, null)
    @Synchronized override fun set(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    @Synchronized override fun remove(key: String) { prefs.edit().remove(key).apply() }
}

/**
 * #92 — one shipped download graph. The resolver is the real SAAVN ladder
 * (`resolveStreamUrl`: decrypt `encryptedUrl`, data-saver/`has320` gates), so
 * catalog rows without a pre-resolved `streamUrl`/`previewUrl` can download.
 * Kept top-level/internal so the app integration lock can exercise the exact
 * production wiring with a fake HTTP transport.
 */
internal fun createShippedDownloadManager(
    appPrivateDir: String,
    store: TsfStore,
    http: DownloadHttp = OkHttpDownloadHttp(),
): DownloadManager = DownloadManager(
    appPrivateDir = appPrivateDir,
    store = store,
    http = http,
    resolveStreamUrl = ::resolveStreamUrl,
)

/**
 * P0 #3 — the single app-owned graph. It installs the real Android SQLite
 * driver, creates the real store/content/download facades and wires a real
 * ConnectivityManager network-state provider. Nothing here is a mock, and
 * no shipped path swaps in an in-memory backend.
 */
object TsfContainer {
    /**
     * #37 — POST_NOTIFICATIONS runtime requester installed by MainActivity
     * (API 33+). The playback controller's platform seam invokes it once
     * before the first foreground-media notification.
     */
    @Volatile
    var postNotificationsRequester: (() -> Unit)? = null

    class Runtime(
        val appContext: Context,
        val kv: KeyValueStore,
        val store: TsfStore,
        val content: ContentStore,
        val downloads: DownloadManager,
        val mindbeat: TsfMindbeatRuntime,
        val haptics: TsfHapticsRuntime,
    )

    @Volatile private var instance: Runtime? = null
    @Volatile private var pulseRepository: TsfPulseRepository? = null
    @Volatile private var audioGraph: TsfAudioGraph? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var networkCallbackManager: ConnectivityManager? = null

    /** #126 test seam: observes KV thread affinity during real container boot. */
    @Volatile internal var keyValueStoreFactory: ((Context) -> KeyValueStore)? = null

    @Synchronized
    fun init(context: Context, hapticSink: HapticSink? = null): Runtime {
        instance?.let { return it } // idempotent: never leak a second DB graph
        AndroidSqliteDriver.install()
        val app = context.applicationContext
        val kv = keyValueStoreFactory?.invoke(app) ?: AndroidKeyValueStore(app)
        val store = TsfStore(kv)
        // #118 E4/E10 — hydrate the local metadata-override cache at boot.
        MetaOverrides.init { store.getMetaOverrides() }
        val content = ContentStoreImpl(
            AppContentDb(File(app.filesDir, "appcontent.db").absolutePath),
        )
        val downloads = createShippedDownloadManager(app.filesDir.absolutePath, store)

        val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        networkStateProvider = {
            val active = manager.activeNetwork
            val caps = active?.let { manager.getNetworkCapabilities(it) }
            val type = when {
                caps == null -> "NONE"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
                else -> "UNKNOWN"
            }
            NetworkState(type)
        }
        // A47/F3: refresh the cached kind whenever the default network
        // changes (Wi-Fi <-> cellular <-> offline) instead of freezing the
        // boot-time snapshot; probe failures are observable, never thrown.
        installNetworkCallback(manager)
        NetworkRuntime.dataSaverActive = store.getDataSaver()
        // #32: assemble the real MINDBEAT graph at app boot so both the UI
        // audio graph and the background PlaybackService resolve the same
        // SQLite ledger + persistent trust/profile runtime.
        val mindbeat = TsfMindbeat.get(app, store)
        // D42: hydrate the persisted haptics settings before opening the gate.
        val haptics = TsfHapticsRuntime(
            store = store,
            sink = hapticSink ?: AndroidHapticSink(app),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            tempoOf = { track ->
                TempoClass.fromWire(
                    mindbeat.mindbeat.featuresForTrack(track.artist, track.title, track.album).tempoClass.wire,
                )
            },
        ).also { it.hydrate() }

        val runtime = Runtime(app, kv, store, content, downloads, mindbeat, haptics)
        instance = runtime
        return runtime
    }

    fun get(): Runtime = instance ?: error("TsfContainer.init() must be called first")

    /** True once the process-wide graph is installed (used by the async boot gate). */
    fun isInitialized(): Boolean = instance != null

    /**
     * Wave 7 (#17): the real audio graph built once over `:core:audio`
     * production components. Lazily constructed so the boot path only pays
     * for the Media3 engine when the UI actually asks for playback.
     */
    @Synchronized
    fun audioGraph(): TsfAudioGraph {
        audioGraph?.let { return it }
        val graph = TsfAudioGraph.build(
            app = get().appContext,
            store = get().store,
            haptics = get().haptics,
            onLibraryWrite = { key ->
                // #126: audio favorites/recents/play counts are raw prefs
                // writes; reconcile the warmed UI cache off-Main afterward.
                if (
                    key == LibraryKeys.FAVORITES ||
                    key == LibraryKeys.RECENTS ||
                    key == LibraryKeys.PLAY_COUNTS
                ) {
                    pulseRepository?.refreshCacheIfWarm()
                }
            },
        )
        audioGraph = graph
        return graph
    }

    /**
     * #126: the one app-owned [TsfPulseRepository]. [refreshAtBoot] warms its
     * store cache off-Main before the shell composes; direct tests that never
     * run the boot gate keep the repository's read-through behavior.
     */
    @Synchronized
    fun pulseRepository(): TsfPulseRepository {
        pulseRepository?.let { return it }
        val runtime = get()
        val repository = TsfPulseRepository(
            store = runtime.store,
            content = runtime.content,
            downloads = runtime.downloads,
            userName = { runtime.store.getRaw(OnboardingSpec.USER_NAME_KEY) },
            downloadLocalPath = { id ->
                Downloads.localPathFor(runtime.appContext.filesDir.absolutePath, id)
            },
            shelves = MindbeatShelves(
                dailyMixes = {
                    runtime.mindbeat.mindbeat.dailyMixes().map { mix ->
                        DailyMix(
                            id = mix.id,
                            title = mix.title,
                            subtitle = mix.subtitle,
                            artwork = mix.artwork,
                            tracks = mix.tracks,
                        )
                    }
                },
                weeklyCrate = { force -> runtime.mindbeat.mindbeat.weeklyCrate(force) },
                onTheRise = {
                    runtime.mindbeat.mindbeat.onTheRise()?.tracks?.map { pick -> pick.track }.orEmpty()
                },
                smartFolders = { runtime.mindbeat.mindbeat.smartFolders() },
            ),
            onCrateGenerated = {
                runtime.haptics.fire(HapticAction.CRATE_GENERATE, null)
            },
        )
        runtime.mindbeat.onFavoriteGenreBackfilled = repository::onFavoriteGenreBackfilled
        runtime.mindbeat.onWeeklyCratePersisted = repository::onWeeklyCratePersisted
        pulseRepository = repository
        return repository
    }

    fun playerController(): PlayerController = audioGraph().player

    /** Forward Activity foreground/background transitions to the live graph. */
    fun onAppState(newState: String) {
        audioGraph?.onAppState(newState)
    }

    /**
     * A47 — real boot refresh with force=true (player setup seam).
     * #126: ledger recovery/init and the connectivity probe run off Main.
     */
    suspend fun refreshAtBoot() {
        withContext(Dispatchers.IO) {
            get().mindbeat.init()
            pulseRepository().warmCache()
            refreshNetworkKind(force = true)
        }
    }

    private fun installNetworkCallback(manager: ConnectivityManager) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            private fun refresh() {
                refreshNetworkKindNow(force = true)
            }

            override fun onAvailable(network: Network) = refresh()

            override fun onLost(network: Network) = refresh()

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) = refresh()
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
            networkCallbackManager = manager
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("app.networkCallback.register", t)
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback
        val manager = networkCallbackManager
        networkCallback = null
        networkCallbackManager = null
        if (callback != null && manager != null) {
            try {
                manager.unregisterNetworkCallback(callback)
            } catch (t: Throwable) {
                NetworkRuntime.bestEffortFailure("app.networkCallback.unregister", t)
            }
        }
    }

    /** Test-only reset of process singletons; production boots once per process. */
    @Synchronized
    fun resetForTests() {
        unregisterNetworkCallback()
        audioGraph?.scope?.cancel()
        audioGraph = null
        instance?.mindbeat?.onFavoriteGenreBackfilled = null
        instance?.mindbeat?.onWeeklyCratePersisted = null
        pulseRepository = null
        instance?.haptics?.close()
        instance = null
        HapticsRuntime.resetHapticsHydrationForTests()
        postNotificationsRequester = null
        keyValueStoreFactory = null
        MetaOverrides.resetForTests()
        PlaybackEngineGraph.resetForTests()
        TsfMindbeat.resetForTests()
    }
}
