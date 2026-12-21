package com.tsf.music.feature.core

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.OutlineText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.model.Playlist
import com.tsf.music.core.model.Track

/**
 * The Crates — PULSE library (F19).
 *
 * Filter chips (Playlists / Artists / Albums / Crates / Saved), RECENT/A-Z
 * sort, list/grid toggle with the exact grid width
 * `floor((frame - 18*2 - 10) / 2)`, Liked Songs orange hero, crates
 * create/rename/delete dialogs, smart-crate honest empty/error rows, and
 * the Premium banner + colophon.
 */
@Composable
fun LibraryScreen(
    data: LibraryData,
    onOpenPlaylist: (Playlist) -> Unit,
    onOpenItem: (LibraryItem) -> Unit = {},
    onOpenLiked: (List<Track>) -> Unit = {},
    onOpenPremium: () -> Unit = {},
    onOpenGenreMap: () -> Unit = {},
    onOpenStats: () -> Unit = {},
    onCreatePlaylist: (String) -> Playlist? = { null },
    onRenamePlaylist: (Playlist, String) -> Boolean = { _, _ -> false },
    onDeletePlaylist: (Playlist) -> Boolean = { false },
    modifier: Modifier = Modifier,
    initialChip: LibraryChip = LibraryChip.PLAYLISTS,
    initialSortRecent: Boolean = true,
    reduceMotion: Boolean = false,
    dataSaver: Boolean = false,
) {
    var chip by remember { mutableStateOf(initialChip) }
    var sortRecent by remember { mutableStateOf(initialSortRecent) }
    var grid by remember { mutableStateOf(false) }
    var createOpen by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var menuFor by remember { mutableStateOf<Playlist?>(null) }
    var renameOpen by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf("") }
    var toast by remember { mutableStateOf<String?>(null) }

    val localPlaylists = remember { mutableStateListOf<Playlist>() }
    LaunchedEffect(data.playlists) {
        localPlaylists.clear()
        localPlaylists.addAll(data.playlists)
    }
    val effectiveData = data.copy(playlists = localPlaylists.toList())
    val libraryItems = LibrarySpec.buildItems(chip, effectiveData, sortRecent)

    fun openItem(item: LibraryItem) {
        when {
            item.kind == "stats" -> onOpenStats()
            item.kind == "liked" -> onOpenLiked(data.favorites)
            item.kind == "crate" && item.tracks.isEmpty() -> {
                toast = "${item.title.uppercase()} IS EMPTY — KEEP LISTENING AND IT FILLS ITSELF"
            }
            item.playlistId != null -> {
                localPlaylists.firstOrNull { it.id == item.playlistId }?.let(onOpenPlaylist)
            }
            else -> onOpenItem(item)
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize().background(PulseColors.paper)) {
        val frameWidth = maxWidth.value.toDouble()
        val computedCell = LibrarySpec.gridCellWidth(frameWidth)
        val cellWidth = if (computedCell > 0) computedCell else 150
        val listState = rememberLazyListState()
        val tracker = rememberParallaxScrollState()
        val density = LocalDensity.current.density
        val scrollYDp: () -> Float = remember(tracker, density) { { tracker.scrollPx / density } }
        val visibleKeys = remember { derivedStateOf { listState.visibleParallaxKeys() } }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().nestedScroll(tracker.connection).testTag("library-list"),
        ) {
            item(key = "library-header") {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp)
                            .padding(top = 14.dp, bottom = 14.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        OutlineText(
                            text = "The Crates",
                            outline = 1.5.dp,
                            style = PulseTypeStyles.heroDisplay.copy(fontSize = 34.sp, lineHeight = 36.sp),
                            modifier = Modifier.weight(1f),
                        )
                        Brutal(
                            onClick = { newName = ""; createOpen = true },
                            shadow = 2.dp,
                            modifier = Modifier
                                .size(38.dp)
                                .testTag("library-create-btn")
                                .border(1.5.dp, PulseColors.ink)
                                .background(PulseColors.paper),
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("+", color = PulseColors.ink, fontSize = 22.sp)
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 18.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LibrarySpec.CHIPS.forEach { option ->
                            val active = chip == option
                            Brutal(
                                onClick = {
                                    chip = option
                                    if (option == LibraryChip.CRATES) {
                                        // Re-selecting Crates retries the live query via host data.
                                        onOpenItem(
                                            LibraryItem(
                                                key = "crates-retry",
                                                title = "Crates",
                                                subtitle = "",
                                                seed = "crates",
                                                kind = "crates-retry",
                                            ),
                                        )
                                    }
                                },
                                shadow = 2.dp,
                                haptic = !active,
                                modifier = Modifier
                                    .testTag("library-chip-${option.key}")
                                    .border(1.5.dp, PulseColors.ink)
                                    .background(if (active) PulseColors.acid else PulseColors.paper),
                            ) {
                                MonoText(
                                    text = option.label,
                                    size = 10.5.sp,
                                    bold = true,
                                    color = if (active) PulseColors.ink else PulseColors.ink60,
                                    letterSpacing = 0.8.sp,
                                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                                )
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp)
                            .padding(top = 12.dp),
                    ) {
                        Brutal(
                            onClick = onOpenGenreMap,
                            shadow = 2.dp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(PulseTestTags.GENRE_MAP_BTN)
                                .border(1.5.dp, PulseColors.ink)
                                .background(PulseColors.paper),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                MonoText("◉", size = 12.sp, bold = true, color = PulseColors.ink)
                                Spacer(Modifier.width(8.dp))
                                MonoText(
                                    text = "THE GENRE MAP",
                                    size = 10.sp,
                                    bold = true,
                                    color = PulseColors.ink,
                                    letterSpacing = 1.4.sp,
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp)
                            .padding(top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier
                                .clickable { sortRecent = !sortRecent }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            MonoText("⇅", size = 12.sp, bold = true, color = PulseColors.ink60)
                            MonoText(
                                text = if (sortRecent) "RECENT" else "A-Z",
                                size = 10.sp,
                                bold = true,
                                color = PulseColors.ink60,
                                letterSpacing = 1.sp,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        MonoText(
                            text = if (grid) "☰ LIST" else "▦ GRID",
                            size = 9.5.sp,
                            bold = true,
                            color = PulseColors.ink60,
                            letterSpacing = 0.8.sp,
                            modifier = Modifier.clickable { grid = !grid }.padding(4.dp),
                        )
                    }
                    if (chip == LibraryChip.PLAYLISTS) {
                        Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(top = 4.dp, bottom = 14.dp)) {
                            Brutal(
                                onClick = { onOpenLiked(data.favorites) },
                                shadow = 4.dp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(PulseTestTags.LIKED_HERO)
                                    .border(1.5.dp, PulseColors.ink)
                                    .background(PulseColors.orange),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(18.dp),
                                    verticalAlignment = Alignment.Bottom,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Liked\nSongs",
                                            color = PulseColors.ink,
                                            style = PulseTypeStyles.heroDisplay.copy(
                                                fontSize = 30.sp,
                                                lineHeight = 29.sp,
                                            ),
                                        )
                                        MonoText(
                                            text = "${data.favorites.size} SONGS · ON DEVICE",
                                            size = 10.sp,
                                            bold = true,
                                            color = PulseColors.ink,
                                            letterSpacing = 0.8.sp,
                                            modifier = Modifier.padding(top = 6.dp),
                                        )
                                    }
                                    Box(
                                        modifier = Modifier.size(48.dp).background(PulseColors.ink),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text("▶", color = PulseColors.acid, fontSize = 16.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (grid) {
                items(
                    items = libraryItems.chunked(2),
                    key = { pair -> pair.joinToString("|") { it.key } },
                ) { pair ->
                    val rowKey = pair.joinToString("|") { it.key }
                    val rowVisible = rowKey in visibleKeys.value
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        pair.forEach { item ->
                            LibraryGridCard(
                                item = item,
                                width = cellWidth,
                                onOpen = { openItem(item) },
                                onLongPress = {
                                    localPlaylists.firstOrNull { it.id == item.playlistId }?.let { pl ->
                                        menuFor = pl
                                        renameText = pl.name
                                    }
                                },
                                scrollY = scrollYDp,
                                visible = rowVisible,
                                reduceMotion = reduceMotion,
                                dataSaver = dataSaver,
                            )
                        }
                        if (pair.size == 1) Spacer(Modifier.width(cellWidth.dp))
                    }
                }
            } else {
                items(items = libraryItems, key = { it.key }) { item ->
                    LibraryListRow(
                        item = item,
                        index = libraryItems.indexOf(item),
                        onOpen = { openItem(item) },
                        onLongPress = {
                            localPlaylists.firstOrNull { it.id == item.playlistId }?.let { pl ->
                                menuFor = pl
                                renameText = pl.name
                            }
                        },
                    )
                }
            }

            if (libraryItems.isEmpty()) {
                item(key = "library-empty") {
                    val copy = LibrarySpec.emptyCopy(chip)
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 44.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = copy.first.uppercase(),
                            color = PulseColors.ink,
                            style = PulseTypeStyles.headline.copy(fontSize = 18.sp),
                        )
                        MonoText(
                            text = copy.second.uppercase(),
                            size = 10.sp,
                            color = PulseColors.ink60,
                        )
                    }
                }
            }

            if (chip == LibraryChip.PLAYLISTS && libraryItems.size <= 2) {
                item(key = "first-crate") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "OPEN YOUR FIRST CRATE",
                            color = PulseColors.ink,
                            style = PulseTypeStyles.headline.copy(fontSize = 18.sp),
                        )
                        MonoText(
                            text = "IT'S EASY — WE'LL HELP YOU",
                            size = 10.sp,
                            color = PulseColors.ink60,
                        )
                        Brutal(
                            onClick = { newName = ""; createOpen = true },
                            shadow = 3.dp,
                            modifier = Modifier.border(1.5.dp, PulseColors.ink).background(PulseColors.paper),
                        ) {
                            MonoText(
                                text = "CREATE",
                                size = 10.5.sp,
                                bold = true,
                                color = PulseColors.ink,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 9.dp),
                            )
                        }
                    }
                }
            }

            item(key = "premium-banner") {
                Column(modifier = Modifier.padding(horizontal = 18.dp).padding(top = 12.dp)) {
                    Brutal(
                        onClick = onOpenPremium,
                        shadow = 4.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(PulseTestTags.PREMIUM_BANNER)
                            .border(1.5.dp, PulseColors.ink)
                            .background(PulseColors.paper2),
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "TSF Premium",
                                color = PulseColors.ink,
                                style = PulseTypeStyles.title.copy(fontSize = 15.sp),
                            )
                            MonoText(
                                text = LibrarySpec.PREMIUM_BANNER_COPY,
                                size = 10.sp,
                                color = PulseColors.ink60,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                            Box(
                                modifier = Modifier
                                    .padding(top = 12.dp)
                                    .background(PulseColors.ink)
                                    .padding(horizontal = 14.dp, vertical = 9.dp),
                            ) {
                                MonoText(
                                    text = "TRY 1 MONTH FREE",
                                    size = 10.sp,
                                    bold = true,
                                    color = PulseColors.acid,
                                    letterSpacing = 1.sp,
                                )
                            }
                        }
                    }
                    MonoText(
                        text = "${LibrarySpec.VERSION_LINE_PREFIX} 6.0.0",
                        size = 9.sp,
                        color = PulseColors.ink40,
                        letterSpacing = 1.4.sp,
                        modifier = Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 176.dp),
                    )
                }
            }
        }

        PulseToastHost(
            message = toast,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 78.dp),
        )
    }

    if (createOpen) {
        LibraryDialog(
            title = "New crate",
            initial = newName,
            confirmLabel = "CREATE",
            onDismiss = { createOpen = false },
            onConfirm = { raw ->
                val name = raw.trim()
                if (name.isEmpty()) {
                    toast = "GIVE THE CRATE A NAME FIRST"
                } else {
                    val created = onCreatePlaylist(name)
                    if (created != null) {
                        if (localPlaylists.none { it.id == created.id }) localPlaylists.add(created)
                        toast = "CRATE FILED"
                        createOpen = false
                    } else {
                        toast = "COULD NOT CREATE THE CRATE"
                    }
                }
            },
        )
    }

    menuFor?.let { playlist ->
        Dialog(
            onDismissRequest = { menuFor = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color(0x8C161513)).padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(2.dp, PulseColors.ink)
                        .background(PulseColors.paper)
                        .padding(18.dp),
                ) {
                    Text(
                        text = playlist.name.uppercase(),
                        color = PulseColors.ink,
                        style = PulseTypeStyles.title.copy(fontSize = 16.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(12.dp))
                    LibrarySheetAction("✎ RENAME", PulseColors.ink) {
                        renameText = playlist.name
                        renameOpen = true
                    }
                    LibrarySheetAction("🗑 DELETE CRATE", PulseColors.orangeDeep) {
                        if (onDeletePlaylist(playlist)) {
                            localPlaylists.removeAll { it.id == playlist.id }
                            toast = "CRATE DELETED"
                        } else {
                            toast = "COULD NOT DELETE THE CRATE"
                        }
                        menuFor = null
                    }
                    LibrarySheetAction("✕ CANCEL", PulseColors.ink60) {
                        menuFor = null
                    }
                }
            }
        }
    }

    if (renameOpen) {
        val target = menuFor
        LibraryDialog(
            title = "Rename crate",
            initial = renameText,
            confirmLabel = "SAVE",
            onDismiss = { renameOpen = false },
            onConfirm = { raw ->
                val name = raw.trim()
                if (name.isEmpty()) {
                    toast = "GIVE THE CRATE A NAME FIRST"
                } else if (target != null) {
                    if (onRenamePlaylist(target, name)) {
                        val idx = localPlaylists.indexOfFirst { it.id == target.id }
                        if (idx >= 0) localPlaylists[idx] = target.copy(name = name)
                        toast = "CRATE RENAMED"
                        renameOpen = false
                        menuFor = null
                    } else {
                        toast = "COULD NOT RENAME THE CRATE"
                    }
                }
            },
        )
    }
}

@Composable
private fun LibraryDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().background(Color(0x8C161513)).padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(2.dp, PulseColors.ink)
                    .background(PulseColors.paper)
                    .padding(18.dp),
            ) {
                Text(
                    text = title,
                    color = PulseColors.ink,
                    style = PulseTypeStyles.headline.copy(fontSize = 18.sp),
                )
                Spacer(Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.5.dp, PulseColors.ink)
                        .background(PulseColors.paper2)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    BasicTextField(
                        value = text,
                        onValueChange = { text = it },
                        singleLine = true,
                        textStyle = TextStyle(
                            fontFamily = PulseFonts.archivo,
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp,
                            color = PulseColors.ink,
                        ),
                        cursorBrush = SolidColor(PulseColors.orange),
                        modifier = Modifier.fillMaxWidth().testTag("library-dialog-input"),
                        decorationBox = { inner ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (text.isEmpty()) {
                                    MonoText(
                                        text = "CRATE NAME",
                                        size = 9.5.sp,
                                        color = PulseColors.ink40,
                                    )
                                }
                                inner()
                            }
                        },
                    )
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Brutal(
                        onClick = onDismiss,
                        shadow = 0.dp,
                        pressOffset = 1.dp,
                        modifier = Modifier.border(1.5.dp, PulseColors.ink).background(PulseColors.paper),
                    ) {
                        MonoText(
                            text = "CANCEL",
                            size = 10.5.sp,
                            bold = true,
                            color = PulseColors.ink,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                        )
                    }
                    Brutal(
                        onClick = { onConfirm(text) },
                        shadow = 0.dp,
                        pressOffset = 1.dp,
                        modifier = Modifier
                            .testTag("library-dialog-confirm")
                            .border(1.5.dp, PulseColors.ink)
                            .background(PulseColors.acid),
                    ) {
                        MonoText(
                            text = confirmLabel,
                            size = 10.5.sp,
                            bold = true,
                            color = PulseColors.ink,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LibrarySheetAction(label: String, color: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
    ) {
        MonoText(text = label, size = 10.5.sp, bold = true, color = color, letterSpacing = 0.8.sp)
    }
}

@Composable
private fun LibraryListRow(
    item: LibraryItem,
    index: Int,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(PulseColors.paper)
            .testTag("library-item-${item.key}")
            .pointerInput(item.key) {
                detectTapGestures(onTap = { onOpen() }, onLongPress = { onLongPress() })
            }
            .padding(horizontal = 18.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        MonoText(
            text = (index + 1).toString().padStart(2, '0'),
            size = 10.sp,
            bold = true,
            color = PulseColors.ink40,
            modifier = Modifier.width(22.dp),
        )
        LibraryKindTile(item = item, size = 48)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title.uppercase(),
                color = PulseColors.ink,
                style = PulseTypeStyles.title.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            MonoText(
                text = item.subtitle.uppercase(),
                size = 9.5.sp,
                color = PulseColors.ink40,
                maxLines = 1,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        MonoText("›", size = 16.sp, bold = true, color = PulseColors.ink40)
    }
}

@Composable
private fun LibraryGridCard(
    item: LibraryItem,
    width: Int,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    scrollY: (() -> Float)? = null,
    visible: Boolean = false,
    reduceMotion: Boolean = false,
    dataSaver: Boolean = false,
) {
    Brutal(
        onClick = onOpen,
        shadow = 3.dp,
        modifier = Modifier.width(width.dp).border(1.5.dp, PulseColors.ink),
    ) {
        Column(
            modifier = Modifier
                .background(PulseColors.paper)
                .testTag("library-item-${item.key}")
                .pointerInput(item.key) {
                    detectTapGestures(onTap = { onOpen() }, onLongPress = { onLongPress() })
                },
        ) {
            LibraryKindTile(
                item = item,
                size = width,
                scrollY = scrollY,
                visible = visible,
                reduceMotion = reduceMotion,
                dataSaver = dataSaver,
            )
            Column(modifier = Modifier.padding(8.dp)) {
                Text(
                    text = item.title.uppercase(),
                    color = PulseColors.ink,
                    style = PulseTypeStyles.title.copy(fontSize = 12.5.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                MonoText(
                    text = item.subtitle.uppercase(),
                    size = 9.sp,
                    color = PulseColors.ink40,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun LibraryKindTile(
    item: LibraryItem,
    size: Int,
    scrollY: (() -> Float)? = null,
    visible: Boolean = false,
    reduceMotion: Boolean = false,
    dataSaver: Boolean = false,
) {
    when (item.kind) {
        "liked" -> Box(
            modifier = Modifier.size(size.dp).background(PulseColors.orange),
            contentAlignment = Alignment.Center,
        ) {
            Text("♥", color = PulseColors.ink, fontSize = (size * 0.42f).coerceIn(16f, 42f).sp)
        }
        "stats" -> Box(
            modifier = Modifier.size(size.dp).background(PulseColors.ink),
            contentAlignment = Alignment.Center,
        ) {
            Text("◉", color = PulseColors.acid, fontSize = (size * 0.42f).coerceIn(16f, 42f).sp)
        }
        "ai" -> Box(
            modifier = Modifier.size(size.dp).background(PulseColors.acid),
            contentAlignment = Alignment.Center,
        ) {
            Text("✦", color = PulseColors.ink, fontSize = (size * 0.42f).coerceIn(16f, 42f).sp)
        }
        "crate" -> Box(
            modifier = Modifier
                .size(size.dp)
                .border(2.dp, PulseColors.ink)
                .background(PulseColors.paper2),
            contentAlignment = Alignment.Center,
        ) {
            Text("◈", color = PulseColors.ink, fontSize = (size * 0.42f).coerceIn(16f, 42f).sp)
        }
        else -> if (scrollY != null) {
            ParallaxArtwork(
                seed = item.seed,
                size = size.dp,
                label = item.title,
                circular = item.circle,
                scrollYDp = scrollY,
                visible = visible,
                reduceMotion = reduceMotion,
                dataSaver = dataSaver,
            )
        } else {
            ArtworkTile(
                seed = item.seed,
                size = size.dp,
                label = item.title,
                circular = item.circle,
            )
        }
    }
}
