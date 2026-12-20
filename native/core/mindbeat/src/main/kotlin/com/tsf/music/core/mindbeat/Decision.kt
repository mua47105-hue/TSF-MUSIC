package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.ReasonCode
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * L4 — THE DECISION ENGINE (§8, "choose, explain, balance"), ported from
 * `src/ai/core/decision.ts`.
 *
 * The single authority that turns candidate pools into "the next tracks"
 * for every surface. Surfaces bring candidates + context; the engine:
 *
 *   1. hygiene-filters (dedup memory, mutes, recency, vetoes)
 *   2. scores Score = w₁·ProfileAffinity + w₂·SessionFit + w₃·DaypartFit
 *      + w₄·Freshness + w₅·SourceTrust + δ(flow) + δ(bandit θ)
 *   3. spends the exploration budget (ε-greedy with context)
 *   4. attaches a truthful reason (closed code set, hard truth conditions)
 *   5. emits deterministically (seeded PRNG — same inputs, same order)
 */

private const val DAY_MS: Double = 86_400_000.0

fun decide(
    candidates: List<Candidate>,
    ctx: DecisionContext,
    deps: EngineDeps,
    opts: DecideOptions = DecideOptions(),
): List<RankedCandidate> {
    val profile = deps.profile
    val session = deps.session
    val now = deps.now
    val banditArms = deps.banditArms
    val exclude = opts.excludeTrackIds
    val mutedArtists = profile.corrections.mutedArtists.map { it.lowercase() }.toSet()
    val mutedTracks = profile.corrections.mutedTracks.toSet()
    // Freshness contract (§8.7) is NOT optional: caller recency + the
    // session's own dedup memory both block re-serves inside the 7d window.
    val lastServed = LinkedHashMap<String, Long>()
    lastServed.putAll(opts.serveRecency)
    for ((id, ts) in session.dedupSet) {
        if (!lastServed.containsKey(id)) lastServed[id] = ts
    }

    // ── Session-brain protocol state (the engine OBEYS the room §7.2) ───
    // Skip-storm: hard-exclude the storm artists and steer energy away for
    // the first 2 emitted slots (the emergency protocol).
    val recentWindow = session.window.takeLast(SessionConfig.STORM_WINDOW)
    val stormRejects = recentWindow.filter { it.grade == ListenGrade.INSTANT_REJECT }
    val stormActive = stormRejects.size >= SessionConfig.STORM_THRESHOLD
    val stormArtists = if (stormActive) stormRejects.map { it.artist.lowercase() }.toSet() else emptySet()
    val stormEnergy = if (stormRejects.isNotEmpty()) stormRejects.sumOf { it.energy } / stormRejects.size else 0.5
    var stormSlotsLeft = if (stormActive) 2 else 0 // first 2 emitted picks obey it

    // ── Hygiene pre-filter ──────────────────────────────────────────────
    val pool = candidates.filter { c ->
        if (exclude.contains(c.trackId) || mutedTracks.contains(c.trackId)) {
            false
        } else if (mutedArtists.contains(c.artist.trim().lowercase())) {
            false
        } else if (stormArtists.contains(c.artist.trim().lowercase())) {
            false
        } else {
            // Freshness contract (§8.7): nothing re-served within the 7-day window.
            val servedTs = lastServed[c.trackId]
            !(servedTs != null && servedTs > now - Retention.REPLAY_WINDOW_DAYS * 86_400_000L)
        }
    }

    // ── Score every candidate ───────────────────────────────────────────
    val cellKey = "${ctx.block.wire}|${ctx.dayKind.wire}"
    val cell = profile.daypart[cellKey]
    val sessionEnergy = sessionEnergyOf(session)
    val seeded = seededRandom(hash32("${ctx.surface.wire}:${ctx.seedTrackIds.joinToString(",")}:${profile.builtAt}"))
    // Phase 3 — a SECOND deterministic stream for the bandit draws (never
    // shared with the exploration stream: one must not perturb the other).
    val banditRng = seededRandom(
        hash32("${ctx.surface.wire}:bandit:${ctx.seedTrackIds.joinToString(",")}:${profile.builtAt}"),
    )

    // Phase 4 — the seed's DIRECTED out-edges ("what follows this"),
    // hoisted once: normalized flow bonus = edgeWeight / maxOutWeight.
    val flowSeed = ctx.seedTrackIds.firstOrNull()?.let { profile.flowTracks[it] }
    var flowMax = 0.0
    if (flowSeed != null) {
        for (w in flowSeed.values) if (w > flowMax) flowMax = w
    }

    val scored: MutableList<RankedCandidate> = pool.map { c ->
        val profileAffinity = artistAffinity(profile, c.artist, now) +
            0.4 * genreAffinity(profile, c.genre, now)

        // SessionFit: quadratic penalty beyond tolerance (§8.3).
        val dEnergy = abs(c.features.energy - sessionEnergy)
        val sessionFit = -maxOf(0.0, dEnergy - ENERGY_TOLERANCE).pow(2) * 4.0

        // DaypartFit: inside the block's observed band ±1σ.
        var daypartFit = 0.0
        if (cell != null) {
            val eDelta = abs(c.features.energy - cell.energyMean)
            daypartFit = if (eDelta <= cell.energyStd) 0.6 else maxOf(-0.4, 0.6 - (eDelta - cell.energyStd) * 2.0)
            val cellArtistW = cell.artistWeights[c.artist.lowercase()] ?: 0.0
            daypartFit += clamp(sqrt(maxOf(0.0, cellArtistW)) * 0.3, 0.0, 0.5)
        }

        // Freshness: bonus for never-played; penalty for recently served.
        val served = lastServed[c.trackId]
        val freshness = if (served == null) {
            1.0
        } else {
            val days = (now - served) / DAY_MS
            clamp(1.0 - days / Retention.REPLAY_WINDOW_DAYS, 0.0, 1.0) * 0.4
        }

        // SourceTrust: per-surface historical completion (§8.3).
        val trustRec = opts.sourceTrust[ctx.surface.wire] ?: SourceTrustStat(completed = 1, exposed = 2)
        val sourceTrust = if (trustRec.exposed > 0) trustRec.completed.toDouble() / trustRec.exposed else 0.5

        // Phase 4 — Markov flow bonus (what the user actually plays NEXT).
        val flowNorm = if (flowSeed != null && flowMax > 0.0) (flowSeed[c.trackId] ?: 0.0) / flowMax else 0.0

        // Phase 3 — Thompson draw: artist arm first, track arm fallback.
        // No arm at all ⇒ the constant 0.5 — identical across unarmed
        // candidates, so ranking is byte-stable without bandit evidence.
        var theta = 0.5
        val aArm = banditArms?.get("a:${c.artist.trim().lowercase()}")
        val tArm = banditArms?.get("t:${c.trackId}")
        val chosenArm = aArm ?: tArm
        if (chosenArm != null) theta = sampleBetaTheta(banditRng, chosenArm)

        val base =
            ScoreWeights.PROFILE_AFFINITY * clamp(profileAffinity, 0.0, 2.5) +
                ScoreWeights.SESSION_FIT * sessionFit +
                ScoreWeights.DAYPART_FIT * daypartFit +
                ScoreWeights.FRESHNESS * freshness +
                ScoreWeights.SOURCE_TRUST * sourceTrust +
                ScoreWeights.FLOW_NEXT * flowNorm +
                ScoreWeights.BANDIT * theta

        RankedCandidate.from(c, base, vetoed = tArm != null && isArmVetoed(tArm))
    }.toMutableList()

    // Sort by score desc, deterministic tiebreak by trackId.
    scored.sortWith(compareByDescending<RankedCandidate> { it.score }.thenBy { it.trackId })

    // ── Exploration budget (§8.4): ε of slots take a calculated risk ─────
    val requested = maxOf(1, ctx.requested)
    // ε is clamped to the schedule's legal range — a stale profile can't
    // over-explore unchecked (cold-start ceiling 0.5, floor 0.10).
    val epsilon = clamp(
        if (opts.forceExploration) maxOf(profile.exploration.epsilon, 0.35) else profile.exploration.epsilon,
        Exploration.FLOOR_EPSILON,
        Exploration.COLD_START_EPSILON,
    )
    val exploreSlots = minOf(
        (requested * epsilon).toInt(),
        if (requested - 1 > 0) requested - 1 else 0,
    )

    val topLangs = topLanguages(profile, 3)
    val picks = mutableListOf<RankedCandidate>()
    val used = mutableSetOf<String>()

    // Serendipity ladder: adjacent-genre first; cross-language ≤1 in 5 explore slots.
    var crossLangUsed = 0
    val maxCrossLang = (exploreSlots / Math.round(1.0 / Exploration.CROSS_LANGUAGE_MAX)).toInt()

    // Exploration picks: from the mid-tier (rank ~35-80th percentile) —
    // genuinely novel but not random noise. Hard-vetoed tracks are NOT a
    // "calculated risk" — the bandit already knows them (BAR 2.1).
    val explorePool = scored.filter {
        !stormArtists.contains(it.artist.trim().lowercase()) && !it.vetoed
    }
    val exploreStart = (explorePool.size * 0.35).toInt()
    val exploreEnd = minOf(explorePool.size, (explorePool.size * 0.8).toInt())
    val exploreFrom = if (exploreStart >= explorePool.size || exploreStart >= exploreEnd) {
        emptyList()
    } else {
        explorePool.subList(exploreStart, exploreEnd)
    }
    for (i in 0 until exploreSlots) {
        if (exploreFrom.isEmpty()) break
        for (attempt in 0 until 12) {
            val pick = exploreFrom[(seeded() * exploreFrom.size).toInt().coerceIn(0, exploreFrom.size - 1)]
            if (used.contains(pick.trackId)) continue
            val lang = pick.language
            val isCrossLang = !lang.isNullOrEmpty() && topLangs.isNotEmpty() && !topLangs.contains(lang)
            if (isCrossLang && crossLangUsed >= maxCrossLang) continue
            if (isCrossLang) crossLangUsed += 1
            used.add(pick.trackId)
            pick.explorationSlot = true
            // Honest even on explore slots: the truth condition must hold.
            pick.reasonCode = truthCondition(pick, deps, ctx, lastServed)
            picks.add(pick)
            break
        }
    }

    // Exploitation picks fill the rest, same-artist cap (≤2 per 6-slot horizon).
    // BAR 2.1 — the HARD VETO: a track the bandit has learned to reject
    // (>75% reject rate, ≥3 net evidence) never enters the exploitation
    // pool — no flowBonus or profile affinity can push it through.
    val artistWindow = mutableListOf<String>()
    for (c in scored) {
        if (picks.size >= requested) break
        if (c.vetoed) continue
        if (used.contains(c.trackId)) continue
        val recentCount = artistWindow.count { it == c.artist }
        if (recentCount >= SessionConfig.MAX_SAME_ARTIST_PER6) continue
        used.add(c.trackId)
        artistWindow.add(c.artist)
        if (artistWindow.size > 6) artistWindow.removeAt(0)
        c.reasonCode = truthCondition(c, deps, ctx, lastServed)
        picks.add(c)
    }

    // Interleave exploration picks evenly through the list (never a tail clump).
    val explorationQueue = picks.filter { it.explorationSlot }
    val exploitation = picks.filter { !it.explorationSlot }
    val every = maxOf(2, (exploitation.size / maxOf(1, explorationQueue.size).toDouble()).toInt())
    val interleaved = mutableListOf<RankedCandidate>()
    var eq = 0
    for ((i, p) in exploitation.withIndex()) {
        interleaved.add(p)
        if ((i + 1) % every == 0 && eq < explorationQueue.size) {
            interleaved.add(explorationQueue[eq++])
        }
    }
    while (eq < explorationQueue.size) interleaved.add(explorationQueue[eq++])

    // ── Same-artist cap over the FINAL order (≤2 per 6-slot, incl. explore) ──
    val finalPicks = mutableListOf<RankedCandidate>()
    for (c in interleaved) {
        val last6Artists = finalPicks.takeLast(6).map { it.artist }
        val count = last6Artists.count { it == c.artist }
        if (count >= SessionConfig.MAX_SAME_ARTIST_PER6) continue // skip; backfill below
        finalPicks.add(c)
    }
    for (c in interleaved) {
        if (finalPicks.size >= requested) break
        if (finalPicks.any { it === c }) continue
        val last6 = finalPicks.takeLast(6).map { it.artist }
        if (last6.count { it == c.artist } >= SessionConfig.MAX_SAME_ARTIST_PER6) continue
        finalPicks.add(c)
    }

    // ── Vibe governance over the final list (the authority is total §7.2) ──
    // FLOW/PEAK vibe-lock: consecutive energies within ±tolerance (5% slack);
    // WIND_DOWN: no upward jumps; storm slots steer away from the storm band.
    val governed = mutableListOf<RankedCandidate>()
    for (c in finalPicks) {
        if (stormSlotsLeft > 0) {
            val away =
                if (stormEnergy >= 0.6) c.features.energy < stormEnergy - 0.1 else c.features.energy > stormEnergy + 0.1
            val better = finalPicks.any { o ->
                o !== c &&
                    governed.none { it === o } &&
                    (if (stormEnergy >= 0.6) o.features.energy < stormEnergy - 0.1 else o.features.energy > stormEnergy + 0.1)
            }
            if (!away && better) continue // defer to a better-steering pick
            stormSlotsLeft -= 1
            governed.add(c)
            continue
        }
        if (governed.isNotEmpty()) {
            val prev = governed.last()
            if (session.vibe == VibeState.FLOW || session.vibe == VibeState.PEAK) {
                if (abs(c.features.energy - prev.features.energy) > ENERGY_TOLERANCE + 0.05) continue
            }
            if (session.vibe == VibeState.WIND_DOWN) {
                if (c.features.energy > prev.features.energy + ENERGY_TOLERANCE) continue
            }
        }
        governed.add(c)
    }
    // Backfill when governance over-prunes — same-artist cap still applies.
    for (c in finalPicks) {
        if (governed.size >= requested) break
        if (governed.any { it === c }) continue
        val last6 = governed.takeLast(6).map { it.artist }
        if (last6.count { it == c.artist } >= SessionConfig.MAX_SAME_ARTIST_PER6) continue
        governed.add(c)
    }
    return governed.take(requested)
}

// ── Truthful explanations (§8.5) ───────────────────────────────────────

/**
 * Pick the reason code whose truth condition actually holds — in priority
 * order. Every emitted rec must pass its truth condition (unit-tested over
 * the full code table). Banned forever: any social-proof phrasing.
 */
fun truthCondition(
    c: CandidateLike,
    deps: EngineDeps,
    ctx: DecisionContext,
    lastServed: Map<String, Long>,
): ReasonCode {
    val profile = deps.profile
    val now = deps.now
    val artistKey = c.artist.trim().lowercase()

    // FLOW_NEXT: a DIRECTED transition from the seed whose weight sits
    // ABOVE THE MEDIAN of the seed's out-edges.
    val flowEdges = ctx.seedTrackIds.firstOrNull()?.let { profile.flowTracks[it] }
    if (flowEdges != null) {
        val w = flowEdges[c.trackId] ?: 0.0
        if (w > 0.0) {
            val weights = flowEdges.values.map { it }.sorted()
            val median = if (weights.isNotEmpty()) weights[weights.size / 2] else 0.0
            if (w > median) return ReasonCode.FLOW_NEXT
        }
    }

    // NEIGHBOR: co-play edge ABOVE THE MEDIAN of the seed's edges exists.
    val neighbors = ctx.seedTrackIds.firstOrNull()?.let { profile.coplayTracks[it] }
    if (neighbors != null) {
        val edge = neighbors[c.trackId] ?: 0.0
        val weights = neighbors.values.map { it }.sorted()
        val median = if (weights.isNotEmpty()) weights[weights.size / 2] else 0.0
        if (edge > median && edge > 0.0) return ReasonCode.NEIGHBOR
    }

    // BECAUSE_HEARTED: a hearted track by the same artist exists.
    val artistEntry = profile.artists[artistKey]
    if (artistEntry?.source == AffinitySource.HEART && artistEntry.evidenceCount >= 1) {
        return ReasonCode.BECAUSE_HEARTED
    }

    // BACK_FOR_MORE: replayed last week (7–14d ago; 7d is a hard block).
    val served = lastServed[c.trackId]
    if (served != null) {
        val age = now - served
        if (age >= 7 * 86_400_000L && age <= 14 * 86_400_000L) return ReasonCode.BACK_FOR_MORE
    }

    // BECAUSE_PLAYED: artist affinity in the top-10 AND ≥3 evidence events.
    val entry = profile.artists[artistKey]
    if (entry != null && entry.evidenceCount >= Normalization.MIN_EVIDENCE_FOR_EXPLAIN) {
        val top10 = topArtists(profile, now, Normalization.TOP_ARTIST_READ).map { it.artist }
        if (top10.contains(artistKey)) return ReasonCode.BECAUSE_PLAYED
    }

    // SOUND_ALIKE: the similarity pass sets sharedTagDims and enforces ≥2.
    if ((c.sharedTagDims ?: 0) >= SimilarityConfig.MIN_SHARED_TAGS) return ReasonCode.SOUND_ALIKE

    // FITS_BLOCK: current daypart cell matches the track's energy.
    val cell = profile.daypart["${ctx.block.wire}|${ctx.dayKind.wire}"]
    if (cell != null && abs(c.features.energy - cell.energyMean) <= maxOf(0.15, cell.energyStd)) {
        return ReasonCode.FITS_BLOCK
    }

    // SESSION_CONTINUITY: energy delta ≤0.2 from the current session energy.
    val dE = abs(c.features.energy - sessionEnergyOf(deps.session))
    if (dE <= ENERGY_TOLERANCE) return ReasonCode.SESSION_CONTINUITY

    return ReasonCode.FRESH_FIND
}

/** Human line for a reason code — the trust layer's voice (§15). */
fun reasonLine(code: ReasonCode, detail: String? = null): String = when (code) {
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

// ── helpers ─────────────────────────────────────────────────────────────

private fun genreAffinity(profile: TasteProfile, genre: String?, now: Long): Double {
    if (genre.isNullOrEmpty()) return 0.0
    val entry = profile.genres[genre.lowercase()] ?: return 0.0
    val ageDays = (now - entry.lastEventTs) / DAY_MS
    return entry.w * 0.5.pow(maxOf(0.0, ageDays) / HalfLife.GENRE)
}

private fun topLanguages(profile: TasteProfile, n: Int): List<String> =
    profile.languages.entries
        .sortedByDescending { it.value.w }
        .take(n)
        .map { it.key }

fun sessionEnergyOf(session: SessionState): Double {
    val t = session.energyTrajectory
    if (t.isEmpty()) return 0.5
    val n = t.size
    val third = maxOf(1, n / 3)
    val recent = t.takeLast(third)
    val mid = if (n > third) t.subList(maxOf(0, n - 2 * third), n - third) else emptyList()
    val old = if (n > 2 * third) t.subList(0, n - 2 * third) else emptyList()
    val wSum = (recent.size * 3 + mid.size * 2 + old.size * 1).toDouble().let { if (it == 0.0) 1.0 else it }
    return (recent.sum() * 3.0 + mid.sum() * 2.0 + old.sum() * 1.0) / wSum
}

/** Serve-recency map builder surfaces use (recent listens + explicit serves). */
fun buildServeRecency(
    listens: List<ListenRecord>,
    days: Int = Retention.REPLAY_WINDOW_DAYS,
    nowMs: Long = 0L,
): Map<String, Long> {
    val cutoff = (if (listens.isNotEmpty()) listens.last().startedTs else nowMs) - days * 86_400_000L
    val m = LinkedHashMap<String, Long>()
    for (l in listens) {
        if (l.startedTs < cutoff) continue
        val cur = m[l.trackId]
        if (cur == null || l.startedTs > cur) m[l.trackId] = l.startedTs
    }
    return m
}

/** ε for the CURRENT session (cold-start aware, §8.4 schedule). */
fun currentEpsilon(profile: TasteProfile, sessionIndex: Int): Double {
    if (sessionIndex <= 5) return Exploration.COLD_START_EPSILON
    return maxOf(Exploration.FLOOR_EPSILON, profile.exploration.epsilon)
}

/** Convert RankedCandidate list to plain rows for surfaces. */
fun toPicks(ranked: List<RankedCandidate>): List<ScoredPick> = ranked.map { r ->
    ScoredPick(
        trackId = r.trackId,
        artist = r.artist,
        score = Math.round(r.score * 1000.0) / 1000.0,
        reasonCode = r.reasonCode,
        explorationSlot = r.explorationSlot,
    )
}
