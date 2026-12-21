package com.tsf.music.feature.core

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import java.io.File

internal fun testTrack(
    id: String,
    title: String = "Song $id",
    artist: String = "Artist $id",
    duration: Double = 180.0,
    genre: String? = null,
    year: Int? = null,
    album: String? = null,
    isRecommended: Boolean = false,
    reason: String? = null,
    previewOnly: Boolean = false,
    explicit: Boolean = false,
    source: TrackSource = TrackSource.SAAVN,
): Track = Track(
    id = id,
    title = title,
    artist = artist,
    artwork = "https://cdn.test/$id-500x500.jpg",
    duration = duration,
    source = source,
    album = album,
    genre = genre,
    year = year,
    reason = reason,
    previewOnly = previewOnly,
    explicit = explicit,
    isRecommended = isRecommended,
)

internal fun testArtworkBitmap(): ImageBitmap =
    Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        .apply { eraseColor(Color.RED) }
        .asImageBitmap()

internal val testArtworkLoader = ShareArtworkLoader { testArtworkBitmap() }

internal fun moduleDir(): File {
    val configured = System.getProperty("tsf.feature.core.dir")
    if (!configured.isNullOrBlank()) return File(configured)
    return File("native/feature/core")
}

internal fun mainSourceText(fileName: String): String =
    File(moduleDir(), "src/main/kotlin/com/tsf/music/feature/core/$fileName").readText()

internal fun allMainSourceText(): String {
    val root = File(moduleDir(), "src/main/kotlin")
    return root.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .joinToString("\n") { it.readText() }
}
