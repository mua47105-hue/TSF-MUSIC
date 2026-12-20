package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.GradeWeights
import com.tsf.music.core.model.ListenGrade
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * L2 — THE TASTE PROFILE (§6, "the brain's memory"), ported from
 * `src/ai/core/profile.ts`.
 *
 * Pure function: buildProfile(listens, events, sessions, opts) → profile.
 * Same inputs → same profile (replay-testable, §11.1).
 */

private const val DAY_MS: Double = 86_400_000.0

fun emptyProfile(now: Long): TasteProfile = TasteProfile(
    builtAt = now,
    sessionCount = 0,
    artists = LinkedHashMap(),
    genres = LinkedHashMap(),
    languages = LinkedHashMap(),
    eras = LinkedHashMap(),
    proxy = ProxyStats(
        energyPref = PreferenceMoment(0.5, 0.2),
        valencePref = PreferenceMoment(0.5, 0.2),
        tempoDist = TempoDist(0.34, 0.33, 0.33),
    ),
    daypart = LinkedHashMap(),
    activities = LinkedHashMap(),
    skipProfiles = LinkedHashMap(),
    coplayTracks = LinkedHashMap(),
    coplayArtists = LinkedHashMap(),
    flowTracks = LinkedHashMap(),
    clusters = Clusters(),
    exploration = ExplorationState(
        epsilon = Exploration.COLD_START_EPSILON,
        noveltyServed = 0,
        noveltyConverted = 0,
        lastScheduleTs = now,
        crossLanguageStreak = 0,
    ),
    corrections = Corrections(),
    boundaries = Boundaries(),
)

/** w ← w · 0.5^(ageDays / halfLife) — stated once, used everywhere (§6.2). */
fun decay(w: Double, ageDays: Double, halfLifeDays: Double): Double {
    if (halfLifeDays <= 0.0) return w
    return w * 0.5.pow(maxOf(0.0, ageDays) / halfLifeDays)
}

private fun bump(
    map: MutableMap<String, AffinityEntry>,
    key: String,
    w: Double,
    ts: Long,
    source: AffinitySource = AffinitySource.ORGANIC,
) {
    if (key.isEmpty()) return
    val cur = map[key]
    if (cur != null) {
        cur.w += w
        cur.lastEventTs = maxOf(cur.lastEventTs, ts)
        cur.evidenceCount += 1
        if (source == AffinitySource.HEART || source == AffinitySource.ONBOARDING) cur.source = source
    } else {
        map[key] = AffinityEntry(w, ts, 1, source)
    }
}

/** Grade → signed evidence for this listen (REPLAY carries the bonus). */
fun gradeWeight(grade: ListenGrade): Double = when (grade) {
    ListenGrade.REPLAY -> GradeWeights.COMPLETED + GradeWeights.REPLAY_BONUS
    ListenGrade.HEART -> GradeWeights.HEART
    ListenGrade.HEART_CONTRADICT -> GradeWeights.HEART_CONTRADICT
    ListenGrade.DOWNLOAD -> GradeWeights.DOWNLOAD
    ListenGrade.NOT_FOR_ME -> GradeWeights.NOT_FOR_ME_TRACK
    ListenGrade.INSTANT_REJECT -> GradeWeights.INSTANT_REJECT
    ListenGrade.EARLY_SKIP -> GradeWeights.EARLY_SKIP
    ListenGrade.MID_SKIP -> GradeWeights.MID_SKIP
    ListenGrade.LATE_SKIP -> GradeWeights.LATE_SKIP
    ListenGrade.COMPLETED -> GradeWeights.COMPLETED
}

fun normalizeArtist(artist: String?): String =
    (artist ?: "").lowercase().replace(Regex("\\s+"), " ").trim()

/** Language from a listen's language field (title heuristic lands later). */
private fun languageOf(l: ListenRecord): String {
    if (!l.language.isNullOrEmpty()) return l.language.lowercase()
    return "unknown"
}

private class BlockCellFold {
    val artists = LinkedHashMap<String, Double>()
    val genres = LinkedHashMap<String, Double>()
    val energies = mutableListOf<Double>()
    val valences = mutableListOf<Double>()
    val sessions = LinkedHashSet<String>()
}

/**
 * Full profile build. O(n) over listens + O(edges) for the co-play graph —
 * the perf budget test asserts a 90-day ~20k-event rebuild stays < 3 s.
 */
fun buildProfile(
    listens: List<ListenRecord>,
    events: List<LedgerEvent>,
    sessions: List<SessionRecord>,
    opts: BuildOptions,
): TasteProfile {
    val now = opts.now
    val p = emptyProfile(now)
    p.sessionCount = sessions.size
    p.corrections = opts.corrections ?: p.corrections

    // Onboarding seeds (§6.7): weight 3.0, heart-tier decay anchored at
    // FIRST-seen so re-seeding at `now` on every rebuild never immortalizes.
    val seedTs = opts.onboardingSeedTs ?: now
    for (artist in opts.onboardingSeeds) {
        val key = normalizeArtist(artist)
        if (key.isNotEmpty()) bump(p.artists, key, Onboarding.SEED_WEIGHT, seedTs, AffinitySource.ONBOARDING)
    }
    for (genre in opts.onboardingGenres) {
        val key = normalizeArtist(genre)
        if (key.isNotEmpty()) bump(p.genres, key, Onboarding.GENRE_SEED_WEIGHT, seedTs, AffinitySource.ONBOARDING)
    }

    // Heart / download / not-for-me discrete events.
    val heartTracks = LinkedHashSet<String>()
    val heartedArtistsByTrack = LinkedHashMap<String, String>()
    val instantRejectCount = LinkedHashMap<String, Int>()
    for (l in listens) {
        if (l.grade == ListenGrade.INSTANT_REJECT) {
            instantRejectCount[l.trackId] = (instantRejectCount[l.trackId] ?: 0) + 1
        }
    }
    for (e in events) {
        val artist = normalizeArtist(e.payload["artist"] as? String)
        when (e.type) {
            EventType.TRACK_LIKE -> {
                heartTracks.add(e.trackId ?: "")
                if (e.trackId != null) heartedArtistsByTrack[e.trackId] = artist
                if (artist.isNotEmpty()) bump(p.artists, artist, GradeWeights.HEART, e.ts, AffinitySource.HEART)
            }
            EventType.TRACK_DOWNLOAD -> {
                if (e.trackId != null) {
                    if (artist.isNotEmpty()) bump(p.artists, artist, GradeWeights.DOWNLOAD, e.ts, AffinitySource.HEART)
                }
            }
            EventType.SINGALONG_DWELL -> {
                if (e.trackId != null) {
                    // V5.3.0 BAR 7 — weak positive artist signal (attention, not a listen).
                    if (artist.isNotEmpty()) bump(p.artists, artist, SingalongDwell.WEIGHT, e.ts, AffinitySource.HEART)
                }
            }
            EventType.NOT_FOR_ME -> {
                if (e.trackId != null) {
                    if (artist.isNotEmpty()) {
                        bump(p.artists, artist, GradeWeights.NOT_FOR_ME_ARTIST, e.ts, AffinitySource.CORRECTION)
                    }
                    if (!p.corrections.mutedTracks.contains(e.trackId)) p.corrections.mutedTracks.add(e.trackId)
                }
            }
            else -> Unit
        }
    }

    // HEART_CONTRADICT: hearted track later instant-skipped ×2 → heart weight
    // for that artist's heart evidence collapses (§5.2).
    for ((trackId, count) in instantRejectCount) {
        if (count >= SkipThresholds.HEART_CONTRADICT_INSTANT_SKIPS && heartTracks.contains(trackId)) {
            val artist = heartedArtistsByTrack[trackId]
            if (!artist.isNullOrEmpty()) {
                bump(p.artists, artist, GradeWeights.HEART_CONTRADICT - GradeWeights.HEART, now)
            }
        }
    }

    // ── Pass 1: graded listens → affinities, daypart cells, proxy stats ──
    val blockCells = LinkedHashMap<String, BlockCellFold>()
    val proxyEnergies = mutableListOf<Double>()
    val proxyValences = mutableListOf<Double>()
    val tempoCount = mutableMapOf("slow" to 0, "mid" to 0, "fast" to 0)
    val playsByTrack = LinkedHashMap<String, Int>()
    val playsByArtist = LinkedHashMap<String, Int>()

    for (l in listens) {
        val artistKey = normalizeArtist(l.artist)
        if (artistKey.isEmpty()) continue
        val w = gradeWeight(l.grade)
        val split = BlameSplits.forGrade(l.grade)
        playsByTrack[l.trackId] = (playsByTrack[l.trackId] ?: 0) + 1
        playsByArtist[artistKey] = (playsByArtist[artistKey] ?: 0) + 1

        if (split != null) {
            bump(p.artists, artistKey, w * split.artist, l.startedTs)
            // Track-level evidence lives in skipProfiles + genre/mood pseudo-genres.
            val moodW = w * split.mood * 0.5
            if (moodW != 0.0) {
                if (l.energy >= 0.65) bump(p.genres, "__high_energy", moodW, l.startedTs)
                else if (l.energy <= 0.35) bump(p.genres, "__low_energy", moodW, l.startedTs)
                if (l.valence >= 0.65) bump(p.genres, "__positive", moodW * 0.6, l.startedTs)
                else if (l.valence <= 0.35) bump(p.genres, "__melancholy", moodW * 0.6, l.startedTs)
            }
            if (!l.genre.isNullOrEmpty()) {
                val genre = l.genre.lowercase()
                bump(p.genres, genre, w * 0.3, l.startedTs)
                // Phase 1 — captured (free) genre evidence: positive grades only.
                if (w > 0) bump(p.genres, genre, CAPTURED_GENRE_WEIGHT, l.startedTs)
            }
        }

        val lang = languageOf(l)
        if (lang != "unknown") bump(p.languages, lang, w * 0.4 + 0.2, l.startedTs)
        bump(p.eras, eraOf(l.year), w * 0.3, l.startedTs)

        // Daypart cell (session's block decides — the room, not the clock).
        val cellKey = "${blockOf(l.startedTs).wire}|${dayKindOf(l.startedTs).wire}"
        val cell = blockCells.getOrPut(cellKey) { BlockCellFold() }
        cell.sessions.add(l.sessionId)
        if (w > 0) {
            val ageDays = (now - l.startedTs) / DAY_MS
            val wDecayed = decay(w, ageDays, HalfLife.DAYPART_CELL)
            cell.artists[artistKey] = (cell.artists[artistKey] ?: 0.0) + wDecayed
            if (!l.genre.isNullOrEmpty()) {
                val genre = l.genre.lowercase()
                cell.genres[genre] = (cell.genres[genre] ?: 0.0) + wDecayed
            }
            cell.energies.add(l.energy)
            cell.valences.add(l.valence)
        }

        // Proxy preference stats from positive listens only.
        if (w > 0.5) {
            proxyEnergies.add(l.energy)
            proxyValences.add(l.valence)
            val t = if (l.energy < 0.35) "slow" else if (l.energy < 0.65) "mid" else "fast"
            tempoCount[t] = (tempoCount[t] ?: 0) + 1
        }

        // Per-track skip profile histogram (§5.2).
        val sp = p.skipProfiles.getOrPut(l.trackId) {
            SkipProfileEntry(MutableList(10) { 0 }, 0)
        }
        val bucket = (l.skipBucket ?: maxOf(1, kotlin.math.ceil(l.completionRatio * 10.0).toInt())) - 1
        sp.buckets[minOf(9, maxOf(0, bucket))] += 1
        sp.listens += 1
    }

    // ── Pass 2: co-play adjacency (§7.3) — consecutive listens in a session ──
    val trackEdgeW = LinkedHashMap<String, Double>() // "a|b" (a<b) → weight
    val flowEdgeW = LinkedHashMap<String, Double>() // "a>b" (a→b, order matters)
    val flowCells = LinkedHashMap<String, MutableMap<String, Int>>()
    val artistAdj = LinkedHashMap<String, MutableMap<String, Double>>()
    val bySession = LinkedHashMap<String, MutableList<ListenRecord>>()
    for (l in listens) {
        bySession.getOrPut(l.sessionId) { mutableListOf() }.add(l)
    }
    for (arr in bySession.values) {
        arr.sortBy { it.startedTs }
        for (i in 1 until arr.size) {
            val a = arr[i - 1]
            val b = arr[i]
            val ageDays = (now - b.startedTs) / DAY_MS
            val wDecayed = decay(1.0, ageDays, HalfLife.COPLAY_EDGE)
            if (wDecayed < 0.02) continue
            val key = if (a.trackId < b.trackId) "${a.trackId}|${b.trackId}" else "${b.trackId}|${a.trackId}"
            val damp = 1.0 + log2(((playsByTrack[a.trackId] ?: 1) + (playsByTrack[b.trackId] ?: 1)).toDouble())
            trackEdgeW[key] = (trackEdgeW[key] ?: 0.0) + wDecayed / damp
            if (a.trackId != b.trackId) {
                val dirKey = "${a.trackId}>${b.trackId}"
                flowEdgeW[dirKey] = (flowEdgeW[dirKey] ?: 0.0) + wDecayed / damp
                val cellKey2 = "${blockOf(b.startedTs).wire}|${dayKindOf(b.startedTs).wire}"
                val cells = flowCells.getOrPut(dirKey) { LinkedHashMap() }
                cells[cellKey2] = (cells[cellKey2] ?: 0) + 1
            }
            val aKey = normalizeArtist(a.artist)
            val bKey = normalizeArtist(b.artist)
            if (aKey.isNotEmpty() && bKey.isNotEmpty() && aKey != bKey) {
                val dampA = 1.0 + log2(((playsByArtist[aKey] ?: 1) + (playsByArtist[bKey] ?: 1)).toDouble())
                addEdge(artistAdj, aKey, bKey, wDecayed / dampA)
                addEdge(artistAdj, bKey, aKey, wDecayed / dampA)
            }
        }
    }

    // Re-key co-play edges into per-track adjacency (bounded top-5000 edges).
    val trackAdj = LinkedHashMap<String, MutableMap<String, Double>>()
    val flatTrackEdges = trackEdgeW.entries.map { (key, w) ->
        val sep = key.indexOf('|')
        Triple(key.substring(0, sep), key.substring(sep + 1), w)
    }.sortedByDescending { it.third }.take(5000)
    for ((a, b, w) in flatTrackEdges) {
        addEdge(trackAdj, a, b, w)
        addEdge(trackAdj, b, a, w)
    }
    p.coplayTracks = trackAdj
    // Artist graph bounded to its top-2000 nodes (Appendix B contract).
    val artistEntries = LinkedHashMap<String, MutableMap<String, Double>>()
    for ((k, v) in artistAdj) {
        if (artistEntries.size >= 2000) break
        artistEntries[k] = v
    }
    p.coplayArtists = artistEntries

    // ── Phase 4 — prune the directed flow graph ─────────────────────────
    val flatFlow = flowEdgeW.entries.map { (key, w) ->
        val gt = key.indexOf('>')
        FlowEdge(key.substring(0, gt), key.substring(gt + 1), w, key)
    }.filter { it.from.isNotEmpty() && it.to.isNotEmpty() && it.w >= Flow.EDGE_WEIGHT_FLOOR }
        .sortedWith(compareByDescending<FlowEdge> { it.w }.thenBy { it.key })
        .take(Flow.GLOBAL_EDGE_CAP)
    val flowAdj = LinkedHashMap<String, MutableMap<String, Double>>()
    val perNodeOut = LinkedHashMap<String, Int>()
    for (e in flatFlow) {
        if ((perNodeOut[e.from] ?: 0) >= Flow.OUT_EDGE_CAP) continue
        var w = e.w
        val cells = flowCells[e.key]
        if (cells != null) {
            for (count in cells.values) {
                if (count >= Flow.DAYPART_BONUS_MIN_COUNT) {
                    w *= Flow.DAYPART_BONUS_MULTIPLIER
                    break
                }
            }
        }
        addEdge(flowAdj, e.from, e.to, w)
        perNodeOut[e.from] = (perNodeOut[e.from] ?: 0) + 1
    }
    p.flowTracks = flowAdj

    // ── Daypart matrix cells ─────────────────────────────────────────────
    for ((key, cell) in blockCells) {
        val decayedArtists = LinkedHashMap<String, Double>()
        for ((artist, w) in cell.artists) decayedArtists[artist] = w
        val eMean = mean(cell.energies) ?: 0.5
        val vMean = mean(cell.valences) ?: 0.5
        p.daypart[key] = BlockCell(
            artistWeights = decayedArtists,
            genreWeights = cell.genres,
            energyMean = eMean,
            energyStd = std(cell.energies, eMean) ?: 0.2,
            valenceMean = vMean,
            valenceStd = std(cell.valences, vMean) ?: 0.2,
            sessionCount = cell.sessions.size,
        )
    }

    // ── Proxy preference moments ──────────────────────────────────────────
    if (proxyEnergies.isNotEmpty()) {
        val em = mean(proxyEnergies)!!
        val vm = mean(proxyValences)!!
        p.proxy = ProxyStats(
            energyPref = PreferenceMoment(em, std(proxyEnergies, em) ?: 0.2),
            valencePref = PreferenceMoment(vm, std(proxyValences, vm) ?: 0.2),
            tempoDist = normTempo(tempoCount),
        )
    }

    // ── Clusters (§6.5) ───────────────────────────────────────────────────
    p.clusters.artistClusters = labelPropagation(artistAdj, playsByArtist).toMutableList()
    p.clusters.moodCells = moodKMeans(listens).toMutableList()

    // ── Exploration schedule (§8.4) ───────────────────────────────────────
    val exposures = events.filter { it.type == EventType.REC_EXPOSURE }
    val freshExposed = exposures.filter { it.payload["exploration"] == true }
    var converted = 0
    val exposedIds = freshExposed.map { it.trackId ?: "" }.toSet()
    for (l in listens) {
        if (l.explorationSlot &&
            (l.grade == ListenGrade.COMPLETED || l.grade == ListenGrade.REPLAY || l.grade == ListenGrade.LATE_SKIP)
        ) {
            if (exposedIds.contains(l.trackId)) converted += 1
        }
    }
    val mature = sessions.size >= Onboarding.FIRST_SESSIONS_EXPLORE
    var eps: Double = if (mature) Exploration.MATURE_EPSILON else Exploration.COLD_START_EPSILON
    if (freshExposed.size >= 20) {
        val weeks = maxOf(
            1L,
            Math.round((now - (sessions.firstOrNull()?.startTs ?: now)) / (7.0 * DAY_MS)),
        ).toInt()
        val rate = converted.toDouble() / freshExposed.size
        if (rate < Exploration.CONVERSION_TARGET) {
            eps = maxOf(Exploration.FLOOR_EPSILON, Exploration.MATURE_EPSILON - Exploration.AUTO_DROP_PER_WEEK * weeks)
        }
    }
    p.exploration = ExplorationState(
        epsilon = eps,
        noveltyServed = freshExposed.size,
        noveltyConverted = converted,
        lastScheduleTs = now,
        crossLanguageStreak = 0,
    )

    // ── Boundary calibration (§6.3, after day 14) ─────────────────────────
    val firstTs = if (listens.isNotEmpty()) listens[0].startedTs else now
    if ((now - firstTs) / DAY_MS >= BOUNDARY_CALIBRATION_MIN && listens.size >= 60) {
        p.boundaries = calibrateBoundaries(listens)
    }

    return p
}

private data class FlowEdge(val from: String, val to: String, val w: Double, val key: String)

// ── helpers ─────────────────────────────────────────────────────────────

private fun addEdge(
    adj: MutableMap<String, MutableMap<String, Double>>,
    from: String,
    to: String,
    w: Double,
) {
    val cur = adj.getOrPut(from) { LinkedHashMap() }
    cur[to] = (cur[to] ?: 0.0) + w
}

private fun mean(xs: List<Double>): Double? {
    if (xs.isEmpty()) return null
    var sum = 0.0
    for (x in xs) sum += x
    return sum / xs.size
}

private fun std(xs: List<Double>, mu: Double): Double? {
    if (xs.size < 2) return null
    var s = 0.0
    for (x in xs) s += (x - mu) * (x - mu)
    return sqrt(s / xs.size)
}

private fun normTempo(c: Map<String, Int>): TempoDist {
    val slow = c["slow"] ?: 0
    val mid = c["mid"] ?: 0
    val fast = c["fast"] ?: 0
    val total = (slow + mid + fast).toDouble().let { if (it == 0.0) 1.0 else it }
    return TempoDist(slow / total, mid / total, fast / total)
}

/**
 * Artist clusters via label propagation (3 iterations, no tree library —
 * §6.5). Deterministic: iteration order is insertion order.
 */
fun labelPropagation(
    adj: Map<String, Map<String, Double>>,
    playsByArtist: Map<String, Int>,
): List<ArtistCluster> {
    val nodes = adj.keys.toList()
    if (nodes.size < 3) return emptyList()
    val labels = LinkedHashMap<String, String>()
    for (n in nodes) labels[n] = n

    for (iter in 0 until 3) {
        for (n in nodes) {
            val edges = adj[n] ?: emptyMap()
            val votes = LinkedHashMap<String, Double>()
            for ((other, w) in edges) {
                val lbl = labels[other] ?: other
                votes[lbl] = (votes[lbl] ?: 0.0) + w
            }
            if (votes.isNotEmpty()) {
                // Tie-break by total play weight → stable clusters.
                var best: String? = null
                var bestW = -1.0
                for ((lbl, w) in votes) {
                    if (w > bestW || (w == bestW && (playsByArtist[lbl] ?: 0) > (playsByArtist[best ?: ""] ?: 0))) {
                        best = lbl
                        bestW = w
                    }
                }
                if (best != null) labels[n] = best
            }
        }
    }

    val groups = LinkedHashMap<String, MutableList<String>>()
    for (n in nodes) {
        val lbl = labels[n] ?: n
        groups.getOrPut(lbl) { mutableListOf() }.add(n)
    }
    return groups.entries
        .filter { it.value.size >= 2 }
        .map { (lbl, members) ->
            ArtistCluster(
                id = "ac-${lbl.take(24)}",
                label = titleCase(lbl),
                artistIds = members.toList(),
            )
        }
}

/** k-means (k∈4..6 by spread) over (energy, valence) of listened tracks. */
fun moodKMeans(listens: List<ListenRecord>, seed: Int = 42): List<MoodCell> {
    val pts = listens
        .filter { it.completionRatio > 0.5 }
        .map { MoodPoint3(it.energy, it.valence, it.trackId) }
    if (pts.size < 12) return emptyList()

    // Deterministic seeding: spread picks across the sorted-by-energy list.
    val k = if (pts.size >= 40) 6 else 4
    val centers = mutableListOf<MoodCenter>()
    val sorted = pts.sortedWith(compareBy<MoodPoint3> { it.e }.thenBy { it.v })
    for (i in 0 until k) {
        val idx = minOf(sorted.size - 1, kotlin.math.floor(((i + 0.5) / k) * sorted.size).toInt())
        centers.add(MoodCenter(sorted[idx].e, sorted[idx].v))
    }

    var assign = MutableList(pts.size) { 0 }
    for (iter in 0 until 8) {
        // Assign.
        assign = pts.map { p ->
            var best = 0
            var bd = Double.POSITIVE_INFINITY
            centers.forEachIndexed { ci, c ->
                val d = (p.e - c.e) * (p.e - c.e) + (p.v - c.v) * (p.v - c.v)
                if (d < bd) {
                    bd = d
                    best = ci
                }
            }
            best
        }.toMutableList()
        // Update.
        val sums = centers.map { Sum3(0.0, 0.0, 0) }.toMutableList()
        pts.forEachIndexed { i, p ->
            val s = sums[assign[i]]
            s.e += p.e
            s.v += p.v
            s.n += 1
        }
        centers.forEachIndexed { ci, c ->
            if (sums[ci].n > 0) {
                c.e = sums[ci].e / sums[ci].n
                c.v = sums[ci].v / sums[ci].n
            }
        }
    }

    val cells = centers.mapIndexed { ci, c ->
        MoodCell(
            id = "mood-$ci",
            label = moodLabel(c.e, c.v),
            energyCenter = round2(c.e),
            valenceCenter = round2(c.v),
            trackIds = pts.withIndex().filter { (i, _) -> assign[i] == ci }.map { it.value.id },
        )
    }
    return cells.filter { it.trackIds.size >= 3 }
}

private data class MoodPoint3(val e: Double, val v: Double, val id: String)
private class MoodCenter(var e: Double, var v: Double)
private class Sum3(var e: Double, var v: Double, var n: Int)

fun moodLabel(e: Double, v: Double): String = when {
    e >= 0.65 && v >= 0.6 -> "euphoric"
    e >= 0.65 && v < 0.45 -> "intense"
    e >= 0.45 && v >= 0.55 -> "upbeat"
    e >= 0.45 && v < 0.45 -> "brooding"
    e < 0.45 && v >= 0.55 -> "serene"
    e < 0.45 && v < 0.45 -> "melancholy"
    else -> "balanced"
}

private fun round2(x: Double): Double = Math.round(x * 100.0) / 100.0

private fun titleCase(s: String): String =
    Regex("\\b\\w").replace(s) { it.value.uppercase() }

/**
 * Personal block-boundary calibration (§6.3): the user's own listen-density
 * edges shift each boundary ±90 min. Light method: median listen hour within
 * ±90 min of the default edge.
 */
private fun calibrateBoundaries(listens: List<ListenRecord>): Boundaries {
    val out = Boundaries()
    data class Edge(val kind: DayKind, val block: BlockName, val hour: Int)
    val edges = listOf(
        Edge(DayKind.WEEKDAY, BlockName.MORNING, 5),
        Edge(DayKind.WEEKDAY, BlockName.AFTERNOON, 11),
        Edge(DayKind.WEEKDAY, BlockName.EVENING, 16),
        Edge(DayKind.WEEKDAY, BlockName.NIGHT, 20),
        Edge(DayKind.WEEKEND, BlockName.MORNING, 7),
        Edge(DayKind.WEEKEND, BlockName.AFTERNOON, 13),
        Edge(DayKind.WEEKEND, BlockName.EVENING, 18),
        Edge(DayKind.WEEKEND, BlockName.NIGHT, 22),
    )
    for (edge in edges) {
        val near = listens
            .filter { dayKindOf(it.startedTs) == edge.kind }
            .map { localClockHours(it.startedTs) }
            .filter { kotlin.math.abs(it - edge.hour) <= 1.5 }
            .sorted()
        if (near.size >= 10) {
            val median = near[near.size / 2]
            val offsetMin = clamp((median - edge.hour) * 60.0, -90.0, 90.0)
            if (kotlin.math.abs(offsetMin) >= 15.0) {
                out.forDay(edge.kind)[edge.block] = Math.round(offsetMin).toInt()
            }
        }
    }
    return out
}

/** Top-N artists after decay + sqrt normalization (§6.2 read shape). */
fun topArtists(p: TasteProfile, now: Long, n: Int = 10): List<ArtistRank> {
    return p.artists.entries
        .map { (artist, e) ->
            val hl = if (e.source == AffinitySource.HEART || e.source == AffinitySource.ONBOARDING) {
                HalfLife.HEART
            } else {
                HalfLife.ARTIST
            }
            ArtistRank(artist, decay(e.w, (now - e.lastEventTs) / 86_400_000.0, hl))
        }
        .filter { !p.corrections.mutedArtists.contains(it.artist) }
        .map { ArtistRank(it.artist, sqrt(maxOf(0.0, it.w))) }
        .sortedByDescending { it.w }
        .take(n)
}

/** Normalized (0..1) artist affinity from the profile (sqrt-damped, §6.2). */
fun artistAffinity(profile: TasteProfile, artist: String, now: Long): Double {
    val key = artist.trim().lowercase()
    val entry = profile.artists[key] ?: return 0.0
    val halfLife = if (entry.source == AffinitySource.HEART || entry.source == AffinitySource.ONBOARDING) {
        HalfLife.HEART
    } else {
        HalfLife.ARTIST
    }
    val ageDays = (now - entry.lastEventTs) / 86_400_000.0
    val decayed = entry.w * 0.5.pow(maxOf(0.0, ageDays) / halfLife)
    val boost = profile.corrections.boosts[key] ?: 1.0
    return sqrt(maxOf(0.0, decayed)) * boost
}
