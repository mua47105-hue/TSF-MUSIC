package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QueuePrewarmLibraryTest {

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Test
    fun `D12 like batch and single toggles strip urls serialize and toast once`() = runBlocking {
        // Pure filter: only unfavorited, deduped, in order, empty ids skipped.
        val a = testTrack("a")
        val b = testTrack("b")
        val c = testTrack("c")
        val fresh = pickUnfavorited(
            listOf(a, b, a, testTrack("", source = TrackSource.SAAVN), c),
            setOf("b"),
        )
        assertEquals(listOf("a", "c"), fresh.map { it.id })
        assertEquals(emptyList(), pickUnfavorited(listOf(a, b), setOf("a", "b")))

        val world = AudioWorld()
        val controller = world.controller
        val dirty = testTrack(
            "like1",
            localUri = "file:///local.mp3",
            streamUrl = "https://stream/ip-bound",
            encryptedUrl = "enc://secret",
        )
        assertTrue(controller.toggleLike(dirty))
        val stored = world.library.favorites().single()
        assertEquals("like1", stored.id)
        assertNull(stored.streamUrl)
        assertNull(stored.localUri)
        assertNull(stored.encryptedUrl)
        assertTrue("like1" in controller.state.value.favorites)
        assertEquals(listOf(dirty to "user_queue"), world.mindbeat.likedTracks)
        assertEquals(listOf("Added to Liked Songs"), world.toasts)

        assertFalse(controller.toggleLike(dirty))
        assertTrue(world.library.favorites().isEmpty())
        assertFalse("like1" in controller.state.value.favorites)
        assertEquals(listOf(dirty), world.mindbeat.unlikedTracks)
        assertEquals("Removed from Liked Songs", world.toasts.last())

        // Batch: one summary toast only after all writes; report resolved counts.
        world.toasts.clear()
        world.mindbeat.likedTracks.clear()
        val existing = testTrack("favExisting", streamUrl = "https://old")
        assertTrue(controller.toggleLike(existing))
        world.toasts.clear()
        world.mindbeat.likedTracks.clear()

        val one = testTrack("one", streamUrl = "https://s")
        val two = testTrack("two", localUri = "file:///two")
        val result = controller.likeBatch(listOf(one, existing, one, two))
        assertEquals(2, result.attempted)
        assertEquals(2, result.liked)
        assertEquals(listOf("Added 2 songs to Liked Songs"), world.toasts)
        assertEquals(setOf("favExisting", "one", "two"), controller.state.value.favorites)
        assertEquals(listOf("one", "two"), world.mindbeat.likedTracks.map { it.first.id })
        val storedFavs = world.library.favorites()
        assertTrue(storedFavs.all { it.streamUrl == null && it.localUri == null && it.encryptedUrl == null })

        world.toasts.clear()
        val single = controller.likeBatch(listOf(testTrack("three")))
        assertEquals(1, single.attempted)
        assertEquals(1, single.liked)
        assertEquals(listOf("Added 1 song to Liked Songs"), world.toasts)

        world.toasts.clear()
        val none = controller.likeBatch(listOf(one, two))
        assertEquals(0, none.attempted)
        assertEquals(0, none.liked)
        assertEquals(listOf("Added 0 songs to Liked Songs"), world.toasts)
    }

    @Test
    fun `D13 library recents play counts defaults keys and recentPushed guard`() = runBlocking {
        assertEquals("tsf.favorites.v1", LibraryKeys.FAVORITES)
        assertEquals("tsf.recents.v1", LibraryKeys.RECENTS)
        assertEquals("tsf.playCounts.v1", LibraryKeys.PLAY_COUNTS)
        assertEquals("tsf.autoplay.v1", LibraryKeys.AUTOPLAY)
        assertEquals("tsf.smartShuffle.v1", LibraryKeys.SMART_SHUFFLE)

        val kv = MemoryRawKeyValueStore()
        var now = 100L
        val store = KvPlaybackLibraryStore(kv, { now })

        // Favorites: prepend, URL-strip, cap 500.
        assertTrue(store.toggleFavorite(testTrack("fav1", streamUrl = "https://stream/fav1", localUri = "file:///f1")))
        assertTrue(store.toggleFavorite(testTrack("fav2")))
        assertEquals(listOf("fav2", "fav1"), store.favorites().map { it.id })
        assertFalse(kv.getRaw(LibraryKeys.FAVORITES)!!.contains("https://stream/fav1"))
        assertFalse(kv.getRaw(LibraryKeys.FAVORITES)!!.contains("file:///f1"))
        assertTrue(store.isFavorite("fav1"))
        for (i in 0 until 505) {
            assertTrue(store.toggleFavorite(testTrack("f$i")))
        }
        val cappedFavs = store.favorites()
        assertEquals(500, cappedFavs.size)
        assertEquals("f504", cappedFavs.first().id)

        // Recents: dedupe-unshift, sanitize, cap 50.
        store.pushRecent(testTrack("r1", streamUrl = "https://stream/r1"))
        store.pushRecent(testTrack("r2", encryptedUrl = "enc://r2"))
        store.pushRecent(testTrack("r1", localUri = "file:///r1"))
        val recents = store.recents()
        assertEquals(listOf("r1", "r2"), recents.map { it.id })
        assertNull(recents[0].streamUrl)
        assertNull(recents[0].localUri)
        assertNull(recents[1].encryptedUrl)
        for (i in 0 until 55) store.pushRecent(testTrack("r$i"))
        val cappedRecents = store.recents()
        assertEquals(50, cappedRecents.size)
        assertEquals("r54", cappedRecents.first().id)
        assertEquals(50, cappedRecents.map { it.id }.toSet().size)
        assertFalse(kv.getRaw(LibraryKeys.RECENTS)!!.contains("https://stream") )
        assertFalse(kv.getRaw(LibraryKeys.RECENTS)!!.contains("enc://"))

        // Play counts: increment existing and cap 300 by oldest lastAt.
        now = 1000L
        store.incrementPlayCount(testTrack("p1", streamUrl = "https://stream/p1"))
        now = 2000L
        store.incrementPlayCount(testTrack("p1"))
        now = 2500L
        val counts = store.playCounts()
        assertEquals(2, counts["p1"]!!.count)
        assertEquals(2000L, counts["p1"]!!.lastAt)
        assertNull(counts["p1"]!!.track.streamUrl)

        val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
        val seeded = JsonObject(
            (0 until 300).associate { i ->
                "s$i" to JsonObject(
                    mapOf(
                        "track" to json.encodeToJsonElement(Track.serializer(), stripForPersistence(testTrack("s$i"))),
                        "count" to JsonPrimitive(1),
                        "lastAt" to JsonPrimitive(i.toLong()),
                    ),
                )
            },
        )
        kv.setRaw(LibraryKeys.PLAY_COUNTS, seeded.toString())
        now = 10_000L
        store.incrementPlayCount(testTrack("fresh"))
        val cappedCounts = store.playCounts()
        assertEquals(300, cappedCounts.size)
        assertNull(cappedCounts["s0"])
        assertTrue(cappedCounts.containsKey("s1"))
        assertTrue(cappedCounts.containsKey("fresh"))
        assertEquals(10_000L, cappedCounts["fresh"]!!.lastAt)

        // Boolean defaults: autoplay ON, smart shuffle OFF; corrupt falls back.
        assertTrue(store.getAutoplay())
        assertFalse(store.getSmartShuffle())
        store.setSmartShuffle(true)
        assertTrue(store.getSmartShuffle())
        kv.setRaw(LibraryKeys.SMART_SHUFFLE, "not-a-bool")
        assertFalse(store.getSmartShuffle())
        store.setAutoplay(false)
        assertFalse(store.getAutoplay())
        kv.setRaw(LibraryKeys.AUTOPLAY, "corrupt")
        assertTrue(store.getAutoplay())

        // recentPushed guard: repeated same-id active handling pushes once.
        val world = AudioWorld()
        val controller = world.controller
        val q = listOf(
            testTrack("t1", streamUrl = "https://cdn/t1"),
            testTrack("t2", streamUrl = "https://cdn/t2"),
        )
        controller.handleActiveTrack(q[0], q)
        controller.handleActiveTrack(q[0], q)
        assertEquals(listOf("t1"), world.library.recents().map { it.id })
        assertEquals(1, world.library.playCounts()["t1"]!!.count)
        assertEquals(1, world.mindbeat.startedTracks.size)
        controller.handleActiveTrack(q[1], q)
        controller.handleActiveTrack(q[1], q)
        assertEquals(listOf("t2", "t1"), world.library.recents().map { it.id })
        assertEquals(1, world.library.playCounts()["t2"]!!.count)
        assertEquals(2, world.mindbeat.startedTracks.size)
    }

    @Test
    fun `D14 ownership foreground instrumentation pending skip and first boot prime guard`() = runBlocking {
        val world = AudioWorld(appStateInitial = "active")
        val controller = world.controller
        val q = listOf(
            testTrack("t1", streamUrl = "https://cdn/t1"),
            testTrack("t2", streamUrl = "https://cdn/t2"),
            testTrack("t3", streamUrl = "https://cdn/t3"),
            testTrack("t4", streamUrl = "https://cdn/t4"),
        )
        world.engine.setQueue(q, 0)
        // First-boot active set instruments start/push but never primes wave1.
        controller.handleActiveTrack(q[0], q)
        assertEquals(1, world.library.recents().size)
        assertEquals(listOf(q[0] to "user_queue"), world.mindbeat.startedTracks)
        assertTrue(world.mindbeat.finishedTracks.isEmpty())
        assertEquals(0, world.prewarm.prewarmSize())
        assertEquals(0, world.imagePrewarm.imagePrewarmSize())

        // Same-id repeated transition is a no-op (phantom-skip prevention).
        controller.handleActiveTrack(q[0], q)
        assertEquals(1, world.mindbeat.startedTracks.size)
        assertEquals(1, world.library.recents().size)

        // Real transition: jump finish, start, one wave1 prime.
        controller.handleActiveTrack(q[1], q)
        assertEquals(listOf(false to "jump"), world.mindbeat.finishedTracks)
        assertEquals(2, world.mindbeat.startedTracks.size)
        assertEquals(q[1] to "user_queue", world.mindbeat.startedTracks.last())
        assertTrue(world.prewarm.prewarmSize() > 0)
        assertTrue(world.imagePrewarm.imagePrewarmSize() > 0)

        // Background transitions apply SmartVolume but the service is the owner.
        world.appState = "background"
        val energy = 0.95
        world.mindbeat.energyById["t3"] = energy
        val startedBefore = world.mindbeat.startedTracks.size
        val finishedBefore = world.mindbeat.finishedTracks.size
        val recentsBefore = world.library.recents().size
        controller.handleActiveTrack(q[2], q)
        assertEquals(startedBefore, world.mindbeat.startedTracks.size)
        assertEquals(finishedBefore, world.mindbeat.finishedTracks.size)
        assertEquals(recentsBefore, world.library.recents().size)
        assertEquals(energy, world.smartVolume.lastEnergy)

        // Service ticks in background and instruments the transition exactly once.
        world.engine.seekTo(0L)
        world.engine.activeIndex = 2
        world.service.onTick(1_000L, 200_000L)
        assertEquals(startedBefore + 1, world.mindbeat.startedTracks.size)
        assertEquals(q[2] to "user_queue", world.mindbeat.startedTracks.last())
        assertEquals(finishedBefore + 1, world.mindbeat.finishedTracks.size)
        world.service.onTick(2_000L, 200_000L)
        assertEquals(startedBefore + 1, world.mindbeat.startedTracks.size)

        // In foreground the service does NOT instrument.
        world.appState = "active"
        world.engine.activeIndex = 3
        world.service.onTick(1_000L, 200_000L)
        assertEquals(startedBefore + 1, world.mindbeat.startedTracks.size)

        // pendingSkip distinguishes skip vs jump.
        val skipWorld = AudioWorld(appStateInitial = "active")
        val c2 = skipWorld.controller
        val q2 = listOf(
            testTrack("a", streamUrl = "https://cdn/a"),
            testTrack("b", streamUrl = "https://cdn/b"),
        )
        c2.playQueue(q2, 0)
        skipWorld.mindbeat.finishedTracks.clear()
        skipWorld.mindbeat.pendingSkipCount = 0
        c2.next()
        assertEquals(1, skipWorld.mindbeat.pendingSkipCount)
        assertEquals(listOf(true to "skip"), skipWorld.mindbeat.finishedTracks)
        // After the skip is consumed, a later jump reports as a jump.
        skipWorld.mindbeat.finishedTracks.clear()
        c2.handleActiveTrack(q2[0], q2)
        assertEquals(listOf(false to "jump"), skipWorld.mindbeat.finishedTracks)
    }

    @Test
    fun `D15 session snapshot cap background only and queue flush`() = runBlocking {
        assertFalse(shouldSnapshotSession(0))
        assertFalse(shouldSnapshotSession(2))
        assertTrue(shouldSnapshotSession(3))
        assertEquals(25, SESSION_SEED_CAP)

        val world = AudioWorld()
        val controller = world.controller
        val q = (0 until 30).map { testTrack("t$it", streamUrl = "https://cdn/t$it") }
        assertEquals(30, controller.playQueue(q, 0))
        world.mindbeat.savedSessions.clear()
        world.mindbeat.events.clear()
        world.queueKv.clear()
        world.toasts.clear()

        world.clock = 500_000L
        controller.onAppStateChanged("active")
        assertEquals(1, world.mindbeat.appActiveCalls)
        assertTrue(world.mindbeat.savedSessions.isEmpty())

        // Pending debounced queue save is flushed on background, snapshot emitted once.
        world.clock = 505_000L
        val pending = listOf(testTrack("p1"), testTrack("p2", streamUrl = "https://x"))
        world.queueSaver.save(pending, "p1")
        assertNull(world.queueKv.getRaw(QUEUE_KEY))
        assertTrue(world.timers.pending.isNotEmpty())
        controller.onAppStateChanged("background")
        assertEquals(1, world.mindbeat.appBackgroundCalls)
        assertTrue(world.timers.pending.isEmpty())
        assertNotNull(world.queueKv.getRaw(QUEUE_KEY))
        val session = world.mindbeat.savedSessions.single()
        assertEquals(world.mindbeat.vibe, session.vibe)
        assertEquals(q.take(25).map { it.id }, session.seedIds)
        assertEquals(25, session.seedIds.size)
        assertEquals(500_000L, session.startedAt)
        assertEquals(505_000L, session.endedAt)
        assertTrue(world.mindbeat.events.any { it.startsWith("appBackground") })
        assertTrue(world.mindbeat.events.any { it.startsWith("saveSession") })

        // Background cleared sessionStartAt; next active starts a fresh span.
        world.clock = 600_000L
        controller.onAppStateChanged("active")
        world.clock = 601_000L
        controller.onAppStateChanged("background")
        val second = world.mindbeat.savedSessions.last()
        assertEquals(600_000L, second.startedAt)
        assertEquals(601_000L, second.endedAt)

        // <3 tracks: background still flushes but never snapshots.
        val smallWorld = AudioWorld()
        val smallController = smallWorld.controller
        val smallQ = listOf(
            testTrack("s1", streamUrl = "https://cdn/s1"),
            testTrack("s2", streamUrl = "https://cdn/s2"),
        )
        assertEquals(2, smallController.playQueue(smallQ, 0))
        smallWorld.mindbeat.savedSessions.clear()
        smallWorld.queueKv.clear()
        smallWorld.queueSaver.save(smallQ, "s1")
        smallController.onAppStateChanged("active")
        smallWorld.clock = 700_000L
        smallController.onAppStateChanged("background")
        assertTrue(smallWorld.mindbeat.savedSessions.isEmpty())
        assertNotNull(smallWorld.queueKv.getRaw(QUEUE_KEY))
        Unit
    }

    @Test
    fun `D29 queue persistence roundtrip strip ttl malformed and absent active`() = runBlocking {
        assertEquals("tsf.queue.v1", QUEUE_KEY)
        assertEquals(50, QueuePersistTuning.MAX_TRACKS)
        assertEquals(24L * 60 * 60 * 1000, QueuePersistTuning.TTL_MS)
        val world = AudioWorld()
        val now = 1_700_000_000_000L
        world.clock = now
        val dirty = testTrack(
            "a1",
            streamUrl = "https://stream/ip-bound",
            localUri = "file:///docs/a1.mp3",
            encryptedUrl = "enc://a1",
            previewUrl = "https://preview/a1",
        )
        val q = listOf(dirty, testTrack("a2"), testTrack("a3"), testTrack("a4"))
        saveQueue(world.queueDeps, q, "a3")
        val raw = world.queueKv.getRaw(QUEUE_KEY)!!
        val root = Json.parseToJsonElement(raw).jsonObject
        assertEquals(now, root["savedAt"]!!.jsonPrimitive.content.toLong())
        assertEquals("a3", root["activeId"]!!.jsonPrimitive.content)
        val storedTracks = root["tracks"]!!.jsonArray
        assertEquals(4, storedTracks.size)
        for (el in storedTracks) {
            val obj = el.jsonObject
            assertFalse(obj.containsKey("streamUrl"))
            assertFalse(obj.containsKey("localUri"))
            assertFalse(obj.containsKey("encryptedUrl"))
            assertFalse(obj.containsKey("url"))
        }

        val loaded = loadQueue(world.queueDeps)
        assertNotNull(loaded)
        assertEquals(listOf("a1", "a2", "a3", "a4"), loaded.tracks.map { it.id })
        assertEquals("a3", loaded.activeId)
        assertEquals(now, loaded.savedAt)
        val restored = loaded.tracks[0]
        assertNull(restored.streamUrl)
        assertNull(restored.localUri)
        assertNull(restored.encryptedUrl)
        assertEquals("https://preview/a1", restored.previewUrl)

        // Defense in depth: a buggy writer smuggling stream fields is scrubbed on load.
        val smuggled = root.toMutableMap()
        val smuggleTracks = storedTracks.map { el ->
            JsonObject(
                el.jsonObject.toMutableMap().apply {
                    put("streamUrl", JsonPrimitive("https://smuggled"))
                    put("url", JsonPrimitive("https://smuggled-url"))
                    put("localUri", JsonPrimitive("file:///smuggled"))
                    put("encryptedUrl", JsonPrimitive("enc://smuggled"))
                },
            )
        }
        smuggled["tracks"] = kotlinx.serialization.json.JsonArray(smuggleTracks)
        world.queueKv.setRaw(QUEUE_KEY, JsonObject(smuggled).toString())
        val scrubbed = loadQueue(world.queueDeps)!!
        assertTrue(scrubbed.tracks.all {
            it.streamUrl == null && it.localUri == null && it.encryptedUrl == null
        })

        // TTL: exact 24h is fresh; one ms past is stale.
        world.clock = now + QueuePersistTuning.TTL_MS
        assertNotNull(loadQueue(world.queueDeps))
        world.clock = now + QueuePersistTuning.TTL_MS + 1
        assertNull(loadQueue(world.queueDeps))
        world.clock = now

        // Malformed / missing fields / missing storage.
        world.queueKv.setRaw(QUEUE_KEY, "{not json")
        assertNull(loadQueue(world.queueDeps))
        world.queueKv.setRaw(QUEUE_KEY, """{"savedAt":$now,"activeId":null,"tracks":"not-an-array"}""")
        assertNull(loadQueue(world.queueDeps))
        world.queueKv.setRaw(QUEUE_KEY, """{"savedAt":$now,"activeId":null,"tracks":[]}""")
        assertNull(loadQueue(world.queueDeps))
        world.queueKv.setRaw(QUEUE_KEY, """{"activeId":null,"tracks":[{"id":"x","title":"X","artist":"A","artwork":"","duration":1,"source":"saavn"}]}""")
        assertNull(loadQueue(world.queueDeps))
        world.queueKv.setRaw(QUEUE_KEY, """{"savedAt":"$now","activeId":null,"tracks":[{"id":"x","title":"X","artist":"A","artwork":"","duration":1,"source":"saavn"}]}""")
        assertNull(loadQueue(world.queueDeps))
        world.queueKv.setRaw(QUEUE_KEY, """{"savedAt":$now,"activeId":null,"tracks":[{"title":"no id","artist":"A","artwork":"","duration":1,"source":"saavn"}]}""")
        assertNull(loadQueue(world.queueDeps))
        world.queueKv.clear()
        assertNull(loadQueue(world.queueDeps))

        // Loading requires a non-null savedAt field.
        val missingSavedAtDeps = object : QueuePersistenceDeps {
            override suspend fun getRaw(key: String): String? =
                """{"activeId":"x","tracks":[{"id":"x","title":"X","artist":"A","artwork":"","duration":1,"source":"saavn"}]}"""
            override suspend fun setRaw(key: String, value: String) = Unit
            override fun now(): Long = now
        }
        assertNull(loadQueue(missingSavedAtDeps))

        // activeId null when absent from tracks; no active stored as null.
        saveQueue(world.queueDeps, q, "missing-id")
        assertNull(loadQueue(world.queueDeps)!!.activeId)
        saveQueue(world.queueDeps, q, null)
        val noActive = loadQueue(world.queueDeps)!!
        assertNull(noActive.activeId)
        assertTrue(Json.parseToJsonElement(world.queueKv.getRaw(QUEUE_KEY)!!).jsonObject["activeId"].toString() == "null")

        // stripForPersistence itself keeps identity fields.
        val stripped = stripForPersistence(dirty)
        assertEquals("a1", stripped.id)
        assertNull(stripped.streamUrl)
        assertNull(stripped.localUri)
        assertNull(stripped.encryptedUrl)
    }

    @Test
    fun `D30 queue saver debounce latest flush cancel and empty no-op`() = runBlocking {
        assertEquals(500L, QueuePersistTuning.DEBOUNCE_MS)
        val world = AudioWorld()
        // Empty queue never persists.
        saveQueue(world.queueDeps, emptyList(), null)
        assertNull(world.queueKv.getRaw(QUEUE_KEY))
        world.queueSaver.save(emptyList(), null)
        world.timers.fireAll()
        assertNull(world.queueKv.getRaw(QUEUE_KEY))
        world.timers.setDelays.clear()
        world.timers.cleared.clear()

        val first = listOf(testTrack("first"))
        val second = listOf(testTrack("first"), testTrack("second"))
        world.queueSaver.save(first, "first")
        world.queueSaver.save(second, "second")
        // Burst coalesces into one armed fuse carrying the latest queue.
        assertEquals(1, world.timers.pending.size)
        assertEquals(listOf(500L), world.timers.setDelays)
        assertNull(world.queueKv.getRaw(QUEUE_KEY))
        world.timers.fireNext()
        assertTrue(world.timers.pending.isEmpty())
        val raw = Json.parseToJsonElement(world.queueKv.getRaw(QUEUE_KEY)!!).jsonObject
        assertEquals(listOf("first", "second"), raw["tracks"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals("second", raw["activeId"]!!.jsonPrimitive.content)

        // After burn a new save arms a fresh fuse.
        world.queueSaver.save(listOf(testTrack("third")), "third")
        assertEquals(1, world.timers.pending.size)
        assertEquals(2, world.timers.setDelays.size)
        world.timers.fireNext()
        val third = Json.parseToJsonElement(world.queueKv.getRaw(QUEUE_KEY)!!).jsonObject
        assertEquals(listOf("third"), third["tracks"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })

        // flush clears the fuse (not burns it) and writes now.
        val pendingQ = listOf(testTrack("pending"))
        world.queueKv.clear()
        world.queueSaver.save(pendingQ, "pending")
        assertEquals(1, world.timers.pending.size)
        val delaysBefore = world.timers.setDelays.size
        world.queueSaver.flush()
        assertTrue(world.timers.pending.isEmpty())
        assertTrue(world.timers.cleared.isNotEmpty())
        assertEquals(delaysBefore, world.timers.setDelays.size)
        val flushed = Json.parseToJsonElement(world.queueKv.getRaw(QUEUE_KEY)!!).jsonObject
        assertEquals(listOf("pending"), flushed["tracks"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals("pending", flushed["activeId"]!!.jsonPrimitive.content)

        // cancel drops the pending save without writing.
        world.queueKv.clear()
        world.queueSaver.save(listOf(testTrack("cancelled")), "cancelled")
        world.queueSaver.cancel()
        assertTrue(world.timers.pending.isEmpty())
        world.queueSaver.flush()
        assertNull(world.queueKv.getRaw(QUEUE_KEY))
    }

    @Test
    fun `D31 tail and mid queue persistence windows`() = runBlocking {
        val q = (0 until 120).map { testTrack("t$it", streamUrl = "https://cdn/t$it") }
        val tail = sanitizeQueue(q, "t100")
        assertEquals(30, tail.size)
        assertEquals((90 until 120).map { "t$it" }, tail.map { it.id })
        assertEquals("t90", tail.first().id)
        assertEquals("t119", tail.last().id)
        assertTrue(tail.any { it.id == "t100" })
        assertTrue(tail.all { it.streamUrl == null })

        val mid = sanitizeQueue(q, "t70")
        assertEquals(50, mid.size)
        assertEquals((60 until 110).map { "t$it" }, mid.map { it.id })

        val activeAbsent = sanitizeQueue(q, "missing")
        assertEquals(50, activeAbsent.size)
        assertEquals((0 until 50).map { "t$it" }, activeAbsent.map { it.id })

        val small = q.take(12)
        assertEquals(small.map { it.id }, sanitizeQueue(small, "t11").map { it.id })
        assertTrue(sanitizeQueue(small, "t11").all { it.streamUrl == null })
    }

    @Test
    fun `D32 prewarm strategy resolvability store ttl cap reset and seek safety`() = runBlocking {
        assertEquals(2, PrewarmTuning.AHEAD)
        assertEquals(5, PrewarmTuning.CAP)
        assertEquals(30_000L, PrewarmTuning.TTL_MS)
        val q = (0 until 6).map { testTrack("q$it") }
        assertEquals(emptyList(), prewarmStrategy(q, 0, false, NetworkKind.NONE))
        assertEquals(emptyList(), prewarmStrategy(q, 0, true, NetworkKind.NONE))
        assertEquals(emptyList(), prewarmStrategy(q, 0, true, NetworkKind.CELLULAR))
        assertEquals(listOf("q1", "q2"), prewarmStrategy(q, 0, true, NetworkKind.WIFI))
        assertEquals(listOf("q1", "q2"), prewarmStrategy(q, 0, false, NetworkKind.WIFI))
        assertEquals(listOf("q1", "q2"), prewarmStrategy(q, 0, false, NetworkKind.CELLULAR))
        assertEquals(listOf("q1", "q2"), prewarmStrategy(q, 0, false, NetworkKind.UNKNOWN))
        assertEquals(listOf("q5"), prewarmStrategy(q, 4, false, NetworkKind.WIFI))
        assertEquals(emptyList(), prewarmStrategy(q, 5, false, NetworkKind.WIFI))
        assertEquals(emptyList(), prewarmStrategy(q, -1, false, NetworkKind.WIFI))
        assertEquals(emptyList(), prewarmStrategy(q, 99, false, NetworkKind.WIFI))
        val dupQ = listOf(testTrack("d0"), testTrack("d1"), testTrack("d1"), testTrack("d2"))
        assertEquals(listOf("d1", "d2"), prewarmStrategy(dupQ, 0, false, NetworkKind.WIFI))

        assertTrue(saavnSyncResolvable(testTrack("x", localUri = "file:///x")))
        assertTrue(saavnSyncResolvable(testTrack("x", previewUrl = "https://preview/x")))
        assertTrue(saavnSyncResolvable(testTrack("x", encryptedUrl = "QUJDREVGR0g=")))
        assertFalse(saavnSyncResolvable(testTrack("x", encryptedUrl = "garbage-not-decryptable")))
        assertFalse(saavnSyncResolvable(testTrack("x", encryptedUrl = "abc")))
        assertFalse(saavnSyncResolvable(testTrack("x", encryptedUrl = "!!!!!!!!")))
        assertFalse(saavnSyncResolvable(testTrack("x")))
        assertTrue(saavnSyncResolvable(testTrack("x", encryptedUrl = "garbage-not-decryptable", previewUrl = "https://preview")))

        assertFalse(needsPrewarm(testTrack("d", localUri = "file:///x.mp4")))
        assertTrue(needsPrewarm(testTrack("y", source = TrackSource.YOUTUBE)))
        assertTrue(needsPrewarm(testTrack("y", source = TrackSource.YOUTUBE, streamUrl = "https://old")))
        assertFalse(needsPrewarm(testTrack("s", previewUrl = "https://prev")))
        assertFalse(needsPrewarm(testTrack("s", localUri = "file:///d")))
        assertFalse(needsPrewarm(testTrack("i", source = TrackSource.ITUNES)))
        assertTrue(needsPrewarm(testTrack("s")))
        assertTrue(needsPrewarm(testTrack("s", encryptedUrl = "not-valid")))

        val calls = mutableListOf<String>()
        val world = AudioWorld()
        world.prewarm.setPrewarmResolver(PrewarmResolver { t ->
            calls.add(t.id)
            PrewarmResult("https://fresh/${t.id}")
        })
        world.clock = 1_000_000L
        world.prewarm.primePrewarm(q, 0)
        assertEquals(2, world.prewarm.prewarmSize())
        assertEquals(listOf("q1", "q2"), calls)
        val taken = world.prewarm.takePrewarmed("q1")
        assertNotNull(taken)
        assertEquals("https://fresh/q1", taken.url)
        assertNull(world.prewarm.takePrewarmed("q1")) // single-use
        assertEquals(1, world.prewarm.prewarmSize())

        // Seek/re-render with same active id after consuming never re-resolves.
        world.prewarm.primePrewarm(q, 0)
        world.prewarm.primePrewarm(q, 0)
        assertEquals(listOf("q1", "q2"), calls)
        // q2 is still parked (the re-prime did nothing); consuming it yields once.
        assertNotNull(world.prewarm.takePrewarmed("q2"))
        assertNull(world.prewarm.takePrewarmed("q2"))
        assertEquals(0, world.prewarm.prewarmSize())

        // Real transition re-primes the upcoming rows.
        world.prewarm.primePrewarm(q, 1)
        assertEquals(listOf("q1", "q2", "q2", "q3"), calls)
        assertNotNull(world.prewarm.takePrewarmed("q2"))
        assertNotNull(world.prewarm.takePrewarmed("q3"))

        // TTL: exact 30s is fresh (strict >), 30_001ms expired and removed.
        world.prewarm.resetPrewarmForTests()
        world.prewarm.setPrewarmResolver(PrewarmResolver { t -> PrewarmResult("u/${t.id}") })
        world.clock = 2_000_000L
        world.prewarm.primePrewarm(q, 0)
        val exact = world.prewarm.takePrewarmed("q1", 2_000_000L + 30_000L)
        assertNotNull(exact)
        val expired = world.prewarm.takePrewarmed("q2", 2_000_000L + 30_001L)
        assertNull(expired)
        assertEquals(0, world.prewarm.prewarmSize())

        // Reset drops store and prime key.
        world.prewarm.resetPrewarm()
        assertEquals(0, world.prewarm.prewarmSize())
        assertNull(world.prewarm.takePrewarmed("q1"))
        world.prewarm.primePrewarm(q, 0)
        assertEquals(2, world.prewarm.prewarmSize())
        world.prewarm.resetPrewarm()
        assertEquals(0, world.prewarm.prewarmSize())
        world.prewarm.primePrewarm(q, 0)
        assertEquals(2, world.prewarm.prewarmSize())

        // LRU cap 5 evicts the oldest.
        extendsPrewarmCapTest()
    }

    private suspend fun extendsPrewarmCapTest() {
        val calls = mutableListOf<String>()
        val big = (0 until 20).map { testTrack("q$it") }
        val pm = PrewarmManager(
            defaultResolver = PrewarmResolver { t ->
                calls.add(t.id)
                PrewarmResult("https://fresh/${t.id}")
            },
            dataSaverActive = { false },
            networkKind = { NetworkKind.WIFI },
            now = { 1_000L },
            scope = scope(),
        )
        for (i in 0 until 10) {
            pm.primePrewarm(big, i)
            assertTrue(pm.prewarmSize() <= PrewarmTuning.CAP)
        }
        assertEquals(5, pm.prewarmSize())
        // Active 4 was the first to push size over the cap: q1 evicted, q2 survives.
        // Advance to index 4 to exercise the exact eviction boundary on a fresh manager.
        val pm2 = PrewarmManager(
            defaultResolver = PrewarmResolver { t -> PrewarmResult("u/${t.id}") },
            dataSaverActive = { false },
            networkKind = { NetworkKind.WIFI },
            now = { 1_000L },
            scope = scope(),
        )
        pm2.primePrewarm(big, 0) // q1,q2
        pm2.primePrewarm(big, 1) // q3
        pm2.primePrewarm(big, 2) // q4
        pm2.primePrewarm(big, 3) // q5 -> size 5
        assertEquals(5, pm2.prewarmSize())
        pm2.primePrewarm(big, 4) // q5 exists, q6 inserted => q1 evicted
        assertEquals(5, pm2.prewarmSize())
        assertNull(pm2.takePrewarmed("q1"))
        assertNotNull(pm2.takePrewarmed("q2"))
    }

    @Test
    fun `D33 range warm gate single flight cap and after resolve`() = runBlocking {
        assertEquals(65_536, PrewarmTuning.RANGE_BYTES)
        assertEquals(30_000L, PrewarmTuning.RANGE_TTL_MS)
        assertEquals(8, PrewarmTuning.RANGE_CAP)

        val world = AudioWorld()
        world.rangeFetcher.calls.clear()
        world.clock = 1_700_000_000_000L
        val t0 = world.clock
        assertFalse(world.prewarm.rangePrewarmUrl(null))
        assertFalse(world.prewarm.rangePrewarmUrl(""))
        assertFalse(world.prewarm.rangePrewarmUrl("   "))
        assertFalse(world.prewarm.rangePrewarmUrl("https://x/none", RangeWarmOptions(networkType = NetworkKind.NONE, now = t0)))
        assertFalse(world.prewarm.rangePrewarmUrl("https://x/cell", RangeWarmOptions(networkType = NetworkKind.CELLULAR, now = t0)))
        assertFalse(world.prewarm.rangePrewarmUrl("https://x/unknown", RangeWarmOptions(networkType = NetworkKind.UNKNOWN, now = t0)))
        assertFalse(world.prewarm.rangePrewarmUrl("https://x/saver", RangeWarmOptions(dataSaver = true, networkType = NetworkKind.WIFI, now = t0)))
        assertTrue(world.rangeFetcher.calls.isEmpty())

        assertTrue(world.prewarm.rangePrewarmUrl("https://cdn/audio.mp4", RangeWarmOptions(now = t0)))
        assertEquals(listOf("https://cdn/audio.mp4" to 65_536), world.rangeFetcher.calls)
        // Single flight per URL inside TTL; re-warm once expired.
        assertFalse(world.prewarm.rangePrewarmUrl("https://cdn/audio.mp4", RangeWarmOptions(now = t0 + 1_000L)))
        assertFalse(world.prewarm.rangePrewarmUrl("https://cdn/audio.mp4", RangeWarmOptions(now = t0 + 29_999L)))
        assertEquals(1, world.rangeFetcher.calls.size)
        assertTrue(world.prewarm.rangePrewarmUrl("https://cdn/audio.mp4", RangeWarmOptions(now = t0 + 30_000L)))
        assertTrue(world.prewarm.rangePrewarmUrl("https://cdn/audio.mp4", RangeWarmOptions(now = t0 + 60_000L)))
        assertEquals(3, world.rangeFetcher.calls.size)

        // LRU cap 8 evicts oldest.
        val rangeWorld = AudioWorld()
        for (i in 0 until 10) {
            assertTrue(rangeWorld.prewarm.rangePrewarmUrl("https://cdn/$i", RangeWarmOptions(now = t0 + i)))
        }
        assertEquals(8, rangeWorld.prewarm.rangeWarmSize())
        // After 10 unique rows the set holds u2..u9; u0 was evicted and can warm again.
        assertTrue(rangeWorld.prewarm.rangePrewarmUrl("https://cdn/0", RangeWarmOptions(now = t0 + 100L)))
        assertEquals(8, rangeWorld.prewarm.rangeWarmSize())
        // u2 was evicted to make room for u0; u3 and u9 remain in the single-flight window.
        assertFalse(rangeWorld.prewarm.rangePrewarmUrl("https://cdn/9", RangeWarmOptions(now = t0 + 101L)))
        assertFalse(rangeWorld.prewarm.rangePrewarmUrl("https://cdn/3", RangeWarmOptions(now = t0 + 102L)))

        // Range warm fires ONLY after the resolver yields a URL.
        val fetcher = FakeRangeFetcher()
        val fetcherWasEmptyAtResolve = mutableListOf<Boolean>()
        val pm = PrewarmManager(
            defaultResolver = PrewarmResolver { t ->
                fetcherWasEmptyAtResolve.add(fetcher.calls.isEmpty())
                PrewarmResult("https://resolved/${t.id}")
            },
            dataSaverActive = { false },
            networkKind = { NetworkKind.WIFI },
            now = { 500_000L },
            rangeFetcher = fetcher,
            scope = scope(),
        )
        val q = listOf(
            testTrack("a", source = TrackSource.YOUTUBE),
            testTrack("b", source = TrackSource.YOUTUBE),
        )
        pm.primePrewarm(q, 0)
        assertEquals(listOf(true), fetcherWasEmptyAtResolve)
        assertEquals(listOf("https://resolved/b" to 65_536), fetcher.calls)
    }

    @Test
    fun `D34 image prewarm list cap ttl fingerprint network state and missing prefetch`() = runBlocking {
        assertEquals(5, ImagePrewarmTuning.AHEAD)
        assertEquals(60, ImagePrewarmTuning.CAP)
        assertEquals(10L * 60L * 1000L, ImagePrewarmTuning.TTL_MS)
        assertEquals(30_000L, ImagePrewarmTuning.NET_REFRESH_MS)

        val q10 = (0 until 10).map { testTrack("q$it") }
        assertEquals(
            (1 until 6).map { "https://art/q$it.jpg" },
            imagePrefetchUris(q10, 0, false, NetworkKind.WIFI),
        )
        assertEquals(emptyList(), imagePrefetchUris(q10, 0, false, NetworkKind.NONE))
        assertEquals(emptyList(), imagePrefetchUris(q10, 0, true, NetworkKind.NONE))
        assertEquals(emptyList(), imagePrefetchUris(q10, 0, true, NetworkKind.CELLULAR))
        assertEquals(5, imagePrefetchUris(q10, 0, true, NetworkKind.WIFI).size)
        assertEquals(5, imagePrefetchUris(q10, 0, false, NetworkKind.CELLULAR).size)
        assertEquals(emptyList(), imagePrefetchUris(q10, -1, false, NetworkKind.WIFI))
        assertEquals(emptyList(), imagePrefetchUris(q10, 9, false, NetworkKind.WIFI))
        assertEquals(emptyList(), imagePrefetchUris(q10, 99, false, NetworkKind.WIFI))

        val dedupQ = listOf(
            testTrack("d0"),
            testTrack("d1", artwork = ""),
            testTrack("d2", artwork = "https://art/shared.jpg"),
            testTrack("d3", artwork = "https://art/shared.jpg"),
            testTrack("d4"),
            testTrack("d5"),
            testTrack("d6"),
            testTrack("d7"),
        )
        val dedup = imagePrefetchUris(dedupQ, 0, false, NetworkKind.WIFI)
        assertEquals(5, dedup.size)
        assertEquals(5, dedup.toSet().size)
        assertFalse(dedup.contains(""))

        // Fingerprint: FNV-1a over ids with separator, order sensitive.
        assertEquals(
            "qf8dnu2",
            queueFingerprintOf(listOf(testTrack("a"), testTrack("b"))),
        )
        assertEquals(
            "qpbluo6",
            queueFingerprintOf(listOf(testTrack("b"), testTrack("a"))),
        )
        assertEquals(
            queueFingerprintOf(listOf(testTrack("a"), testTrack("b"))),
            queueFingerprintOf(listOf(testTrack("a"), testTrack("b"))),
        )
        assertNotEquals(
            queueFingerprintOf(listOf(testTrack("a"), testTrack("b"))),
            queueFingerprintOf(listOf(testTrack("a"), testTrack("b"), testTrack("c"))),
        )

        // NetworkKindState: injected pin, throttle, transient failure retry, null no overwrite.
        var fetches = 0
        val pinned = NetworkKindState(fetch = { fetches += 1; NetworkKind.CELLULAR }, now = { 0L })
        pinned.setForTests(NetworkKind.WIFI)
        pinned.refresh(force = true)
        assertEquals(NetworkKind.WIFI, pinned.current())
        assertEquals(0, fetches)

        val missing = NetworkKindState(fetch = null, now = { 0L })
        missing.refresh(force = true)
        assertEquals(NetworkKind.UNKNOWN, missing.current())
        missing.refresh(force = true)
        assertEquals(NetworkKind.UNKNOWN, missing.current())

        var clock = 1_000L
        var throwFetch = true
        var answer: NetworkKind? = null
        var fetchCalls = 0
        val state = NetworkKindState(
            fetch = {
                fetchCalls += 1
                if (throwFetch) throw RuntimeException("transient")
                answer
            },
            now = { clock },
        )
        state.refresh(force = true)
        assertEquals(NetworkKind.UNKNOWN, state.current())
        assertEquals(1, fetchCalls)
        throwFetch = false
        answer = NetworkKind.CELLULAR
        clock = 2_000L
        state.refresh() // throttled
        assertEquals(NetworkKind.UNKNOWN, state.current())
        assertEquals(1, fetchCalls)
        clock = 31_000L
        state.refresh()
        assertEquals(NetworkKind.CELLULAR, state.current())
        assertEquals(2, fetchCalls)
        answer = null
        clock = 62_000L
        state.refresh()
        assertEquals(NetworkKind.CELLULAR, state.current())
        assertEquals(3, fetchCalls)

        // Runtime: prime pure list, re-prime no-op, advancing dedupes.
        val fired = mutableListOf<String>()
        val net = NetworkKindState(now = { 0L }).apply { setForTests(NetworkKind.WIFI) }
        val img = ImagePrewarmManager(
            dataSaverActive = { false },
            networkState = net,
            prefetcher = ImagePrefetcher { uri -> fired.add(uri); true },
            now = { 50_000L },
            scope = scope(),
        )
        img.primeImagePrewarm(q10, 0)
        assertEquals((1 until 6).map { "https://art/q$it.jpg" }, fired)
        img.primeImagePrewarm(q10, 0)
        assertEquals(5, fired.size)
        img.primeImagePrewarm(q10, 1)
        assertEquals(6, fired.size)
        assertEquals("https://art/q6.jpg", fired.last())
        assertEquals(6, fired.toSet().size)
        assertEquals(6, img.imagePrewarmSize())

        // Gates at runtime.
        val cellNet = NetworkKindState(now = { 0L }).apply { setForTests(NetworkKind.CELLULAR) }
        val gatedFired = mutableListOf<String>()
        val gated = ImagePrewarmManager(
            dataSaverActive = { true },
            networkState = cellNet,
            prefetcher = ImagePrefetcher { uri -> gatedFired.add(uri); true },
            now = { 0L },
            scope = scope(),
        )
        gated.primeImagePrewarm(q10, 0)
        assertTrue(gatedFired.isEmpty())
        assertEquals(0, gated.imagePrewarmSize())

        val offlineNet = NetworkKindState(now = { 0L }).apply { setForTests(NetworkKind.NONE) }
        val offlineFired = mutableListOf<String>()
        val offline = ImagePrewarmManager(
            dataSaverActive = { false },
            networkState = offlineNet,
            prefetcher = ImagePrefetcher { uri -> offlineFired.add(uri); true },
            now = { 0L },
            scope = scope(),
        )
        offline.primeImagePrewarm(q10, 0)
        assertTrue(offlineFired.isEmpty())

        val wifiSaverFired = mutableListOf<String>()
        val wifiSaver = ImagePrewarmManager(
            dataSaverActive = { true },
            networkState = NetworkKindState(now = { 0L }).apply { setForTests(NetworkKind.WIFI) },
            prefetcher = ImagePrefetcher { uri -> wifiSaverFired.add(uri); true },
            now = { 0L },
            scope = scope(),
        )
        wifiSaver.primeImagePrewarm(q10, 0)
        assertEquals(5, wifiSaverFired.size)

        // TTL inside never re-issues; past TTL re-issues.
        val ttlFired = mutableListOf<String>()
        val ttlMgr = ImagePrewarmManager(
            dataSaverActive = { false },
            networkState = NetworkKindState(now = { 0L }).apply { setForTests(NetworkKind.WIFI) },
            prefetcher = ImagePrefetcher { uri -> ttlFired.add(uri); true },
            now = { 1_000_000L },
            scope = scope(),
        )
        val ttlQ = (0 until 7).map { testTrack("k$it") }
        val t0 = 1_000_000L
        val ttl = ImagePrewarmTuning.TTL_MS
        ttlMgr.primeImagePrewarm(ttlQ, 0, t0)
        assertEquals(5, ttlFired.size)
        ttlMgr.primeImagePrewarm(ttlQ, 1, t0 + ttl - 1)
        // k6 enters the window for the first time; k2..k5 are inside TTL and skipped.
        assertEquals(6, ttlFired.size)
        ttlMgr.primeImagePrewarm(ttlQ, 2, t0 + ttl + 1)
        // k3..k5 were warm at t0 -> past TTL all re-issue; k6 is still inside TTL.
        assertEquals(9, ttlFired.size)
        assertEquals(2, ttlFired.count { it == "https://art/k3.jpg" })
        assertEquals(2, ttlFired.count { it == "https://art/k4.jpg" })

        // Cap 60.
        val capMgr = ImagePrewarmManager(
            dataSaverActive = { false },
            networkState = NetworkKindState(now = { 0L }).apply { setForTests(NetworkKind.WIFI) },
            prefetcher = ImagePrefetcher { true },
            now = { 2_000_000L },
            scope = scope(),
        )
        val bigQ = (0 until 120).map { testTrack("c$it") }
        for (i in 0 until 110) {
            capMgr.primeImagePrewarm(bigQ, i, 2_000_000L + i)
            assertTrue(capMgr.imagePrewarmSize() <= ImagePrewarmTuning.CAP)
        }
        assertEquals(60, capMgr.imagePrewarmSize())

        // Queue fingerprint invalidates done set under the same active track.
        val fpFired = mutableListOf<String>()
        val fpMgr = ImagePrewarmManager(
            dataSaverActive = { false },
            networkState = NetworkKindState(now = { 0L }).apply { setForTests(NetworkKind.WIFI) },
            prefetcher = ImagePrefetcher { uri -> fpFired.add(uri); true },
            now = { 3_000_000L },
            scope = scope(),
        )
        val baseQ = (0 until 10).map { testTrack("f$it") }
        fpMgr.primeImagePrewarm(baseQ, 0, 3_000_000L)
        assertEquals((1 until 6).map { "https://art/f$it.jpg" }, fpFired)
        fpMgr.primeImagePrewarm(baseQ, 0, 3_001_000L) // pure seek: same key
        assertEquals(5, fpFired.size)
        val changedQ = listOf(
            baseQ[0],
            testTrack("f90"),
        ) + baseQ.drop(1)
        fpMgr.primeImagePrewarm(changedQ, 0, 3_002_000L)
        assertEquals(10, fpFired.size)
        assertEquals(1, fpFired.count { it == "https://art/f90.jpg" })
        assertTrue(fpFired.contains("https://art/f90.jpg"))

        // Missing prefetch API degrades to a no-op while still tracking the window.
        val noPrefetch = ImagePrewarmManager(
            dataSaverActive = { false },
            networkState = NetworkKindState(now = { 0L }).apply { setForTests(NetworkKind.WIFI) },
            prefetcher = null,
            now = { 0L },
            scope = scope(),
        )
        val smallQ = (0 until 4).map { testTrack("n$it") }
        noPrefetch.primeImagePrewarm(smallQ, 0)
        assertEquals(3, noPrefetch.imagePrewarmSize())
    }
}
