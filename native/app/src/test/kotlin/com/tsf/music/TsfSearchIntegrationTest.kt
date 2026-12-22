package com.tsf.music

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.tsf.music.core.network.FetchFn
import com.tsf.music.core.network.FetchResponse
import com.tsf.music.core.network.NetworkRuntime
import java.net.URLDecoder
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #28 / F18 real-backend behavior lock: the shipped `TsfApp` Index tab drives
 * the real `TsfSearchBackend` -> `searchMusicV2` pipeline and `NetworkRuntime`
 * provider requests, painting provider rows + honest verified metadata instead
 * of filtering the local demo catalog.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1400dp-mdpi")
class TsfSearchIntegrationTest {

    @get:Rule
    val compose = createComposeRule()

    private val providerQueries = Collections.synchronizedList(ArrayList<String>())

    @Before
    fun setUp() {
        NetworkRuntime.resetForTests()
        NetworkRuntime.fetchImpl = FetchFn { _, _, _ -> FetchResponse(200, "{}") }
        providerQueries.clear()
    }

    @After
    fun tearDown() {
        NetworkRuntime.fetchImpl = null
        NetworkRuntime.resetForTests()
    }

    private fun queryParam(url: String, key: String): String? {
        val idx = url.indexOf('?')
        if (idx < 0) return null
        for (pair in url.substring(idx + 1).split('&')) {
            val eq = pair.indexOf('=')
            val k = if (eq < 0) pair else pair.substring(0, eq)
            if (URLDecoder.decode(k, "UTF-8") == key) {
                return if (eq < 0) "" else URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }
        }
        return null
    }

    private fun awaitCondition(timeoutMs: Long = 8000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            Thread.sleep(10L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", condition())
    }

    @Test
    fun shippedIndexTabCallsRealSearchPipelineAndRendersProviderRows() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = TsfContainer.init(app)
        runtime.store.clearRecentSearches()

        val row = """
            {"id":"prov-1","title":"Monsoon Anthem","image":"https://cdn/150x150.jpg",
             "encrypted_media_url":"enc-prov-1","explicit_content":"0","duration":"210",
             "play_count":900000,"more_info":{"artistMap":{"primary_artists":[{"name":"Real Singer"}]},
             "320kbps":"true","album":"Monsoon","album_id":"alb-1","year":"2022"}}
        """.trimIndent()
        NetworkRuntime.fetchImpl = FetchFn { url, _, _ ->
            when {
                url.contains("search.getResults") -> {
                    providerQueries += queryParam(url, "q").orEmpty()
                    FetchResponse(200, """{"results":[$row]}""")
                }
                url.contains("itunes.apple.com") -> FetchResponse(200, """{"results":[]}""")
                url.contains("lrclib.net") -> FetchResponse(200, "[]")
                else -> FetchResponse(200, "{}")
            }
        }

        val controller = TsfContainer.playerController()
        compose.setContent { TsfApp(controllerOverride = controller) }
        compose.onNodeWithTag("tab-search").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("search-input").performTextInput("monsoon")
        awaitCondition {
            runCatching { compose.onNodeWithTag("search-top-result").assertExists() }.isSuccess
        }

        assertTrue("provider query must reach searchMusicV2", providerQueries.any { it == "monsoon" })
        compose.onNodeWithTag("search-top-result").assertExists()
        compose.onNodeWithText("MONSOON ANTHEM").assertExists()
        compose.onNodeWithText("REAL SINGER").assertExists()
        compose.onNodeWithText("1 VERIFIED").assertExists()
    }
}
