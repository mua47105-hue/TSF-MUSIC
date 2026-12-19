package com.tsf.music

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.tsf.music.core.database.AndroidSqliteDriver
import com.tsf.music.core.database.AppContentDb
import com.tsf.music.core.database.ContentStore
import com.tsf.music.core.database.ContentStoreImpl
import com.tsf.music.core.database.DownloadManager
import com.tsf.music.core.database.KeyValueStore
import com.tsf.music.core.database.OkHttpDownloadHttp
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.NetworkState
import com.tsf.music.core.network.networkStateProvider
import com.tsf.music.core.network.refreshNetworkKind
import java.io.File

/** Real Android KV backend — SharedPreferences, not a test double. */
class AndroidKeyValueStore(context: Context) : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
    @Synchronized override fun get(key: String): String? = prefs.getString(key, null)
    @Synchronized override fun set(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    @Synchronized override fun remove(key: String) { prefs.edit().remove(key).apply() }
}

/**
 * P0 #3 — the single app-owned graph. It installs the real Android SQLite
 * driver, creates the real store/content/download facades and wires a real
 * ConnectivityManager network-state provider. Nothing here is a mock, and
 * no shipped path swaps in an in-memory backend.
 */
object TsfContainer {
    class Runtime(
        val store: TsfStore,
        val content: ContentStore,
        val downloads: DownloadManager,
    )

    @Volatile private var instance: Runtime? = null

    @Synchronized
    fun init(context: Context): Runtime {
        instance?.let { return it } // idempotent: never leak a second DB graph
        AndroidSqliteDriver.install()
        val app = context.applicationContext
        val store = TsfStore(AndroidKeyValueStore(app))
        val content = ContentStoreImpl(
            AppContentDb(File(app.filesDir, "appcontent.db").absolutePath),
        )
        val downloads = DownloadManager(app.filesDir.absolutePath, store, OkHttpDownloadHttp())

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
        NetworkRuntime.dataSaverActive = store.getDataSaver()

        val runtime = Runtime(store, content, downloads)
        instance = runtime
        return runtime
    }

    fun get(): Runtime = instance ?: error("TsfContainer.init() must be called first")

    /** A47 — real boot refresh with force=true (player setup seam). */
    suspend fun refreshAtBoot() {
        refreshNetworkKind(force = true)
    }
}
