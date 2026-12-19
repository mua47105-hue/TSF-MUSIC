package com.tsf.music.core.model

import kotlinx.serialization.Serializable

/**
 * Domain types ported from `src/types.ts` (TSF Music v5.3.0).
 *
 * Zero Android dependencies: this module is the shared vocabulary for every
 * native module (network, database, search, mindbeat, audio, features).
 */

@Serializable
enum class TrackSource(val wire: String) {
    SAAVN("saavn"),
    ITUNES("itunes"),
    YOUTUBE("youtube"),
}

@Serializable
enum class CollectionKind(val wire: String) {
    CHART("chart"),
    SEARCH("search"),
    ALBUM("album"),
    ARTIST("artist"),
}

@Serializable
enum class YtKind(val wire: String) {
    SONG("song"),
    VIDEO("video"),
    ALBUM("album"),
}

@Serializable
enum class RescueRung(val wire: String) {
    YOUTUBE("youtube"),
    ITUNES("itunes"),
    VARIANT("variant"),
    ALBUM("album"),
}

@Serializable
enum class SigState(val wire: String) {
    HIT("hit"),
    RESCUED("rescued"),
    PARTIAL("partial"),
    ZERO("zero"),
}

@Serializable
data class Track(
    /** Stable provider id. */
    val id: String,
    val title: String,
    val artist: String,
    /** Remote artwork URL (already upgraded to 500px where possible). */
    val artwork: String,
    /** Seconds — may be 0/unknown for streams until playback starts. */
    val duration: Double,
    val source: TrackSource,
    val album: String? = null,
    val albumId: String? = null,
    val artistId: String? = null,
    /** JioSaavn song id when source == SAAVN (used to refresh stream URLs). */
    val saavnId: String? = null,
    /** Provider-encrypted stream URL — decrypted lazily at play time. */
    val encryptedUrl: String? = null,
    /** iTunes 30s preview (fallback stream). */
    val previewUrl: String? = null,
    /** True when only a preview-length stream is available. */
    val previewOnly: Boolean = false,
    /** JioSaavn 320kbps availability flag — false keeps the 96k URL. */
    val has320: Boolean? = null,
    val language: String? = null,
    val genre: String? = null,
    val year: Int? = null,
    /** Attached by MINDBEAT surfaces — the truthful explanation line. */
    val reason: String? = null,
    val reasonCode: String? = null,
    /** True when this serve came from an exploration slot. */
    val exploration: Boolean = false,
    val artistsFull: List<String>? = null,
    val featuredArtists: List<String>? = null,
    val hasLyrics: Boolean? = null,
    val lyricsSnippet: String? = null,
    val releaseDate: String? = null,
    val playCount: Long? = null,
    val lyricMatch: Boolean = false,
    val matchedLine: String? = null,
    val versionCount: Int? = null,
    val planKind: String? = null,
    val localUri: String? = null,
    /** Provider explicit flag (kept for search badges; filtered off home). */
    val explicit: Boolean = false,
    /** Injected by Smart Shuffle — badges the row with a sparkle. */
    val isRecommended: Boolean = false,
    val youtubeId: String? = null,
    val streamUrl: String? = null,
    val ytKind: YtKind? = null,
    /** True when the row arrived through a SIG rescue rung. */
    val rescued: Boolean = false,
    val rescueRung: RescueRung? = null,
)

/** Port of `Collection` in `src/types.ts` (collections/albums/charts/playlists). */
@Serializable
data class Collection(
    val id: String,
    val title: String,
    val artwork: String,
    val subtitle: String? = null,
    val trackCount: Int? = null,
    val kind: CollectionKind? = null,
    val query: String? = null,
)

@Serializable
data class SearchResult(
    val tracks: List<Track>,
    val degraded: Boolean,
)

@Serializable
data class Playlist(
    val id: String,
    val name: String,
    val createdAt: Long,
    val tracks: List<Track>,
    val aiGenerated: Boolean = false,
    val prompt: String? = null,
    /** Epoch ms of the pin; absent = unpinned. */
    val pinnedAt: Long? = null,
)

@Serializable
data class DailyMix(
    val id: String,
    val title: String,
    val subtitle: String,
    val artwork: String,
    val tracks: List<Track>,
)

/** THE WEEKLY CRATE — one edition per ISO week, discovery-weighted. */
@Serializable
data class WeeklyCrate(
    val id: String,
    val title: String,
    val subtitle: String,
    val artwork: String,
    val tracks: List<Track>,
    /** ISO week key ('2026-W40') — the crate's identity + rollover lock. */
    val weekKey: String,
)

@Serializable
data class PlayCountEntry(
    val track: Track,
    val count: Int,
    val lastAt: Long,
)

@Serializable
data class TopArtist(
    val artist: String,
    val plays: Int,
    val artwork: String? = null,
)

@Serializable
data class ListeningStats(
    val totalPlays: Int,
    val distinctTracks: Int,
    val topArtists: List<TopArtist>,
    val topTracks: List<PlayCountEntry>,
    val minutesEstimate: Double,
)
