package com.tsf.music

import com.tsf.music.core.audio.NetworkKind
import com.tsf.music.core.audio.NetworkPlaybackResolver
import com.tsf.music.core.audio.PlayableBuilder
import com.tsf.music.core.audio.PlayableOrigin
import com.tsf.music.core.audio.PrewarmManager
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * #35 shipped-wiring lock: `TsfAudioGraph` builds its prewarm manager with
 * `networkPrewarmResolver`, sharing `NetworkPlaybackResolver`'s D43 rescue
 * cache + fresh metadata instead of calling `resolveFresh` directly.
 */
class TsfAudioPrewarmWiringTest {

    private fun track(
        id: String,
        source: TrackSource = TrackSource.SAAVN,
        title: String = "Title $id",
        artist: String = "Artist $id",
        streamUrl: String? = null,
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "https://art/$id.jpg",
        duration = 180_000.0,
        source = source,
        streamUrl = streamUrl,
    )

    @Test
    @DisplayName("#35: shipped prewarm uses rescue negative cache once across resets and merges fresh metadata")
    fun shippedPrewarmUsesNetworkPrewarmResolver() = runBlocking {
        val source = File(
            System.getProperty("tsf.app.dir") ?: ".",
            "src/main/kotlin/com/tsf/music/TsfAudioGraph.kt",
        ).readText()
        assertTrue(source.contains("defaultResolver = shippedPrewarmResolver(resolver)"))
        assertFalse(source.contains("resolver.resolveFresh(track)"), "TsfAudioGraph must not bypass the rescue cache")

        val fetchCalls = mutableListOf<String>()
        fun freshFor(rawId: String): Track = Track(
            id = "saavn-$rawId",
            title = "Fresh Title",
            artist = "Fresh Artist",
            artwork = "https://art/fresh.jpg",
            duration = 123_000.0,
            source = TrackSource.SAAVN,
            album = "Fresh Album",
            saavnId = rawId,
            encryptedUrl = "enc-$rawId",
            has320 = true,
            previewUrl = "https://preview/fresh",
        )
        val resolver = NetworkPlaybackResolver(
            fetchSongById = { id ->
                fetchCalls += id
                if (id.startsWith("dead")) null else freshFor(id)
            },
            resolveSyncUrl = { t -> t.saavnId?.let { raw -> "https://cdn/${raw}_320.mp4" } },
        )

        val pm = PrewarmManager(
            defaultResolver = shippedPrewarmResolver(resolver),
            dataSaverActive = { false },
            networkKind = { NetworkKind.WIFI },
            now = { 1_000L },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        // Dead SAAVN ID: exactly one provider fetch per session, even after reset/re-prime.
        val anchor = track("anchor", streamUrl = "https://cdn/anchor")
        val dead = track("saavn-dead")
        pm.primePrewarm(listOf(anchor, dead), 0)
        assertNull(pm.takePrewarmed("saavn-dead"))
        assertEquals(listOf("dead"), fetchCalls)

        pm.resetPrewarm()
        pm.primePrewarm(listOf(track("anchor2", streamUrl = "https://cdn/a2"), dead), 0)
        assertNull(pm.takePrewarmed("saavn-dead"))
        assertEquals(listOf("dead"), fetchCalls, "negative cache must survive prewarm reset")

        // Non-SAAVN rows never touch the SAAVN rescue fetch.
        val itunes = track("it-1", source = TrackSource.ITUNES)
        pm.resetPrewarm()
        pm.primePrewarm(listOf(anchor, itunes), 0)
        assertNull(pm.takePrewarmed("it-1"))
        assertEquals(listOf("dead"), fetchCalls)

        // A fresh prewarm hit parks the full fresh row and PlayableBuilder merges
        // it while preserving the original row identity/title/artist.
        val queued = track("saavn-freshq", title = "Original Title", artist = "Original Artist")
        pm.resetPrewarm()
        pm.primePrewarm(listOf(anchor, queued), 0)
        val builder = PlayableBuilder(resolver = resolver, prewarm = pm, now = { 6_000L })
        val built = builder.build(listOf(queued))
        assertEquals(1, built.rows.size)
        assertEquals(PlayableOrigin.PREWARM, built.rows[0].origin)
        assertEquals("https://cdn/freshq_320.mp4", built.rows[0].url)
        val row = built.rows[0].track
        assertEquals("saavn-freshq", row.id)
        assertEquals("Original Title", row.title)
        assertEquals("Original Artist", row.artist)
        assertEquals("https://art/fresh.jpg", row.artwork)
        assertEquals("Fresh Album", row.album)
        assertEquals("enc-freshq", row.encryptedUrl)
        assertEquals("https://preview/fresh", row.previewUrl)
        assertEquals(true, row.has320)
        assertEquals("freshq", row.saavnId)
        assertEquals(1, fetchCalls.count { it == "freshq" })
        assertNotNull(built.rows[0])
    }

    @Test
    @DisplayName("#126: shipped prewarm gates read the cached data-saver flag instead of the store")
    fun shippedPrewarmDataSaverGateUsesCachedRuntimeFlag() {
        val source = File(
            System.getProperty("tsf.app.dir") ?: ".",
            "src/main/kotlin/com/tsf/music/TsfAudioGraph.kt",
        ).readText()
        assertTrue(
            source.contains("val dataSaver = { NetworkRuntime.dataSaverActive }"),
            "TsfAudioGraph prewarm gate must read NetworkRuntime.dataSaverActive",
        )
        assertFalse(
            source.contains("store.getDataSaver()"),
            "TsfAudioGraph must not read the store from synchronous prewarm gates",
        )
    }

    @Test
    @DisplayName("#126: playback service prewarm gates read the cached data-saver flag instead of SharedPreferences")
    fun shippedServicePrewarmDataSaverGateUsesCachedRuntimeFlag() {
        val service = File(
            System.getProperty("tsf.app.dir") ?: ".",
            "../core/audio/src/main/kotlin/com/tsf/music/core/audio/PlaybackService.kt",
        ).readText()
        assertTrue(
            Regex("dataSaverActive\\s*=\\s*\\{\\s*NetworkRuntime\\.dataSaverActive\\s*}").findAll(service).count() >= 2,
            "PlaybackService must pass the cached NetworkRuntime.dataSaverActive to both prewarm managers",
        )
        assertFalse(
            service.contains("prefs.tsfBooleanValue(\"tsf.dataSaver.v1\""),
            "PlaybackService must not read SharedPreferences synchronously from prewarm gates",
        )
    }

    @Test
    @DisplayName("#132: shipped audio graph + playback service pass explicit off-main scopes to both prewarm managers")
    fun shippedPrewarmManagersUseExplicitOffMainScopes() {
        val root = File(System.getProperty("tsf.app.dir") ?: ".")
        val graph = File(root, "src/main/kotlin/com/tsf/music/TsfAudioGraph.kt").readText()
        val service = File(
            root,
            "../core/audio/src/main/kotlin/com/tsf/music/core/audio/PlaybackService.kt",
        ).readText()
        for ((name, source) in listOf("TsfAudioGraph" to graph, "PlaybackService" to service)) {
            assertTrue(
                source.contains("val prewarmScope = CoroutineScope(scope.coroutineContext + Dispatchers.IO)"),
                "$name must derive an IO prewarm scope from the owned scope",
            )
            assertTrue(
                Regex("scope\\s*=\\s*prewarmScope").findAll(source).count() >= 2,
                "$name must pass prewarmScope to both PrewarmManager and ImagePrewarmManager",
            )
        }
    }
}
