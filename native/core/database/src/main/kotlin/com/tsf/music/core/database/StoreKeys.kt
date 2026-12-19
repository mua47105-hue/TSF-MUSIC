package com.tsf.music.core.database

/**
 * E4 — verbatim `tsf.*` DataStore/AsyncStorage key literals and caps from
 * `src/storage/store.ts` (TSF Music v5.3.0). These are persisted identifiers:
 * a single-character drift silently loses the user's library.
 */
object StoreKeys {
    const val FAVORITES = "tsf.favorites.v1"
    const val RECENTS = "tsf.recents.v1"
    const val RECENT_SEARCHES = "tsf.recentSearches.v1"
    const val DOWNLOADS = "tsf.downloads.v1"
    const val CHARTS_CACHE = "tsf.chartsCache.v1"
    const val HOME_FEED_CACHE = "tsf.homeFeedCache.v1"
    const val PLAYLISTS = "tsf.playlists.v1"
    const val PLAY_COUNTS = "tsf.playCounts.v1"
    const val DAILY_MIXES = "tsf.dailyMixes.v1"
    const val WEEKLY_CRATE = "tsf.weeklyCrate.v1"
    const val AUTOPLAY = "tsf.autoplay.v1"
    const val SMART_SHUFFLE = "tsf.smartShuffle.v1"
    const val DATA_SAVER = "tsf.dataSaver.v1"
    const val REDUCED_HAPTICS = "tsf.reducedHaptics.v1"
    const val HAPTIC_GENRE_MODE = "tsf.hapticGenreMode.v1"
    const val SMART_VOLUME = "tsf.smartVolume.v1"
    const val CROSSFADE = "tsf.crossfade.v1"
    const val PLAYBACK_RATE = "tsf.playbackRate.v1"
    const val META_OVERRIDES = "tsf.metaOverrides.v1"

    /** E12/F10 — What's New dialog (src/components/WhatsNewDialog.tsx:19-20). */
    const val WHATS_NEW_SEEN = "tsf.whatsNew.v5_3_0"
    const val WHATS_NEW_DISMISSED = "tsf.whatsNewDismissed"

    const val FAVORITES_CAP = 500
    const val RECENTS_CAP = 50
    const val RECENT_SEARCHES_CAP = 12
    const val PLAY_COUNTS_CAP = 300
    const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L

    const val ALL_KEYS = "all" // internal sentinel, never persisted
}

/** E4 default semantics from `src/storage/store.ts` (no fabricated values). */
object StoreDefaults {
    /** `return v !== false` — autoplay is ON unless explicitly disabled. */
    fun autoplay(v: Boolean?): Boolean = v != false
    /** `smartShuffle` defaults false. */
    fun smartShuffle(v: Boolean?): Boolean = v == true
    fun dataSaver(v: Boolean?): Boolean = v == true
    fun reducedHaptics(v: Boolean?): Boolean = v == true
    /**
     * Corrupt / unknown haptic genre mode is honest 'auto'. TS truth
     * `src/storage/store.ts:433-436` accepts EXACTLY `uniform` / `off`;
     * the legacy `on` literal is invalid and must degrade to `auto`.
     */
    fun hapticGenreMode(v: String?): String = if (v == "uniform" || v == "off") v else "auto"
    /** `null ⇒ true` for smart volume. */
    fun smartVolume(v: Boolean?): Boolean = v != false
    /** `null ⇒ 0` crossfade seconds. */
    fun crossfade(v: Int?): Int = v ?: 0
    /** `null ⇒ 1.0` playback rate. */
    fun playbackRate(v: Double?): Double = v ?: 1.0
}
