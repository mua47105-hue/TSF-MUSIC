package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.SafetyFilter
import com.tsf.music.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.Locale
import java.util.regex.Pattern
import kotlin.math.abs
import kotlin.math.max

/**
 * AI Playlist Generator v2 — the flagship (§9.3). Five stages, one
 * contract. Ported verbatim from `src/ai/surfaces/playlist.ts`.
 *
 *   S1 UNDERSTAND  intent parse — negations first-class, Hinglish/code-mix,
 *                  multi-mood, languages, activities, energyTarget (0–1).
 *   S2 HUNT        deterministic, parallel — per named artist + per
 *                  mood×genre×language cell; pool 60–120.
 *   S3 CURATE      ID-in/ID-out scoring (every ID in the output exists in
 *                  the pool).
 *   S4 POLISH      safety re-check → dedupe → artist cap 5 → no 3
 *                  consecutive same-artist → activity energy arc (App. D1)
 *                  → max energy step 0.25.
 *   S5 NARRATE     name in the verified daylist pattern with vernacular
 *                  flavor + description.
 */

data class Intent(
    val artists: List<String>,
    val moods: List<String>,
    val genres: List<String>,
    val languages: List<String>,
    val eras: List<String>,
    val activities: List<String>,
    val energyTarget: Double?,
    val negations: List<String>,
    val raw: String,
)

private val LANGUAGE_WORDS: Map<String, List<String>> = linkedMapOf(
    "hindi" to listOf("hindi", "bollywood", "filmy", "hindi gaane"),
    "punjabi" to listOf("punjabi", "punjbai", "desi", "bhangra"),
    "english" to listOf("english", "hollywood", "western"),
    "tamil" to listOf("tamil"),
    "telugu" to listOf("telugu"),
    "marathi" to listOf("marathi"),
    "bengali" to listOf("bengali", "bangla"),
    "haryanvi" to listOf("haryanvi"),
    "bhojpuri" to listOf("bhojpuri"),
)

private val ERA_WORDS: Map<String, List<String>> = linkedMapOf(
    "90s" to listOf("90s", "90's", "nineties"),
    "80s" to listOf("80s", "80's", "eighties"),
    "2000s" to listOf("2000s", "early 2000"),
    "2010s" to listOf("2010s"),
    "current" to listOf("latest", "new", "2024", "2025", "trending", "fresh", "naya"),
    "retro" to listOf("retro", "old", "classic", "golden", "purane"),
)

private val ACTIVITY_WORDS: Map<String, List<String>> = linkedMapOf(
    "workout" to listOf("gym", "workout", "pump", "training", "running", "exercise", "hustle", "beast", "gym ke liye"),
    "focus" to listOf("study", "focus", "concentration", "work", "coding", "reading", "padhai"),
    "sleep" to listOf("sleep", "insomnia", "lullaby", "sona", "neend", "raat"),
    "party" to listOf("party", "bash", "dance", "club", "celebration", "shaadi", "wedding", "nach"),
    "commute" to listOf("commute", "drive", "driving", "drive ke liye", "safar", "road trip"),
    "devotional" to listOf("bhajan", "devotional", "god", "krishna", "shiv", "mantra", "aarti", "bhakti", "puja"),
)

/** Negation markers — EN + Hinglish. A negated token that survives to
 *  candidates is a P0 bug (the corpus includes "no remixes"). */
private val NEGATION_RE = Regex(
    """\b(?:no|without|bina|non|exclude|except)\s+([a-z][a-z-]*(?:\s+[a-z][a-z-]*){0,2}?)(?=[,.]|${'$'}|\s+(?:but|and|or|with|for|ke|liye|par|bina|aur|vaale|wale|party|gym|sad|happy|chill|remix|english|hindi|punjabi|love|sleep|focus)\b)""",
    RegexOption.IGNORE_CASE,
)

/** Mid-sentence negations the terminator lookahead missed. */
private val LOOSE_NEGATION_RE = Regex(
    """\b(?:no|without|bina|non|exclude|except)\s+([a-z][a-z-]*(?:\s+[a-z][a-z-]*){0,2})""",
    RegexOption.IGNORE_CASE,
)

private val NEGATION_LANG_SYNONYMS: Map<String, List<String>> = mapOf(
    "bollywood" to listOf("hindi"),
    "desi" to listOf("punjabi"),
    "hollywood" to listOf("english"),
    "filmy" to listOf("hindi"),
)

private val NEGATION_COMPOUNDS = setOf("sad songs", "love songs", "party songs")

/** Known music vocabulary a negation can bind to (everything else stops it). */
private val NEGATABLE = setOf(
    "remix", "remixes", "remixed", "cover", "covers", "sad", "sad songs", "party", "slow",
    "english", "hindi", "punjabi", "tamil", "telugu", "old", "new", "latest", "romantic",
    "love", "lofi", "remake", "reverb", "slowed", "instrumental", "acoustic", "dual",
    "gaane", "songs", "music", "bollywood", "retro", " remix party",
)

private val NAME_BANK: Map<String, List<String>> = mapOf(
    "sad" to listOf("Dard Bhare", "Broken Strings", "Aansu", "Heartbreak Hotel"),
    "happy" to listOf("Khushi", "Sunshine", "Muskurahat"),
    "romantic" to listOf("Ishq", "Mohabbat", "Pyaar Ka", "Do Dil"),
    "chill" to listOf("Sukoon", "Chill S cafe", "Aaram"),
    "party" to listOf("Nachle", "DJ Night", "Balle Balle"),
    "workout" to listOf("Beast Mode", "Pump Iron", "Hustle"),
    "focus" to listOf("Deep Work", "Padhai Mode", "Flow State"),
    "sleep" to listOf("Neend", "Moonlight Lullabies", "Sona"),
    "commute" to listOf("Road Trip", "Safar", "Highway Nights"),
    "angry" to listOf("Aggi", "Storm", "Gussa"),
    "devotional" to listOf("Bhakti", "Morning Aarti", "Mantra"),
    "hopeful" to listOf("Umeed", "Rise Again"),
    "euphoric" to listOf("Euphoria", "Cloud 9"),
    "melancholic" to listOf("Nostalgia", "Bittersweet"),
)

private fun quotedToken(s: String): String = Pattern.quote(s)

/** Bind a raw negation capture to vocabulary (1 token + known compounds). */
private fun bindNegation(raw: String, out: MutableList<String>) {
    val words = raw.split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return
    val pair = words.take(2).joinToString(" ")
    if (NEGATION_COMPOUNDS.contains(pair)) {
        if (!out.contains(pair)) out.add(pair)
        return
    }
    val first = words[0]
    if (NEGATABLE.contains(first) && !out.contains(first)) out.add(first)
    val synonym = NEGATION_LANG_SYNONYMS[first]
    if (synonym != null) {
        for (s in synonym) if (!out.contains(s)) out.add(s)
    }
}

/** Token-level negation match with word boundaries (substring-free). */
internal fun negated(negations: List<String>, token: String): Boolean {
    val tok = token.lowercase(Locale.ROOT).trim()
    if (tok.isEmpty()) return false
    val tokWords = tok.split(Regex("\\s+")).toSet()
    for (n in negations) {
        val nTokens = n.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (nTokens.isEmpty()) continue
        val phrase = nTokens.joinToString("\\s+") { quotedToken(it) }
        if (Regex("(?:^|\\s)$phrase(?:${'$'}|\\s)", RegexOption.IGNORE_CASE).containsMatchIn(tok)) return true
        if (nTokens.any { tokWords.contains(it) }) return true
    }
    return false
}

/** Boundary match tolerant of singular/plural ("remixes" ↔ "remix"). */
internal fun negMatches(negation: String, text: String): Boolean {
    val base = negation.lowercase(Locale.ROOT).replace(Regex("(es|s)$"), "")
    if (base.isEmpty()) return false
    val re = Regex(
        "(?:^|[^a-z])${quotedToken(base)}(?:es|s)?(?:${'$'}|[^a-z])",
        RegexOption.IGNORE_CASE,
    )
    return re.containsMatchIn(text)
}

/** Word-boundary containment — "madhuri" must never trigger "mad". */
internal fun hasWord(haystack: String, needle: String): Boolean {
    if (needle.isEmpty()) return false
    val re = Regex(
        "(?:^|[^a-z])${quotedToken(needle.lowercase(Locale.ROOT))}(?:${'$'}|[^a-z])",
        RegexOption.IGNORE_CASE,
    )
    return re.containsMatchIn(haystack)
}

private fun dedupeCaseInsensitive(arr: List<String>): List<String> {
    val seen = HashSet<String>()
    return arr.filter { x ->
        val k = x.lowercase(Locale.ROOT).trim()
        if (seen.contains(k)) false else {
            seen.add(k)
            true
        }
    }
}

fun parseIntent(prompt: String): Intent {
    val lower = prompt.lowercase(Locale.ROOT)
    val negations = mutableListOf<String>()
    for (m in NEGATION_RE.findAll(lower)) {
        val g = m.groupValues.getOrNull(1)?.trim() ?: ""
        bindNegation(g, negations)
    }
    if (negations.isEmpty()) {
        for (m in LOOSE_NEGATION_RE.findAll(lower)) {
            val g = m.groupValues.getOrNull(1)?.trim() ?: ""
            bindNegation(g, negations)
        }
    }

    // Artists: quoted + known priors + capitalized multi-words.
    val artists = mutableListOf<String>()
    val quotedRegex = Regex("[\"“']([^\"”']{2,40})[\"”']")
    for (q in quotedRegex.findAll(prompt)) {
        val name = q.value.replace(Regex("[\"“”']"), "").trim()
        if (name.isNotEmpty()) artists.add(name)
    }
    for (a in ARTIST_PRIORS.keys) {
        if (lower.contains(a) && !negated(negations, a)) artists.add(a)
    }
    val capsRegex = Regex("\\b([A-Z][a-z]+(?:\\s+[A-Z][a-z]+){1,2})\\b")
    val keywordish = HashSet<String>()
    keywordish.addAll(LANGUAGE_WORDS.values.flatten())
    keywordish.addAll(ERA_WORDS.values.flatten())
    keywordish.addAll(ACTIVITY_WORDS.values.flatten())
    for (mo in MOOD_PRIORS) keywordish.addAll(mo.words)
    keywordish.addAll(GENRE_PRIORS.keys)
    for (m in capsRegex.findAll(prompt)) {
        val c = m.groupValues[1]
        val cl = c.lowercase(Locale.ROOT)
        if (!keywordish.contains(cl) && !negated(negations, cl)) artists.add(c)
    }

    // Moods (multi — "sad but hopeful" is two). Word-boundary matched.
    val moods = MOOD_PRIORS
        .filter { mo -> mo.words.any { w -> hasWord(lower, w) && !negated(negations, w) } }
        .map { it.key }

    // Genres (word-boundary + negation-aware).
    val genreBlocklist = setOf("sad", "party", "workout", "sleep", "focus", "romantic", "happy", "devotional")
    val genres = GENRE_PRIORS.keys
        .filter { g -> !genreBlocklist.contains(g) && hasWord(lower, g) && !negated(negations, g) }
        .take(3)

    // Languages / eras / activities — negation-aware ("english songs, no hindi").
    val languages = LANGUAGE_WORDS.entries
        .filter { (lang, words) ->
            if (words.none { w -> hasWord(lower, w) }) return@filter false
            if (negated(negations, lang)) return@filter false
            words.none { w -> negated(negations, w) }
        }
        .map { it.key }
        .take(2)

    val eras = ERA_WORDS.entries
        .filter { (_, words) -> words.any { w -> hasWord(lower, w) } && !negated(negations, words[0]) }
        .map { it.key }
        .take(1)

    val activities = ACTIVITY_WORDS.entries
        .filter { (_, words) -> words.any { w -> hasWord(lower, w) } && !negated(negations, words[0]) }
        .map { it.key }
        .take(2)

    // Energy target: mean of matched moods, or explicit words.
    var energyTarget: Double? = null
    val matched = MOOD_PRIORS.filter { moods.contains(it.key) }
    if (matched.isNotEmpty()) {
        energyTarget = (matched.sumOf { it.energy } / matched.size).coerceIn(0.05, 0.95)
    }
    if (Regex("\\b(high energy|energetic|hype|fast|loud)\\b").containsMatchIn(lower)) energyTarget = 0.85
    if (Regex("\\b(calm|slow|gentle|soft|dheere)\\b").containsMatchIn(lower)) energyTarget = 0.25

    return Intent(
        artists = dedupeCaseInsensitive(artists).take(4),
        moods = moods.take(3),
        genres = genres,
        languages = languages,
        eras = eras,
        activities = activities,
        energyTarget = energyTarget,
        negations = negations,
        raw = prompt,
    )
}

// ── S2 — HUNT ────────────────────────────────────────────────────────────

/**
 * S2 hunt plan — the pool-width guarantee (60–120 candidates, §9.3).
 * The plan always issues multiple hunts: named artists, the
 * mood×genre×language spine, the era cell, the activity cell, a second
 * facet, and a broad backfill.
 */
fun planHunts(intent: Intent): List<String> {
    val queries = mutableListOf<String>()
    intent.artists.forEach { queries.add(it) }

    val moodWords = intent.moods
    val genreSeed = intent.genres.firstOrNull()
    val langSeed = intent.languages.firstOrNull()
    val eraSeed = intent.eras.firstOrNull()
    val activitySeed = intent.activities.firstOrNull()

    val moodQueryBits = listOfNotNull(moodWords.firstOrNull(), genreSeed, langSeed)
    if (moodQueryBits.isNotEmpty()) {
        queries.add(moodQueryBits.distinct().joinToString(" ") + " songs")
    }
    if (moodWords.size > 1) {
        queries.add("${moodWords[1]} ${langSeed ?: ""} songs".trim())
    }

    if (moodWords.isEmpty() && (genreSeed != null || langSeed != null || eraSeed != null)) {
        queries.add(listOfNotNull(genreSeed, langSeed, eraSeed).joinToString(" ") + " songs")
    }

    // Era cell.
    if (eraSeed != null && eraSeed != "current") {
        queries.add("$eraSeed ${langSeed ?: "hits"} songs".trim())
    }
    if (eraSeed == "retro") queries.add("old is gold hindi songs")

    // Activity cell (Appendix D1 arcs hunt here).
    if (activitySeed != null) {
        val activityQuery = mapOf(
            "workout" to "workout gym motivation songs",
            "focus" to "lofi study focus beats",
            "sleep" to "sleep calm instrumental",
            "party" to "party dance hits",
            "commute" to "road trip drive songs",
            "devotional" to "bhajan mantra morning",
        )
        queries.add(activityQuery[activitySeed] ?: "top hits")
    }

    // Second facet + broad backfill.
    if (intent.genres.size > 1) queries.add("${intent.genres[1]} songs")
    queries.add(if (langSeed != null) "top $langSeed hits" else "top hits")
    // Mood-only prompts ("sad songs") need width too: dedicated mood hunts.
    if (intent.artists.isEmpty() && moodWords.isNotEmpty()) {
        queries.add("${moodWords[0]} hits")
        queries.add("best ${moodWords[0]} songs")
    }
    // Artist-only prompts still need pool WIDTH (25-track contract).
    if (intent.artists.isNotEmpty()) {
        queries.add("${intent.artists[0]} type songs")
        queries.add("${intent.artists[0]} best hits")
    }

    return dedupeCaseInsensitive(queries).take(8)
}

// ── S3 — CURATE (deterministic; every ID exists in the pool) ───────────

data class PoolItem(
    val track: Track,
    val score: Double,
)

fun scorePool(
    pool: List<Track>,
    intent: Intent,
    huntIndexById: Map<String, Int>,
): List<PoolItem> {
    val negs = intent.negations
    val items = mutableListOf<PoolItem>()
    val moodPriors = intent.moods.mapNotNull { k -> MOOD_PRIORS.firstOrNull { it.key == k } }

    for (track in pool) {
        val text = "${track.title} ${track.album ?: ""} ${track.artist}".lowercase(Locale.ROOT)

        // Negation gate — P0 if violated (§9.3 rules). Morphology-aware.
        if (negs.any { negMatches(it, text) }) continue

        var score = 0.0
        // Artist seed match — strongest.
        if (intent.artists.any { a -> track.artist.lowercase(Locale.ROOT).contains(a.lowercase(Locale.ROOT)) }) score += 14.0
        // Language match.
        if (intent.languages.any { l -> (track.language ?: "").lowercase(Locale.ROOT) == l }) score += 5.0
        // Era match.
        val year = track.year
        if (year != null) {
            if (intent.eras.contains("90s") && year >= 1990 && year < 2000) score += 6.0
            if (intent.eras.contains("80s") && year >= 1980 && year < 1990) score += 6.0
            if (intent.eras.contains("2000s") && year >= 2000 && year < 2010) score += 6.0
            if (intent.eras.contains("retro") && year < 2000) score += 6.0
            if (intent.eras.contains("current") && year >= 2023) score += 4.0
        }
        // Mood resonance via proxy features.
        val feats = estimateFeatures(artist = track.artist, title = track.title, album = track.album)
        val eTarget = intent.energyTarget
        if (eTarget != null) {
            score += max(0.0, 8.0 - abs(feats.energy - eTarget) * 16.0)
        }
        if (moodPriors.isNotEmpty()) {
            val targetE = moodPriors.sumOf { it.energy } / moodPriors.size
            val targetV = moodPriors.sumOf { it.valence } / moodPriors.size
            score += max(0.0, 6.0 - abs(feats.valence - targetV) * 10.0)
            score += max(0.0, 4.0 - abs(feats.energy - targetE) * 8.0)
        }
        // Mood word echo in title (word-boundary).
        if (moodPriors.any { mo -> mo.words.any { w -> hasWord(text, w) } }) score += 4.0
        // Popularity: earlier search hits score higher.
        val hi = huntIndexById[track.id] ?: 8
        score += max(0.0, 10.0 - hi * 1.2)
        // Full streams beat previews.
        if (!track.previewOnly) score += 4.0

        items.add(PoolItem(track, score))
    }
    items.sortWith(compareByDescending<PoolItem> { it.score }.thenBy { it.track.id })
    return items
}

// ── S4 — POLISH ─────────────────────────────────────────────────────────

data class ActivityArc(
    val intro: Double,
    val peak: Double,
    val cooldown: Boolean,
    val flat: Boolean,
)

/** Activity arcs (Appendix D1) — used to order the final list. */
fun activityArc(activity: String?): ActivityArc = when (activity) {
    "workout" -> ActivityArc(0.6, 0.85, cooldown = false, flat = false)
    "focus" -> ActivityArc(0.4, 0.45, cooldown = false, flat = true)
    "sleep" -> ActivityArc(0.2, 0.12, cooldown = false, flat = false)
    "party" -> ActivityArc(0.75, 0.85, cooldown = false, flat = false)
    "commute" -> ActivityArc(0.5, 0.7, cooldown = false, flat = false)
    "devotional" -> ActivityArc(0.3, 0.35, cooldown = false, flat = true)
    else -> ActivityArc(0.4, 0.6, cooldown = true, flat = false)
}

fun polish(items: List<PoolItem>, intent: Intent): List<Track> {
    val target = Cadence.AI_OUTPUT
    val minN = Cadence.AI_OUTPUT_MIN
    val perArtist = HashMap<String, Int>()
    val picked = mutableListOf<Track>()

    for (item in items) {
        if (picked.size >= target) break
        val track = item.track
        val used = perArtist[track.artist] ?: 0
        if (used >= Cadence.AI_ARTIST_CAP) continue
        perArtist[track.artist] = used + 1
        picked.add(track)
    }

    // No 3 consecutive same-artist — DEFER, never drop.
    val noTriple = mutableListOf<Track>()
    val deferred = mutableListOf<Track>()
    for (t in picked) {
        val n = noTriple.size
        if (n >= 2 && noTriple[n - 1].artist == t.artist && noTriple[n - 2].artist == t.artist) {
            deferred.add(t)
            continue
        }
        noTriple.add(t)
    }
    // Weave deferred tracks back in wherever the rule allows.
    for (t in deferred) {
        for (i in 0..noTriple.size) {
            val prevA = noTriple.getOrNull(i - 1)?.artist
            val prevB = noTriple.getOrNull(i - 2)?.artist
            val nextA = noTriple.getOrNull(i)?.artist
            if (prevA != t.artist || prevB != t.artist) {
                if (nextA == null || nextA != t.artist || noTriple.getOrNull(i + 1)?.artist != t.artist) {
                    noTriple.add(i, t)
                    break
                }
            }
        }
    }

    // Energy arc ordering: ramp to peak, optional cooldown tail, max step 0.25.
    val arc = activityArc(intent.activities.firstOrNull())
    val energyOf: (Track) -> Double = { t ->
        estimateFeatures(artist = t.artist, title = t.title, album = t.album).energy
    }
    val out = arcOrder(noTriple, energyOf, arc)
    // Output contract: 25 target, 18 floor — never truncate below the floor.
    if (out.size >= target) return out.take(target)
    return out
}

private fun arcOrder(
    tracks: List<Track>,
    energyOf: (Track) -> Double,
    arc: ActivityArc,
): List<Track> {
    if (tracks.size < 4) return tracks
    val remaining = tracks.toMutableList()
    val out = mutableListOf<Track>()
    val n = tracks.size
    var prevEnergy = arc.intro

    fun makesTriple(t: Track): Boolean {
        val m = out.size
        return m >= 2 && out[m - 1].artist == t.artist && out[m - 2].artist == t.artist
    }

    while (remaining.isNotEmpty()) {
        val progress = out.size.toDouble() / max(1, n - 1)
        val target = when {
            arc.flat -> (arc.intro + arc.peak) / 2.0
            arc.cooldown && progress > 0.8 -> arc.intro
            else -> arc.intro + (arc.peak - arc.intro) * minOf(1.0, progress * 1.4)
        }
        var bestIdx = -1
        var bestCost = Double.POSITIVE_INFINITY
        for (i in remaining.indices) {
            val t = remaining[i]
            if (makesTriple(t)) continue
            val e = energyOf(t)
            val dTarget = abs(e - target)
            val dStep = max(0.0, abs(e - prevEnergy) - Cadence.AI_MAX_ENERGY_STEP) * 2.0
            val cost = dTarget + dStep
            if (cost < bestCost) {
                bestCost = cost
                bestIdx = i
            }
        }
        if (bestIdx == -1) break
        val chosen = remaining.removeAt(bestIdx)
        prevEnergy = energyOf(chosen)
        out.add(chosen)
    }
    return out
}

// ── S5 — NARRATE ────────────────────────────────────────────────────────

data class Narration(
    val name: String,
    val description: String,
)

fun narrate(intent: Intent, count: Int): Narration {
    val activityPrimary = intent.activities.firstOrNull()?.takeIf { NAME_BANK.containsKey(it) }
    val primary = activityPrimary
        ?: intent.moods.firstOrNull()
        ?: intent.genres.firstOrNull()
        ?: "vibe"
    val bank = NAME_BANK[primary]
        ?: NAME_BANK[intent.moods.getOrNull(1) ?: "happy"]
        ?: listOf("Mix")
    val flavor = bank[abs(intent.raw.length * 31 + count) % bank.size]
    val era = intent.eras.firstOrNull()
    val eraBit = if (era != null && era != "current") " ${era.uppercase(Locale.ROOT)}" else ""
    val artistBit = intent.artists.firstOrNull()?.let { "${it.split(" ")[0]} " } ?: ""
    val name = "$artistBit$flavor$eraBit".trim().ifEmpty { "TSF Mix" }
    val bits = listOfNotNull(
        intent.moods.take(2).joinToString(" + ").takeIf { it.isNotEmpty() },
        intent.genres.firstOrNull(),
        intent.languages.firstOrNull(),
        if (era == "current") "fresh" else era,
        intent.activities.firstOrNull()?.let { "for $it" },
    ).filter { it.isNotEmpty() }
    return Narration(
        name = name,
        description = "TSF AI · ${bits.joinToString(" · ").ifEmpty { "your vibe" }} · $count songs",
    )
}

// ── The pipeline ────────────────────────────────────────────────────────

data class GenerationStageV2(
    val phase: String,
    val detail: String,
)

data class GeneratedPlaylistV2(
    val name: String,
    val description: String,
    val tracks: List<Track>,
    val intent: Intent,
    val hunts: List<String>,
)

data class GenerateOptions(
    /** Phase 6 — the sound-alike hunt source (active track seeds two hunts). */
    val soundAlikeSeed: Track? = null,
)

suspend fun generatePlaylistV2(
    catalog: CatalogApi,
    prompt: String,
    onStage: ((GenerationStageV2) -> Unit)? = null,
    variant: Int = 0,
    opts: GenerateOptions? = null,
): GeneratedPlaylistV2 {
    val t0 = System.currentTimeMillis()
    onStage?.invoke(GenerationStageV2("understanding", "Reading your vibe…"))
    val intent = parseIntent(prompt)

    onStage?.invoke(
        GenerationStageV2(
            "hunting",
            if (intent.artists.isNotEmpty()) {
                "Digging through ${intent.artists.take(2).joinToString(", ")}…"
            } else {
                "Searching the catalog…"
            },
        ),
    )
    val hunts = planHunts(intent).toMutableList()
    // Phase 6 — the sound-alike hunts (bounded, deduped, honest).
    val seed = opts?.soundAlikeSeed
    if (seed != null) {
        val seedArtist = seed.artist.split(Regex(",|&")).firstOrNull()?.trim() ?: ""
        if (seedArtist.isNotEmpty() && intent.artists.none { it.lowercase(Locale.ROOT) == seedArtist.lowercase(Locale.ROOT) }) {
            hunts.add(seedArtist)
        }
        val genre = seed.genre
        if (!genre.isNullOrEmpty() && !hunts.contains("$genre songs")) {
            hunts.add("$genre songs")
        } else if (!seed.language.isNullOrEmpty() && !hunts.contains("${seed.language} songs")) {
            hunts.add("${seed.language} songs")
        }
    }

    // S2 — parallel hunts, each contributing up to ~14 candidates.
    val results = coroutineScope {
        hunts.mapIndexed { i, q ->
            async {
                val tracks = try {
                    catalog.search(q, 20)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    emptyList()
                }
                Triple(q, i, tracks)
            }
        }.awaitAll()
    }

    // Merge pool (60–120 target), dedupe, keep hunt index for popularity.
    val pool = mutableListOf<Track>()
    val huntIndexById = HashMap<String, Int>()
    for ((_, i, tracks) in results) {
        for (t in tracks) {
            if (pool.none { it.id == t.id }) {
                pool.add(t)
                huntIndexById[t.id] = i
            }
        }
    }

    onStage?.invoke(GenerationStageV2("curating", "Scoring ${pool.size} candidates…"))
    val scored = scorePool(pool, intent, huntIndexById)

    onStage?.invoke(GenerationStageV2("polishing", "Ordering the arc…"))
    // Clean full-length first; previews only when nothing else exists.
    val fullLength = SafetyFilter.filterClean(scored.map { it.track }.filter { !it.previewOnly })
    val clean = if (fullLength.isNotEmpty()) fullLength else SafetyFilter.filterClean(scored.map { it.track })
    val cleanIds = clean.map { it.id }.toSet()
    val cleanItems = scored.filter { cleanIds.contains(it.track.id) }
    var tracks = polish(cleanItems, intent)

    // Regenerate variant: rotate the pool head so variant ≠ parent.
    if (variant > 0 && cleanItems.size > tracks.size) {
        val k = variant * 3
        val rot = cleanItems.drop(k) + cleanItems.take(k)
        tracks = polish(rot, intent)
    }

    onStage?.invoke(GenerationStageV2("narrating", "Naming the mix…"))
    val (name, description) = narrate(intent, tracks.size).let { it.name to it.description }
    val elapsed = String.format(Locale.ROOT, "%.1f", (System.currentTimeMillis() - t0) / 1000.0)
    onStage?.invoke(GenerationStageV2("done", "${tracks.size} songs ready in ${elapsed}s"))

    return GeneratedPlaylistV2(
        name = name,
        description = description,
        tracks = tracks,
        intent = intent,
        hunts = hunts,
    )
}
