package com.tsf.music.core.mindbeat

import com.tsf.music.core.model.EventType
import com.tsf.music.core.model.ListenGrade
import com.tsf.music.core.model.SourceSurface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * Wave 4 L6 lock tests — C48 trust & data ownership (export aggregates,
 * kill-switch persistence, resetProfile wipe), ported from the facade
 * contracts in `src/ai/mindbeat.ts`.
 */
class MindbeatTrustTest {
    private val now = 1_750_000_000_000L
    private val day = 86_400_000L

    private fun listen(
        id: String,
        startedTs: Long,
        artist: String = "arijit singh",
    ): ListenRecord = ListenRecord(
        trackId = id,
        artist = artist,
        title = "Song $id",
        language = "hindi",
        genre = "bollywood",
        year = 2024,
        energy = 0.5,
        valence = 0.5,
        sessionId = "s-$id",
        surface = SourceSurface.USER_QUEUE,
        startedTs = startedTs,
        listenedMs = 200_000.0,
        durationMs = 210_000.0,
        completionRatio = 0.95,
        grade = ListenGrade.COMPLETED,
        wasRecommended = false,
        explorationSlot = false,
    )

    private fun session(
        id: String,
        startTs: Long,
        trackCount: Int = 2,
        totalListenMs: Double = 400_000.0,
        endTs: Long? = startTs + 600_000L,
    ): SessionRecord = SessionRecord(
        id = id,
        startTs = startTs,
        endTs = endTs,
        daypart = BlockName.EVENING,
        dayKind = DayKind.WEEKDAY,
        trackCount = trackCount,
        totalListenMs = totalListenMs,
    )

    private fun populatedProfile(at: Long): TasteProfile = emptyProfile(at).apply {
        sessionCount = 3
        artists["arijit singh"] = AffinityEntry(2.5, at - 1000L, 7, AffinitySource.HEART)
        corrections.mutedArtists.add("muted act")
        corrections.mutedTracks.add("t-muted")
        corrections.boosts["arijit singh"] = 2.0
        corrections.wrongLabels.add("wrong")
    }

    private fun collectKeysAndStrings(el: JsonElement, keys: MutableSet<String>, values: MutableList<String>) {
        when (el) {
            is JsonObject -> for ((k, v) in el) {
                keys.add(k)
                collectKeysAndStrings(v, keys, values)
            }
            is JsonArray -> for (item in el) collectKeysAndStrings(item, keys, values)
            is JsonPrimitive -> if (el.isString) values.add(el.content)
        }
    }

    @Test
    @DisplayName("C48: export JSON = profile + 180d listens + sessions (aggregates only; no raw events, URLs, or device ids)")
    fun c48ExportAggregatesOnly() = runBlocking {
        val store = MemoryLedgerStore()
        store.appendEvents(
            listOf(
                LedgerEvent(
                    id = "evt-raw-secret-1",
                    ts = now - 5_000L,
                    type = EventType.TRACK_LIKE,
                    sessionId = "s-old",
                    trackId = "t-raw",
                    payload = mapOf(
                        "streamUrl" to "https://cdn.example.invalid/raw-track.mp3?token=secret",
                        "deviceId" to "device-secret-id-999",
                        "raw-event-payload-marker" to "should-never-export",
                    ),
                ),
            ),
        )
        val recentListen = listen("recent-track", now - day)
        val oldListen = listen("ancient-track", now - 181 * day)
        store.appendListen(recentListen)
        store.appendListen(oldListen)
        val recentSession = session("recent-session", now - 2 * day)
        val oldSession = session("ancient-session", now - 182 * day)
        store.upsertSession(recentSession)
        store.upsertSession(oldSession)

        val trust = MindbeatTrust(
            kv = MemoryTrustKV(),
            ledger = store,
            clock = { now },
        )
        val handle = trust.coldStart(now) { populatedProfile(now) }
        handle.deferredRebuild()

        val json = trust.exportJSON(now)
        val root = Json.parseToJsonElement(json).jsonObject
        assertEquals(setOf("profile", "listens", "sessions", "exportedAt"), root.keys)

        val profile = root["profile"]!!.jsonObject
        assertEquals(now, profile["builtAt"]!!.jsonPrimitive.content.toLong())
        assertEquals(3, profile["sessionCount"]!!.jsonPrimitive.content.toInt())
        assertTrue(profile["artists"]!!.jsonObject.containsKey("arijit singh"))
        assertEquals(
            "muted act",
            profile["corrections"]!!.jsonObject["mutedArtists"]!!.jsonArray[0].jsonPrimitive.content,
        )

        val listens = root["listens"]!!.jsonArray
        assertEquals(1, listens.size)
        assertEquals("recent-track", listens[0].jsonObject["trackId"]!!.jsonPrimitive.content)
        val sessions = root["sessions"]!!.jsonArray
        assertEquals(1, sessions.size)
        assertEquals("recent-session", sessions[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(Instant.ofEpochMilli(now).toString(), root["exportedAt"]!!.jsonPrimitive.content)

        // Verifier-style scan: no raw event identifiers, URLs, or device ids survive.
        assertFalse(json.contains("evt-raw-secret"))
        assertFalse(json.contains("raw-event-payload-marker"))
        assertFalse(json.contains("device-secret-id-999"))
        assertFalse(json.contains("https://"))
        assertFalse(json.contains("http://"))
        assertFalse(json.contains("streamUrl"))
        assertFalse(json.contains("deviceId"))

        val keys = HashSet<String>()
        val strings = mutableListOf<String>()
        collectKeysAndStrings(Json.parseToJsonElement(json), keys, strings)
        val forbiddenKeys = setOf("events", "rawevents", "url", "streamurl", "encryptedurl", "deviceid", "device", "payload")
        for (k in keys) {
            assertFalse(forbiddenKeys.contains(k.lowercase()), "forbidden export key leaked: '$k'")
        }
        assertTrue(strings.none { it.startsWith("http://") || it.startsWith("https://") }, "URL leaked in export string values")
    }

    @Test
    @DisplayName("C48: kill switch persists intelligenceDisabled across restarts and fires cancel hook only on disable")
    fun c48KillSwitchPersists() = runBlocking {
        val kv = MemoryTrustKV()
        var cancelCalls = 0
        val first = MindbeatTrust(
            kv = kv,
            clock = { now },
            onKillSwitch = { cancelCalls += 1 },
        )
        assertFalse(first.disabled)
        first.setDisabled(true)
        assertTrue(first.disabled)
        assertTrue(first.isDisabled())
        assertEquals(1, cancelCalls)
        assertEquals(true, kv.get("intelligenceDisabled"))

        // Simulated restart: a fresh instance loads the persisted flag.
        val second = MindbeatTrust(
            kv = kv,
            clock = { now },
            onKillSwitch = { cancelCalls += 100 },
        )
        assertFalse(second.disabled)
        assertTrue(second.isDisabled())
        assertTrue(second.disabled)

        val third = MindbeatTrust(kv = kv, clock = { now })
        val handle = third.coldStart(now) { error("deferred rebuild must not run during coldStart") }
        assertTrue(third.disabled)
        assertEquals(true, kv.get("intelligenceDisabled"))
        // Re-enabling is also persisted and never invokes the disable hook.
        val before = cancelCalls
        second.setDisabled(false)
        assertFalse(second.isDisabled())
        assertFalse(second.disabled)
        assertEquals(before, cancelCalls)
        val fourth = MindbeatTrust(kv = kv, clock = { now })
        assertFalse(fourth.isDisabled())
        assertEquals(false, kv.get("intelligenceDisabled"))
    }

    @Test
    @DisplayName("C48: resetProfile wipes events/listens/sessions/caches/corrections, resets snapshot + brain, notifies listeners")
    fun c48ResetProfile() = runBlocking {
        val store = MemoryLedgerStore()
        store.appendEvents(
            listOf(
                LedgerEvent("e-1", now - 2_000L, EventType.TRACK_START, "s-reset", trackId = "t-1"),
                LedgerEvent("e-2", now - 1_000L, EventType.TRACK_LIKE, "s-reset", trackId = "t-1"),
            ),
        )
        store.appendListen(listen("t-1", now - 1_000L))
        val oldSession = session("s-reset", startTs = now - 10_000L, trackCount = 4, totalListenMs = 700_000.0, endTs = now - 1_000L)
        store.upsertSession(oldSession)

        val kv = MemoryTrustKV()
        kv.put("onboardingSeeds", listOf("arijit singh"))
        kv.put("onboardingGenres", listOf("bollywood"))
        kv.put("onboardingSeedTs", now - 100_000L)
        kv.put("corrections", Corrections(mutableListOf("x"), mutableListOf("y"), mutableMapOf("z" to 2.0), mutableListOf("w")))
        kv.put("profileSnapshot", populatedProfile(now - 100_000L))

        val failures = mutableListOf<String>()
        var cacheClears = 0
        val trust = MindbeatTrust(
            kv = kv,
            ledger = store,
            clock = { now },
            onCacheClear = { cacheClears += 1 },
            onFailure = { stage, _ -> failures.add(stage) },
        )
        val handle = trust.coldStart(now) { populatedProfile(now - 1000L) }
        handle.deferredRebuild()
        trust.mixesCache = Any()
        trust.nowSoundCache = Any()
        trust.riseCache = Any()
        val oldBrain = trust.brain

        val notifications = mutableListOf<TasteProfile>()
        trust.addListener { notifications.add(it) }
        trust.resetProfile(now)

        // Profile + corrections reset.
        assertTrue(trust.profile.artists.isEmpty())
        assertTrue(trust.profile.genres.isEmpty())
        assertTrue(trust.profile.corrections.mutedArtists.isEmpty())
        assertTrue(trust.profile.corrections.mutedTracks.isEmpty())
        assertTrue(trust.profile.corrections.boosts.isEmpty())
        assertTrue(trust.profile.corrections.wrongLabels.isEmpty())
        assertEquals(0, trust.profile.sessionCount)
        assertEquals(now, trust.profile.builtAt)

        // KV inputs reset + snapshot replaced.
        assertEquals(emptyList<String>(), kv.get("onboardingSeeds"))
        assertEquals(emptyList<String>(), kv.get("onboardingGenres"))
        assertEquals(now, kv.get("onboardingSeedTs"))
        assertEquals(Corrections(), kv.get("corrections"))
        assertEquals(trust.profile, kv.get("profileSnapshot"))

        // Ledger raw events + listens gone; sessions zeroed in place.
        assertEquals(0, store.countEvents())
        assertTrue(store.getListens().isEmpty())
        val sessions = store.getSessions()
        assertEquals(1, sessions.size)
        val resetSession = sessions[0]
        assertEquals("s-reset", resetSession.id)
        assertEquals(oldSession.startTs, resetSession.startTs)
        assertEquals(0, resetSession.trackCount)
        assertEquals(0.0, resetSession.totalListenMs, 1e-12)
        assertEquals(oldSession.startTs, resetSession.endTs)

        // Surface caches + session brain reset.
        assertNull(trust.mixesCache)
        assertNull(trust.nowSoundCache)
        assertNull(trust.riseCache)
        assertEquals(1, cacheClears)
        assertNotSame(oldBrain, trust.brain)
        assertEquals(now, trust.brain.state.startTs)
        assertEquals("s-live", trust.brain.state.id)
        assertTrue(trust.brain.state.window.isEmpty())

        // Listeners saw the wiped profile.
        assertEquals(1, notifications.size)
        assertEquals(trust.profile, notifications[0])
        assertTrue(failures.isEmpty(), "unexpected reset failures: $failures")
    }

    @Test
    @DisplayName("#148: reset supersedes an in-flight deferred rebuild — wiped profile/snapshot never resurrect")
    fun c48ResetSupersedesInFlightDeferredRebuild() = runBlocking {
        val kv = MemoryTrustKV()
        val store = MemoryLedgerStore().apply { appendListen(listen("old-track", now - 1_000L)) }
        kv.put("profileSnapshot", populatedProfile(now - 5_000L))
        val trust = MindbeatTrust(kv = kv, ledger = store, clock = { now })
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val handle = trust.coldStart(now) {
            started.complete(Unit)
            release.await()
            populatedProfile(now)
        }
        val job = launch(Dispatchers.Default) { handle.deferredRebuild() }
        withTimeout(5_000) { started.await() }
        trust.resetProfile(now)
        release.complete(Unit)
        withTimeout(5_000) { job.join() }

        assertTrue(trust.profile.artists.isEmpty())
        assertEquals(0, trust.profile.sessionCount)
        val snapshot = kv.get("profileSnapshot") as TasteProfile
        assertTrue(snapshot.artists.isEmpty())
        assertEquals(0, snapshot.sessionCount)
        assertTrue(store.getListens().isEmpty())
    }

    @Test
    @DisplayName("#149: exportedAt matches Instant.toString without java.time across millisecond shapes")
    fun c48ExportedAtMatchesInstantWithoutJavaTime() {
        val samples = listOf(
            now, // .000 => no fraction
            now + 1L, // .001
            now + 123L, // .123
            now + 120L, // .120 (trailing zero retained)
            1_000_000_007L, // .007
            -1L, // pre-epoch floor semantics
        )
        val empty = emptyProfile(now)
        for (ms in samples) {
            val root = Json.parseToJsonElement(exportProfileJson(empty, emptyList(), emptyList(), ms)).jsonObject
            val actual = root["exportedAt"]!!.jsonPrimitive.content
            assertEquals(Instant.ofEpochMilli(ms).toString(), actual, "exportedAt parity for $ms")
        }
    }

    @Test
    @DisplayName("C48: coldStart loads snapshot synchronously and defers rebuild; rebuild persists snapshot + notifies")
    fun c48ColdStartSnapshot() = runBlocking {
        val kv = MemoryTrustKV()
        val snapshot = populatedProfile(now - 5000L)
        kv.put("profileSnapshot", snapshot)
        kv.put("intelligenceDisabled", true)
        val trust = MindbeatTrust(kv = kv, clock = { now })
        var rebuiltCalls = 0
        val handle = trust.coldStart(now) {
            rebuiltCalls += 1
            populatedProfile(now).apply { sessionCount = 9 }
        }
        assertTrue(handle.usedSnapshot)
        assertEquals(0, rebuiltCalls)
        assertEquals(snapshot, trust.profile)
        assertTrue(trust.disabled)
        assertTrue(handle.syncMs >= 0.0)
        assertTrue(handle.syncMs < PerfBudgets.COLD_START_DELTA_MS, "coldStart sync took ${handle.syncMs}ms")

        val notifications = mutableListOf<TasteProfile>()
        trust.addListener { notifications.add(it) }
        val rebuilt = handle.deferredRebuild()
        assertEquals(1, rebuiltCalls)
        assertEquals(9, rebuilt.sessionCount)
        assertEquals(rebuilt, trust.profile)
        assertEquals(rebuilt, kv.get("profileSnapshot"))
        assertEquals(listOf(rebuilt), notifications)

        // No snapshot ⇒ honest empty profile, deferred rebuild still separate.
        val freshKv = MemoryTrustKV()
        val fresh = MindbeatTrust(kv = freshKv, clock = { now })
        val freshHandle = fresh.coldStart(now) { populatedProfile(now) }
        assertFalse(freshHandle.usedSnapshot)
        assertEquals(now, fresh.profile.builtAt)
        assertTrue(fresh.profile.artists.isEmpty())
    }

    @Test
    @DisplayName("F22/C48: boost/mute/unmute persist corrections + snapshot and survive restart")
    fun tasteDnaCorrectionsPersist() = runBlocking {
        val kv = MemoryTrustKV()
        val first = MindbeatTrust(kv = kv, clock = { now })
        val handle = first.coldStart(now) { populatedProfile(now) }
        handle.deferredRebuild()

        first.boostArtist("  Arijit Singh ")
        first.muteArtist("Diljit Dosanjh")
        assertEquals(2.0, first.profile.corrections.boosts["arijit singh"] ?: 0.0, 1e-12)
        assertTrue(first.profile.corrections.mutedArtists.contains("diljit dosanjh"))

        val persisted = kv.get("corrections") as Corrections
        assertEquals(2.0, persisted.boosts["arijit singh"] ?: 0.0, 1e-12)
        assertTrue(persisted.mutedArtists.contains("diljit dosanjh"))
        val snapshot = kv.get("profileSnapshot") as TasteProfile
        assertTrue(snapshot.corrections.mutedArtists.contains("diljit dosanjh"))

        // Restart: a fresh trust instance cold-starts from the persisted snapshot.
        val second = MindbeatTrust(kv = kv, clock = { now })
        second.coldStart(now) { emptyProfile(now) }
        assertEquals(2.0, second.profile.corrections.boosts["arijit singh"] ?: 0.0, 1e-12)
        assertTrue(second.profile.corrections.mutedArtists.contains("diljit dosanjh"))

        second.unmuteArtist("Diljit Dosanjh")
        assertFalse(second.profile.corrections.mutedArtists.contains("diljit dosanjh"))
        assertFalse((kv.get("corrections") as Corrections).mutedArtists.contains("diljit dosanjh"))

        // Blank artist names are ignored rather than persisted as empty keys.
        val before = second.profile.corrections.boosts.toMap()
        second.boostArtist("   ")
        assertEquals(before, second.profile.corrections.boosts)
    }
}
