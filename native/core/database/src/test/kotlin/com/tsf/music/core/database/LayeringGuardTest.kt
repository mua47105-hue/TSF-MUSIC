package com.tsf.music.core.database

import com.tsf.music.core.model.BookmarkLimits
import com.tsf.music.core.model.META_OVERRIDES_CAP
import com.tsf.music.core.model.MemoryTagLimits
import com.tsf.music.core.model.SessionMemoryLimits
import com.tsf.music.core.model.StoryLimits
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.model.recordingKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File

/**
 * P2 #13 layering guard: :core:database is a persistence leaf that may
 * depend on the pure :core:model contract, never on :core:network or a
 * feature module. Shared caps and recording identity live in :core:model.
 */
class LayeringGuardTest {

    private fun nativeRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile ?: return@repeat
        }
        error("could not locate native/settings.gradle.kts from ${System.getProperty("user.dir")}")
    }

    @Test
    @DisplayName("P2 #13: database build depends only on :core:model and main sources never import network")
    fun databaseHasNoNetworkEdge() {
        val native = nativeRoot()
        val gradle = File(native, "core/database/build.gradle.kts").readText()
        assertTrue(gradle.contains("api(project(\":core:model\"))"))
        val declaredNetworkEdge = Regex(
            """(?m)^\s*(?:api|implementation|testImplementation)\s*\(\s*project\(\s*":core:network"\s*\)\s*\)""",
        )
        assertFalse(
            declaredNetworkEdge.containsMatchIn(gradle),
            "database must not depend on :core:network",
        )
        val declaredAudioEdge = Regex(
            """(?m)^\s*(?:api|implementation|testImplementation)\s*\(\s*project\(\s*":core:audio"\s*\)\s*\)""",
        )
        assertFalse(
            declaredAudioEdge.containsMatchIn(gradle),
            "database must not depend on :core:audio",
        )

        val leaks = ArrayList<String>()
        val mainRoot = File(native, "core/database/src/main/kotlin")
        mainRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".kt") }
            .forEach { file ->
                val text = file.readText()
                if (text.contains("com.tsf.music.core.network") || text.contains("com.tsf.music.core.audio")) {
                    leaks.add(file.relativeTo(native).path)
                }
            }
        assertTrue(leaks.isEmpty(), "forbidden imports in database main: $leaks")
    }

    @Test
    @DisplayName("P2 #13: shared caps and recordingKey resolve from :core:model with exact literals")
    fun sharedDomainContractsLiveInModel() {
        val t = Track(
            id = "t1",
            title = "Zalima (From \"Dhoom 3\")",
            artist = "Pritam",
            artwork = "",
            duration = 0.0,
            source = TrackSource.SAAVN,
        )
        assertEquals("zalima|pritam", recordingKey(t))
        assertEquals(1000, StoryLimits.cap)
        assertEquals(500, StoryLimits.maxChars)
        assertEquals(50, BookmarkLimits.perTrackCap)
        assertEquals(500, BookmarkLimits.totalCap)
        assertEquals(120, BookmarkLimits.maxNoteChars)
        assertEquals(550L, BookmarkLimits.longPressMs)
        assertEquals(10f, BookmarkLimits.moveTolerancePx)
        assertEquals(1000L, BookmarkLimits.snapMs)
        assertEquals(500, MemoryTagLimits.cap)
        assertEquals(240, MemoryTagLimits.maxNoteChars)
        assertEquals(3, SessionMemoryLimits.maxSnapshots)
        assertEquals(3, SessionMemoryLimits.minTracks)
        assertEquals(25, SessionMemoryLimits.maxSeedTracks)
        assertEquals(0.3, SessionMemoryLimits.freshShare)
        assertEquals(12, SessionMemoryLimits.resumeCount)
        assertEquals(500, META_OVERRIDES_CAP)
    }
}
