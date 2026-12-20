package com.tsf.music.feature.core

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.designsystem.hardShadow
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.Track

/**
 * Playlist — PULSE crate detail (F20).
 *
 * AI crates wear an acid 180px block and the MINDBEAT DISPATCH label; user
 * crates show their cover at 180px with the classic 6px hard shadow. The pin
 * heart persists first and only then toasts the truth; per-row removal
 * strikes the row and confirms. Empty crates explain how to add songs.
 */
@Composable
fun PlaylistScreen(
    playlist: Playlist,
    palette: DynamicPalette = PaletteEngine.fallbackPalette(playlist.id),
    onBack: () -> Unit = {},
    onPlay: (List<Track>, Int) -> Unit = { _, _ -> },
    onRemoveTrack: (String) -> Unit = {},
    onPersistPin: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var tracks by remember(playlist.id, playlist.tracks) { mutableStateOf(playlist.tracks) }
    var pinned by remember(playlist.id, playlist.pinnedAt) { mutableStateOf(playlist.pinnedAt != null) }
    var toast by remember { mutableStateOf<String?>(null) }

    val shuffled = remember(tracks) {
        tracks.sortedBy { PaletteEngine.hashSeed("shuffle-${playlist.id}-${it.id}") }
    }

    fun togglePin() {
        // Persist happens inside togglePlaylistPin BEFORE notify runs; if the
        // write throws, the toast is never reached (honesty law).
        val result = CollectionSpec.togglePlaylistPin(
            currentlyPinned = pinned,
            persist = { next ->
                onPersistPin(next)
                pinned = next
            },
            notify = { message -> toast = message },
        )
        pinned = result.nextPinned
    }

    fun remove(trackId: String) {
        onRemoveTrack(trackId)
        tracks = CollectionSpec.removeTrack(tracks, trackId)
        toast = "STRUCK FROM THE CRATE"
    }

    Box(modifier = modifier.fillMaxSize().background(PulseColors.paper)) {
        GradientBackdrop(
            stops = PaletteEngine.playlistWash(palette, aiGenerated = playlist.aiGenerated),
            modifier = Modifier.fillMaxWidth().fillMaxSize(0.45f),
        )
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Brutal(
                    onClick = onBack,
                    shadow = 0.dp,
                    pressOffset = 1.dp,
                    modifier = Modifier
                        .size(38.dp)
                        .border(2.dp, PulseColors.ink)
                        .background(PulseColors.paper),
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("‹", color = PulseColors.ink, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    }
                }
                MonoText(
                    text = if (playlist.aiGenerated) "MINDBEAT DISPATCH" else "YOUR CRATE",
                    size = 9.5.sp,
                    bold = true,
                    color = PulseColors.ink60,
                    letterSpacing = 2.sp,
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                    maxLines = 1,
                )
                Spacer(Modifier.width(38.dp))
            }

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(bottom = 170.dp),
            ) {
                item(key = "playlist-header") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(top = 8.dp, bottom = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (playlist.aiGenerated) {
                            Box(
                                modifier = Modifier
                                    .size(CollectionSpec.PLAYLIST_ART_SIZE_DP.dp)
                                    .hardShadow(CollectionSpec.ART_SHADOW_DP.dp)
                                    .border(2.dp, PulseColors.ink)
                                    .background(PulseColors.acid),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("✦", color = PulseColors.ink, fontSize = 44.sp)
                            }
                        } else {
                            ArtworkTile(
                                seed = playlist.id,
                                size = CollectionSpec.PLAYLIST_ART_SIZE_DP.dp,
                                palette = palette,
                                label = playlist.name,
                                shadow = CollectionSpec.ART_SHADOW_DP.dp,
                            )
                        }
                        Text(
                            text = playlist.name.uppercase(),
                            color = PulseColors.ink,
                            style = PulseTypeStyles.heroDisplay.copy(fontSize = 26.sp, lineHeight = 27.sp),
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        MonoText(
                            text = CollectionSpec.playlistMeta(tracks.size, playlist.prompt),
                            size = 10.sp,
                            color = PulseColors.ink60,
                            letterSpacing = 1.sp,
                            maxLines = 2,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            SquareActionButton(
                                glyph = if (pinned) "♥" else "♡",
                                onClick = { togglePin() },
                                modifier = Modifier.testTag(PulseTestTags.CRATE_PIN),
                                background = if (pinned) PulseColors.orange else PulseColors.paper,
                                shadow = 2.dp,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                SquareActionButton(
                                    glyph = "⇄",
                                    onClick = { if (tracks.isNotEmpty()) onPlay(shuffled, 0) },
                                    size = CollectionSpec.SHUFFLE_BUTTON_DP,
                                    background = PulseColors.acid,
                                    shadow = 0.dp,
                                )
                                PlayFab(
                                    onClick = { if (tracks.isNotEmpty()) onPlay(tracks, 0) },
                                    size = CollectionSpec.PLAYLIST_PLAY_FAB_DP,
                                )
                            }
                        }
                    }
                }

                if (tracks.isEmpty()) {
                    item(key = "playlist-empty") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 36.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("▤", color = PulseColors.ink40, fontSize = 34.sp)
                            Text(
                                text = "THIS CRATE IS EMPTY",
                                color = PulseColors.ink,
                                style = PulseTypeStyles.headline.copy(fontSize = 18.sp),
                            )
                            MonoText(
                                text = "SEARCH FOR SONGS AND USE \"ADD TO PLAYLIST\" FROM A LONG-PRESS",
                                size = 10.sp,
                                color = PulseColors.ink60,
                                letterSpacing = 0.6.sp,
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
                        onPress = { onPlay(tracks, index) },
                        trailing = {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .border(1.5.dp, PulseColors.ink16)
                                    .testTag("crate-remove-${track.id}")
                                    .clickable { remove(track.id) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("−", color = PulseColors.ink40, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            }
                        },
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
