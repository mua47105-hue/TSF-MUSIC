package com.tsf.music.core.model

/**
 * Fixed explanation lines for the closed reason vocabularies.
 * Port of `reasonLine()` in `src/ai/core/decision.ts` and `REASON_LINES`
 * in `src/search/rank.ts`. No social-proof phrasing (law G3).
 */
object ReasonLines {
    fun forCode(code: ReasonCode, detail: String? = null): String = when (code) {
        ReasonCode.BECAUSE_PLAYED -> "Because you play ${detail ?: "this artist"} a lot"
        ReasonCode.BECAUSE_HEARTED -> "You loved ${detail ?: "this artist's"} songs"
        ReasonCode.NEIGHBOR -> "You keep playing this next to ${detail ?: "similar songs"}"
        ReasonCode.FLOW_NEXT -> "Keeps your flow going"
        ReasonCode.SOUND_ALIKE -> "Sounds like ${detail ?: "what you picked"}"
        ReasonCode.FITS_BLOCK -> "Fits your ${detail ?: "right-now"} sound"
        ReasonCode.SESSION_CONTINUITY -> "Keeps tonight's mood going"
        ReasonCode.FRESH_FIND -> "A fresh find — see if it sticks"
        ReasonCode.BACK_FOR_MORE -> "You replayed this last week"
    }

    fun forSearchCode(code: SearchReasonCode): String = when (code) {
        SearchReasonCode.MATCHES_SEARCH -> "Best match for your search"
        SearchReasonCode.LYRIC_MATCH -> "Matches the lyric you typed"
        SearchReasonCode.YOU_LISTEN -> "You listen to this artist a lot"
        SearchReasonCode.YOUR_PAST_CLICK -> "You chose this for this search before"
        SearchReasonCode.PROVIDER_TOP -> "Top result from the catalog"
    }
}
