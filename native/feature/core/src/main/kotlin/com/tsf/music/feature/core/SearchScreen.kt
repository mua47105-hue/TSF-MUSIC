package com.tsf.music.feature.core

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tsf.music.core.designsystem.Brutal
import com.tsf.music.core.designsystem.CssColor
import com.tsf.music.core.designsystem.MonoText
import com.tsf.music.core.designsystem.OutlineText
import com.tsf.music.core.designsystem.PulseColors
import com.tsf.music.core.designsystem.PulseFonts
import com.tsf.music.core.designsystem.PulseTokens
import com.tsf.music.core.designsystem.PulseTypeStyles
import com.tsf.music.core.model.Collection
import com.tsf.music.core.model.RescueRung
import com.tsf.music.core.model.Track
import kotlinx.coroutines.delay
import kotlin.math.floor
import kotlin.math.max

/** One personal note search hit (FTS snippet + optional track id). */
data class NoteHit(
    val id: String,
    val text: String,
    val trackId: String? = null,
)

/**
 * The Index — PULSE search (F18).
 *
 * Uncontrolled field with a stable state holder, 120ms suggestions and
 * 700ms search debounce, source toggle, 18-category adaptive browse grid
 * (aspect 1.45, capped at 3 columns), verified top result, honest zero
 * state with did-you-mean + YouTube/vibe actions, notes hits, and the
 * 480px bottom probe contract exposed in SearchSpec.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    modifier: Modifier = Modifier,
    initialQuery: String = "",
    results: List<Track> = emptyList(),
    meta: SearchMeta = SearchMeta(),
    recents: List<String> = emptyList(),
    recentSearches: List<String> = emptyList(),
    noteHits: List<NoteHit> = emptyList(),
    charts: List<Collection> = emptyList(),
    initialSource: SearchSource = SearchSource.CATALOG,
    initialVibe: Boolean = false,
    /** #116 parsed-intent chips (moods ≤2, language ≤1, shortcut label). */
    vibeChips: List<String> = emptyList(),
    loading: Boolean = false,
    dataSaver: Boolean = false,
    onQuerySubmit: (query: String, source: SearchSource, page: Int, vibe: Boolean) -> Unit = { _, _, _, _ -> },
    onQueryChange: (query: String, source: SearchSource, vibe: Boolean) -> Unit = { _, _, _ -> },
    onVibeModeChange: (Boolean) -> Unit = {},
    onLoadMore: () -> Unit = {},
    onPlay: (List<Track>, Int) -> Unit = { _, _ -> },
    onOpenCollection: (Collection) -> Unit = {},
    onClearRecents: () -> Unit = {},
    onOpenWire: () -> Unit = {},
) {
    var query by remember { mutableStateOf(initialQuery) }
    var source by remember { mutableStateOf(initialSource) }
    var vibeMode by remember { mutableStateOf(initialVibe) }
    var suggestionsReady by remember { mutableStateOf(false) }
    // Direct submits (Enter, toggle, suggestion tap) already fire onQuerySubmit;
    // guard the debounce effect so it does not repeat the same request 700 ms later.
    val pendingDirectSubmit = remember { arrayOfNulls<Triple<String, SearchSource, Boolean>>(1) }

    val suggestions = remember(query, recents, recentSearches) {
        SearchSpec.suggestionRows(query, (recents + recentSearches).distinct())
    }
    val didYouMean = remember(query, recents, recentSearches, vibeMode) {
        if (vibeMode) emptyList() else SearchSpec.didYouMean(query, (recents + recentSearches).distinct())
    }

    // Uncontrolled field debounce: suggestions after 120ms in keyword mode,
    // search after 700ms. VIBE mode suppresses the keyword typeahead.
    LaunchedEffect(query, source, vibeMode) {
        val q = query.trim()
        val direct = pendingDirectSubmit[0]
        pendingDirectSubmit[0] = null
        if (q.isEmpty()) {
            suggestionsReady = false
            return@LaunchedEffect
        }
        if (direct != null && direct.first == q && direct.second == source && direct.third == vibeMode) {
            suggestionsReady = false
            return@LaunchedEffect
        }
        suggestionsReady = false
        if (!vibeMode) {
            delay(SearchSpec.SUGGEST_DEBOUNCE_MS)
            suggestionsReady = true
            delay(SearchSpec.DEBOUNCE_MS - SearchSpec.SUGGEST_DEBOUNCE_MS)
        } else {
            delay(SearchSpec.DEBOUNCE_MS)
        }
        // Enter/toggle while this debounce was in flight must not re-fire the same query.
        val lateDirect = pendingDirectSubmit[0]
        pendingDirectSubmit[0] = null
        if (lateDirect != null && lateDirect.first == q && lateDirect.second == source && lateDirect.third == vibeMode) {
            return@LaunchedEffect
        }
        onQuerySubmit(q, source, 1, vibeMode)
    }

    fun submit(
        text: String,
        nextSource: SearchSource = source,
        nextVibe: Boolean = vibeMode,
    ) {
        val q = text.trim()
        source = nextSource
        vibeMode = nextVibe
        onVibeModeChange(nextVibe)
        if (q.isNotEmpty()) {
            pendingDirectSubmit[0] = Triple(q, nextSource, nextVibe)
            onQueryChange(q, nextSource, nextVibe)
            onQuerySubmit(q, nextSource, 1, nextVibe)
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize().background(PulseColors.paper)) {
        val winWidth = maxWidth.value.toDouble()
        val showBrowse = SearchSpec.shouldShowBrowse(query)
        LazyColumn(modifier = Modifier.fillMaxSize().testTag("search-list")) {
            item(key = "search-head") {
                Column(modifier = Modifier.padding(horizontal = 18.dp).padding(top = 14.dp)) {
                    OutlineText(
                        text = "The Index",
                        outline = 1.5.dp,
                        style = PulseTypeStyles.heroDisplay.copy(fontSize = 32.sp, lineHeight = 34.sp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(false to "KEYWORD", true to "VIBE").forEach { (isVibe, label) ->
                            val active = vibeMode == isVibe
                            Brutal(
                                onClick = {
                                    if (!active) {
                                        vibeMode = isVibe
                                        onVibeModeChange(isVibe)
                                        if (query.trim().isNotEmpty()) {
                                            submit(query, source, isVibe)
                                        }
                                    }
                                },
                                shadow = 2.dp,
                                haptic = !active,
                                modifier = Modifier
                                    .border(1.5.dp, PulseColors.ink)
                                    .background(if (active) PulseColors.acid else PulseColors.paper),
                            ) {
                                MonoText(
                                    text = label,
                                    size = 10.5.sp,
                                    bold = true,
                                    color = if (active) PulseColors.ink else PulseColors.ink60,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    letterSpacing = 0.8.sp,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.5.dp, PulseColors.ink)
                            .background(PulseColors.paper2)
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MonoText("⌕", size = 16.sp, bold = true, color = PulseColors.ink60)
                        BasicTextField(
                            value = query,
                            onValueChange = {
                                query = it
                                onQueryChange(it, source, vibeMode)
                            },
                            singleLine = true,
                            textStyle = TextStyle(
                                fontFamily = PulseFonts.archivo,
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                                color = PulseColors.ink,
                            ),
                            cursorBrush = SolidColor(PulseColors.orange),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { submit(query) }),
                            modifier = Modifier.weight(1f).testTag(PulseTestTags.SEARCH_INPUT),
                            decorationBox = { inner ->
                                Box(contentAlignment = Alignment.CenterStart) {
                                    if (query.isEmpty()) {
                                        MonoText(
                                            text = if (vibeMode) "DESCRIBE A VIBE — “RAINY 2AM DRIVE”"
                                            else "TYPE A SONG, ARTIST, OR A LINE YOU REMEMBER",
                                            size = 9.sp,
                                            color = PulseColors.ink40,
                                            maxLines = 1,
                                            letterSpacing = 0.5.sp,
                                        )
                                    }
                                    inner()
                                }
                            },
                        )
                        if (query.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .testTag(PulseTestTags.SEARCH_CLEAR)
                                    .clickable {
                                        query = ""
                                        suggestionsReady = false
                                        onQueryChange("", source, vibeMode)
                                        onQuerySubmit("", source, 1, vibeMode)
                                    }
                                    .padding(4.dp),
                            ) {
                                MonoText("✕", size = 12.sp, bold = true, color = PulseColors.ink60)
                            }
                        }
                    }
                    if (!showBrowse && vibeChips.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        FlowRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(PulseTestTags.SEARCH_VIBE_CHIPS),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            vibeChips.forEach { chip ->
                                Box(
                                    modifier = Modifier
                                        .testTag(PulseTestTags.SEARCH_VIBE_CHIP)
                                        .border(1.5.dp, PulseColors.ink)
                                        .background(PulseColors.paper)
                                        .padding(horizontal = 9.dp, vertical = 4.dp),
                                ) {
                                    MonoText(
                                        text = chip.uppercase(),
                                        size = 9.5.sp,
                                        bold = true,
                                        color = PulseColors.ink,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                    if (!showBrowse) {
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SearchSource.entries.forEach { option ->
                                val active = source == option
                                Brutal(
                                    onClick = {
                                        if (!active) submit(query, option)
                                    },
                                    shadow = 2.dp,
                                    haptic = !active,
                                    modifier = Modifier
                                        .testTag(PulseTestTags.sourceToggle(option.key))
                                        .border(1.5.dp, PulseColors.ink)
                                        .background(if (active) PulseColors.acid else PulseColors.paper),
                                ) {
                                    MonoText(
                                        text = option.label,
                                        size = 10.sp,
                                        bold = true,
                                        color = if (active) PulseColors.ink else PulseColors.ink60,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (showBrowse) {
                if (recentSearches.isNotEmpty()) {
                    item(key = "recent-searches") {
                        Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                MonoText(
                                    text = "RECENT SEARCHES",
                                    size = 9.5.sp,
                                    bold = true,
                                    color = PulseColors.ink60,
                                    letterSpacing = 2.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                MonoText(
                                    text = "CLEAR",
                                    size = 9.sp,
                                    bold = true,
                                    color = PulseColors.orangeDeep,
                                    modifier = Modifier.clickable(onClick = onClearRecents).padding(4.dp),
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                recentSearches.take(6).forEach { recent ->
                                    Brutal(
                                        onClick = {
                                            query = recent
                                            submit(recent)
                                        },
                                        shadow = 2.dp,
                                        modifier = Modifier.border(1.5.dp, PulseColors.ink).background(PulseColors.paper),
                                    ) {
                                        MonoText(
                                            text = recent,
                                            size = 10.sp,
                                            bold = true,
                                            color = PulseColors.ink60,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                item(key = "browse-label") {
                    Column(modifier = Modifier.padding(horizontal = 18.dp).padding(top = 8.dp)) {
                        MonoText(
                            text = "BROWSE THE STACKS",
                            size = 9.5.sp,
                            bold = true,
                            color = PulseColors.ink60,
                            letterSpacing = 2.2.sp,
                        )
                        Spacer(Modifier.height(6.dp))
                        Box(Modifier.fillMaxWidth().height(2.dp).background(PulseColors.ink))
                    }
                }
                item(key = "genre-grid") {
                    val cols = SearchSpec.browseColumns(winWidth)
                    val gap = 10f
                    val cellWidth = max(60f, ((winWidth - 36.0 - gap * (cols - 1)) / cols).toFloat())
                    val cellHeight = cellWidth / SearchSpec.BROWSE_TILE_ASPECT
                    Column(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SearchSpec.GENRES.withIndex().chunked(cols).forEach { rowItems ->
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                rowItems.forEach { indexed ->
                                    val genre = indexed.value
                                    val pair = PulseTokens.genreGradient(indexed.index)
                                    val bg = CssColor.parse(pair.first)
                                    val fg = CssColor.parse(pair.second)
                                    Brutal(
                                        onClick = {
                                            query = genre.query
                                            submit(genre.query)
                                        },
                                        shadow = 3.dp,
                                        modifier = Modifier
                                            .width(cellWidth.dp)
                                            .height(cellHeight.dp)
                                            .testTag(PulseTestTags.STACK_CHIP)
                                            .border(1.5.dp, PulseColors.ink),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .background(bg)
                                                .padding(10.dp),
                                        ) {
                                            MonoText(
                                                text = (indexed.index + 1).toString().padStart(2, '0'),
                                                size = 8.5.sp,
                                                color = fg,
                                                modifier = Modifier.align(Alignment.TopStart),
                                            )
                                            Text(
                                                text = genre.label.uppercase(),
                                                color = fg,
                                                fontFamily = PulseFonts.display,
                                                fontSize = (cellWidth * 0.14f).coerceIn(11f, 19f).sp,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.align(Alignment.BottomStart),
                                            )
                                        }
                                    }
                                }
                                // Keep ragged final row cells aligned to the grid.
                                repeat(cols - rowItems.size) {
                                    Spacer(Modifier.width(cellWidth.dp))
                                }
                            }
                        }
                    }
                }
                if (charts.isNotEmpty()) {
                    item(key = "charts") {
                        Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                            MonoText(
                                text = "THE COUNTING HOUSE",
                                size = 9.5.sp,
                                bold = true,
                                color = PulseColors.ink60,
                                letterSpacing = 2.2.sp,
                            )
                            Spacer(Modifier.height(8.dp))
                            charts.take(6).forEachIndexed { index, chart ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 8.dp)
                                        .border(1.5.dp, PulseColors.ink)
                                        .background(PulseColors.paper2)
                                        .testTag(PulseTestTags.CHART_CHIP)
                                        .clickable { onOpenCollection(chart) }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MonoText(
                                        text = (index + 1).toString().padStart(2, '0'),
                                        size = 9.sp,
                                        bold = true,
                                        color = PulseColors.orangeDeep,
                                    )
                                    MonoText(
                                        text = chart.title,
                                        size = 10.5.sp,
                                        bold = true,
                                        color = PulseColors.ink,
                                        maxLines = 1,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
                item(key = "wire-banner") {
                    Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                        Brutal(
                            onClick = onOpenWire,
                            shadow = 3.dp,
                            modifier = Modifier.fillMaxWidth().border(1.5.dp, PulseColors.ink).background(PulseColors.acid),
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "MINDBEAT WIRE",
                                        color = PulseColors.ink,
                                        style = PulseTypeStyles.title.copy(fontSize = 15.sp),
                                    )
                                    MonoText(
                                        text = "TYPE A VIBE · GET 25 SONGS",
                                        size = 9.sp,
                                        color = PulseColors.ink60,
                                    )
                                }
                                Text("→", color = PulseColors.ink, fontSize = 18.sp)
                            }
                        }
                        MonoText(
                            text = if (dataSaver) "TSF MUSIC · THE INDEX · DATA SAVER ON"
                            else "TSF MUSIC · THE INDEX · 320 KBPS ALWAYS",
                            size = 9.sp,
                            color = PulseColors.ink40,
                            letterSpacing = 1.4.sp,
                            modifier = Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 170.dp),
                        )
                    }
                }
            } else {
                // Typeahead rail (120ms) — top-query row + matching recents.
                // VIBE mode suppresses the keyword typeahead (TS SearchScreen.tsx:268).
                if (!vibeMode && suggestionsReady) {
                    item(key = "suggest-rail") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 8.dp)
                                .testTag(PulseTestTags.SEARCH_SUGGEST_RAIL),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(PulseTestTags.SEARCH_SUGGEST_TOPQUERY)
                                    .clickable { submit(query) }
                                    .padding(vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                MonoText("⌕", size = 13.sp, bold = true, color = PulseColors.orangeDeep)
                                MonoText(
                                    text = "SEARCH FOR “${query.trim()}”",
                                    size = 10.sp,
                                    bold = true,
                                    color = PulseColors.ink,
                                    maxLines = 1,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            suggestions.forEach { suggestion ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag(PulseTestTags.SEARCH_SUGGEST_ROW)
                                        .clickable {
                                            query = suggestion
                                            submit(suggestion)
                                        }
                                        .padding(vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MonoText("↺", size = 11.sp, color = PulseColors.ink40)
                                    Text(
                                        text = suggestion,
                                        color = PulseColors.ink,
                                        style = PulseTypeStyles.body,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                if (noteHits.isNotEmpty()) {
                    item(key = "notes") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 8.dp)
                                .testTag("your-notes-section"),
                        ) {
                            MonoText(
                                text = "YOUR NOTES",
                                size = 9.5.sp,
                                bold = true,
                                color = PulseColors.ink60,
                                letterSpacing = 2.sp,
                            )
                            noteHits.forEach { hit ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp)
                                        .testTag(PulseTestTags.NOTE_HIT_ROW)
                                        .border(1.5.dp, PulseColors.ink)
                                        .background(PulseColors.paper2)
                                        .padding(10.dp),
                                ) {
                                    MonoText(text = hit.text, size = 9.5.sp, color = PulseColors.ink, maxLines = 3)
                                }
                            }
                        }
                    }
                }

                if (loading && results.isEmpty()) {
                    item(key = "searching") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 42.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            MonoText(
                                text = "SEARCHING THE STACKS…",
                                size = 10.sp,
                                bold = true,
                                color = PulseColors.ink60,
                                letterSpacing = 2.sp,
                            )
                        }
                    }
                } else if (results.isEmpty() && query.trim().isNotEmpty()) {
                    item(key = "zero") {
                        Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 26.dp)) {
                            if (meta.ytUnavailable) {
                                MonoText(
                                    text = "YOUTUBE IS COOLING DOWN AFTER FAILURES — TRY CATALOG",
                                    size = 9.sp,
                                    bold = true,
                                    color = PulseColors.orangeDeep,
                                    modifier = Modifier.padding(bottom = 8.dp),
                                )
                            }
                            if (meta.degraded) {
                                MonoText(
                                    text = "FULL STREAMS UNAVAILABLE — SOME RESULTS ARE 30S PREVIEWS",
                                    size = 9.sp,
                                    bold = true,
                                    color = PulseColors.orangeDeep,
                                    modifier = Modifier.padding(bottom = 8.dp),
                                )
                            }
                            meta.endNote?.takeIf { it.isNotBlank() }?.let { note ->
                                MonoText(
                                    text = note,
                                    size = 9.5.sp,
                                    bold = true,
                                    color = PulseColors.ink60,
                                    letterSpacing = 1.4.sp,
                                    modifier = Modifier
                                        .padding(bottom = 10.dp)
                                        .testTag(PulseTestTags.SEARCH_END_NOTE),
                                )
                            }
                            Text(
                                text = "NOT IN THE STACKS",
                                color = PulseColors.ink,
                                style = PulseTypeStyles.headline.copy(fontSize = 22.sp),
                            )
                            if (didYouMean.isNotEmpty()) {
                                MonoText(
                                    text = "DID YOU MEAN",
                                    size = 9.5.sp,
                                    bold = true,
                                    color = PulseColors.ink60,
                                    letterSpacing = 2.sp,
                                    modifier = Modifier.padding(top = 12.dp),
                                )
                                Row(
                                    modifier = Modifier.padding(top = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    didYouMean.forEach { suggestion ->
                                        Brutal(
                                            onClick = {
                                                query = suggestion
                                                submit(suggestion)
                                            },
                                            shadow = 2.dp,
                                            modifier = Modifier.border(1.5.dp, PulseColors.ink).background(PulseColors.paper2),
                                        ) {
                                            MonoText(
                                                text = suggestion,
                                                size = 10.sp,
                                                bold = true,
                                                color = PulseColors.ink,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                            )
                                        }
                                    }
                                }
                            } else if (meta.endNote.isNullOrBlank()) {
                                MonoText(
                                    text = "Nothing verified matches that query. MINDBEAT filed it — results may land as the catalog updates.",
                                    size = 10.5.sp,
                                    color = PulseColors.ink60,
                                    modifier = Modifier.padding(top = 10.dp),
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .padding(top = 18.dp)
                                    .testTag(PulseTestTags.SEARCH_ZERO_ACTIONS),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                if (source == SearchSource.CATALOG) {
                                    Brutal(
                                        onClick = {
                                            source = SearchSource.YOUTUBE
                                            submit(query, SearchSource.YOUTUBE)
                                        },
                                        shadow = 2.dp,
                                        modifier = Modifier.border(1.5.dp, PulseColors.ink).background(PulseColors.paper),
                                    ) {
                                        MonoText(
                                            text = SearchSpec.TRY_YOUTUBE,
                                            size = 10.sp,
                                            bold = true,
                                            color = PulseColors.ink,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                        )
                                    }
                                }
                                Brutal(
                                    onClick = onOpenWire,
                                    shadow = 2.dp,
                                    modifier = Modifier.border(1.5.dp, PulseColors.ink).background(PulseColors.acid),
                                ) {
                                    MonoText(
                                        text = SearchSpec.FILE_THE_VIBE,
                                        size = 10.sp,
                                        bold = true,
                                        color = PulseColors.ink,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                    )
                                }
                            }
                        }
                    }
                } else if (results.isNotEmpty()) {
                    val top = results.first()
                    val rest = results.drop(1)
                    item(key = "meta") {
                        Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                            if (meta.sigState == "partial") {
                                MonoText(
                                    text = "SONGS MATCHING “${query.trim().uppercase()}”",
                                    size = 10.sp,
                                    bold = true,
                                    color = PulseColors.ink,
                                    letterSpacing = 0.8.sp,
                                    modifier = Modifier.padding(bottom = 2.dp),
                                )
                                MonoText(
                                    text = "The artist version isn't available on JioSaavn right now",
                                    size = 9.5.sp,
                                    color = PulseColors.ink60,
                                    modifier = Modifier.padding(bottom = 6.dp),
                                )
                            }
                            if (meta.sigState == "rescued") {
                                val rescueNote = when (top.rescueRung) {
                                    RescueRung.YOUTUBE -> "FOUND ON YOUTUBE · FULL SONG, AD-FREE"
                                    RescueRung.ITUNES -> "FOUND VIA APPLE MUSIC · 30S PREVIEW"
                                    RescueRung.VARIANT -> "FOUND UNDER A DIFFERENT SPELLING"
                                    RescueRung.ALBUM -> "FOUND VIA ITS ALBUM · FULL SONG"
                                    null -> "FOUND VIA RESCUE LADDER"
                                }
                                MonoText(
                                    text = rescueNote,
                                    size = 9.sp,
                                    bold = true,
                                    color = PulseColors.ink,
                                    modifier = Modifier
                                        .padding(bottom = 6.dp)
                                        .background(PulseColors.acid)
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                )
                            }
                            if (meta.sigState == "zero") {
                                MonoText(
                                    text = "NOTHING VERIFIED HERE — TRY THE YOUTUBE TAB",
                                    size = 9.sp,
                                    bold = true,
                                    color = PulseColors.ink60,
                                    modifier = Modifier.padding(bottom = 6.dp),
                                )
                            }
                            if (meta.ytUnavailable) {
                                MonoText(
                                    text = "YOUTUBE IS COOLING DOWN AFTER FAILURES — TRY CATALOG",
                                    size = 9.sp,
                                    bold = true,
                                    color = PulseColors.orangeDeep,
                                    modifier = Modifier.padding(bottom = 6.dp),
                                )
                            }
                            if (meta.degraded) {
                                MonoText(
                                    text = "FULL STREAMS UNAVAILABLE — SOME RESULTS ARE 30S PREVIEWS",
                                    size = 9.sp,
                                    bold = true,
                                    color = PulseColors.orangeDeep,
                                    modifier = Modifier.padding(bottom = 6.dp),
                                )
                            }
                            meta.relaxedQuery?.takeIf { it.isNotBlank() }?.let { relaxed ->
                                MonoText(
                                    text = "SHOWING RESULTS FOR “${relaxed.uppercase()}”",
                                    size = 9.sp,
                                    bold = true,
                                    color = PulseColors.ink60,
                                    modifier = Modifier.padding(bottom = 6.dp),
                                )
                            }
                            meta.correctedTo?.let { corrected ->
                                if (source == SearchSource.YOUTUBE) {
                                    MonoText(
                                        text = "SHOWING RESULTS FOR “${corrected.uppercase()}”",
                                        size = 9.sp,
                                        bold = true,
                                        color = PulseColors.ink60,
                                        modifier = Modifier.padding(bottom = 6.dp),
                                    )
                                } else if (!corrected.equals(query.trim(), ignoreCase = true)) {
                                    MonoText(
                                        text = "DID YOU MEAN “${corrected.uppercase()}”? TAP TO SEARCH",
                                        size = 9.5.sp,
                                        bold = true,
                                        color = PulseColors.orangeDeep,
                                        modifier = Modifier
                                            .clickable {
                                                query = corrected
                                                submit(corrected)
                                            }
                                            .padding(bottom = 6.dp),
                                    )
                                }
                            }
                            val count = if (meta.verifiedCount > 0) meta.verifiedCount else results.size
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                MonoText(
                                    text = SearchSpec.verifiedLabel(count),
                                    size = 10.sp,
                                    bold = true,
                                    color = PulseColors.acid,
                                    modifier = Modifier.background(PulseColors.ink).padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                                MonoText(
                                    text = " FOR “${query.trim().uppercase()}”",
                                    size = 10.sp,
                                    color = PulseColors.ink60,
                                )
                            }
                        }
                    }
                    item(key = "top-result") {
                        Brutal(
                            onClick = { onPlay(results, 0) },
                            shadow = 4.dp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 8.dp)
                                .testTag(PulseTestTags.SEARCH_TOP_RESULT)
                                .border(2.dp, PulseColors.ink)
                                .background(PulseColors.paper2),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                ArtworkTile(seed = top.id, size = 92.dp, label = top.title)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = top.title.uppercase(),
                                        color = PulseColors.ink,
                                        style = PulseTypeStyles.title.copy(fontSize = 16.sp),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    MonoText(
                                        text = top.artist,
                                        size = 9.5.sp,
                                        color = PulseColors.ink60,
                                        maxLines = 1,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                    val matchedLine = top.matchedLine
                                    if (top.lyricMatch && !matchedLine.isNullOrBlank()) {
                                        MonoText(
                                            text = "LYRIC MATCH · “${matchedLine.uppercase()}”",
                                            size = 8.5.sp,
                                            bold = true,
                                            color = PulseColors.ink,
                                            maxLines = 1,
                                            modifier = Modifier
                                                .padding(top = 6.dp)
                                                .testTag("top-lyric-chip")
                                                .background(PulseColors.acid)
                                                .padding(horizontal = 6.dp, vertical = 3.dp),
                                        )
                                    } else {
                                        val reasonLine = top.reason ?: meta.topReason
                                        if (!reasonLine.isNullOrBlank()) {
                                            MonoText(
                                                text = reasonLine,
                                                size = 8.5.sp,
                                                bold = true,
                                                color = PulseColors.ink,
                                                maxLines = 1,
                                                modifier = Modifier
                                                    .padding(top = 6.dp)
                                                    .border(1.dp, PulseColors.ink)
                                                    .padding(horizontal = 6.dp, vertical = 3.dp),
                                            )
                                        }
                                    }
                                    meta.lyricsLine?.takeIf { it.isNotBlank() }?.let { line ->
                                        MonoText(
                                            text = line,
                                            size = 8.5.sp,
                                            color = PulseColors.ink40,
                                            maxLines = 2,
                                            modifier = Modifier.padding(top = 4.dp),
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier.size(40.dp).background(PulseColors.ink),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("▶", color = PulseColors.acid, fontSize = 15.sp)
                                }
                            }
                        }
                    }
                    if (rest.isNotEmpty()) {
                        item(key = "songs-label") {
                            SectionRuleLabel(text = "SONGS")
                        }
                        rest.forEachIndexed { index, track ->
                            item(key = "result-${track.id}-$index") {
                                TrackRow(
                                    track = track,
                                    index = index + 1,
                                    playing = false,
                                    onPress = { onPlay(results, index + 1) },
                                )
                            }
                        }
                    }
                    if (meta.partialArtists.isNotEmpty()) {
                        item(key = "partial-artists") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 8.dp)
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                meta.partialArtists.forEach { artist ->
                                    Brutal(
                                        onClick = {
                                            query = artist
                                            submit(artist)
                                        },
                                        shadow = 2.dp,
                                        modifier = Modifier.border(1.5.dp, PulseColors.ink).background(PulseColors.paper),
                                    ) {
                                        MonoText(
                                            text = artist,
                                            size = 9.5.sp,
                                            bold = true,
                                            color = PulseColors.ink,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    item(key = "results-footer") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp).padding(bottom = 150.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (meta.loadingMore) {
                                MonoText(
                                    text = "LOADING MORE…",
                                    size = 9.5.sp,
                                    bold = true,
                                    color = PulseColors.ink40,
                                    letterSpacing = 1.6.sp,
                                    modifier = Modifier.testTag(PulseTestTags.SEARCH_LOADING_MORE),
                                )
                            } else {
                                meta.endNote?.takeIf { it.isNotBlank() }?.let { note ->
                                    MonoText(
                                        text = note,
                                        size = 9.5.sp,
                                        bold = true,
                                        color = PulseColors.ink40,
                                        letterSpacing = 1.6.sp,
                                        modifier = Modifier.testTag(PulseTestTags.SEARCH_END_NOTE),
                                    )
                                }
                                if (meta.hasMore) {
                                    if (!meta.endNote.isNullOrBlank()) Spacer(Modifier.height(10.dp))
                                    Brutal(
                                        onClick = onLoadMore,
                                        shadow = 2.dp,
                                        modifier = Modifier
                                            .testTag(PulseTestTags.SEARCH_LOAD_MORE)
                                            .border(1.5.dp, PulseColors.ink)
                                            .background(PulseColors.acid),
                                    ) {
                                        MonoText(
                                            text = "LOAD MORE RESULTS",
                                            size = 9.5.sp,
                                            bold = true,
                                            color = PulseColors.ink,
                                            letterSpacing = 1.4.sp,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                        )
                                    }
                                } else if (meta.endNote.isNullOrBlank()) {
                                    MonoText(
                                        text = SearchSpec.END_OF_RESULTS,
                                        size = 9.5.sp,
                                        bold = true,
                                        color = PulseColors.ink40,
                                        letterSpacing = 1.6.sp,
                                        modifier = Modifier.testTag(PulseTestTags.SEARCH_END_NOTE),
                                    )
                                }
                            }
                        }
                    }
                } else {
                    item(key = "awaiting") {
                        MonoText(
                            text = "TYPE TO SEARCH THE INDEX",
                            size = 9.5.sp,
                            bold = true,
                            color = PulseColors.ink40,
                            letterSpacing = 1.6.sp,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 24.dp),
                        )
                    }
                }
            }
        }
    }
}
