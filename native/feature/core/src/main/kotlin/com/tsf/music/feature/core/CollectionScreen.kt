package com.tsf.music.feature.core

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.Kicker
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.designsystem.orangeShadow
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.CollectionKind
import com.tsf.music.core.model.Track
import kotlinx.coroutines.launch

/**
 * Collection — PULSE collection page (F20):
 * palette-wash hero (liked orange .22 / plain wash .5 → paper @ .8),
 * 180px bordered cover with 6px ink shadow, display title + mono meta,
 * real like-all batch + per-track download crate with honest partial
 * counts, acid shuffle + ink 56px play FAB, artist top-albums rail,
 * real-year decade timeline (thin eras captioned, undated counted) and
 * lazy-loaded track rows.
 */
@Composable
fun CollectionScreen(
    collection: Collection,
    tracks: List<Track>,
    favorites: Set<String> = emptySet(),
    loading: Boolean = false,
    failed: Boolean = false,
    onRetry: (() -> Unit)? = null,
    artistAlbums: List<Collection> = emptyList(),
    palette: DynamicPalette = PaletteEngine.fallbackPalette(collection.id),
    onBack: () -> Unit = {},
    onPlay: (List<Track>, Int) -> Unit = { _, _ -> },
    onToggleLike: (Track) -> Unit = {},
    isDownloaded: (Track) -> Boolean = { false },
    onDownloadTrack: suspend (Track) -> Boolean = { false },
    onOpenCollection: (Collection) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val isLiked = collection.title == "Liked Songs"
    val isArtist = collection.kind == CollectionKind.ARTIST ||
        collection.subtitle?.lowercase()?.startsWith("artist") == true
    var favoriteIds by remember(collection.id, favorites) { mutableStateOf(favorites) }
    var toast by remember { mutableStateOf<String?>(null) }
    var crateBusy by remember { mutableStateOf(false) }
    val crateScope = rememberCoroutineScope()

    val timelineDecades = remember(tracks) {
        CollectionSpec.groupTracksByDecade(tracks, CollectionSpec.ARTIST_TIMELINE_MAX_TRACKS)
    }
    val undatedCount = remember(tracks) { CollectionSpec.undatedCount(tracks) }
    val shuffled = remember(tracks, collection.id) {
        tracks.sortedBy { PaletteEngine.hashSeed("shuffle-${collection.id}-${it.id}") }
    }

    fun likeAll() {
        if (tracks.isEmpty()) return
        val result = CollectionSpec.likeAll(tracks, favoriteIds) { track ->
            favoriteIds = favoriteIds + track.id
            onToggleLike(track)
        }
        toast = result.message
    }

    fun downloadCrate() {
        if (tracks.isEmpty() || crateBusy) return
        crateBusy = true
        val batch = tracks
        crateScope.launch {
            try {
                val result = CollectionSpec.downloadCrate(
                    tracks = batch,
                    isDownloaded = isDownloaded,
                    downloadTrack = onDownloadTrack,
                )
                toast = result.message
            } finally {
                crateBusy = false
            }
        }
    }

    Box(modifier = modifier.fillMaxSize().background(PulseColors.paper)) {
        GradientBackdrop(
            stops = PaletteEngine.collectionWash(palette, liked = isLiked),
            modifier = Modifier.fillMaxWidth().fillMaxSize(0.45f),
        )
        Column(modifier = Modifier.fillMaxSize()) {
            // top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp)
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Brutal(
                    onClick = onBack,
                    shadow = 0.dp,
                    pressOffset = 1.dp,
                    modifier = Modifier
                        .size(38.dp)
                        .testTag(PulseTestTags.COLLECTION_BACK)
                        .border(2.dp, PulseColors.ink)
                        .background(PulseColors.paper),
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("‹", color = PulseColors.ink, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    }
                }
                MonoText(
                    text = (collection.subtitle ?: "COLLECTION").uppercase(),
                    size = 9.5.sp,
                    bold = true,
                    color = PulseColors.ink60,
                    letterSpacing = 2.sp,
                    maxLines = 1,
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                )
                Spacer(Modifier.width(38.dp))
            }

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(bottom = 170.dp),
            ) {
                item(key = "collection-header") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(top = 8.dp, bottom = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (isLiked) {
                            ArtworkTile(
                                seed = "liked",
                                size = CollectionSpec.ART_SIZE_DP.dp,
                                fill = PulseColors.orange,
                                label = "♥",
                                shadow = CollectionSpec.ART_SHADOW_DP.dp,
                            )
                        } else {
                            ArtworkTile(
                                seed = collection.id,
                                size = CollectionSpec.ART_SIZE_DP.dp,
                                palette = palette,
                                label = collection.title,
                                shadow = CollectionSpec.ART_SHADOW_DP.dp,
                            )
                        }
                        Text(
                            text = collection.title.uppercase(),
                            color = PulseColors.ink,
                            style = PulseTypeStyles.heroDisplay.copy(fontSize = 26.sp, lineHeight = 27.sp),
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        MonoText(
                            text = if (loading) "LOADING…" else CollectionSpec.metaLine(tracks.size),
                            size = 10.sp,
                            color = PulseColors.ink60,
                            letterSpacing = 1.sp,
                        )
                        if (tracks.isNotEmpty() && !loading) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    SquareActionButton(
                                        glyph = "♡",
                                        onClick = { likeAll() },
                                        modifier = Modifier.testTag(PulseTestTags.COLLECTION_LIKE_ALL),
                                        background = PulseColors.paper,
                                        shadow = 2.dp,
                                    )
                                    SquareActionButton(
                                        glyph = if (crateBusy) "…" else "↓",
                                        onClick = { if (!crateBusy) downloadCrate() },
                                        modifier = Modifier.testTag(PulseTestTags.COLLECTION_DOWNLOAD_CRATE),
                                        background = PulseColors.paper,
                                        shadow = 2.dp,
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    SquareActionButton(
                                        glyph = "⇄",
                                        onClick = { onPlay(shuffled, 0) },
                                        size = CollectionSpec.SHUFFLE_BUTTON_DP,
                                        background = PulseColors.acid,
                                        shadow = 0.dp,
                                    )
                                    PlayFab(onClick = { onPlay(tracks, 0) })
                                }
                            }
                        }
                        if (loading) {
                            Column(
                                modifier = Modifier.padding(vertical = 30.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text("◎", color = PulseColors.orange, fontSize = 28.sp)
                                MonoText(
                                    text = "PULLING THE RECORDS…",
                                    size = 9.5.sp,
                                    bold = true,
                                    color = PulseColors.ink60,
                                    letterSpacing = 2.sp,
                                )
                            }
                        }
                        if (failed && !loading) {
                            Column(
                                modifier = Modifier.padding(vertical = 30.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text("☁", color = PulseColors.ink40, fontSize = 30.sp)
                                MonoText(
                                    text = "COULDNT LOAD THIS — CHECK YOUR CONNECTION",
                                    size = 10.sp,
                                    color = PulseColors.ink60,
                                    letterSpacing = 1.sp,
                                )
                                if (onRetry != null) {
                                    Brutal(
                                        onClick = onRetry,
                                        shadow = 2.dp,
                                        modifier = Modifier
                                            .testTag("collection-retry")
                                            .border(1.5.dp, PulseColors.ink)
                                            .background(PulseColors.paper),
                                    ) {
                                        MonoText(
                                            text = "TRY AGAIN ▸",
                                            size = 10.sp,
                                            bold = true,
                                            color = PulseColors.ink,
                                            letterSpacing = 1.sp,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                        )
                                    }
                                }
                            }
                        }
                        if (artistAlbums.isNotEmpty() && !loading) {
                            Column(modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    MonoText(
                                        text = "TOP ALBUMS",
                                        size = 9.5.sp,
                                        bold = true,
                                        color = PulseColors.ink60,
                                        letterSpacing = 2.sp,
                                    )
                                    Box(Modifier.weight(1f).height(1.5.dp).background(PulseColors.ink16))
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    artistAlbums.forEach { album ->
                                        Brutal(
                                            onClick = { onOpenCollection(album) },
                                            shadow = 3.dp,
                                            modifier = Modifier.width(140.dp).border(1.5.dp, PulseColors.ink),
                                        ) {
                                            Column(modifier = Modifier.background(PulseColors.paper)) {
                                                ArtworkTile(
                                                    seed = "artist-album-${album.id}",
                                                    size = 140.dp,
                                                    label = album.title,
                                                    bordered = false,
                                                )
                                                Column(modifier = Modifier.padding(8.dp)) {
                                                    Text(
                                                        text = album.title.uppercase(),
                                                        color = PulseColors.ink,
                                                        style = PulseTypeStyles.title.copy(fontSize = 11.5.sp),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    album.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                                                        MonoText(
                                                            text = sub,
                                                            size = 8.5.sp,
                                                            color = PulseColors.ink60,
                                                            maxLines = 1,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (isArtist && timelineDecades.isNotEmpty() && !loading) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 10.dp)
                                    .testTag(PulseTestTags.ARTIST_TIMELINE),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    MonoText(
                                        text = "TIMELINE",
                                        size = 9.5.sp,
                                        bold = true,
                                        color = PulseColors.ink60,
                                        letterSpacing = 2.sp,
                                    )
                                    Box(Modifier.weight(1f).height(1.5.dp).background(PulseColors.ink16))
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    timelineDecades.forEach { (decade, rows) ->
                                        Brutal(
                                            onClick = { onPlay(rows, 0) },
                                            shadow = 0.dp,
                                            pressOffset = 1.dp,
                                            modifier = Modifier
                                                .testTag(PulseTestTags.timeline(decade))
                                                .border(2.dp, PulseColors.ink)
                                                .background(PulseColors.paper2)
                                                .padding(horizontal = 14.dp, vertical = 8.dp),
                                        ) {
                                            Column(
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                MonoText(
                                                    text = "${decade}s",
                                                    size = 10.sp,
                                                    bold = true,
                                                    color = PulseColors.ink,
                                                    letterSpacing = 1.4.sp,
                                                )
                                                MonoText(
                                                    text = CollectionSpec.timelineChipLabel(rows.size),
                                                    size = 8.sp,
                                                    color = PulseColors.ink40,
                                                    letterSpacing = 0.8.sp,
                                                )
                                            }
                                        }
                                    }
                                }
                                if (undatedCount > 0) {
                                    MonoText(
                                        text = CollectionSpec.undatedNote(undatedCount),
                                        size = 8.sp,
                                        color = PulseColors.ink40,
                                        letterSpacing = 0.6.sp,
                                    )
                                }
                            }
                        }
                    }
                }

                if (!loading && !failed && tracks.isEmpty()) {
                    item(key = "collection-empty") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 30.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "NOTHING FILED HERE YET",
                                color = PulseColors.ink,
                                style = PulseTypeStyles.headline.copy(fontSize = 18.sp),
                            )
                            MonoText(
                                text = "THE CATALOG DID NOT RETURN ANY SONGS FOR THIS PAGE",
                                size = 10.sp,
                                color = PulseColors.ink60,
                            )
                        }
                    }
                }

                itemsIndexed(
                    items = tracks,
                    key = { index, track -> "${track.id}-$index" },
                ) { index, track ->
                    TrackRow(
                        track = track,
                        index = index,
                        playing = false,
                        onPress = { onPlay(tracks, index) },
                    )
                }
            }
        }
        PulseToastHost(
            message = toast,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 110.dp),
        )
    }
}

@Composable
internal fun SquareActionButton(
    glyph: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Int = 42,
    background: Color = PulseColors.paper,
    shadow: Dp = 2.dp,
    glyphColor: Color = PulseColors.ink,
) {
    Brutal(
        onClick = onClick,
        shadow = shadow,
        haptic = false,
        modifier = modifier
            .size(size.dp)
            .border(1.5.dp, PulseColors.ink)
            .background(background),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(text = glyph, color = glyphColor, fontSize = (size * 0.42f).coerceIn(14f, 24f).sp)
        }
    }
}

@Composable
internal fun PlayFab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Int = CollectionSpec.PLAY_FAB_DP,
) {
    Brutal(
        onClick = onClick,
        shadow = 4.dp,
        modifier = modifier
            .size(size.dp)
            .orangeShadow(4.dp)
            .background(PulseColors.ink),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(text = "▶", color = PulseColors.acid, fontSize = (size * 0.33f).coerceIn(13f, 22f).sp)
        }
    }
}
