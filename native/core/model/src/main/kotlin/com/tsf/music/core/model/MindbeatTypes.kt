package com.tsf.music.core.model

/**
 * MINDBEAT closed vocabularies + grade weights, ported verbatim from
 * `src/ai/core/types.ts` and `src/ai/core/constants.ts`.
 */

/** 20 event types (closed set — ledger law C1). */
enum class EventType(val wire: String) {
    SESSION_START("SESSION_START"),
    APP_BACKGROUND("APP_BACKGROUND"),
    TRACK_START("TRACK_START"),
    TRACK_HEARTBEAT("TRACK_HEARTBEAT"),
    TRACK_SKIP("TRACK_SKIP"),
    TRACK_END("TRACK_END"),
    TRACK_SEEK("TRACK_SEEK"),
    TRACK_LIKE("TRACK_LIKE"),
    TRACK_UNLIKE("TRACK_UNLIKE"),
    TRACK_DOWNLOAD("TRACK_DOWNLOAD"),
    QUEUE_ADD_MANUAL("QUEUE_ADD_MANUAL"),
    QUEUE_REMOVE("QUEUE_REMOVE"),
    REC_EXPOSURE("REC_EXPOSURE"),
    SEARCH_QUERY("SEARCH_QUERY"),
    SEARCH_CLICK("SEARCH_CLICK"),
    PLAYLIST_SAVE_AI("PLAYLIST_SAVE_AI"),
    AI_REGENERATE("AI_REGENERATE"),
    NOT_FOR_ME("NOT_FOR_ME"),
    STATION_ENDED("STATION_ENDED"),
    SINGALONG_DWELL("SINGALONG_DWELL"),
}

/** 15 enumerated source surfaces — never free-text. */
enum class SourceSurface(val wire: String) {
    USER_PLAYLIST("user_playlist"),
    USER_QUEUE("user_queue"),
    SEARCH("search"),
    CHART("chart"),
    DAILY_MIX("daily_mix"),
    WEEKLY_CRATE("weekly_crate"),
    SMART_SHUFFLE("smart_shuffle"),
    RADIO("radio"),
    DAYLIST("daylist"),
    ON_THE_RISE("on_the_rise"),
    AI_PLAYLIST("ai_playlist"),
    LIKED("liked"),
    ALBUM("album"),
    ARTIST_PAGE("artist_page"),
    HOME_FEED("home_feed"),
}

/** Listen grades (§5.2) — 10 locked values. */
enum class ListenGrade(val wire: String) {
    INSTANT_REJECT("INSTANT_REJECT"),
    EARLY_SKIP("EARLY_SKIP"),
    MID_SKIP("MID_SKIP"),
    LATE_SKIP("LATE_SKIP"),
    COMPLETED("COMPLETED"),
    REPLAY("REPLAY"),
    HEART("HEART"),
    HEART_CONTRADICT("HEART_CONTRADICT"),
    DOWNLOAD("DOWNLOAD"),
    NOT_FOR_ME("NOT_FOR_ME"),
}

/** Closed 9-value recommendation reason vocabulary (decision engine). */
enum class ReasonCode(val wire: String) {
    BECAUSE_PLAYED("BECAUSE_PLAYED"),
    BECAUSE_HEARTED("BECAUSE_HEARTED"),
    NEIGHBOR("NEIGHBOR"),
    FLOW_NEXT("FLOW_NEXT"),
    SOUND_ALIKE("SOUND_ALIKE"),
    FITS_BLOCK("FITS_BLOCK"),
    SESSION_CONTINUITY("SESSION_CONTINUITY"),
    FRESH_FIND("FRESH_FIND"),
    BACK_FOR_MORE("BACK_FOR_MORE"),
}

/** Closed 5-value search reason vocabulary (`src/search/rank.ts`). */
enum class SearchReasonCode(val wire: String) {
    MATCHES_SEARCH("MATCHES_SEARCH"),
    LYRIC_MATCH("LYRIC_MATCH"),
    YOU_LISTEN("YOU_LISTEN"),
    YOUR_PAST_CLICK("YOUR_PAST_CLICK"),
    PROVIDER_TOP("PROVIDER_TOP"),
}

/**
 * The single tuning table for listen-grade weights (constants.ts:13-25).
 * Effective REPLAY weight is COMPLETED + REPLAY_BONUS == 3.0 (code is truth;
 * WAVE0-REPORT §5.1 documents the doc/code divergence).
 */
object GradeWeights {
    const val INSTANT_REJECT: Double = -3.0
    const val EARLY_SKIP: Double = -1.5
    const val MID_SKIP: Double = -0.5
    const val LATE_SKIP: Double = 0.5
    const val COMPLETED: Double = 2.0
    const val REPLAY_BONUS: Double = 1.0
    const val HEART: Double = 4.0
    const val HEART_CONTRADICT: Double = 1.0
    const val DOWNLOAD: Double = 2.5
    const val NOT_FOR_ME_TRACK: Double = -4.0
    const val NOT_FOR_ME_ARTIST: Double = -1.0

    /** +3.0 = COMPLETED 2.0 + REPLAY_BONUS 1.0. */
    const val REPLAY_EFFECTIVE: Double = COMPLETED + REPLAY_BONUS
}
