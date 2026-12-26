package com.tsf.music.core.mindbeat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * L6 — TRUST & DATA OWNERSHIP, ported from the kill switch, resetProfile()
 * and exportJSON() contracts in `src/ai/mindbeat.ts` (invariant C48) plus
 * the cold-start snapshot/deferred-rebuild path (C49).
 *
 * • Export JSON = profile + 180d listens + sessions (aggregates only — no
 *   raw events, no URLs, no device ids).
 * • Kill switch (`intelligenceDisabled`) persists across restarts and
 *   cancels pending bandit writes on disable.
 * • resetProfile wipes corrections/events/listens/sessions/caches and
 *   rebuilds an empty profile.
 */

interface TrustKV {
    suspend fun get(key: String): Any?
    suspend fun put(key: String, value: Any?)
}

/** Deterministic in-memory TrustKV (restart tests reuse one instance). */
class MemoryTrustKV : TrustKV {
    private val lock = Mutex()
    private val values = LinkedHashMap<String, Any?>()

    override suspend fun get(key: String): Any? = lock.withLock { values[key] }

    override suspend fun put(key: String, value: Any?) = lock.withLock {
        values[key] = value
    }
}

private const val TRUST_KEY_DISABLED = "intelligenceDisabled"
private const val TRUST_KEY_SNAPSHOT = "profileSnapshot"
private const val TRUST_KEY_ONBOARDING_ARTISTS = "onboardingSeeds"
private const val TRUST_KEY_ONBOARDING_GENRES = "onboardingGenres"
private const val TRUST_KEY_ONBOARDING_TS = "onboardingSeedTs"
private const val TRUST_KEY_CORRECTIONS = "corrections"

/** Snapshot-first cold-start handle — the rebuild runs behind first paint. */
data class ColdStartHandle(
    val syncMs: Double,
    val usedSnapshot: Boolean,
    val deferredRebuild: suspend () -> TasteProfile,
)

class MindbeatTrust(
    private val kv: TrustKV,
    private val ledger: LedgerStore? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Pending bandit writes die with the kill switch. */
    private val onKillSwitch: (() -> Unit)? = null,
    /** Surface cache eviction hook (app wires this to its memoized caches). */
    private val onCacheClear: (() -> Unit)? = null,
    private val onFailure: (String, Throwable) -> Unit = { _, _ -> },
) {
    var profile: TasteProfile = emptyProfile(clock())
        private set

    var disabled: Boolean = false
        private set

    var brain: SessionBrain = SessionBrain(clock())
        private set

    var mixesCache: Any? = null
        internal set
    var nowSoundCache: Any? = null
        internal set
    var riseCache: Any? = null
        internal set

    private val listeners = mutableListOf<(TasteProfile) -> Unit>()

    /**
     * #148: serializes profile mutations/snapshot writes against reset.
     * A rebuild captures [profileGeneration] before reading the ledger and
     * applies its result only if no reset landed in the meantime.
     */
    private val profileMutex = Mutex()

    @Volatile
    private var generationCounter: Long = 0L

    fun addListener(fn: (TasteProfile) -> Unit) {
        listeners.add(fn)
    }

    /** Current reset epoch for profile rebuilds (#148). */
    fun profileGeneration(): Long = generationCounter

    /**
     * Cold-start slice: synchronously load `intelligenceDisabled` + the
     * cached `profileSnapshot`, then return a deferred rebuild so the
     * first read never pays a hidden profile rebuild (C49 <80ms).
     */
    suspend fun coldStart(now: Long = clock(), rebuild: suspend () -> TasteProfile): ColdStartHandle {
        val t0 = System.nanoTime()
        disabled = kv.get(TRUST_KEY_DISABLED) == true
        val snapshot = kv.get(TRUST_KEY_SNAPSHOT) as? TasteProfile
        val usedSnapshot = snapshot != null && snapshot.builtAt > 0
        profile = if (snapshot != null && snapshot.builtAt > 0) snapshot else emptyProfile(now)
        brain = SessionBrain(now)
        val syncMs = (System.nanoTime() - t0) / 1_000_000.0
        val generation = generationCounter
        return ColdStartHandle(
            syncMs = syncMs,
            usedSnapshot = usedSnapshot,
            deferredRebuild = {
                val rebuilt = rebuild()
                if (applyProfileIfCurrent(rebuilt, generation)) rebuilt else profile
            },
        )
    }

    /** Persist a freshly rebuilt profile snapshot and notify listeners. */
    suspend fun updateProfile(value: TasteProfile) {
        profileMutex.withLock {
            profile = value
            kv.put(TRUST_KEY_SNAPSHOT, value)
            listeners.forEach { it(value) }
        }
    }

    /**
     * Persist [value] only when [generation] still matches the current reset
     * epoch. Serialized with [resetProfile] so a rebuild that began before a
     * reset can never resurrect the wiped profile or snapshot (#148).
     */
    suspend fun applyProfileIfCurrent(value: TasteProfile, generation: Long): Boolean =
        profileMutex.withLock {
            if (generation != generationCounter) return@withLock false
            profile = value
            kv.put(TRUST_KEY_SNAPSHOT, value)
            listeners.forEach { it(value) }
            true
        }

    /** Taste DNA action (§6.6): boost an artist ×2 and persist corrections. */
    suspend fun boostArtist(artist: String) {
        val key = normalizeArtist(artist)
        if (key.isEmpty()) return
        profileMutex.withLock {
            profile.corrections.boosts[key] = 2.0
            persistCorrectionsLocked()
        }
    }

    /** Taste DNA action (§6.6): mute an artist and persist corrections. */
    suspend fun muteArtist(artist: String) {
        val key = normalizeArtist(artist)
        if (key.isEmpty()) return
        profileMutex.withLock {
            if (!profile.corrections.mutedArtists.contains(key)) {
                profile.corrections.mutedArtists.add(key)
            }
            persistCorrectionsLocked()
        }
    }

    /** Taste DNA action (§6.6): un-mute an artist and persist corrections. */
    suspend fun unmuteArtist(artist: String) {
        val key = normalizeArtist(artist)
        if (key.isEmpty()) return
        profileMutex.withLock {
            profile.corrections.mutedArtists.removeAll { it == key }
            persistCorrectionsLocked()
        }
    }

    private suspend fun persistCorrectionsLocked() {
        kv.put(TRUST_KEY_CORRECTIONS, profile.corrections)
        kv.put(TRUST_KEY_SNAPSHOT, profile)
        listeners.forEach { it(profile) }
    }

    /** Kill switch: disable all recommendations (classic-only, §10.4). */
    suspend fun setDisabled(off: Boolean) {
        disabled = off
        kv.put(TRUST_KEY_DISABLED, off)
        // A dead intelligence layer never writes after death: pending
        // bandit arm updates + debounce timers die with the switch.
        if (off) onKillSwitch?.invoke()
    }

    suspend fun isDisabled(): Boolean {
        if (disabled) return true
        val v = kv.get(TRUST_KEY_DISABLED)
        disabled = v == true
        return disabled
    }

    /** Reset the whole taste model (one button, §6.6). */
    suspend fun resetProfile(now: Long = clock()) {
        profileMutex.withLock {
            try {
                kv.put(TRUST_KEY_ONBOARDING_ARTISTS, emptyList<String>())
                kv.put(TRUST_KEY_ONBOARDING_GENRES, emptyList<String>())
                kv.put(TRUST_KEY_ONBOARDING_TS, now)
                kv.put(TRUST_KEY_CORRECTIONS, Corrections())
                profile = emptyProfile(now)
                kv.put(TRUST_KEY_SNAPSHOT, profile)
                try {
                    ledger?.deleteEventsBefore(now)
                    ledger?.deleteListensBefore(now)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    onFailure("trust.reset.ledger", t)
                }
                // Sessions + surface caches reset too — nothing pre-reset survives.
                try {
                    val sessions = ledger?.getSessions() ?: emptyList()
                    for (s in sessions) {
                        ledger?.upsertSession(s.copy(trackCount = 0, totalListenMs = 0.0, endTs = s.startTs))
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    onFailure("trust.reset.sessions", t)
                }
                mixesCache = null
                nowSoundCache = null
                riseCache = null
                onCacheClear?.invoke()
                brain = SessionBrain(now)
            } finally {
                // Bump last so every rebuild that captured an older epoch —
                // including one racing the ledger wipe — is rejected (#148).
                generationCounter += 1
            }
            listeners.forEach { it(profile) }
        }
    }

    /** Export: full profile + ledger as JSON (the user's data, literally). */
    suspend fun exportJSON(now: Long = clock()): String {
        val cutoff = now - 180L * 86_400_000L
        val listens = try {
            ledger?.getListens(cutoff) ?: emptyList()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onFailure("trust.export.listens", t)
            emptyList()
        }
        val sessions = try {
            ledger?.getSessions(cutoff) ?: emptyList()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onFailure("trust.export.sessions", t)
            emptyList()
        }
        return exportProfileJson(profile, listens, sessions, now)
    }
}

// ── JSON encoders — aggregates only (C48) ───────────────────────────────

private fun anyToJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to anyToJson(v) })
    is Iterable<*> -> JsonArray(value.map { anyToJson(it) })
    is Array<*> -> JsonArray(value.map { anyToJson(it) })
    else -> JsonPrimitive(value.toString())
}

private fun affinityEntryJson(e: AffinityEntry): JsonObject = buildJsonObject {
    put("w", e.w)
    put("lastEventTs", e.lastEventTs)
    put("evidenceCount", e.evidenceCount)
    put("source", e.source.wire)
}

private fun affinityMapJson(map: Map<String, AffinityEntry>): JsonObject = buildJsonObject {
    for ((k, v) in map) put(k, affinityEntryJson(v))
}

private fun nestedNumberMapJson(map: Map<String, Map<String, Double>>): JsonObject = buildJsonObject {
    for ((k, v) in map) {
        putJsonObject(k) {
            for ((nk, nv) in v) put(nk, nv)
        }
    }
}

private fun blockCellJson(cell: BlockCell): JsonObject = buildJsonObject {
    putJsonObject("artistWeights") {
        for ((k, v) in cell.artistWeights) put(k, v)
    }
    putJsonObject("genreWeights") {
        for ((k, v) in cell.genreWeights) put(k, v)
    }
    put("energyMean", cell.energyMean)
    put("energyStd", cell.energyStd)
    put("valenceMean", cell.valenceMean)
    put("valenceStd", cell.valenceStd)
    put("sessionCount", cell.sessionCount)
}

private fun profileJson(p: TasteProfile): JsonObject = buildJsonObject {
    put("builtAt", p.builtAt)
    put("sessionCount", p.sessionCount)
    put("artists", affinityMapJson(p.artists))
    put("genres", affinityMapJson(p.genres))
    put("languages", affinityMapJson(p.languages))
    put("eras", affinityMapJson(p.eras))
    putJsonObject("proxy") {
        putJsonObject("energyPref") {
            put("mean", p.proxy.energyPref.mean)
            put("std", p.proxy.energyPref.std)
        }
        putJsonObject("valencePref") {
            put("mean", p.proxy.valencePref.mean)
            put("std", p.proxy.valencePref.std)
        }
        putJsonObject("tempoDist") {
            put("slow", p.proxy.tempoDist.slow)
            put("mid", p.proxy.tempoDist.mid)
            put("fast", p.proxy.tempoDist.fast)
        }
    }
    putJsonObject("daypart") {
        for ((k, v) in p.daypart) put(k, blockCellJson(v))
    }
    put("activities", anyToJson(p.activities))
    putJsonObject("skipProfiles") {
        for ((k, v) in p.skipProfiles) {
            putJsonObject(k) {
                putJsonArray("buckets") { for (b in v.buckets) add(JsonPrimitive(b)) }
                put("listens", v.listens)
            }
        }
    }
    put("coplayTracks", nestedNumberMapJson(p.coplayTracks))
    put("coplayArtists", nestedNumberMapJson(p.coplayArtists))
    put("flowTracks", nestedNumberMapJson(p.flowTracks))
    putJsonObject("clusters") {
        putJsonArray("artistClusters") {
            for (c in p.clusters.artistClusters) {
                add(
                    buildJsonObject {
                        put("id", c.id)
                        put("label", c.label)
                        putJsonArray("artistIds") { for (a in c.artistIds) add(JsonPrimitive(a)) }
                    },
                )
            }
        }
        putJsonArray("moodCells") {
            for (c in p.clusters.moodCells) {
                add(
                    buildJsonObject {
                        put("id", c.id)
                        put("label", c.label)
                        put("energyCenter", c.energyCenter)
                        put("valenceCenter", c.valenceCenter)
                        putJsonArray("trackIds") { for (t in c.trackIds) add(JsonPrimitive(t)) }
                    },
                )
            }
        }
    }
    putJsonObject("exploration") {
        put("epsilon", p.exploration.epsilon)
        put("noveltyServed", p.exploration.noveltyServed)
        put("noveltyConverted", p.exploration.noveltyConverted)
        put("lastScheduleTs", p.exploration.lastScheduleTs)
        put("crossLanguageStreak", p.exploration.crossLanguageStreak)
    }
    putJsonObject("corrections") {
        putJsonArray("mutedArtists") { for (a in p.corrections.mutedArtists) add(JsonPrimitive(a)) }
        putJsonArray("mutedTracks") { for (t in p.corrections.mutedTracks) add(JsonPrimitive(t)) }
        putJsonObject("boosts") { for ((k, v) in p.corrections.boosts) put(k, v) }
        putJsonArray("wrongLabels") { for (w in p.corrections.wrongLabels) add(JsonPrimitive(w)) }
    }
    putJsonObject("boundaries") {
        putJsonObject("weekday") { for ((k, v) in p.boundaries.weekday) put(k.wire, v) }
        putJsonObject("weekend") { for ((k, v) in p.boundaries.weekend) put(k.wire, v) }
    }
}

private fun listenJson(l: ListenRecord): JsonObject = buildJsonObject {
    put("trackId", l.trackId)
    l.artistId?.let { put("artistId", it) }
    put("artist", l.artist)
    l.title?.let { put("title", it) }
    l.language?.let { put("language", it) }
    l.genre?.let { put("genre", it) }
    l.year?.let { put("year", it) }
    put("energy", l.energy)
    put("valence", l.valence)
    put("sessionId", l.sessionId)
    put("surface", l.surface.wire)
    put("startedTs", l.startedTs)
    put("listenedMs", l.listenedMs)
    put("durationMs", l.durationMs)
    put("completionRatio", l.completionRatio)
    put("grade", l.grade.wire)
    l.skipBucket?.let { put("skipBucket", it) }
    put("wasRecommended", l.wasRecommended)
    l.reasonCode?.let { put("reasonCode", it.wire) }
    put("explorationSlot", l.explorationSlot)
}

private fun sessionJson(s: SessionRecord): JsonObject = buildJsonObject {
    put("id", s.id)
    put("startTs", s.startTs)
    s.endTs?.let { put("endTs", it) }
    put("daypart", s.daypart.wire)
    put("dayKind", s.dayKind.wire)
    put("trackCount", s.trackCount)
    put("totalListenMs", s.totalListenMs)
}

/** Persistable profile snapshot codec used by the app TrustKV store (C48/C49). */
fun tasteProfileToJson(profile: TasteProfile): String =
    Json.encodeToString(JsonObject.serializer(), profileJson(profile))

/**
 * Pure export encoder: profile aggregates + listens + sessions + timestamp.
 * Deliberately omits raw events, URLs and device identifiers.
 */
fun exportProfileJson(
    profile: TasteProfile,
    listens: List<ListenRecord>,
    sessions: List<SessionRecord>,
    now: Long = System.currentTimeMillis(),
): String {
    val root = buildJsonObject {
        put("profile", profileJson(profile))
        putJsonArray("listens") { for (l in listens) add(listenJson(l)) }
        putJsonArray("sessions") { for (s in sessions) add(sessionJson(s)) }
        put("exportedAt", isoUtcMillis(now))
    }
    return Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), root)
}

/**
 * #149: API-24-safe reproduction of `Instant.ofEpochMilli(ms).toString()`
 * (ISO-8601 UTC, 0 or 3 fractional millisecond digits) without java.time,
 * which is unavailable before API 26 unless core library desugaring is on.
 */
internal fun isoUtcMillis(epochMs: Long): String {
    val millis = ((epochMs % 1000L) + 1000L) % 1000L
    val seconds = (epochMs - millis) / 1000L
    val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
    fmt.timeZone = TimeZone.getTimeZone("UTC")
    val base = fmt.format(Date(seconds * 1000L))
    return if (millis == 0L) "${base}Z" else "$base.${millis.toString().padStart(3, '0')}Z"
}
