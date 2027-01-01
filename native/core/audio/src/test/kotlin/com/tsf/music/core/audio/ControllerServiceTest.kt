package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ControllerServiceTest {

    @Test
    fun `D1 setup retry capabilities and notification once`() = runBlocking {
        val world = AudioWorld(setupFailures = 2, apiLevel = 33)
        val controller = world.controller
        assertEquals(0, controller.setupAttempts)

        assertFalse(controller.ensureSetup())
        assertEquals(1, controller.setupAttempts)
        assertFalse(controller.notificationAsked)
        assertEquals(0, controller.notificationPermissionRequests)
        assertEquals(0, world.notificationRequests)

        assertFalse(controller.ensureSetup())
        assertEquals(2, controller.setupAttempts)
        assertFalse(controller.notificationAsked)

        // A thrown setup failure is retryable too, never cached.
        world.engine.setupThrow = RuntimeException("boom")
        assertFalse(controller.ensureSetup())
        assertEquals(3, controller.setupAttempts)
        assertFalse(controller.notificationAsked)
        world.engine.setupThrow = null

        assertTrue(controller.ensureSetup())
        assertEquals(4, controller.setupAttempts)
        // #84/RN parity (PlayerProvider.tsx:568-569): the ask rides the
        // FIRST PLAY, not engine setup — asking at boot put the system
        // permission dialog over the fresh shell at every cold launch.
        assertFalse(controller.notificationAsked)
        assertEquals(0, controller.notificationPermissionRequests)
        assertEquals(0, world.notificationRequests)
        assertEquals(4, world.engine.setupCalls)

        // Success is cached; the first playQueue asks exactly once.
        assertEquals(1, controller.playQueue(listOf(testTrack("first-play", streamUrl = "https://cdn/first")), 0))
        assertTrue(controller.notificationAsked)
        assertEquals(1, controller.notificationPermissionRequests)
        assertEquals(1, world.notificationRequests)
        assertEquals(1, controller.playQueue(listOf(testTrack("second-play", streamUrl = "https://cdn/second")), 0))
        assertEquals(1, world.notificationRequests)

        // Below API 33 the flag is set on first play but no runtime request.
        val old = AudioWorld(apiLevel = 32)
        assertTrue(old.controller.ensureSetup())
        assertFalse(old.controller.notificationAsked)
        assertEquals(1, old.controller.playQueue(listOf(testTrack("old-play", streamUrl = "https://cdn/old")), 0))
        assertTrue(old.controller.notificationAsked)
        assertEquals(0, old.controller.notificationPermissionRequests)
        assertEquals(0, old.notificationRequests)

        val config = controller.capabilityConfig
        assertEquals(
            listOf(
                PlaybackCapability.PLAY,
                PlaybackCapability.PAUSE,
                PlaybackCapability.SKIP_TO_NEXT,
                PlaybackCapability.SKIP_TO_PREVIOUS,
                PlaybackCapability.SEEK_TO,
            ),
            config.capabilities,
        )
        assertEquals(config.capabilities, config.notificationCapabilities)
        assertEquals(
            listOf(
                PlaybackCapability.PLAY,
                PlaybackCapability.PAUSE,
                PlaybackCapability.SKIP_TO_NEXT,
            ),
            config.compactCapabilities,
        )
    }

    @Test
    fun `D2 progress flows separate queue mirror and optimistic`() = runBlocking {
        val world = AudioWorld()
        val controller = world.controller
        val q = listOf(testTrack("a"), testTrack("b"))
        world.engine.setQueue(q, 1)
        world.engine.play()
        world.engine.setRepeatMode(RepeatMode.QUEUE)
        world.engine.positionMs = 500L
        world.engine.durationMs = 900L
        // Engine state before controller refresh has playing/repeat.
        world.engine.play()

        controller.updateProgress(-10L, 1_500L)
        assertEquals(0L, controller.progressMs.value)
        assertEquals(1_500L, controller.durationMs.value)
        controller.updateProgress(420L, -5L)
        assertEquals(420L, controller.progressMs.value)
        assertEquals(0L, controller.durationMs.value)
        assertNotEquals(420L, controller.durationMs.value)
        assertNull(controller.state.value.active)

        controller.updateEngineState(
            EngineState(
                queue = q,
                activeIndex = 0,
                activeId = "a",
                isPlaying = true,
                positionMs = -3L,
                durationMs = 4_200L,
                repeatMode = RepeatMode.TRACK,
            ),
        )
        assertEquals(0L, controller.progressMs.value)
        assertEquals(4_200L, controller.durationMs.value)
        assertEquals(q, controller.state.value.queue)
        assertEquals(q[0], controller.state.value.active)
        assertTrue(controller.state.value.isPlaying)
        assertEquals(RepeatMode.TRACK, controller.state.value.repeat)

        controller.refreshQueue()
        assertEquals(q, controller.state.value.queue)
        assertEquals(q[1], controller.state.value.active)
        assertTrue(controller.state.value.isPlaying)
        assertEquals(RepeatMode.QUEUE, controller.state.value.repeat)
        assertEquals(500L, world.engine.positionMs)

        // Optimistic plant survives refresh only while it is not the active row.
        val gateWorld = AudioWorld()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        gateWorld.engine.setupGate = gate
        val gc = gateWorld.controller
        val optTracks = listOf(
            testTrack("opt1", streamUrl = "https://cdn/opt1"),
            testTrack("opt2", streamUrl = "https://cdn/opt2"),
        )
        val job = launch(Dispatchers.Unconfined) { gc.playQueue(optTracks, 0) }
        yield()
        assertEquals("opt1", gc.state.value.optimistic?.id)
        gateWorld.engine.setQueue(listOf(testTrack("other")), 0)
        gc.refreshQueue()
        assertEquals("opt1", gc.state.value.optimistic?.id)
        gateWorld.engine.setQueue(listOf(optTracks[0]), 0)
        gc.refreshQueue()
        assertNull(gc.state.value.optimistic)
        gate.complete(Unit)
        job.join()
    }

    @Test
    fun `D3 boot engine first quiet restore and activeId handoff`() = runBlocking {
        val world = AudioWorld()
        val saved = listOf(
            testTrack("s1", streamUrl = "https://saved/s1"),
            testTrack("s2", streamUrl = "https://saved/s2"),
            testTrack("s3", streamUrl = "https://saved/s3"),
        )
        saveQueue(world.queueDeps, saved, "s2")
        world.library.toggleFavorite(testTrack("fav1"))
        world.library.setSmartShuffle(true)
        world.library.setAutoplay(false)
        world.rateStore.setRaw(PlaybackRateTuning.KEY, "1.5")
        val engineTracks = listOf(testTrack("e1"), testTrack("e2"), testTrack("e3"))
        world.engine.setQueue(engineTracks, 1)
        world.engine.play()
        world.engine.setRepeatMode(RepeatMode.TRACK)

        val controller = world.controller
        controller.boot()
        assertEquals(engineTracks, controller.state.value.queue)
        assertEquals(engineTracks[1], controller.state.value.active)
        assertTrue(controller.state.value.isPlaying)
        assertEquals(RepeatMode.TRACK, controller.state.value.repeat)
        assertNull(controller.pendingRestoredActiveId)
        assertEquals(setOf("fav1"), controller.state.value.favorites)
        assertTrue(controller.state.value.smartShuffle)
        assertFalse(controller.state.value.autoplay)
        assertEquals(1, world.mindbeat.initCalls)
        assertEquals(1, world.mindbeat.warmCalls)
        assertEquals(1.5, world.engine.rate)
        assertEquals(listOf(engineTracks[1] to "user_queue"), world.mindbeat.startedTracks)

        // Engine empty: persisted queue restores quietly with one-shot handoff.
        val quietWorld = AudioWorld()
        saveQueue(quietWorld.queueDeps, saved, "s2")
        quietWorld.resolver.syncImpl = { t -> "https://resolved/${t.id}" }
        val quiet = quietWorld.controller
        quiet.boot()
        assertEquals(saved.map { it.id }, quiet.state.value.queue.map { it.id })
        assertNull(quiet.state.value.active)
        assertFalse(quiet.state.value.isPlaying)
        assertTrue(quietWorld.engine.queue.isEmpty())
        assertTrue(quietWorld.mindbeat.startedTracks.isEmpty())
        assertEquals("s2", quiet.pendingRestoredActiveId)

        quiet.togglePlay()
        assertNull(quiet.pendingRestoredActiveId)
        assertEquals("s2", quietWorld.engine.queue.getOrNull(quietWorld.engine.activeIndex)?.id)
        assertTrue(quietWorld.engine.isPlaying)
        assertNull(quiet.state.value.optimistic)
        assertEquals("s2", quiet.state.value.active?.id)

        // Once active exists togglePlay pauses instead of re-queueing.
        quiet.togglePlay()
        assertFalse(quietWorld.engine.isPlaying)
        assertFalse(quiet.state.value.isPlaying)
    }

    @Test
    fun `D4 playQueue honest failures optimistic clear and wanted row guard`() = runBlocking {
        val a = testTrack("a", streamUrl = "https://cdn/a")
        val b = testTrack("b", streamUrl = "https://cdn/b")

        val failWorld = AudioWorld(setupFailures = 1)
        val failController = failWorld.controller
        assertEquals(0, failController.playQueue(listOf(a, b), 0))
        assertNull(failController.state.value.optimistic)
        assertTrue(failWorld.engine.queue.isEmpty())
        assertTrue(failWorld.engine.setQueueCalls == 0)

        val emptyWorld = AudioWorld()
        assertEquals(0, emptyWorld.controller.playQueue(listOf(testTrack("plain")), 0))
        assertNull(emptyWorld.controller.state.value.optimistic)
        assertTrue(emptyWorld.toasts.isEmpty())
        assertTrue(emptyWorld.engine.queue.isEmpty())

        // Non-empty rows but the wanted row vanished: honest source-specific toast.
        val missingWorld = AudioWorld()
        assertEquals(0, missingWorld.controller.playQueue(listOf(a, testTrack("wanted")), 1))
        assertNull(missingWorld.controller.state.value.optimistic)
        assertEquals(listOf("Could not queue that song"), missingWorld.toasts)
        assertTrue(missingWorld.engine.queue.isEmpty())

        val missingYtWorld = AudioWorld()
        val ytWanted = testTrack("ytWanted", source = TrackSource.YOUTUBE)
        assertEquals(0, missingYtWorld.controller.playQueue(listOf(a, ytWanted), 1))
        assertNull(missingYtWorld.controller.state.value.optimistic)
        assertEquals(listOf("That YouTube track is unavailable right now"), missingYtWorld.toasts)
        assertTrue(missingYtWorld.engine.queue.isEmpty())

        // Engine insert <= 0 clears the optimistic plant and returns 0.
        val zeroWorld = AudioWorld()
        zeroWorld.engine.setQueueResultOverride = 0
        assertEquals(0, zeroWorld.controller.playQueue(listOf(a, b), 0))
        assertNull(zeroWorld.controller.state.value.optimistic)
        assertTrue(zeroWorld.engine.queue.isEmpty())

        // Wanted-row guard: engine drops the tapped row, controller refuses to
        // fall through to a different song and clears the engine queue.
        val dropWorld = AudioWorld()
        dropWorld.engine.dropIds = setOf("a")
        assertEquals(0, dropWorld.controller.playQueue(listOf(a, b), 0))
        assertNull(dropWorld.controller.state.value.optimistic)
        assertTrue(dropWorld.engine.queue.isEmpty())
        assertEquals(2, dropWorld.engine.setQueueCalls)
        assertTrue(dropWorld.engine.lastSetQueueQueue.isEmpty())

        // Happy path: counts actual rows, plays, instruments and mirrors queue.
        val okWorld = AudioWorld()
        val c = okWorld.controller
        assertEquals(3, c.playQueue(listOf(a, b, testTrack("c", streamUrl = "https://cdn/c")), 1))
        assertEquals(listOf("a", "b", "c"), okWorld.engine.queue.map { it.id })
        assertEquals("b", okWorld.engine.getActiveTrack()?.id)
        assertTrue(okWorld.engine.isPlaying)
        assertEquals(1, okWorld.engine.playCalls)
        assertTrue(okWorld.engine.rateWrites.isNotEmpty())
        assertNull(c.state.value.optimistic)
        assertEquals("b", c.state.value.active?.id)
        assertTrue(c.state.value.isPlaying)
        assertEquals(listOf("b" to "user_playlist"), okWorld.mindbeat.startedTracks.map { it.first.id to it.second })
    }

    @Test
    fun `D5 build ladder origins stats worker pool and saavn rescue`() = runBlocking {
        val world = AudioWorld()
        world.prewarm.resetPrewarmForTests()
        world.prewarm.setPrewarmResolver { t -> PrewarmResult("https://pre/${t.id}", t) }
        val preTrack = testTrack("pre", source = TrackSource.SAAVN)
        world.prewarm.primePrewarm(listOf(testTrack("anchor"), preTrack), 0)
        assertEquals(1, world.prewarm.prewarmSize())
        world.downloadIndex.put("dl", "file://downloads/dl.m4a")
        world.resolver.syncImpl = { t ->
            when {
                t.id == "sync" -> "https://sync/sync"
                t.saavnId == "rescued-sid" -> "https://sync/rescued"
                else -> null
            }
        }
        world.resolver.freshImpl = { t -> if (t.id == "fresh") "https://fresh/fresh" else null }
        world.resolver.rescueImpl = { t ->
            when (t.id) {
                "rescue" -> Track(
                    id = t.id,
                    title = t.title,
                    artist = t.artist,
                    artwork = "https://art/rescued.jpg",
                    duration = t.duration,
                    source = t.source,
                    album = "Rescue Album",
                    saavnId = "rescued-sid",
                    encryptedUrl = "enc-rescued",
                    previewUrl = "https://preview/rescued",
                    has320 = true,
                )
                "rescueThrow" -> throw RuntimeException("rescue boom")
                else -> null
            }
        }
        val dlTrack = testTrack("dl", streamUrl = "https://row/dl")
        val localTrack = testTrack("local", localUri = "file://local/local.mp3")
        world.downloadIndex.put("local", "file://downloads/local.mp3")
        val rowTrack = testTrack("row", streamUrl = "https://row/row")
        val syncTrack = testTrack("sync")
        val freshTrack = testTrack("fresh", source = TrackSource.ITUNES)
        val rescueTrack = testTrack("rescue")
        val rescueFail = testTrack("rescueFail")
        val rescueThrow = testTrack("rescueThrow")
        val tracks = listOf(
            dlTrack, localTrack, preTrack, rowTrack, syncTrack, freshTrack,
            rescueTrack, rescueFail, rescueThrow,
        )
        val result = world.builder.build(tracks)
        assertEquals(tracks.map { it.id }.filter { it != "rescueFail" && it != "rescueThrow" }, result.rows.map { it.track.id })
        val byId = result.rows.associateBy { it.track.id }
        assertEquals(PlayableOrigin.DOWNLOAD to "file://downloads/dl.m4a", byId["dl"]!!.let { it.origin to it.url })
        assertEquals(PlayableOrigin.DOWNLOAD to "file://local/local.mp3", byId["local"]!!.let { it.origin to it.url })
        assertEquals(PlayableOrigin.PREWARM to "https://pre/pre", byId["pre"]!!.let { it.origin to it.url })
        assertEquals(PlayableOrigin.ROW_STREAM_URL to "https://row/row", byId["row"]!!.let { it.origin to it.url })
        assertEquals(PlayableOrigin.SYNC_RESOLVE to "https://sync/sync", byId["sync"]!!.let { it.origin to it.url })
        assertEquals(PlayableOrigin.FRESH_RESOLVE to "https://fresh/fresh", byId["fresh"]!!.let { it.origin to it.url })
        val rescued = byId["rescue"]!!
        assertEquals(PlayableOrigin.RESCUE, rescued.origin)
        assertEquals("https://sync/rescued", rescued.url)
        assertEquals("https://art/rescued.jpg", rescued.track.artwork)
        assertEquals("rescued-sid", rescued.track.saavnId)
        assertEquals("enc-rescued", rescued.track.encryptedUrl)
        assertEquals("https://preview/rescued", rescued.track.previewUrl)
        assertEquals(true, rescued.track.has320)
        assertEquals("Rescue Album", rescued.track.album)
        assertEquals("https://sync/rescued", rescued.track.streamUrl)
        val stats = result.stats
        assertEquals(2, stats.downloadHits)
        assertEquals(1, stats.prewarmHits)
        assertEquals(1, stats.rowUrlHits)
        assertEquals(1, stats.syncResolves)
        assertEquals(1, stats.freshResolves)
        assertEquals(3, stats.rescueCalls)
        assertEquals(0, stats.youtubeResolved)
        assertEquals(0, stats.youtubeWorkers)
        assertEquals(2, stats.failures)
        assertEquals(0, world.resolver.invalidateCalls)

        val ytTracks = (1..5).map { testTrack("yt$it", source = TrackSource.YOUTUBE) }
        world.resolver.youtubeImpl = { t -> if (t.id == "yt5") null else "https://yt/${t.id}" }
        val ytResult = world.builder.build(ytTracks, invalidateYoutubeCacheFirst = true)
        assertEquals(1, world.resolver.invalidateCalls)
        assertEquals(4, ytResult.rows.size)
        assertEquals(ytTracks.take(4).map { it.id }, ytResult.rows.map { it.track.id })
        assertTrue(ytResult.rows.all { it.origin == PlayableOrigin.YOUTUBE })
        assertEquals(4, ytResult.stats.youtubeResolved)
        assertEquals(4, ytResult.stats.youtubeWorkers)
        assertEquals(1, ytResult.stats.failures)
        assertEquals(4, world.builder.lastYoutubeWorkers)
        assertEquals(5, world.resolver.youtubeCalls.size)
    }

    @Test
    fun `D6 youtube second chance single rebuild retry and final toast`() = runBlocking {
        val world = AudioWorld()
        val yt = testTrack("yt1", source = TrackSource.YOUTUBE)
        var attempts = 0
        world.resolver.youtubeImpl = {
            attempts += 1
            if (attempts == 1) null else "https://yt/retry"
        }
        val controller = world.controller
        assertEquals(1, controller.playQueue(listOf(yt), 0))
        assertEquals(2, attempts)
        assertEquals(1, world.resolver.invalidateCalls)
        assertEquals(
            listOf("YouTube stream unavailable right now — retrying via secure resolver in a moment"),
            world.toasts,
        )
        assertEquals(listOf(1200L), world.waits)
        assertEquals("https://yt/retry", world.engine.getActiveTrack()?.streamUrl)
        assertTrue(world.engine.isPlaying)

        val deadWorld = AudioWorld()
        val deadYt = testTrack("dead", source = TrackSource.YOUTUBE)
        deadWorld.resolver.youtubeImpl = { null }
        assertEquals(0, deadWorld.controller.playQueue(listOf(deadYt), 0))
        assertEquals(2, deadWorld.resolver.youtubeCalls.size)
        assertEquals(1, deadWorld.resolver.invalidateCalls)
        assertEquals(listOf(1200L), deadWorld.waits)
        assertEquals(
            listOf(
                "YouTube stream unavailable right now — retrying via secure resolver in a moment",
                "That YouTube track is unavailable right now",
            ),
            deadWorld.toasts,
        )
        assertNull(deadWorld.controller.state.value.optimistic)
        assertTrue(deadWorld.engine.queue.isEmpty())

        // Non-empty build that only lost the wanted YouTube row gets no retry.
        val partialWorld = AudioWorld()
        val saavn = testTrack("s", streamUrl = "https://cdn/s")
        val missingYt = testTrack("missingYt", source = TrackSource.YOUTUBE)
        partialWorld.resolver.youtubeImpl = { null }
        assertEquals(0, partialWorld.controller.playQueue(listOf(saavn, missingYt), 1))
        assertEquals(1, partialWorld.resolver.youtubeCalls.size)
        assertEquals(0, partialWorld.resolver.invalidateCalls)
        assertTrue(partialWorld.waits.isEmpty())
        assertEquals(listOf("That YouTube track is unavailable right now"), partialWorld.toasts)
    }

    @Test
    fun `D7 shuffle upcoming deterministic seed original order restore and flag on failure`() = runBlocking {
        val world = AudioWorld()
        val q = listOf(
            testTrack("cur", artist = "A", streamUrl = "https://cdn/cur"),
            testTrack("a", artist = "A", streamUrl = "https://cdn/a"),
            testTrack("b", artist = "B", streamUrl = "https://cdn/b"),
            testTrack("c", artist = "C", streamUrl = "https://cdn/c"),
            testTrack("d", artist = "B", streamUrl = "https://cdn/d"),
        )
        val controller = world.controller
        assertEquals(5, controller.playQueue(q, 0))
        world.clock = 1_234_567L
        val upcoming = q.drop(1)
        val seed = shuffleSeedFor(upcoming.map { it.id }, world.clock, ::hash32)
        val expected = spreadShuffle(
            upcoming.map { SpreadItem(it.id, it.artist) },
            seededRandom(seed),
        ).map { it.id }
        world.engine.removedIndices.clear()
        controller.setShuffle(true)
        assertTrue(controller.state.value.shuffle)
        assertEquals(q[0].id, world.engine.queue.first().id)
        assertEquals(expected, world.engine.queue.drop(1).map { it.id })
        assertEquals(emptyList(), world.engine.queue.drop(1).map { it.id }.filter { it == q[0].id })
        assertEquals(listOf(4, 3, 2, 1), world.engine.removedIndices)
        assertFalse(world.engine.isPlaying.not())

        controller.setShuffle(false)
        assertFalse(controller.state.value.shuffle)
        assertEquals(listOf("cur", "a", "b", "c", "d"), world.engine.queue.map { it.id })
        assertEquals(q[0].id, world.engine.queue.first().id)

        val failWorld = AudioWorld(setupFailures = 1)
        val fc = failWorld.controller
        val base = listOf(testTrack("x"), testTrack("y"))
        failWorld.engine.setQueue(base, 0)
        fc.setShuffle(true)
        assertTrue(fc.state.value.shuffle)
        assertEquals(listOf("x", "y"), failWorld.engine.queue.map { it.id })
    }

    @Test
    fun `D8 smart shuffle toasts base gate interval insertion fallback skip healing and off removal`() = runBlocking {
        val world = AudioWorld()
        val base = listOf(
            testTrack("b0", streamUrl = "https://cdn/b0"),
            testTrack("b1", streamUrl = "https://cdn/b1"),
            testTrack("b2", streamUrl = "https://cdn/b2"),
        )
        val recA = testTrack("recA", streamUrl = "https://cdn/recA")
        val recB = testTrack("recB", streamUrl = "https://cdn/recB")
        val healA = testTrack("healA", streamUrl = "https://cdn/healA")
        val healB = testTrack("healB", streamUrl = "https://cdn/healB")
        val controller = world.controller
        assertEquals(3, controller.playQueue(base, 0))
        world.mindbeat.shuffleRecsImpl = { _, _ -> listOf(recA, recB) }
        controller.setSmartShuffle(true)
        assertTrue(controller.state.value.smartShuffle)
        assertTrue(world.library.getSmartShuffle())
        assertEquals(listOf("Smart Shuffle on — TSF AI is mixing in picks"), world.toasts)
        assertEquals(listOf("b1", "b2"), world.mindbeat.shuffleRecsCalls.last().first.map { it.id })
        assertEquals(
            listOf("b0", "recA", "b1", "recB", "b2"),
            world.engine.queue.map { it.id },
        )
        assertEquals(
            listOf("recA", "recB"),
            world.engine.queue.filter { it.isRecommended }.map { it.id },
        )

        // Skipping a recommended row: pending skip, finish(skip), heal + re-seed, then advance.
        world.engine.activeIndex = 1
        assertTrue(world.engine.getActiveTrack()!!.isRecommended)
        world.mindbeat.shuffleRecsImpl = { _, _ -> listOf(healA, healB) }
        world.mindbeat.finishedTracks.clear()
        world.mindbeat.pendingSkipCount = 0
        world.engine.removedIndices.clear()
        world.engine.skipNextCalls = 0
        controller.next()
        assertEquals(1, world.mindbeat.pendingSkipCount)
        assertEquals(listOf(true to "skip"), world.mindbeat.finishedTracks)
        assertEquals("recA", world.mindbeat.shuffleRecsCalls.last().second?.id)
        assertEquals(listOf("b1", "recB", "b2"), world.mindbeat.shuffleRecsCalls.last().first.map { it.id })
        assertTrue(3 in world.engine.removedIndices)
        assertEquals(listOf("recA", "healA", "healB"), world.engine.queue.filter { it.isRecommended }.map { it.id })
        assertEquals(1, world.engine.skipNextCalls)

        // OFF removes every recommended row descending and persists.
        world.engine.removedIndices.clear()
        controller.setSmartShuffle(false)
        assertFalse(controller.state.value.smartShuffle)
        assertFalse(world.library.getSmartShuffle())
        assertEquals("Smart Shuffle off", world.toasts.last())
        assertEquals(listOf("b0", "b1", "b2"), world.engine.queue.map { it.id })
        val offRemovals = world.engine.removedIndices.toList()
        assertEquals(offRemovals.sortedDescending(), offRemovals)

        // Fewer than 2 non-rec base rows is a no-op without healing.
        val tiny = AudioWorld()
        val solo = testTrack("solo", streamUrl = "https://cdn/solo")
        tiny.engine.setQueue(listOf(solo), 0)
        tiny.controller.injectRecommendations(0)
        assertTrue(tiny.mindbeat.shuffleRecsCalls.isEmpty())
        assertTrue(tiny.mindbeat.recommendationsCalls.isEmpty())

        // Fallback to recommendations(..., 6) and cap at 6 rows.
        val fb = AudioWorld()
        val fbBase = (0..3).map { testTrack("fb$it", streamUrl = "https://cdn/fb$it") }
        fb.engine.setQueue(fbBase, 0)
        val fbRecs = (0 until 8).map { testTrack("fbRec$it", streamUrl = "https://cdn/fbRec$it") }
        fb.mindbeat.recommendationsImpl = { _, _ -> fbRecs }
        fb.controller.injectRecommendations(0)
        assertEquals(listOf("fb0", "fb1", "fb2", "fb3"), fb.mindbeat.recommendationsCalls.single().first.map { it.id })
        assertEquals(6, fb.mindbeat.recommendationsCalls.single().second)
        assertEquals(6, fb.engine.queue.count { it.isRecommended })
        assertTrue(fb.engine.queue.filter { it.isRecommended }.all { it.isRecommended })
    }

    @Test
    fun `smart shuffle healing keeps a pinned playNext row ahead of fresh recommendations`() = runBlocking {
        val world = AudioWorld()
        val controller = world.controller
        val base = listOf(
            testTrack("b0", streamUrl = "https://cdn/b0"),
            testTrack("b1", streamUrl = "https://cdn/b1"),
            testTrack("b2", streamUrl = "https://cdn/b2"),
        )
        val recA = testTrack("recA", streamUrl = "https://cdn/recA")
        val recB = testTrack("recB", streamUrl = "https://cdn/recB")
        val healA = testTrack("healA", streamUrl = "https://cdn/healA")
        val healB = testTrack("healB", streamUrl = "https://cdn/healB")
        val pick = testTrack("pick", streamUrl = "https://cdn/pick")
        assertEquals(3, controller.playQueue(base, 0))
        world.mindbeat.shuffleRecsImpl = { _, _ -> listOf(recA, recB) }
        controller.setSmartShuffle(true)
        assertEquals(listOf("b0", "recA", "b1", "recB", "b2"), world.engine.queue.map { it.id })

        // Skip a recommended row while the user has pinned a playNext pick.
        world.engine.activeIndex = 1
        assertTrue(world.engine.getActiveTrack()?.isRecommended == true)
        assertTrue(controller.playNext(pick))
        assertEquals(listOf("b0", "recA", "pick", "b1", "recB", "b2"), world.engine.queue.map { it.id })
        world.mindbeat.shuffleRecsImpl = { _, _ -> listOf(healA, healB) }
        controller.next()

        assertEquals("pick", world.engine.getActiveTrack()?.id, "playNext pick must remain the next active row")
        assertEquals(2, world.engine.activeIndex)
        assertEquals(1, world.engine.skipNextCalls)
        assertEquals(
            listOf("b0", "recA", "pick", "healA", "b1", "healB", "b2"),
            world.engine.queue.map { it.id },
        )
        assertEquals(
            listOf("recA", "healA", "healB"),
            world.engine.queue.filter { it.isRecommended }.map { it.id },
        )
    }

    @Test
    fun `D9 repeat cycle prev threshold and seek ledger order`() = runBlocking {
        val world = AudioWorld()
        val controller = world.controller
        val q = listOf(
            testTrack("a", streamUrl = "https://cdn/a"),
            testTrack("b", streamUrl = "https://cdn/b"),
        )
        assertEquals(2, controller.playQueue(q, 0))
        assertEquals(RepeatMode.OFF, controller.state.value.repeat)
        controller.cycleRepeat()
        assertEquals(RepeatMode.QUEUE, controller.state.value.repeat)
        assertEquals(RepeatMode.QUEUE, world.engine.repeatMode)
        controller.cycleRepeat()
        assertEquals(RepeatMode.TRACK, controller.state.value.repeat)
        assertEquals(RepeatMode.TRACK, world.engine.repeatMode)
        controller.cycleRepeat()
        assertEquals(RepeatMode.OFF, controller.state.value.repeat)
        assertEquals(RepeatMode.OFF, world.engine.repeatMode)

        world.engine.activeIndex = 1
        world.engine.positionMs = 3_001L
        world.engine.skipPreviousCalls = 0
        world.engine.seekCalls.clear()
        controller.prev()
        assertEquals(listOf(0L), world.engine.seekCalls)
        assertEquals(0, world.engine.skipPreviousCalls)
        assertEquals(1, world.engine.activeIndex)

        world.engine.positionMs = 3_000L
        controller.prev()
        assertEquals(1, world.engine.skipPreviousCalls)
        assertEquals(0, world.engine.activeIndex)
        assertEquals(listOf(0L), world.engine.seekCalls)

        world.engine.positionMs = 1_000L
        world.mindbeat.seeks.clear()
        world.engine.seekCalls.clear()
        controller.seek(-500L)
        assertEquals(listOf(1_000L to 0L), world.mindbeat.seeks)
        assertEquals(listOf(0L), world.engine.seekCalls)
        assertEquals(0L, controller.progressMs.value)

        world.engine.positionMs = 2_500L
        controller.seek(1_500L)
        assertEquals(2_500L to 1_500L, world.mindbeat.seeks.last())
        assertEquals(1_500L, world.engine.seekCalls.last())
        assertEquals(1_500L, world.engine.positionMs)
        assertEquals(1_500L, controller.progressMs.value)
    }

    @Test
    fun `D10 play next add remove queue shift toasts ledger and pinning`() = runBlocking {
        val world = AudioWorld()
        val controller = world.controller
        val a = testTrack("a", streamUrl = "https://cdn/a")
        val b = testTrack("b", streamUrl = "https://cdn/b")
        val c = testTrack("c", streamUrl = "https://cdn/c")
        assertEquals(3, controller.playQueue(listOf(a, b, c), 0))
        world.mindbeat.queueAddedTracks.clear()
        world.mindbeat.queueRemovedTracks.clear()
        world.toasts.clear()

        val extra = testTrack("extra", streamUrl = "https://cdn/extra")
        assertTrue(controller.playNext(extra))
        assertEquals(listOf("a", "extra", "b", "c"), world.engine.queue.map { it.id })
        assertEquals(extra to 1, world.engine.addCalls.last())
        assertEquals(listOf(extra to "user_playlist"), world.mindbeat.queueAddedTracks)
        assertEquals("Playing next: Title extra", world.toasts.last())
        assertEquals(listOf("a", "extra", "b", "c"), controller.state.value.queue.map { it.id })

        assertFalse(controller.playNext(testTrack("noUrl")))
        assertEquals("Could not queue that song", world.toasts.last())
        assertFalse(controller.playNext(testTrack("deadYt", source = TrackSource.YOUTUBE)))
        assertEquals("That YouTube track is unavailable right now", world.toasts.last())

        val blocked = testTrack("blocked", streamUrl = "https://cdn/blocked")
        world.engine.addToQueueFailIds.add("blocked")
        assertFalse(controller.playNext(blocked))
        assertEquals("Could not queue that song", world.toasts.last())
        world.engine.addToQueueFailIds.clear()

        val d = testTrack("d", streamUrl = "https://cdn/d")
        assertTrue(controller.addToQueue(d))
        assertEquals(d to -1, world.engine.addCalls.last())
        assertEquals(listOf("a", "extra", "b", "c", "d"), world.engine.queue.map { it.id })
        assertEquals("Added to queue: Title d", world.toasts.last())
        assertEquals(1, world.mindbeat.queueAddedTracks.size)
        assertFalse(controller.addToQueue(testTrack("noUrl2")))
        assertEquals("Could not queue that song", world.toasts.last())

        controller.removeFromQueue("extra")
        assertEquals(listOf("a", "b", "c", "d"), world.engine.queue.map { it.id })
        assertEquals("extra" to false, world.mindbeat.queueRemovedTracks.last())
        assertEquals("Removed from queue", world.toasts.last())

        val rec = testTrack("rec", streamUrl = "https://cdn/rec", recommended = true)
        world.engine.addToQueue(rec, -1)
        controller.refreshQueue()
        controller.removeFromQueue("rec")
        assertEquals("rec" to true, world.mindbeat.queueRemovedTracks.last())
        assertEquals(listOf("a", "b", "c", "d"), world.engine.queue.map { it.id })

        val v1 = testTrack("v1", streamUrl = "https://cdn/v1")
        val v2 = testTrack("v2", streamUrl = "https://cdn/v2")
        assertEquals(2, controller.queueVibeShift(listOf(v1, v2)))
        assertEquals(listOf("a", "v1", "v2", "b", "c", "d"), world.engine.queue.map { it.id })
        assertEquals(
            listOf("v1", "v2"),
            world.mindbeat.queueAddedTracks.takeLast(2).map { it.first.id },
        )
        assertTrue(world.mindbeat.queueAddedTracks.takeLast(2).all { it.second == "user_playlist" })
        assertEquals(world.engine.queue.map { it.id }, controller.state.value.queue.map { it.id })
        assertEquals(0, controller.queueVibeShift(emptyList()))
    }

    @Test
    fun `D11 vibe sort pure bounds pinned slots and controller guard`() = runBlocking {
        assertEquals(0.5, QueueVibeTuning.MISSING_ENERGY)
        assertEquals(4, QueueVibeTuning.MIN_TRACKS)
        assertEquals(0.25, CadenceTuning.AI_MAX_ENERGY_STEP)
        assertEquals(0.5, energyOf("unknown", emptyMap()))
        assertTrue(stepWithinBound(0.25))
        assertFalse(stepWithinBound(0.251))

        // Missing energy is 0.5; ties keep original index order.
        val m1 = testTrack("m1")
        val m2 = testTrack("m2")
        val e05 = testTrack("e05")
        val e08 = testTrack("e08")
        val tie = optimizeQueueByVibe(
            listOf(m1, m2, e05, e08),
            mapOf("e05" to 0.5, "e08" to 0.8),
            emptyList(),
            0.5,
        )
        assertEquals(listOf("m1", "m2", "e05", "e08"), tie.order.map { it.id })
        assertEquals(4, tie.order.map { it.id }.distinct().size)
        assertEquals(0.3, tie.largestStep)
        assertFalse(stepWithinBound(tie.largestStep))
        assertEquals(0, tie.pinnedKept)

        // Seed -> first step is included in the honest largestStep.
        val s1 = testTrack("s1")
        val s2 = testTrack("s2")
        val seedHeavy = optimizeQueueByVibe(
            listOf(s1, s2),
            mapOf("s1" to 0.2, "s2" to 0.1),
            emptyList(),
            0.9,
        )
        assertEquals(listOf("s1", "s2"), seedHeavy.order.map { it.id })
        assertEquals(0.7, seedHeavy.largestStep)
        assertFalse(stepWithinBound(seedHeavy.largestStep))

        // Pinned keeps exact slot, permutation holds, rounding is 3 decimals.
        val x = testTrack("x")
        val p = testTrack("p")
        val y = testTrack("y")
        val z = testTrack("z")
        val pinned = optimizeQueueByVibe(
            listOf(x, p, y, z),
            mapOf("x" to 0.1234, "p" to 0.5, "y" to 0.5, "z" to 0.5),
            listOf("p"),
            0.5,
        )
        assertEquals(listOf("y", "p", "z", "x"), pinned.order.map { it.id })
        assertEquals(setOf("x", "p", "y", "z"), pinned.order.map { it.id }.toSet())
        assertEquals("p", pinned.order[1].id)
        assertEquals(1, pinned.pinnedKept)
        assertEquals(0.377, pinned.largestStep)
        assertFalse(stepWithinBound(pinned.largestStep))

        // Auditor counterexample [0, 0.4, 0.8, 1] cannot hold bound: honest false.
        val ce = listOf(testTrack("c0"), testTrack("c4"), testTrack("c8"), testTrack("c10"))
        val counter = optimizeQueueByVibe(
            ce,
            mapOf("c0" to 0.0, "c4" to 0.4, "c8" to 0.8, "c10" to 1.0),
            emptyList(),
            0.0,
        )
        assertEquals(listOf("c0", "c4", "c8", "c10"), counter.order.map { it.id })
        assertEquals(0.4, counter.largestStep)
        assertFalse(stepWithinBound(counter.largestStep))

        val world = AudioWorld()
        val controller = world.controller
        val q = listOf(
            testTrack("cur", streamUrl = "https://cdn/cur"),
            testTrack("u1", streamUrl = "https://cdn/u1"),
            testTrack("u2", streamUrl = "https://cdn/u2"),
            testTrack("u3", streamUrl = "https://cdn/u3"),
            testTrack("u4", streamUrl = "https://cdn/u4"),
        )
        assertEquals(5, controller.playQueue(q, 0))
        val extra = testTrack("extra", streamUrl = "https://cdn/extra")
        assertTrue(controller.playNext(extra))
        world.mindbeat.featuresById["cur"] = 0.0
        world.mindbeat.featuresById["extra"] = 0.5
        world.mindbeat.featuresById["u1"] = 0.1
        world.mindbeat.featuresById["u2"] = 0.2
        world.mindbeat.featuresById["u3"] = 0.6
        world.mindbeat.featuresById["u4"] = 0.7
        world.engine.removedIndices.clear()
        val outcome = controller.optimizeQueueByVibe()
        assertEquals(5, outcome.count)
        assertEquals(0.5, outcome.largestStep)
        assertFalse(outcome.honest)
        assertEquals(
            listOf("cur", "extra", "u1", "u2", "u3", "u4"),
            world.engine.queue.map { it.id },
        )
        assertEquals("extra", world.engine.queue[1].id)
        assertEquals(listOf(5, 4, 3, 2, 1), world.engine.removedIndices)
        assertEquals(world.engine.queue.map { it.id }, controller.state.value.queue.map { it.id })

        val guardWorld = AudioWorld()
        val gc = guardWorld.controller
        val gq = (0..3).map { testTrack("g$it", streamUrl = "https://cdn/g$it") }
        assertEquals(4, gc.playQueue(gq, 0))
        // Only 3 upcoming (< 4) is a no-op.
        val guarded = gc.optimizeQueueByVibe()
        assertEquals(PlaybackController.VibeSortOutcome(0, 0.0, true), guarded)
        assertEquals(gq.map { it.id }, guardWorld.engine.queue.map { it.id })

        val failWorld = AudioWorld(setupFailures = 1)
        failWorld.engine.setQueue(q, 0)
        val failOutcome = failWorld.controller.optimizeQueueByVibe()
        assertEquals(PlaybackController.VibeSortOutcome(0, 0.0, true), failOutcome)
        assertTrue(failWorld.engine.removedIndices.isEmpty())
    }

    @Test
    fun `D16 remote controls headless idempotent persisted prefs duck and active change`() = runBlocking {
        val world = AudioWorld()
        world.kv.setRaw(CROSSFADE_KEY, "6")
        world.rateStore.setRaw(PlaybackRateTuning.KEY, "1.25")
        val q = listOf(
            testTrack("r1", streamUrl = "https://cdn/r1"),
            testTrack("r2", streamUrl = "https://cdn/r2"),
        )
        world.engine.setQueue(q, 0)
        val service = world.service
        assertEquals(0, service.headlessInitCalls)

        service.onRemotePlay()
        assertEquals(1, service.headlessInitCalls)
        assertEquals(6, world.crossfade.seconds)
        assertEquals(1.25, world.rate.currentRate)
        assertEquals(1.25, world.engine.rate)
        assertTrue(world.engine.isPlaying)
        assertEquals(1, world.engine.playCalls)

        service.initHeadless()
        service.onRemotePlay()
        assertEquals(1, service.headlessInitCalls)

        service.onRemotePause()
        assertFalse(world.engine.isPlaying)
        assertEquals(1, world.engine.pauseCalls)

        world.mindbeat.pendingSkipCount = 0
        service.onRemoteNext()
        assertEquals(1, world.mindbeat.pendingSkipCount)
        assertEquals(1, world.engine.skipNextCalls)
        assertEquals(1, world.engine.activeIndex)
        service.onRemotePrevious()
        assertEquals(1, world.engine.skipPreviousCalls)
        assertEquals(0, world.engine.activeIndex)

        world.engine.seekCalls.clear()
        service.onRemoteSeek(1_234L)
        assertEquals(listOf(1_234L), world.engine.seekCalls)
        assertEquals(1_234L, world.engine.positionMs)

        val pauseBefore = world.engine.pauseCalls
        service.onRemoteDuck(false)
        assertEquals(pauseBefore, world.engine.pauseCalls)
        service.onRemoteDuck(true)
        assertEquals(pauseBefore + 1, world.engine.pauseCalls)
        assertFalse(world.engine.isPlaying)

        service.onPlaybackActiveTrackChanged()
        assertEquals(1, world.surface.resets)
        assertTrue(world.bus.ownsFade(FadeOwner.CROSSFADE).not())

        val floatWorld = AudioWorld()
        floatWorld.kv.setRaw(CROSSFADE_KEY, " \"8.0\" ")
        floatWorld.engine.setQueue(q, 0)
        floatWorld.service.onRemotePlay()
        assertEquals(8, floatWorld.crossfade.seconds)
    }

    @Test
    fun `D17 tick instrumentation ratios cap crossfade feed prewarm and heartbeat`() = runBlocking {
        val world = AudioWorld(appStateInitial = "background")
        val dsp = GainLimiterCore()
        world.replayGainDsp = dsp
        world.rateStore.setRaw(PlaybackRateTuning.KEY, "1.25")
        world.prewarm.resetPrewarmForTests()
        world.prewarm.setPrewarmResolver { t -> PrewarmResult("https://pre/${t.id}", t) }
        val t1 = testTrack("t1", streamUrl = "https://cdn/t1")
        val t2 = testTrack("t2", streamUrl = "https://cdn/t2", recommended = true)
        val t3 = testTrack("t3", streamUrl = "https://cdn/t3")
        world.engine.setQueue(listOf(t1, t2, t3), 0)
        world.mindbeat.energyById["t1"] = 0.9
        world.mindbeat.loudnessById["t1"] = -18.0
        world.mindbeat.energyById["t2"] = 0.2
        world.mindbeat.loudnessById["t2"] = -10.0
        world.crossfade.setSeconds(4)
        val service = world.service

        service.onTick(97_000L, 100_000L)
        assertEquals(1, service.headlessInitCalls)
        assertEquals(1.25, world.engine.rate)
        assertEquals(0.9, world.smartVolume.lastEnergy)
        assertEquals(Math.pow(10.0, 4.0 / 20.0), dsp.replayGainFactor)
        assertEquals(listOf(false to "jump"), world.mindbeat.finishedTracks)
        assertEquals(t1 to "user_queue", world.mindbeat.startedTracks.last())
        assertEquals(listOf(97_000L), world.mindbeat.heartbeats)
        assertEquals(listOf(Triple(97_000L, 100_000L, 4)), world.surface.advances)
        // #174: a dual-deck surface owns the equal-power ramp; the bus keeps
        // only the base product so the cosine fade is never stacked twice.
        assertFalse(world.bus.ownsFade(FadeOwner.CROSSFADE))
        assertTrue(world.prewarm.prewarmSize() > 0)
        assertTrue(world.imagePrewarmed.isNotEmpty())
        assertEquals(listOf(0.97), service.radioListenRatiosSnapshot())
        assertEquals(0, service.radioServedCountSnapshot())

        // Same active id: no duplicate transition instrumentation, ratio added.
        service.onTick(100_000L, 100_000L)
        assertEquals(1, world.mindbeat.startedTracks.size)
        assertEquals(1, world.mindbeat.finishedTracks.size)
        assertEquals(listOf(0.97, 1.0), service.radioListenRatiosSnapshot())
        // Ratio boundary: 1.05 is not < 1.05 and duration 0 adds nothing.
        service.onTick(105_000L, 100_000L)
        service.onTick(1_000L, 0L)
        assertEquals(listOf(0.97, 1.0), service.radioListenRatiosSnapshot())

        // New recommended row instruments as radio and increments served once.
        world.engine.activeIndex = 1
        service.onTick(10_000L, 100_000L)
        assertEquals(2, world.mindbeat.startedTracks.size)
        assertEquals(t2 to "radio", world.mindbeat.startedTracks.last())
        assertEquals(2, world.mindbeat.finishedTracks.size)
        assertEquals(0.2, world.smartVolume.lastEnergy)
        assertEquals(1, service.radioServedCountSnapshot())
        service.onTick(20_000L, 100_000L)
        assertEquals(1, service.radioServedCountSnapshot())

        // Listen ratio list is capped at 400 entries, FIFO eviction.
        val capWorld = AudioWorld(appStateInitial = "background")
        capWorld.engine.setQueue(listOf(t1), 0)
        val capService = capWorld.service
        for (i in 1..405) {
            capService.onTick(i * 1_000L, 1_000_000L)
        }
        val ratios = capService.radioListenRatiosSnapshot()
        assertEquals(400, ratios.size)
        assertEquals(0.006, ratios.first(), 1e-12)
        assertEquals(0.405, ratios.last(), 1e-12)
    }

    @Test
    fun `D18 stale url recovery single flight sources same track and skip fallback`() = runBlocking {
        val world = AudioWorld()
        val saavn = testTrack("s1", streamUrl = "https://old/s1")
        world.engine.setQueue(listOf(saavn), 0)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        world.resolver.recoverSaavnImpl = { gate.await(); "https://fresh/s1" }
        val service = world.service

        val first = launch(Dispatchers.Unconfined) { service.onPlaybackError() }
        yield()
        service.onPlaybackError()
        assertEquals(1, world.resolver.recoverSaavnCalls.size)
        assertTrue(world.engine.replacedCalls.isEmpty())
        gate.complete(Unit)
        first.join()
        val replaced = world.engine.replacedCalls.single()
        assertEquals("s1", replaced.first.id)
        assertEquals("https://fresh/s1", replaced.first.streamUrl)
        assertNull(replaced.first.localUri)
        assertEquals("https://fresh/s1", replaced.second)
        assertEquals("https://fresh/s1", world.engine.getActiveTrack()?.streamUrl)
        assertTrue(world.engine.isPlaying)
        assertEquals(0, world.engine.skipNextCalls)

        // Guard reset in finally: a later error recovers again.
        world.engine.replacedCalls.clear()
        world.resolver.recoverSaavnImpl = { "https://fresh/s1-again" }
        service.onPlaybackError()
        assertEquals(2, world.resolver.recoverSaavnCalls.size)
        assertEquals("https://fresh/s1-again", world.engine.replacedCalls.single().second)

        // YouTube recovery invalidates cache first via resolver.
        val ytWorld = AudioWorld()
        val yt = testTrack("y1", source = TrackSource.YOUTUBE, streamUrl = "https://old/y1")
        ytWorld.engine.setQueue(listOf(yt), 0)
        ytWorld.resolver.youtubeImpl = { "https://fresh/y1" }
        ytWorld.service.onPlaybackError()
        assertEquals(1, ytWorld.resolver.recoverYoutubeCalls.size)
        assertEquals(1, ytWorld.resolver.invalidateCalls)
        assertEquals("https://fresh/y1", ytWorld.engine.replacedCalls.single().second)
        assertEquals("y1", ytWorld.engine.replacedCalls.single().first.id)
        assertNull(ytWorld.engine.replacedCalls.single().first.localUri)
        assertTrue(ytWorld.engine.isPlaying)

        // Dead URL or throwing recovery skips; replace failure also skips.
        val dead = AudioWorld()
        dead.engine.setQueue(listOf(testTrack("d1", streamUrl = "https://old/d1"), testTrack("d2", streamUrl = "https://old/d2")), 0)
        dead.resolver.recoverSaavnImpl = { null }
        dead.service.onPlaybackError()
        assertEquals(1, dead.resolver.recoverSaavnCalls.size)
        assertEquals(1, dead.engine.skipNextCalls)
        assertEquals(1, dead.engine.activeIndex)
        dead.resolver.recoverSaavnImpl = { throw RuntimeException("boom") }
        dead.service.onPlaybackError()
        assertEquals(2, dead.resolver.recoverSaavnCalls.size)
        assertEquals(2, dead.engine.skipNextCalls)
        assertTrue(dead.engine.replacedCalls.isEmpty())

        val replaceFail = AudioWorld()
        replaceFail.engine.setQueue(listOf(testTrack("rf1", streamUrl = "https://old/rf1"), testTrack("rf2", streamUrl = "https://old/rf2")), 0)
        replaceFail.resolver.recoverSaavnImpl = { "https://fresh/rf1" }
        replaceFail.engine.replaceResult = false
        replaceFail.service.onPlaybackError()
        assertEquals(1, replaceFail.engine.replacedCalls.size)
        assertEquals(1, replaceFail.engine.skipNextCalls)
        assertEquals(1, replaceFail.engine.activeIndex)
        assertFalse(replaceFail.engine.isPlaying)

        // iTunes rows are skipped without recovery or skipping.
        val itunes = AudioWorld()
        itunes.engine.setQueue(listOf(testTrack("it1", source = TrackSource.ITUNES, streamUrl = "https://old/it1")), 0)
        itunes.service.onPlaybackError()
        assertTrue(itunes.resolver.recoverSaavnCalls.isEmpty())
        assertTrue(itunes.resolver.recoverYoutubeCalls.isEmpty())
        assertTrue(itunes.engine.replacedCalls.isEmpty())
        assertEquals(0, itunes.engine.skipNextCalls)
        assertEquals(0, itunes.engine.activeIndex)
    }

    @Test
    fun `D19 queue ended seed station ended radio fallback dedup add play autoplay and guard`() = runBlocking {
        val world = AudioWorld(appStateInitial = "background")
        val seed = testTrack("seed", streamUrl = "https://cdn/seed")
        val rec = testTrack("rec", streamUrl = "https://cdn/rec", recommended = true)
        val ytTail = testTrack("ytTail", source = TrackSource.YOUTUBE)
        world.engine.setQueue(listOf(seed, rec, ytTail), 1)
        val fresh1 = testTrack("fresh1", streamUrl = "https://cdn/fresh1")
        val duplicate = testTrack("seed", streamUrl = "https://cdn/dup")
        val fresh2 = testTrack("fresh2", source = TrackSource.YOUTUBE)
        val freshFail = testTrack("freshFail")
        world.mindbeat.radioTracks = listOf(fresh1, duplicate, fresh2, freshFail)
        world.resolver.youtubeImpl = { t -> if (t.id == "fresh2") "https://yt/fresh2" else null }
        val service = world.service

        // Build a live radio session: recommended track served and listened.
        service.onTick(50_000L, 100_000L)
        service.onTick(100_000L, 100_000L)
        assertEquals(1, service.radioServedCountSnapshot())
        assertEquals(listOf(0.5, 1.0), service.radioListenRatiosSnapshot())

        service.onQueueEnded()
        assertTrue(world.surface.resets >= 1)
        assertEquals(seed.id to 10, world.mindbeat.radioCalls.single().let { it.first.id to it.second })
        assertEquals(1, world.mindbeat.stationEndedCalls.size)
        assertEquals(1, world.mindbeat.stationEndedCalls.single().first)
        assertEquals(0.75, world.mindbeat.stationEndedCalls.single().second, 1e-12)
        assertEquals(0, service.radioServedCountSnapshot())
        assertTrue(service.radioListenRatiosSnapshot().isEmpty())
        val added = world.engine.queue.takeLast(2)
        assertEquals(listOf("fresh1", "fresh2"), added.map { it.id })
        assertTrue(added.all { it.isRecommended })
        assertEquals("https://yt/fresh2", added[1].streamUrl)
        assertEquals(listOf("seed", "rec", "ytTail", "fresh1", "fresh2"), world.engine.queue.map { it.id })
        assertTrue(world.engine.isPlaying)
        assertEquals(1, world.engine.playCalls)

        // Radio throws/empty => legacy fallback, still dedup + recommended + play.
        val legacy = testTrack("legacy1", streamUrl = "https://cdn/legacy1")
        world.mindbeat.radioTracks = emptyList()
        world.mindbeat.radioThrows = RuntimeException("radio down")
        world.mindbeat.legacyTracks = listOf(legacy)
        service.onQueueEnded()
        assertEquals(2, world.mindbeat.radioCalls.size)
        assertEquals(1, world.mindbeat.legacyCalls.size)
        assertEquals("seed", world.mindbeat.legacyCalls.single().first.id)
        assertEquals(10, world.mindbeat.legacyCalls.single().second)
        val legacyRow = world.engine.queue.last()
        assertEquals("legacy1", legacyRow.id)
        assertTrue(legacyRow.isRecommended)
        assertTrue(world.engine.isPlaying)

        // Overlapping queue-end while extending is ignored, radio runs once.
        val gateWorld = AudioWorld(appStateInitial = "background")
        gateWorld.engine.setQueue(listOf(testTrack("gseed", streamUrl = "https://cdn/gseed")), 0)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        gateWorld.mindbeat.radioGate = gate
        gateWorld.mindbeat.radioTracks = listOf(testTrack("gonext", streamUrl = "https://cdn/gonext"))
        val gateService = gateWorld.service
        val job = launch(Dispatchers.Unconfined) { gateService.onQueueEnded() }
        yield()
        gateService.onQueueEnded()
        assertEquals(1, gateWorld.mindbeat.radioCalls.size)
        assertTrue(gateWorld.engine.queue.map { it.id } == listOf("gseed"))
        gate.complete(Unit)
        job.join()
        assertEquals(1, gateWorld.mindbeat.radioCalls.size)
        assertEquals(listOf("gseed", "gonext"), gateWorld.engine.queue.map { it.id })
        assertTrue(gateWorld.engine.isPlaying)

        // Autoplay OFF: no radio, no play.
        val offWorld = AudioWorld()
        offWorld.library.setAutoplay(false)
        offWorld.engine.setQueue(listOf(testTrack("offseed", streamUrl = "https://cdn/offseed")), 0)
        offWorld.service.onQueueEnded()
        assertTrue(offWorld.mindbeat.radioCalls.isEmpty())
        assertTrue(offWorld.mindbeat.legacyCalls.isEmpty())
        assertEquals(1, offWorld.engine.queue.size)
        assertFalse(offWorld.engine.isPlaying)
        assertEquals(0, offWorld.engine.playCalls)

        // Seed fallback: no non-rec SAAVN row => literally last queue row, even recommended.
        val fbWorld = AudioWorld()
        val fbLast = testTrack("fbLast", recommended = true)
        fbWorld.engine.setQueue(listOf(testTrack("fbYt", source = TrackSource.YOUTUBE), fbLast), 0)
        fbWorld.service.onQueueEnded()
        assertEquals("fbLast", fbWorld.mindbeat.radioCalls.single().first.id)
        assertEquals(10, fbWorld.mindbeat.radioCalls.single().second)
        assertEquals("fbLast", fbWorld.mindbeat.legacyCalls.single().first.id)
        assertTrue(fbWorld.engine.queue.size == 2)
        assertEquals(0, fbWorld.engine.playCalls)

        // Offline/double failure: silent stop, extending guard resets for retry.
        val offline = AudioWorld(appStateInitial = "background")
        offline.engine.setQueue(listOf(testTrack("offseed", streamUrl = "https://cdn/offseed")), 0)
        offline.mindbeat.radioThrows = RuntimeException("offline")
        offline.mindbeat.legacyThrows = RuntimeException("offline")
        offline.service.onQueueEnded()
        assertEquals(1, offline.mindbeat.radioCalls.size)
        assertEquals(1, offline.mindbeat.legacyCalls.size)
        assertEquals(listOf("offseed"), offline.engine.queue.map { it.id })
        assertFalse(offline.engine.isPlaying)
        assertEquals(0, offline.engine.playCalls)
        offline.mindbeat.radioThrows = null
        offline.mindbeat.legacyThrows = null
        offline.mindbeat.legacyTracks = listOf(testTrack("recovered", streamUrl = "https://cdn/recovered"))
        offline.service.onQueueEnded()
        assertEquals(2, offline.mindbeat.radioCalls.size)
        assertEquals(listOf("offseed", "recovered"), offline.engine.queue.map { it.id })
        assertTrue(offline.engine.isPlaying)
    }
}
