package com.tsf.music.feature.core

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.Kicker
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.OutlineText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.designsystem.Ticker
import com.tsf.music.core.designsystem.orangeShadow
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.DailyMix
import com.tsf.music.core.model.Track
import com.tsf.music.core.model.WeeklyCrate
import com.tsf.music.core.network.FeedBatch
import java.util.Calendar
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * The Front Page — PULSE broadsheet home (F17).
 *
 * Masthead (edition + greeting + outlined reader name + avatar) → filter
 * chips → Now Sound daypart hero → ticker → numbered two-column quick tiles
 * at the source width `floor((w - 36 - 9) / 2)` → horizontal shelves →
 * windowed endless feed with an honest end marker and colophon.
 */
@Composable
fun HomeScreen(
    data: HomeData,
    onPlay: (List<Track>, Int) -> Unit,
    onOpenArtist: (String) -> Unit = {},
    onOpenCollection: (Collection) -> Unit = {},
    onOpenAI: () -> Unit = {},
    onOpenStats: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
    modifier: Modifier = Modifier,
    hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
    reduceMotion: Boolean = false,
    dataSaver: Boolean = false,
    /**
     * F17 incremental endless feed. A non-null [feedState] switches the
     * screen from the legacy static [HomeData.endlessFeed] list to the
     * pager batches + honest footer machine; null preserves the existing
     * static/demo behavior.
     */
    feedBatches: List<FeedBatch> = emptyList(),
    feedState: HomeFeedState? = null,
    onLoadMore: (() -> Unit)? = null,
    onRetryFeed: (() -> Unit)? = null,
    /**
     * F17 BAR 3: warm context-bandit shelf order from Mindbeat. Null renders
     * the byte-exact legacy anchors (`crate`, `mixes`, `onTheRise`, `because`).
     */
    shelfOrder: List<String>? = null,
    onEngageShelf: (String) -> Unit = {},
    /** D42/TS pull-to-refresh: fresh home hydrate; null hides the control. */
    onRefresh: (() -> Unit)? = null,
    refreshing: Boolean = false,
) {
    val daypart = HomeSpec.daypartForHour(hourOfDay)
    val greeting = when {
        hourOfDay < 12 -> "Good morning,"
        hourOfDay < 17 -> "Good afternoon,"
        else -> "Good evening,"
    }
    val dayWord = when {
        hourOfDay < 12 -> "Morning"
        hourOfDay < 17 -> "Afternoon"
        else -> "Evening"
    }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    val showAI = filter != 1
    val presentAiShelves = buildSet {
        if (data.weeklyCrate != null && showAI) add("crate")
        if (data.dailyMixes.isNotEmpty() && showAI) add("mixes")
        if (data.onTheRise.size > 2 && showAI) add("onTheRise")
        if (data.because.isNotEmpty()) add("because")
    }
    val aiSlots = HomeSpec.shelfSlots(presentAiShelves, shelfOrder)
    val heroTitle = data.heroTitle?.takeIf { it.isNotBlank() } ?: daypart.title
    val heroSubtitle = data.heroSubtitle?.takeIf { it.isNotBlank() } ?: daypart.subtitle

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(PulseColors.paper),
    ) {
        val winWidth = maxWidth.value.toDouble()
        if (data.loading) {
            ScreenSkeleton(modifier = Modifier.fillMaxSize())
            return@BoxWithConstraints
        }
        val listState = rememberLazyListState()
        val tracker = rememberParallaxScrollState()
        val density = LocalDensity.current.density
        val scrollYDp: () -> Float = remember(tracker, density) { { tracker.scrollPx / density } }
        val visibleKeys = remember { derivedStateOf { listState.visibleParallaxKeys() } }
        val loadedSongs = remember(feedBatches) {
            feedBatches.filterIsInstance<FeedBatch.Songs>().flatMap { it.songs }
        }
        val latestOnLoadMore = rememberUpdatedState(onLoadMore)
        val pagedFeed = feedState != null
        LaunchedEffect(listState, pagedFeed, onLoadMore != null) {
            if (!pagedFeed) return@LaunchedEffect
            // #123: one auto-load per end-reached transition. Use the feed
            // footer's own visibility rather than the last list index: the
            // footer grows while LOADING and the colophon follows it, so a
            // last-index check can flicker false→true as the spinner appears
            // and disappears while the footer never leaves the viewport.
            // Appending a batch also must not re-arm the pager until the
            // footer actually leaves view (scroll away/back) or retry.
            snapshotFlow {
                listState.layoutInfo.visibleItemsInfo.any { it.key == "feed-footer" }
            }.distinctUntilChanged().collect { atEnd ->
                if (atEnd) latestOnLoadMore.value?.invoke()
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(tracker.connection)
                .testTag("home-feed"),
        ) {
            item(key = "masthead") {
                HomeMasthead(
                    dayWord = dayWord,
                    greeting = greeting,
                    userName = data.userName,
                    offline = data.offline,
                    onAvatar = onOpenStats,
                )
            }
            item(key = "filters") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf("All", "Music", "AI").forEachIndexed { index, label ->
                        val active = filter == index
                        Brutal(
                            onClick = { filter = index },
                            shadow = 2.dp,
                            haptic = !active,
                            modifier = Modifier
                                .border(1.5.dp, PulseColors.ink)
                                .background(if (active) PulseColors.acid else PulseColors.paper),
                        ) {
                            MonoText(
                                text = label,
                                size = 11.5.sp,
                                bold = true,
                                color = if (active) PulseColors.ink else PulseColors.ink60,
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                            )
                        }
                    }
                    if (onRefresh != null) {
                        Brutal(
                            onClick = onRefresh,
                            shadow = 2.dp,
                            haptic = false,
                            modifier = Modifier
                                .testTag("home-refresh")
                                .border(1.5.dp, PulseColors.ink)
                                .background(PulseColors.paper),
                        ) {
                            MonoText(
                                text = if (refreshing) "…" else "REFRESH",
                                size = 11.5.sp,
                                bold = true,
                                color = PulseColors.ink60,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
            }
            if (showAI) {
                item(key = "now-sound") {
                    Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Column(modifier = Modifier.weight(1f)) {
                                MonoText(
                                    text = "MINDBEAT FEATURE · UPDATES WITH YOUR DAY",
                                    size = 9.sp,
                                    bold = true,
                                    color = PulseColors.orangeDeep,
                                    letterSpacing = 2.sp,
                                )
                                Text(
                                    text = "Now Sound",
                                    color = PulseColors.ink,
                                    style = PulseTypeStyles.headline.copy(fontSize = 22.sp),
                                )
                            }
                            Brutal(
                                onClick = onOpenAI,
                                shadow = 0.dp,
                                pressOffset = 1.dp,
                                modifier = Modifier.padding(end = 4.dp),
                            ) {
                                MonoText(
                                    text = "RUN IT ▸",
                                    size = 10.sp,
                                    bold = true,
                                    color = PulseColors.ink60,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Brutal(
                            onClick = onOpenAI,
                            onInk = true,
                            shadow = 5.dp,
                            modifier = Modifier.fillMaxWidth().background(PulseColors.ink),
                        ) {
                            Row(
                                modifier = Modifier.padding(18.dp),
                                verticalAlignment = Alignment.Bottom,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = heroTitle.uppercase(),
                                        color = PulseColors.onInk,
                                        style = PulseTypeStyles.headline.copy(
                                            fontSize = 21.sp,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    MonoText(
                                        text = heroSubtitle,
                                        size = 10.5.sp,
                                        color = PulseColors.onInk60,
                                        maxLines = 2,
                                        modifier = Modifier.padding(top = 8.dp),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .background(PulseColors.acid),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("▶", color = PulseColors.ink, fontSize = 16.sp)
                                }
                            }
                        }
                    }
                }
            }
            item(key = "ticker") {
                val tickerItems = remember(data.trending, data.charts, data.favorites.size) {
                    listOf(
                        data.trending.firstOrNull()?.let { "NOW CHARTING · ${it.title.uppercase()}" }
                            ?: "320 KBPS · ALWAYS",
                        "MINDBEAT · RECOMMENDATIONS EXPLAIN THEMSELVES",
                        data.charts.firstOrNull()?.let { "NEW DROP · ${it.title.uppercase()}" }
                            ?: "JIOSAAVN · FULL CATALOG",
                        "SEARCH · TYPO-TOLERANT · LYRIC-VERIFIED",
                        if (data.favorites.isNotEmpty()) "YOUR CRATES · ${data.favorites.size} LIKED"
                        else "PULL TO REFRESH THE EDITION",
                    )
                }
                Ticker(items = tickerItems, modifier = Modifier.fillMaxWidth())
            }
            val tiles = buildHomeTiles(data, onPlay, onOpenCollection)
            if (tiles.isNotEmpty()) {
                val tileWidth = HomeSpec.quickTileWidth(winWidth)
                if (tileWidth > 0) {
                    item(key = "quick-tiles") {
                        Column(
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            tiles.chunked(2).forEachIndexed { rowIndex, rowTiles ->
                                Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                    rowTiles.forEachIndexed { colIndex, tile ->
                                        val index = rowIndex * 2 + colIndex
                                        HomeQuickTile(
                                            tile = tile,
                                            index = index,
                                            width = tileWidth,
                                            onPress = tile.onPress,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            aiSlots.getOrNull(0)?.let { shelfId ->
                item(key = HomeSpec.shelfKey(shelfId)) {
                    HomeAiShelf(
                        shelfId = shelfId,
                        data = data,
                        onPlay = onPlay,
                        onOpenArtist = onOpenArtist,
                        onEngageShelf = onEngageShelf,
                        scrollY = scrollYDp,
                        visible = HomeSpec.shelfKey(shelfId) in visibleKeys.value,
                        reduceMotion = reduceMotion,
                        dataSaver = dataSaver,
                    )
                }
            }
            aiSlots.getOrNull(1)?.let { shelfId ->
                item(key = HomeSpec.shelfKey(shelfId)) {
                    HomeAiShelf(
                        shelfId = shelfId,
                        data = data,
                        onPlay = onPlay,
                        onOpenArtist = onOpenArtist,
                        onEngageShelf = onEngageShelf,
                        scrollY = scrollYDp,
                        visible = HomeSpec.shelfKey(shelfId) in visibleKeys.value,
                        reduceMotion = reduceMotion,
                        dataSaver = dataSaver,
                    )
                }
            }
            if (data.recents.isNotEmpty()) {
                item(key = "jump-back") {
                    HomeShelf(
                        kicker = "THE REWIND DESK",
                        title = "Jump Back In",
                        items = data.recents.take(10),
                        keyOf = { it.id },
                        titleOf = { it.title },
                        subtitleOf = { it.artist },
                        seedOf = { it.id },
                        onOpen = { track -> onPlay(data.recents, data.recents.indexOfFirst { it.id == track.id }.coerceAtLeast(0)) },
                        testTag = PulseTestTags.SHELF_CARD,
                        scrollY = scrollYDp,
                        visible = "jump-back" in visibleKeys.value,
                        reduceMotion = reduceMotion,
                        dataSaver = dataSaver,
                    )
                }
            }
            if (data.popularArtists.isNotEmpty()) {
                item(key = "artists") {
                    HomeShelf(
                        kicker = "THE PHOTO DESK",
                        title = "Popular Artists",
                        items = data.popularArtists.take(10),
                        keyOf = { it.artist },
                        titleOf = { it.artist },
                        subtitleOf = { "Artist" },
                        seedOf = { it.artist },
                        circular = true,
                        testTag = PulseTestTags.HOME_ARTIST,
                        onOpen = { artist -> onOpenArtist(artist.artist) },
                        scrollY = scrollYDp,
                        visible = "artists" in visibleKeys.value,
                        reduceMotion = reduceMotion,
                        dataSaver = dataSaver,
                    )
                }
            }
            if (data.trending.isNotEmpty()) {
                item(key = "trending") {
                    HomeShelf(
                        kicker = "CHART · THIS WEEK",
                        title = "Trending Now",
                        items = data.trending.take(10),
                        keyOf = { it.id },
                        titleOf = { it.title },
                        subtitleOf = { it.artist },
                        seedOf = { it.id },
                        onOpen = { track -> onPlay(data.trending, data.trending.indexOfFirst { it.id == track.id }.coerceAtLeast(0)) },
                        testTag = PulseTestTags.SHELF_CARD,
                        scrollY = scrollYDp,
                        visible = "trending" in visibleKeys.value,
                        reduceMotion = reduceMotion,
                        dataSaver = dataSaver,
                    )
                }
            }
            aiSlots.getOrNull(2)?.let { shelfId ->
                item(key = HomeSpec.shelfKey(shelfId)) {
                    HomeAiShelf(
                        shelfId = shelfId,
                        data = data,
                        onPlay = onPlay,
                        onOpenArtist = onOpenArtist,
                        onEngageShelf = onEngageShelf,
                        scrollY = scrollYDp,
                        visible = HomeSpec.shelfKey(shelfId) in visibleKeys.value,
                        reduceMotion = reduceMotion,
                        dataSaver = dataSaver,
                    )
                }
            }
            aiSlots.getOrNull(3)?.let { shelfId ->
                item(key = HomeSpec.shelfKey(shelfId)) {
                    HomeAiShelf(
                        shelfId = shelfId,
                        data = data,
                        onPlay = onPlay,
                        onOpenArtist = onOpenArtist,
                        onEngageShelf = onEngageShelf,
                        scrollY = scrollYDp,
                        visible = HomeSpec.shelfKey(shelfId) in visibleKeys.value,
                        reduceMotion = reduceMotion,
                        dataSaver = dataSaver,
                    )
                }
            }
            if (data.charts.isNotEmpty()) {
                item(key = "charts") {
                    HomeShelf(
                        kicker = "THE COUNTING HOUSE",
                        title = "Charts",
                        items = data.charts.take(10),
                        keyOf = { it.id },
                        titleOf = { it.title },
                        subtitleOf = { it.subtitle.orEmpty() },
                        seedOf = { it.id },
                        onOpen = onOpenCollection,
                        testTag = PulseTestTags.SHELF_CARD,
                        scrollY = scrollYDp,
                        visible = "charts" in visibleKeys.value,
                        reduceMotion = reduceMotion,
                        dataSaver = dataSaver,
                    )
                }
            }
            if (feedState != null) {
                feedBatches.forEachIndexed { batchIndex, batch ->
                    when (batch) {
                        is FeedBatch.Songs -> {
                            item(key = "fh-$batchIndex") {
                                SectionRuleLabel(
                                    text = batch.title,
                                    modifier = Modifier.testTag(PulseTestTags.ENDLESS_FEED_SONGS),
                                )
                            }
                            items(
                                items = batch.songs,
                                key = { track -> "feed-$batchIndex-${track.id}" },
                            ) { track ->
                                Box(modifier = Modifier.testTag(PulseTestTags.ENDLESS_FEED_SONG)) {
                                    val queueIndex = loadedSongs.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
                                    TrackRow(
                                        track = track,
                                        index = queueIndex,
                                        onPress = { onPlay(loadedSongs, queueIndex) },
                                    )
                                }
                            }
                        }
                        is FeedBatch.Albums -> {
                            item(key = "fa-$batchIndex") {
                                HomeShelf(
                                    kicker = null,
                                    title = batch.title,
                                    items = batch.albums,
                                    keyOf = { it.id },
                                    titleOf = { it.title },
                                    subtitleOf = { it.subtitle.orEmpty() },
                                    seedOf = { it.id },
                                    onOpen = onOpenCollection,
                                    testTag = PulseTestTags.SHELF_CARD,
                                    scrollY = scrollYDp,
                                    visible = "fa-$batchIndex" in visibleKeys.value,
                                    reduceMotion = reduceMotion,
                                    dataSaver = dataSaver,
                                )
                            }
                        }
                        FeedBatch.Retry -> Unit
                    }
                }
                item(key = "feed-footer") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("endless-feed-footer"),
                    ) {
                        HomeFeedFooter(state = feedState, onRetry = onRetryFeed ?: {})
                    }
                }
            } else if (data.endlessFeed.isNotEmpty()) {
                item(key = "feed-header") {
                    SectionRuleLabel(
                        text = "THE ENDLESS EDITION",
                        modifier = Modifier.testTag(PulseTestTags.ENDLESS_FEED_SONGS),
                    )
                }
                itemsIndexed(
                    items = data.endlessFeed,
                    key = { index, track -> "feed-${index}-${track.id}" },
                ) { index, track ->
                    Box(modifier = Modifier.testTag(PulseTestTags.ENDLESS_FEED_SONG)) {
                        TrackRow(
                            track = track,
                            index = index,
                            onPress = { onPlay(data.endlessFeed, index) },
                        )
                    }
                }
                item(key = "feed-end") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(PulseTestTags.ENDLESS_FEED_END)
                            .padding(vertical = 22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        MonoText(
                            text = HomeSpec.END_LINE,
                            size = 10.sp,
                            color = PulseColors.ink40,
                            letterSpacing = 1.6.sp,
                        )
                    }
                }
            }
            if (data.endlessFeed.isEmpty() && data.dailyMixes.isEmpty() &&
                data.trending.isEmpty() && data.charts.isEmpty() && data.weeklyCrate == null &&
                data.onTheRise.isEmpty() && data.because.isEmpty()
            ) {
                item(key = "empty") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 36.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "Your front page, your music",
                            color = PulseColors.ink,
                            style = PulseTypeStyles.title.copy(fontSize = 18.sp),
                        )
                        MonoText(
                            text = "Search for something you love — TSF learns your taste and builds mixes, radios and recommendations just for you.",
                            size = 10.5.sp,
                            color = PulseColors.ink60,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        Spacer(Modifier.height(14.dp))
                        Brutal(
                            onClick = onOpenSearch,
                            shadow = 3.dp,
                            modifier = Modifier.border(2.dp, PulseColors.ink).background(PulseColors.acid),
                        ) {
                            MonoText(
                                text = "SEARCH THE STACKS",
                                size = 10.5.sp,
                                bold = true,
                                color = PulseColors.ink,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }
            item(key = "colophon") {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 190.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(Modifier.width(64.dp).height(2.dp).background(PulseColors.ink))
                    MonoText(
                        text = HomeSpec.COLOPHON,
                        size = 9.sp,
                        color = PulseColors.ink40,
                        letterSpacing = 1.4.sp,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
            }
        }
    }
}

/**
 * One AI shelf anchor. The four anchors render whichever present shelf the
 * resolved slot names (BAR 3), and every open reports engagement for the
 * context bandit (`noteShelfEngagement`).
 */
@Composable
private fun HomeAiShelf(
    shelfId: String,
    data: HomeData,
    onPlay: (List<Track>, Int) -> Unit,
    onOpenArtist: (String) -> Unit,
    onEngageShelf: (String) -> Unit,
    scrollY: (() -> Float)?,
    visible: Boolean,
    reduceMotion: Boolean,
    dataSaver: Boolean,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ai-shelf-$shelfId"),
    ) {
        when (shelfId) {
            "crate" -> data.weeklyCrate?.let { crate ->
                WeeklyCrateShelf(
                    crate = crate,
                    onPlay = { tracks, index ->
                        onEngageShelf("crate")
                        onPlay(tracks, index)
                    },
                    scrollY = scrollY,
                    visible = visible,
                    reduceMotion = reduceMotion,
                    dataSaver = dataSaver,
                )
            }
            "mixes" -> if (data.dailyMixes.isNotEmpty()) {
                HomeShelf(
                    kicker = "FOR YOU",
                    title = "Daily Mixes",
                    items = data.dailyMixes,
                    keyOf = { it.id },
                    titleOf = { it.title },
                    subtitleOf = { it.subtitle },
                    seedOf = { it.id },
                    onOpen = { mix ->
                        onEngageShelf("mixes")
                        onPlay(mix.tracks, 0)
                    },
                    testTag = PulseTestTags.SHELF_CARD,
                    scrollY = scrollY,
                    visible = visible,
                    reduceMotion = reduceMotion,
                    dataSaver = dataSaver,
                )
            }
            "onTheRise" -> if (data.onTheRise.size > 2) {
                HomeShelf(
                    kicker = "DISCOVERY DESK",
                    title = "On The Rise",
                    items = data.onTheRise.take(10),
                    keyOf = { it.id },
                    titleOf = { it.artist },
                    subtitleOf = { it.artist },
                    seedOf = { "rise-${it.id}" },
                    circular = true,
                    onOpen = { track ->
                        onEngageShelf("onTheRise")
                        val index = data.onTheRise.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
                        onPlay(data.onTheRise, index)
                    },
                    testTag = PulseTestTags.SHELF_CARD,
                    scrollY = scrollY,
                    visible = visible,
                    reduceMotion = reduceMotion,
                    dataSaver = dataSaver,
                )
            }
            "because" -> if (data.because.isNotEmpty()) {
                Column {
                    data.because.forEach { entry ->
                        val cards = buildList {
                            add(HomeBecauseCard(entry.artist, "Artist radio", "because-${entry.artist}"))
                            entry.seedTrack?.let { track ->
                                add(HomeBecauseCard(track.title, track.artist, "because-${track.id}"))
                            }
                        }
                        HomeShelf(
                            kicker = "FROM THE ${entry.artist.uppercase()} LEDGER",
                            title = "Because You Listened",
                            items = cards,
                            keyOf = { it.seed },
                            titleOf = { it.title },
                            subtitleOf = { it.subtitle },
                            seedOf = { it.seed },
                            onOpen = {
                                onEngageShelf("because")
                                onOpenArtist(entry.artist)
                            },
                            testTag = PulseTestTags.SHELF_CARD,
                            scrollY = scrollY,
                            visible = visible,
                            reduceMotion = reduceMotion,
                            dataSaver = dataSaver,
                        )
                    }
                }
            }
        }
    }
}

private data class HomeBecauseCard(
    val title: String,
    val subtitle: String,
    val seed: String,
)

private data class HomeTile(
    val title: String,
    val subtitle: String,
    val seed: String,
    val tone: Color,
    val glyph: String,
    val onPress: () -> Unit,
)

private fun buildHomeTiles(
    data: HomeData,
    onPlay: (List<Track>, Int) -> Unit,
    onOpenCollection: (Collection) -> Unit,
): List<HomeTile> {
    val tiles = mutableListOf<HomeTile>()
    if (data.favorites.isNotEmpty()) {
        tiles += HomeTile(
            title = "Liked Songs",
            subtitle = "${data.favorites.size} filed",
            seed = "liked-songs",
            tone = PulseColors.orange,
            glyph = "♥",
            onPress = {
                onOpenCollection(
                    Collection(
                        id = "liked",
                        title = "Liked Songs",
                        artwork = "",
                        subtitle = "Playlist",
                    ),
                )
            },
        )
    }
    data.dailyMixes.take(3).forEach { mix ->
        tiles += HomeTile(
            title = mix.title,
            subtitle = mix.subtitle,
            seed = mix.id,
            tone = PulseColors.paper2,
            glyph = "♪",
            onPress = { onPlay(mix.tracks, 0) },
        )
    }
    if (data.trending.isNotEmpty()) {
        tiles += HomeTile(
            title = "Trending Now",
            subtitle = "${data.trending.size} charting",
            seed = "trending",
            tone = PulseColors.acid,
            glyph = "↑",
            onPress = { onPlay(data.trending, 0) },
        )
    }
    data.weeklyCrate?.let { crate ->
        tiles += HomeTile(
            title = crate.title,
            subtitle = crate.subtitle,
            seed = crate.id,
            tone = PulseColors.paper2,
            glyph = "✦",
            onPress = { onPlay(crate.tracks, 0) },
        )
    }
    if (data.recents.isNotEmpty()) {
        tiles += HomeTile(
            title = "Jump Back In",
            subtitle = "${data.recents.size} recent",
            seed = "rewind",
            tone = PulseColors.paper2,
            glyph = "↺",
            onPress = { onPlay(data.recents, 0) },
        )
    }
    return tiles.take(8)
}

/** Spinner / retry row / honest end marker (`HomeScreen.tsx` FeedFooter). */
@Composable
private fun HomeFeedFooter(state: HomeFeedState, onRetry: () -> Unit) {
    when (state) {
        HomeFeedState.IDLE -> Unit
        HomeFeedState.LOADING -> Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 18.dp)
                .testTag("endless-feed-loading"),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(
                color = PulseColors.orange,
                strokeWidth = 2.dp,
                modifier = Modifier.size(22.dp),
            )
        }
        HomeFeedState.RETRY -> Box(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Brutal(
                onClick = onRetry,
                shadow = 2.dp,
                modifier = Modifier.testTag("endless-feed-retry"),
            ) {
                MonoText(
                    text = HomeSpec.FEED_RETRY_LABEL,
                    size = 10.5.sp,
                    bold = true,
                    color = PulseColors.ink60,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
        HomeFeedState.EXHAUSTED -> Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag(PulseTestTags.ENDLESS_FEED_END)
                .padding(vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            MonoText(
                text = HomeSpec.END_LINE,
                size = 10.sp,
                color = PulseColors.ink40,
                letterSpacing = 1.6.sp,
            )
        }
    }
}

@Composable
private fun HomeQuickTile(tile: HomeTile, index: Int, width: Int, onPress: () -> Unit) {
    // Numbered broadsheet tile at the exact source width.
    Brutal(
        onClick = onPress,
        shadow = 4.dp,
        modifier = Modifier.width(width.dp).border(1.5.dp, PulseColors.ink),
    ) {
        Column(modifier = Modifier.background(tile.tone)) {
            Box(
                modifier = Modifier.fillMaxWidth().height(84.dp).padding(12.dp),
                contentAlignment = Alignment.BottomStart,
            ) {
                MonoText(
                    text = (index + 1).toString().padStart(2, '0'),
                    size = 9.sp,
                    bold = true,
                    color = PulseColors.ink60,
                    modifier = Modifier.align(Alignment.TopStart),
                )
                Text(text = tile.glyph, color = PulseColors.ink, fontSize = 30.sp)
            }
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = tile.title.uppercase(),
                    color = PulseColors.ink,
                    style = PulseTypeStyles.title.copy(fontSize = 13.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                MonoText(text = tile.subtitle, size = 9.sp, color = PulseColors.ink60, maxLines = 1)
            }
        }
    }
}

@Composable
private fun HomeMasthead(
    dayWord: String,
    greeting: String,
    userName: String,
    offline: Boolean,
    onAvatar: () -> Unit,
) {
    Column(modifier = Modifier.padding(horizontal = 18.dp).padding(top = 14.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.width(6.dp).height(6.dp).background(PulseColors.orange))
                    MonoText(
                        text = "${dayWord.uppercase()} EDITION",
                        size = 9.5.sp,
                        bold = true,
                        color = PulseColors.ink60,
                        letterSpacing = 1.8.sp,
                    )
                    MonoText(
                        text = HomeSpec.EDITION_VOLUME,
                        size = 9.5.sp,
                        color = PulseColors.ink40,
                        letterSpacing = 1.8.sp,
                    )
                }
                Text(
                    text = greeting,
                    color = PulseColors.ink,
                    style = PulseTypeStyles.heroDisplay.copy(fontSize = 30.sp, lineHeight = 30.sp),
                    modifier = Modifier.padding(top = 8.dp),
                )
                OutlineText(
                    text = (userName.ifBlank { "Reader" }).uppercase(),
                    outline = 1.6.dp,
                    style = PulseTypeStyles.heroDisplay.copy(fontSize = 30.sp, lineHeight = 32.sp),
                )
            }
            Brutal(
                onClick = onAvatar,
                shadow = 3.dp,
                onInk = true,
                modifier = Modifier
                    .size(46.dp)
                    .background(PulseColors.ink)
                    .testTag(PulseTestTags.HOME_AVATAR),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = (userName.ifBlank { "Reader" }).take(1).uppercase(),
                        color = PulseColors.onInk,
                        style = PulseTypeStyles.headline.copy(fontSize = 18.sp),
                    )
                }
            }
        }
        if (offline) {
            Row(
                modifier = Modifier.padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(8.dp).background(PulseColors.orange))
                MonoText(text = "OFFLINE — PULL TO RETRY", size = 9.5.sp, bold = true, color = PulseColors.ink60)
            }
        }
    }
}

@Composable
private fun WeeklyCrateShelf(
    crate: WeeklyCrate,
    onPlay: (List<Track>, Int) -> Unit,
    scrollY: (() -> Float)?,
    visible: Boolean,
    reduceMotion: Boolean,
    dataSaver: Boolean,
) {
    HomeShelf(
        kicker = "THE WEEKLY CRATE · ${crate.weekKey}",
        title = crate.title,
        items = crate.tracks.take(10),
        keyOf = { it.id },
        titleOf = { it.title },
        subtitleOf = { it.artist },
        seedOf = { it.id },
        onOpen = { track -> onPlay(crate.tracks, crate.tracks.indexOfFirst { it.id == track.id }.coerceAtLeast(0)) },
        testTag = PulseTestTags.SHELF_CARD,
        scrollY = scrollY,
        visible = visible,
        reduceMotion = reduceMotion,
        dataSaver = dataSaver,
    )
}

@Composable
private fun <T> HomeShelf(
    kicker: String?,
    title: String,
    items: List<T>,
    keyOf: (T) -> String,
    titleOf: (T) -> String,
    subtitleOf: (T) -> String,
    seedOf: (T) -> String,
    onOpen: (T) -> Unit,
    circular: Boolean = false,
    testTag: String? = null,
    scrollY: (() -> Float)? = null,
    visible: Boolean = false,
    reduceMotion: Boolean = false,
    dataSaver: Boolean = false,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp)) {
        Column(modifier = Modifier.padding(horizontal = 18.dp)) {
            if (kicker != null) {
                Kicker(text = kicker)
            }
            Text(
                text = title,
                color = PulseColors.ink,
                style = PulseTypeStyles.headline.copy(fontSize = 21.sp),
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items.forEachIndexed { index, item ->
                Brutal(
                    onClick = { onOpen(item) },
                    shadow = 4.dp,
                    modifier = Modifier
                        .width(150.dp)
                        .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
                ) {
                    Column(modifier = Modifier.background(PulseColors.paper)) {
                        Box {
                            if (scrollY != null) {
                                ParallaxArtwork(
                                    seed = seedOf(item),
                                    size = 150.dp,
                                    label = titleOf(item),
                                    circular = circular,
                                    bordered = false,
                                    scrollYDp = scrollY,
                                    visible = visible,
                                    reduceMotion = reduceMotion,
                                    dataSaver = dataSaver,
                                )
                            } else {
                                ArtworkTile(
                                    seed = seedOf(item),
                                    size = 150.dp,
                                    circular = circular,
                                    bordered = false,
                                    label = titleOf(item),
                                )
                            }
                            MonoText(
                                text = (index + 1).toString().padStart(2, '0'),
                                size = 9.sp,
                                bold = true,
                                color = PulseColors.ink,
                                modifier = Modifier
                                    .padding(7.dp)
                                    .background(PulseColors.acid)
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                        }
                        Column(modifier = Modifier.padding(9.dp)) {
                            Text(
                                text = titleOf(item).uppercase(),
                                color = PulseColors.ink,
                                style = PulseTypeStyles.title.copy(fontSize = 12.sp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            MonoText(
                                text = subtitleOf(item),
                                size = 9.sp,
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
