package com.tsf.music.feature.core

import com.tsf.music.core.network.NetworkRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class OnboardingStep(val wire: String) {
    NAME("name"),
    ARTISTS("artists"),
    GENRES("genres"),
}

data class OnboardingArtist(
    val name: String,
    val image: String? = null,
)

data class OnboardingGenre(
    val key: String,
    val label: String,
    val from: String,
    val to: String,
)

data class OnboardingProgress(
    val step: OnboardingStep,
    val name: String,
    val picked: List<String>,
    val genres: List<String>,
)

/** Exact gate/step constants from `src/components/Onboarding.tsx` (F10). */
object OnboardingSpec {
    const val DONE_KEY = "tsf.onboardingDone"
    const val PROGRESS_KEY = "tsf.onboardingProgress"
    const val USER_NAME_KEY = "tsf.userName"
    const val KV_USER_NAME_KEY = "userName"
    const val KV_SEEDS_KEY = "onboardingSeeds"
    const val KV_GENRES_KEY = "onboardingGenres"
    const val READY_TIMEOUT_MS = 4000L
    const val DISMISS_POLL_MS = 600L
    const val DISMISS_POLL_ATTEMPTS = 50
    const val MIN_ARTISTS = 3
    const val MAX_ARTISTS = 12
    const val SEED_CHUNK = 15
    const val NAME_MAX_CHARS = 24

    val GENRES: List<OnboardingGenre> = listOf(
        OnboardingGenre("bollywood", "Bollywood", "#e13300", "#ff8a00"),
        OnboardingGenre("punjabi", "Punjabi", "#ca8a04", "#facc15"),
        OnboardingGenre("indie", "Indie", "#158a56", "#1ed760"),
        OnboardingGenre("rap", "Hip-Hop", "#6d28d9", "#a21caf"),
        OnboardingGenre("pop", "Pop", "#db2777", "#f472b6"),
        OnboardingGenre("sufi", "Sufi & Qawwali", "#1e1b4b", "#4338ca"),
        OnboardingGenre("retro", "Retro", "#7c2d12", "#a16207"),
        OnboardingGenre("romantic", "Romantic", "#e11d48", "#fb7185"),
        OnboardingGenre("lofi", "Lofi & Chill", "#0f172a", "#475569"),
        OnboardingGenre("workout", "Workout", "#b91c1c", "#ef4444"),
        OnboardingGenre("ghazal", "Ghazal", "#4c1d95", "#7c3aed"),
        OnboardingGenre("devotional", "Devotional", "#c2410c", "#fb923c"),
    )

    val ARTIST_SEEDS: List<OnboardingArtist> = listOf(
        "Arijit Singh",
        "Diljit Dosanjh",
        "AP Dhillon",
        "Shreya Ghoshal",
        "Pritam",
        "Badshah",
        "A.R. Rahman",
        "Karan Aujla",
        "Sonu Nigam",
        "Neha Kakkar",
        "Shubh",
        "DIVINE",
        "Tanishk Bagchi",
        "Jubin Nautiyal",
        "KK",
        "Sidhu Moose Wala",
        "Guru Randhawa",
        "Yo Yo Honey Singh",
        "Raftaar",
        "Mohit Chauhan",
        "Armaan Malik",
        "Darshan Raval",
        "Amit Trivedi",
        "Anuv Jain",
        "Prateek Kuhad",
        "Ritviz",
        "Jasleen Royal",
        "B Praak",
        "Sachet-Parampara",
        "Vishal & Shekhar",
        "Shankar Mahadevan",
        "Udit Narayan",
        "Kishore Kumar",
        "Lata Mangeshkar",
        "Asha Bhosle",
        "Alka Yagnik",
        "Kumar Sanu",
        "Hariharan",
        "Sunidhi Chauhan",
        "Mithoon",
        "Pawan Singh",
        "Neeti Mohan",
        "Shankar-Ehsaan-Loy",
        "Anu Malik",
        "Amaal Mallik",
        "Ravi Basrur",
        "Shreyas Puranik",
    ).map { OnboardingArtist(it) }
}

/** JSON codec for the TS `tsf.onboardingProgress` checkpoint shape. */
object OnboardingProgressCodec {
    fun encode(progress: OnboardingProgress): String {
        val picked = progress.picked.joinToString(separator = ",", prefix = "[", postfix = "]") { "\"${escape(it)}\"" }
        val genres = progress.genres.joinToString(separator = ",", prefix = "[", postfix = "]") { "\"${escape(it)}\"" }
        return "{\"step\":\"${progress.step.wire}\",\"name\":\"${escape(progress.name)}\",\"picked\":$picked,\"genres\":$genres}"
    }

    fun decode(raw: String?): OnboardingProgress? {
        if (raw.isNullOrBlank()) return null
        val step = when (extractString(raw, "step")) {
            OnboardingStep.ARTISTS.wire -> OnboardingStep.ARTISTS
            OnboardingStep.GENRES.wire -> OnboardingStep.GENRES
            else -> return null
        }
        return OnboardingProgress(
            step = step,
            name = extractString(raw, "name").orEmpty(),
            picked = extractStrings(raw, "picked"),
            genres = extractStrings(raw, "genres"),
        )
    }

    fun encodeList(values: List<String>): String =
        values.joinToString(separator = ",", prefix = "[", postfix = "]") { value ->
            "\"${escape(value)}\""
        }

    private fun escape(value: String): String = buildString {
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    private fun unescape(value: String): String = buildString {
        var i = 0
        while (i < value.length) {
            val ch = value[i++]
            if (ch != '\\' || i >= value.length) {
                append(ch)
                continue
            }
            when (val escaped = value[i++]) {
                'n' -> append('\n')
                'r' -> append('\r')
                't' -> append('\t')
                '"' -> append('"')
                '\\' -> append('\\')
                else -> append(escaped)
            }
        }
    }

    private fun extractString(json: String, key: String): String? {
        val marker = "\"$key\":"
        val keyIndex = json.indexOf(marker)
        if (keyIndex < 0) return null
        var i = keyIndex + marker.length
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != '"') return null
        i++
        val out = StringBuilder()
        while (i < json.length) {
            val ch = json[i++]
            if (ch == '\\' && i < json.length) {
                out.append(ch).append(json[i++])
            } else if (ch == '"') {
                return unescape(out.toString())
            } else {
                out.append(ch)
            }
        }
        return null
    }

    private fun extractStrings(json: String, key: String): List<String> {
        val marker = "\"$key\":"
        val keyIndex = json.indexOf(marker)
        if (keyIndex < 0) return emptyList()
        var i = keyIndex + marker.length
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != '[') return emptyList()
        i++
        val values = mutableListOf<String>()
        while (i < json.length) {
            while (i < json.length && (json[i].isWhitespace() || json[i] == ',')) i++
            if (i >= json.length || json[i] == ']') return values
            if (json[i] != '"') return values
            i++
            val out = StringBuilder()
            var closed = false
            while (i < json.length) {
                val ch = json[i++]
                if (ch == '\\' && i < json.length) {
                    out.append(ch).append(json[i++])
                } else if (ch == '"') {
                    closed = true
                    break
                } else {
                    out.append(ch)
                }
            }
            if (!closed) return values
            values += unescape(out.toString())
        }
        return values
    }
}

data class OnboardingStartup(
    val show: Boolean,
    val resumed: OnboardingProgress? = null,
)

object OverlayGate {
    /**
     * Port of the Onboarding gate:
     * 1. await `mindbeat.ready()` raced against 4s;
     * 2. dual-read `onboardingDone` (ledger kv OR prefs presence);
     * 3. resume the progress checkpoint;
     * 4. poll `tsf.whatsNewDismissed` at 600ms × 50 so fresh installs never
     *    stack the What's-new and onboarding modals.
     */
    suspend fun decideOnboarding(
        prefs: PulseOverlayStorage,
        ledger: PulseOverlayStorage,
        ready: suspend () -> Unit,
        awaitReady: suspend (timeoutMs: Long, ready: suspend () -> Unit) -> Unit = ::awaitReadyWithTimeout,
        sleep: suspend (Long) -> Unit = { delay(it) },
    ): OnboardingStartup {
        awaitReady(OnboardingSpec.READY_TIMEOUT_MS, ready)
        return withContext(Dispatchers.IO) {
            if (isOnboardingDone(prefs, ledger)) {
                return@withContext OnboardingStartup(show = false)
            }
            val resumed = OnboardingProgressCodec.decode(prefs.get(OnboardingSpec.PROGRESS_KEY))
            if (prefs.get(WhatsNewSpec.DISMISSED_KEY) == null) {
                for (attempt in 0 until OnboardingSpec.DISMISS_POLL_ATTEMPTS) {
                    sleep(OnboardingSpec.DISMISS_POLL_MS)
                    if (prefs.get(WhatsNewSpec.DISMISSED_KEY) != null) break
                }
            }
            OnboardingStartup(show = true, resumed = resumed)
        }
    }

    private fun isOnboardingDone(prefs: PulseOverlayStorage, ledger: PulseOverlayStorage): Boolean {
        val kv = ledger.get(OnboardingSpec.DONE_KEY)
        val kvDone = kv == "true" || kv == "1"
        return kvDone || prefs.get(OnboardingSpec.DONE_KEY) != null
    }

    private suspend fun awaitReadyWithTimeout(
        timeoutMs: Long,
        ready: suspend () -> Unit,
    ) {
        try {
            withTimeoutOrNull(timeoutMs) { ready() }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            NetworkRuntime.bestEffortFailure("overlay.mindbeat.ready", t)
        }
    }
}

data class OnboardingUiState(
    val visible: Boolean = true,
    val step: OnboardingStep = OnboardingStep.NAME,
    val name: String = "",
    val picked: Set<String> = emptySet(),
    val genres: Set<String> = emptySet(),
    val shownCount: Int = OnboardingSpec.SEED_CHUNK,
    val searchQuery: String = "",
    val searchHits: List<OnboardingArtist>? = null,
    val catalog: List<OnboardingArtist> = OnboardingSpec.ARTIST_SEEDS,
)

object OnboardingModel {
    fun initial(resumed: OnboardingProgress?): OnboardingUiState {
        if (resumed == null) return OnboardingUiState()
        val catalog = OnboardingSpec.ARTIST_SEEDS
        val shown = catalog.map { it.name }.indexOfLast { it in resumed.picked } + 1
        return OnboardingUiState(
            step = resumed.step,
            name = resumed.name.take(OnboardingSpec.NAME_MAX_CHARS),
            picked = resumed.picked
                .filter { name -> catalog.any { it.name == name } }
                .take(OnboardingSpec.MAX_ARTISTS)
                .toSet(),
            genres = resumed.genres
                .filter { key -> OnboardingSpec.GENRES.any { it.key == key } }
                .toSet(),
            shownCount = maxOf(OnboardingSpec.SEED_CHUNK, shown).coerceAtMost(catalog.size),
            catalog = catalog,
        )
    }

    fun setName(state: OnboardingUiState, value: String): OnboardingUiState =
        state.copy(name = value.take(OnboardingSpec.NAME_MAX_CHARS))

    fun checkpoint(prefs: PulseOverlayStorage, state: OnboardingUiState) {
        if (state.step == OnboardingStep.NAME) return
        prefs.set(
            OnboardingSpec.PROGRESS_KEY,
            OnboardingProgressCodec.encode(
                OnboardingProgress(
                    step = state.step,
                    name = state.name,
                    picked = state.picked.toList(),
                    genres = state.genres.toList(),
                ),
            ),
        )
    }

    fun goStep(
        prefs: PulseOverlayStorage,
        state: OnboardingUiState,
        target: OnboardingStep,
    ): OnboardingUiState {
        checkpoint(prefs, state.copy(step = target))
        return state.copy(step = target)
    }

    fun toggleArtist(state: OnboardingUiState, name: String): OnboardingUiState {
        val picked = state.picked
        val next = when {
            name in picked -> picked - name
            picked.size < OnboardingSpec.MAX_ARTISTS -> picked + name
            else -> picked
        }
        return state.copy(picked = next)
    }

    fun toggleGenre(state: OnboardingUiState, key: String): OnboardingUiState {
        val next = if (key in state.genres) state.genres - key else state.genres + key
        return state.copy(genres = next)
    }

    fun setSearchQuery(state: OnboardingUiState, raw: String): OnboardingUiState {
        val query = raw.trim()
        val hits = if (query.isEmpty()) {
            null
        } else {
            state.catalog.filter { it.name.contains(query, ignoreCase = true) }
        }
        return state.copy(searchQuery = query, searchHits = hits)
    }

    fun loadMore(state: OnboardingUiState): OnboardingUiState {
        if (state.searchHits != null) return state
        if (state.shownCount >= state.catalog.size) return state
        return state.copy(
            shownCount = (state.shownCount + OnboardingSpec.SEED_CHUNK).coerceAtMost(state.catalog.size),
        )
    }

    fun visibleArtists(state: OnboardingUiState): List<OnboardingArtist> =
        state.searchHits ?: state.catalog.take(state.shownCount)

    fun hasMoreArtists(state: OnboardingUiState): Boolean =
        state.searchHits == null && state.shownCount < state.catalog.size

    fun ctaLabel(state: OnboardingUiState): String = when (state.step) {
        OnboardingStep.NAME -> "CONTINUE ▸"
        OnboardingStep.ARTISTS -> when {
            state.picked.isEmpty() -> "Choose ${OnboardingSpec.MIN_ARTISTS} artists"
            state.picked.size < OnboardingSpec.MIN_ARTISTS ->
                "Choose ${OnboardingSpec.MIN_ARTISTS - state.picked.size} more"
            else -> "Continue"
        }
        OnboardingStep.GENRES -> if (state.genres.isEmpty()) "Pick at least one" else "Continue"
    }

    fun ctaDisabled(state: OnboardingUiState): Boolean = when (state.step) {
        OnboardingStep.NAME -> state.name.trim().isEmpty()
        OnboardingStep.ARTISTS -> state.picked.size < OnboardingSpec.MIN_ARTISTS
        OnboardingStep.GENRES -> state.genres.isEmpty()
    }

    data class FinishResult(
        val name: String,
        val picked: List<String>,
        val genres: List<String>,
    )

    /**
     * Durable writes before close: prefs done/progress/name first, then the
     * ledger kv dual-write (done + user name + onboarding artist/genre seeds).
     */
    fun finish(
        prefs: PulseOverlayStorage,
        ledger: PulseOverlayStorage,
        state: OnboardingUiState,
    ): FinishResult {
        val cleanName = state.name.trim().take(OnboardingSpec.NAME_MAX_CHARS)
        prefs.set(OnboardingSpec.DONE_KEY, "1")
        prefs.remove(OnboardingSpec.PROGRESS_KEY)
        if (cleanName.isNotEmpty()) prefs.set(OnboardingSpec.USER_NAME_KEY, cleanName)
        if (cleanName.isNotEmpty()) ledger.set(OnboardingSpec.KV_USER_NAME_KEY, cleanName)
        ledger.set(OnboardingSpec.KV_SEEDS_KEY, OnboardingProgressCodec.encodeList(state.picked.toList()))
        ledger.set(OnboardingSpec.KV_GENRES_KEY, OnboardingProgressCodec.encodeList(state.genres.toList()))
        ledger.set(OnboardingSpec.DONE_KEY, "true")
        return FinishResult(
            name = cleanName,
            picked = state.picked.toList(),
            genres = state.genres.toList(),
        )
    }
}
