package com.tsf.music.feature.core

import com.tsf.music.core.model.Track

/**
 * Host seam for the Index (F18) search pipeline.
 *
 * `:feature:core` owns the Compose screen and its generation/pagination
 * state; `:app` implements this interface over the real `:core:search`
 * engine (`searchMusicV2`, `verifyLyrics`, `prefetchSearch`,
 * `YtAppendController`), `:core:network` providers and the persisted store.
 */
data class PulseSearchPage(
    val tracks: List<Track> = emptyList(),
    val verifiedCount: Int = tracks.size,
    val degraded: Boolean = false,
    val correctedTo: String? = null,
    val partialArtists: List<String> = emptyList(),
    val sigState: String? = null,
    val probes: List<String> = emptyList(),
    val topReason: String? = null,
    val relaxedQuery: String? = null,
    val hasMore: Boolean = false,
    val endNote: String? = null,
    val ytUnavailable: Boolean = false,
    /** Raw provider rows received before client-side filtering (page-2 stop rule). */
    val receivedCount: Int = tracks.size,
)

/** Post-paint LRCLIB verification: matched track id -> matched lyric line. */
fun interface PulseLyricsVerifier {
    suspend fun verify(tracks: List<Track>): Map<String, String>
}

data class PulseSearchResponse(
    val page: PulseSearchPage,
    val verifyLyrics: PulseLyricsVerifier? = null,
)

/**
 * #116 — VIBE mode (§9.8 / C43) outcome: intent-ranked tracks plus the
 * parsed-intent chips TS renders above results (moods ≤2, language ≤1,
 * shortcut label).
 */
data class PulseVibePage(
    val tracks: List<Track> = emptyList(),
    val chips: List<String> = emptyList(),
)

interface PulseSearchBackend {
    /**
     * One search page. Page 1 runs the full V2 pipeline; page 2+ walks the
     * catalog pagination / YouTube continuation. [onEarly] may paint
     * progressive rows before the final outcome settles.
     */
    suspend fun search(
        query: String,
        source: SearchSource,
        page: Int,
        onEarly: (PulseSearchPage) -> Unit = {},
    ): PulseSearchResponse

    /**
     * #116 — VIBE mode routes through the shipped `:core:mindbeat`
     * `vibeSearch` engine over a clean catalog adapter, never the keyword
     * `searchMusicV2` pipeline. Hosts without a vibe engine return an empty
     * page (no tracks, no chips) rather than fabricating intent.
     */
    suspend fun vibeSearch(query: String, limit: Int = 25): PulseVibePage = PulseVibePage()

    /** Fire-and-forget catalog prefetch from the 3rd character (learning off). */
    fun prefetch(query: String) {}

    /** Cancel a pending prefetch (clear/unmount/non-catalog source). */
    fun cancelPrefetch() {}

    /** Abort any in-flight catalog/YouTube search for the current generation. */
    fun cancelActive() {}

    suspend fun recentSearches(): List<String> = emptyList()

    suspend fun recordRecent(query: String) {}

    suspend fun clearRecents() {}

    /** Personal-note FTS hits for the query (empty below the 3-char gate). */
    suspend fun noteHits(query: String): List<NoteHit> = emptyList()

    /**
     * S5 learning (B23/C35): a result-row click reports the SEARCH_CLICK
     * event through the real MINDBEAT ledger (kill-switch gated inside
     * the facade). Fire-and-forget; never blocks playback. Hosts call this
     * ONLY from real Search result taps, with the 0-based result rank.
     */
    fun noteResultClick(track: Track, rankInResults: Int) {}

    /**
     * B23/#110: clear the current click correlation when navigating away
     * from the Index so a later playback can never join a stale query.
     */
    fun clearClickContext() {}
}
