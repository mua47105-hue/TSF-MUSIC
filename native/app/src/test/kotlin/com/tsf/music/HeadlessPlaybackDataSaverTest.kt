package com.tsf.music

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import com.tsf.music.core.audio.ImagePrefetcher
import com.tsf.music.core.audio.ImagePrewarmManager
import com.tsf.music.core.audio.NetworkKind
import com.tsf.music.core.audio.NullPlaybackMindbeat
import com.tsf.music.core.audio.PlaybackEngineGraph
import com.tsf.music.core.audio.PlaybackMindbeatProvider
import com.tsf.music.core.audio.PlaybackService
import com.tsf.music.core.audio.PrefsRawKeyValueStore
import com.tsf.music.core.audio.PrewarmManager
import com.tsf.music.core.audio.PrewarmResolver
import com.tsf.music.core.audio.PrewarmResult
import com.tsf.music.core.audio.freshNetworkKind
import com.tsf.music.core.audio.hydrateDataSaverCache
import com.tsf.music.core.database.StoreKeys
import com.tsf.music.core.database.TsfStore
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.NetworkRuntime
import com.tsf.music.core.network.NetworkState
import com.tsf.music.core.network.networkStateProvider
import com.tsf.music.core.network.refreshNetworkKindNow
import com.tsf.music.core.network.resetImagePrewarmForTests
import com.tsf.music.core.network.resolveStreamUrl
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * #171: a headless PlaybackService boot (no TsfContainer.init) must honor the
 * persisted Data Saver setting before prewarm/image prefetch and stream
 * quality resolution, while keeping the persisted read off the main looper.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HeadlessPlaybackDataSaverTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        TsfContainer.resetForTests()
        NetworkRuntime.resetForTests()
        resetImagePrewarmForTests()
        PlaybackMindbeatProvider.install { NullPlaybackMindbeat }
        val prefs = app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        PlaybackEngineGraph.resetForTests()
        PlaybackMindbeatProvider.install { context -> TsfMindbeat.get(context).playback }
        networkStateProvider = null
        resetImagePrewarmForTests()
        TsfContainer.resetForTests()
        NetworkRuntime.resetForTests()
        val prefs = app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    private fun privateField(target: Any, name: String): Any {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target)!!
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    private fun streamRow(id: String): Track = Track(
        id = id,
        title = "Track $id",
        artist = "Artist",
        artwork = "https://art.test/$id.jpg",
        duration = 180_000.0,
        source = TrackSource.SAAVN,
        previewUrl = "https://cdn.test/${id}_96.mp4",
        has320 = true,
    )

    private fun youtubeRow(id: String): Track = Track(
        id = id,
        title = "Track $id",
        artist = "Artist",
        artwork = "https://art.test/$id.jpg",
        duration = 180_000.0,
        source = TrackSource.YOUTUBE,
    )

    @Test
    fun headlessServiceHydratesPersistedDataSaverBlocksCellularPrewarmAndKeepsBaseStreamUrl() {
        // Persist Data Saver ON through the real TsfStore; do NOT initialize TsfContainer.
        val store = TsfStore(AndroidKeyValueStore(app))
        store.setDataSaver(true)
        assertEquals("true", app.getSharedPreferences("tsf.store.v1", Context.MODE_PRIVATE)
            .getString(StoreKeys.DATA_SAVER, null))
        assertFalse("container must stay uninitialized on the headless path", TsfContainer.isInitialized())

        networkStateProvider = { NetworkState("CELLULAR") }
        refreshNetworkKindNow(force = true)
        assertEquals(NetworkKind.CELLULAR, freshNetworkKind())

        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        try {
            val hydration = privateField(service, "dataSaverHydration") as CompletableDeferred<*>
            runBlocking { withTimeout(5_000L) { hydration.await() } }
            assertTrue("headless boot must hydrate persisted Data Saver", NetworkRuntime.dataSaverActive)
            assertTrue("hydration must mark the cache hydrated", NetworkRuntime.dataSaverHydrated)

            val prewarm = privateField(service, "prewarm") as PrewarmManager
            val imagePrewarm = privateField(service, "imagePrewarm") as ImagePrewarmManager
            val resolved = CopyOnWriteArrayList<String>()
            prewarm.setPrewarmResolver(PrewarmResolver { track ->
                resolved += track.id
                PrewarmResult("https://cdn.test/${track.id}.m4a")
            })
            val prefetched = CopyOnWriteArrayList<String>()
            imagePrewarm.setImagePrefetcher(ImagePrefetcher { uri ->
                prefetched += uri
                true
            })

            val active = streamRow("active")
            val next = youtubeRow("next")
            val queue = listOf(active, next)

            prewarm.primePrewarm(queue, 0)
            imagePrewarm.primeImagePrewarm(queue, 0)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(150L)
            assertTrue("data-saver ON on cellular must not resolve ahead URLs: $resolved", resolved.isEmpty())
            assertTrue("data-saver ON on cellular must not prefetch artwork: $prefetched", prefetched.isEmpty())
            assertEquals(0, prewarm.prewarmSize())
            assertEquals(0, imagePrewarm.imagePrewarmSize())

            val streamTrack = streamRow("quality")
            assertEquals(
                "data-saver ON must keep the base stream URL instead of upgrading to _320",
                "https://cdn.test/quality_96.mp4",
                resolveStreamUrl(streamTrack),
            )

            // Prove the gate is not frozen: clearing the cached flag opens both
            // prewarm paths and 320 stream selection.
            NetworkRuntime.dataSaverActive = false
            prewarm.resetPrewarm()
            imagePrewarm.resetForTests()
            imagePrewarm.setImagePrefetcher(ImagePrefetcher { uri ->
                prefetched += uri
                true
            })
            prewarm.primePrewarm(queue, 0)
            imagePrewarm.primeImagePrewarm(queue, 0)
            awaitCondition { resolved.contains("next") && prefetched.contains(next.artwork) }
            assertEquals("https://cdn.test/quality_320.mp4", resolveStreamUrl(streamTrack))
        } finally {
            PlaybackEngineGraph.resetForTests()
            service.onDestroy()
        }
    }

    @Test
    fun dataSaverCacheHydrationReadsPersistedStoreOffMainLooper() {
        val prefs = app.getSharedPreferences("headless-hydrate-io-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        prefs.edit().putString(StoreKeys.DATA_SAVER, "true").commit()
        val threads = CopyOnWriteArrayList<Thread>()
        val proxy = recordingPreferences(prefs, threads)
        NetworkRuntime.resetForTests()
        runBlocking {
            hydrateDataSaverCache(PrefsRawKeyValueStore(proxy))
        }
        assertTrue(NetworkRuntime.dataSaverActive)
        assertTrue(NetworkRuntime.dataSaverHydrated)
        assertTrue("expected persisted SharedPreferences read", threads.isNotEmpty())
        val onMain = threads.count { it === Looper.getMainLooper().thread }
        assertEquals("data-saver hydration must not touch SharedPreferences on the main looper", 0, onMain)
    }

    @Test
    fun lateHeadlessHydrationDoesNotOverwriteNewerSetting() {
        NetworkRuntime.resetForTests()
        NetworkRuntime.beginDataSaverHydration()
        assertTrue("boot gate must stay conservatively closed until hydration", NetworkRuntime.dataSaverActive)
        NetworkRuntime.hydrateDataSaver(false)
        NetworkRuntime.completeDataSaverHydration(true)
        assertFalse("stale boot read must not overwrite a newer hydration", NetworkRuntime.dataSaverActive)
        assertTrue(NetworkRuntime.dataSaverHydrated)
    }

    private fun recordingPreferences(
        delegate: SharedPreferences,
        threads: MutableList<Thread>,
    ): SharedPreferences {
        val handler = InvocationHandler { proxy, method, args ->
            if (method.declaringClass == Any::class.java) {
                method.invoke(proxy, *(args ?: emptyArray<Any?>()))
            } else {
                threads.add(Thread.currentThread())
                if (method.name == "edit") {
                    val editor = delegate.edit()
                    Proxy.newProxyInstance(
                        SharedPreferences.Editor::class.java.classLoader,
                        arrayOf(SharedPreferences.Editor::class.java),
                    ) { editorProxy, editorMethod, editorArgs ->
                        if (editorMethod.declaringClass == Any::class.java) {
                            editorMethod.invoke(editorProxy, *(editorArgs ?: emptyArray<Any?>()))
                        } else {
                            threads.add(Thread.currentThread())
                            val result = editorMethod.invoke(editor, *(editorArgs ?: emptyArray<Any?>()))
                            if (result === editor) editorProxy else result
                        }
                    }
                } else {
                    method.invoke(delegate, *(args ?: emptyArray<Any?>()))
                }
            }
        }
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
            handler,
        ) as SharedPreferences
    }
}
