package com.tsf.music.core.audio

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.max

fun testTrack(
    id: String,
    source: TrackSource = TrackSource.SAAVN,
    artist: String = "Artist $id",
    album: String? = null,
    artwork: String = "https://art/$id.jpg",
    duration: Double = 180.0,
    localUri: String? = null,
    streamUrl: String? = null,
    encryptedUrl: String? = null,
    previewUrl: String? = null,
    saavnId: String? = null,
    recommended: Boolean = false,
): Track = Track(
    id = id,
    title = "Title $id",
    artist = artist,
    artwork = artwork,
    duration = duration,
    source = source,
    album = album,
    localUri = localUri,
    streamUrl = streamUrl,
    encryptedUrl = encryptedUrl,
    previewUrl = previewUrl,
    saavnId = saavnId,
    isRecommended = recommended,
)

class FakePlaybackEngine : PlaybackEngine {
    private val _state = MutableStateFlow(EngineState())
    override val state: StateFlow<EngineState> = _state

    val queue = mutableListOf<Track>()
    var activeIndex: Int = -1
    var isPlaying: Boolean = false
    var positionMs: Long = 0L
    var durationMs: Long = 0L
    var repeatMode: RepeatMode = RepeatMode.OFF
    var rate: Double = 1.0
    var volume: Double = 1.0
    val rateWrites = mutableListOf<Double>()

    var setupFailuresRemaining: Int = 0
    var setupThrow: Throwable? = null
    var setupGate: CompletableDeferred<Unit>? = null
    var setupCalls: Int = 0
    var playCalls: Int = 0
    var pauseCalls: Int = 0
    var skipNextCalls: Int = 0
    var skipPreviousCalls: Int = 0
    var seekCalls = mutableListOf<Long>()
    var setQueueCalls: Int = 0
    var setQueueResultOverride: Int? = null
    var setQueueThrow: Throwable? = null
    var dropIds: Set<String> = emptySet()
    var addToQueueFailIds: MutableSet<String> = mutableSetOf()
    var addToQueueResultOverride: Boolean? = null
    val addCalls = mutableListOf<Pair<Track, Int>>()
    val removedIndices = mutableListOf<Int>()
    val replacedCalls = mutableListOf<Pair<Track, String>>()
    var replaceResult: Boolean = true
    var lastSetQueueQueue: List<Track> = emptyList()
    var lastSetQueueStart: Int = -1

    private fun sync() {
        _state.value = EngineState(
            queue = queue.toList(),
            activeIndex = activeIndex,
            activeId = queue.getOrNull(activeIndex)?.id,
            isPlaying = isPlaying,
            positionMs = positionMs,
            durationMs = durationMs,
            repeatMode = repeatMode,
            rate = rate,
            volume = volume,
        )
    }

    override suspend fun setup(): Result<Unit> {
        setupCalls += 1
        setupGate?.await()
        setupThrow?.let { return Result.failure(it) }
        if (setupFailuresRemaining > 0) {
            setupFailuresRemaining -= 1
            return Result.failure(RuntimeException("setup failure"))
        }
        return Result.success(Unit)
    }

    override suspend fun setQueue(queue: List<Track>, startIndex: Int, startPositionMs: Long): Int {
        setQueueCalls += 1
        setQueueThrow?.let { throw it }
        lastSetQueueQueue = queue.toList()
        lastSetQueueStart = startIndex
        setQueueResultOverride?.let { return it }
        val filtered = queue.filterNot { it.id in dropIds }
        this.queue.clear()
        this.queue.addAll(filtered)
        val wantedId = queue.getOrNull(startIndex)?.id
        val wantedAfterDrop = if (wantedId != null) filtered.indexOfFirst { it.id == wantedId } else -1
        activeIndex = when {
            filtered.isEmpty() -> -1
            wantedAfterDrop >= 0 -> wantedAfterDrop
            else -> minOf(max(0, startIndex), filtered.lastIndex)
        }
        positionMs = startPositionMs
        isPlaying = false
        sync()
        return filtered.size
    }

    override suspend fun addToQueue(track: Track, index: Int): Boolean {
        addCalls.add(track to index)
        if (track.id in addToQueueFailIds) return false
        addToQueueResultOverride?.let { return it }
        val insertAt = if (index < 0 || index >= queue.size) queue.size else index
        queue.add(insertAt, track)
        if (activeIndex == -1) activeIndex = 0
        sync()
        return true
    }

    override suspend fun removeAt(index: Int): Boolean {
        if (index !in queue.indices) return false
        removedIndices.add(index)
        queue.removeAt(index)
        if (queue.isEmpty()) {
            activeIndex = -1
            isPlaying = false
            positionMs = 0L
            durationMs = 0L
        } else if (index < activeIndex) {
            activeIndex -= 1
        } else if (index == activeIndex) {
            activeIndex = minOf(activeIndex, queue.lastIndex)
        }
        sync()
        return true
    }

    override suspend fun getQueue(): List<Track> = queue.toList()
    override suspend fun getActiveIndex(): Int? = activeIndex.takeIf { it in queue.indices }
    override suspend fun getActiveTrack(): Track? = queue.getOrNull(activeIndex)
    override suspend fun getPositionMs(): Long = positionMs
    override suspend fun getDurationMs(): Long = durationMs

    override suspend fun play() {
        playCalls += 1
        isPlaying = true
        sync()
    }

    override suspend fun pause() {
        pauseCalls += 1
        isPlaying = false
        sync()
    }

    override suspend fun skipToNext() {
        skipNextCalls += 1
        if (activeIndex + 1 < queue.size) {
            activeIndex += 1
            positionMs = 0L
        }
        sync()
    }

    override suspend fun skipToPrevious() {
        skipPreviousCalls += 1
        if (activeIndex > 0) {
            activeIndex -= 1
            positionMs = 0L
        }
        sync()
    }

    override suspend fun seekTo(positionMs: Long) {
        seekCalls.add(positionMs)
        this.positionMs = positionMs
        sync()
    }

    override suspend fun setRate(rate: Double) {
        rateWrites.add(rate)
        this.rate = rate
        sync()
    }

    override suspend fun setVolume(volume: Double) {
        this.volume = volume
        sync()
    }

    override suspend fun setRepeatMode(mode: RepeatMode) {
        repeatMode = mode
        sync()
    }

    override suspend fun replaceCurrentAndPlay(track: Track, url: String): Boolean {
        replacedCalls.add(track to url)
        if (!replaceResult) return false
        if (activeIndex in queue.indices) {
            queue[activeIndex] = track.copy(streamUrl = url)
        } else {
            queue.add(track.copy(streamUrl = url))
            activeIndex = queue.lastIndex
        }
        isPlaying = true
        sync()
        return true
    }
}

class FakeStreamResolver : PlaybackStreamResolver {
    var syncImpl: suspend (Track) -> String? = { null }
    var freshImpl: suspend (Track) -> String? = { null }
    var rescueImpl: suspend (Track) -> Track? = { null }
    var youtubeImpl: suspend (Track) -> String? = { null }
    var recoverSaavnImpl: suspend (Track) -> String? = { freshImpl(it) }
    var recoverYoutubeImpl: suspend (Track) -> String? = {
        invalidateYoutubeCache()
        youtubeImpl(it)
    }

    val syncCalls = mutableListOf<Track>()
    val freshCalls = mutableListOf<Track>()
    val rescueCalls = mutableListOf<Track>()
    val youtubeCalls = mutableListOf<Track>()
    val recoverYoutubeCalls = mutableListOf<Track>()
    val recoverSaavnCalls = mutableListOf<Track>()
    var invalidateCalls: Int = 0

    override suspend fun resolveSync(track: Track): String? {
        syncCalls.add(track)
        return syncImpl(track)
    }

    override suspend fun rescueSaavn(track: Track): Track? {
        rescueCalls.add(track)
        return rescueImpl(track)
    }

    override suspend fun resolveFresh(track: Track): String? {
        freshCalls.add(track)
        return freshImpl(track)
    }

    override suspend fun resolveYoutube(track: Track): String? {
        youtubeCalls.add(track)
        return youtubeImpl(track)
    }

    override fun invalidateYoutubeCache() {
        invalidateCalls += 1
    }

    override suspend fun recoverYoutube(track: Track): String? {
        recoverYoutubeCalls.add(track)
        return recoverYoutubeImpl(track)
    }

    override suspend fun recoverSaavn(track: Track): String? {
        recoverSaavnCalls.add(track)
        return recoverSaavnImpl(track)
    }
}

data class SavedSession(
    val vibe: String,
    val seedIds: List<String>,
    val startedAt: Long,
    val endedAt: Long,
)

class FakeMindbeat : PlaybackMindbeat {
    val events = mutableListOf<String>()
    val seeks = mutableListOf<Pair<Long, Long>>()
    val savedSessions = mutableListOf<SavedSession>()
    val startedTracks = mutableListOf<Pair<Track, String>>()
    val finishedTracks = mutableListOf<Pair<Boolean, String>>()
    val queueAddedTracks = mutableListOf<Pair<Track, String>>()
    val queueRemovedTracks = mutableListOf<Pair<String, Boolean>>()
    val likedTracks = mutableListOf<Pair<Track, String>>()
    val unlikedTracks = mutableListOf<Track>()
    val heartbeats = mutableListOf<Long>()
    val stationEndedCalls = mutableListOf<Pair<Int, Double>>()

    var pendingSkipCount: Int = 0
    var initCalls: Int = 0
    var warmCalls: Int = 0
    var appActiveCalls: Int = 0
    var appBackgroundCalls: Int = 0
    var radioTracks: List<Track> = emptyList()
    var legacyTracks: List<Track> = emptyList()
    var radioThrows: Throwable? = null
    var legacyThrows: Throwable? = null
    var radioGate: CompletableDeferred<Unit>? = null
    val radioCalls = mutableListOf<Pair<Track, Int>>()
    val legacyCalls = mutableListOf<Pair<Track, Int>>()
    var shuffleRecsImpl: suspend (List<Track>, Track?) -> List<Track> = { _, _ -> emptyList() }
    var recommendationsImpl: suspend (List<Track>, Int) -> List<Track> = { _, _ -> emptyList() }
    val shuffleRecsCalls = mutableListOf<Pair<List<Track>, Track?>>()
    val recommendationsCalls = mutableListOf<Pair<List<Track>, Int>>()

    val energyById = mutableMapOf<String, Double>()
    val loudnessById = mutableMapOf<String, Double?>()
    val featuresById = mutableMapOf<String, Double>()
    var defaultEnergy: Double? = null
    var defaultLoudness: Double? = null
    var defaultFeatures: Double = 0.5
    var vibe: String = "WARMUP"

    override suspend fun init() {
        initCalls += 1
        events.add("init")
    }

    override suspend fun warmHeavyTables() {
        warmCalls += 1
        events.add("warm")
    }

    override suspend fun appActive() {
        appActiveCalls += 1
        events.add("appActive")
    }

    override suspend fun appBackground() {
        appBackgroundCalls += 1
        events.add("appBackground")
    }

    override suspend fun trackStarted(track: Track, surface: String) {
        startedTracks.add(track to surface)
        events.add("trackStarted:${track.id}:$surface")
    }

    override suspend fun trackFinished(skip: Boolean, cause: String) {
        finishedTracks.add(skip to cause)
        events.add("trackFinished:$skip:$cause")
    }

    override fun markPendingSkip() {
        pendingSkipCount += 1
        events.add("markPendingSkip")
    }

    override suspend fun seek(fromMs: Long, toMs: Long) {
        seeks.add(fromMs to toMs)
        events.add("seek:$fromMs:$toMs")
    }

    override suspend fun liked(track: Track, surface: String) {
        likedTracks.add(track to surface)
        events.add("liked:${track.id}:$surface")
    }

    override suspend fun unliked(track: Track) {
        unlikedTracks.add(track)
        events.add("unliked:${track.id}")
    }

    override suspend fun queueAdded(track: Track, surface: String) {
        queueAddedTracks.add(track to surface)
        events.add("queueAdded:${track.id}:$surface")
    }

    override suspend fun queueRemoved(trackId: String, wasRecommended: Boolean) {
        queueRemovedTracks.add(trackId to wasRecommended)
        events.add("queueRemoved:$trackId:$wasRecommended")
    }

    override suspend fun heartbeat(positionMs: Long) {
        heartbeats.add(positionMs)
        events.add("heartbeat:$positionMs")
    }

    override suspend fun bakedEnergy(track: Track): Double? = energyById[track.id] ?: defaultEnergy
    override suspend fun bakedLoudness(track: Track): Double? =
        if (loudnessById.containsKey(track.id)) loudnessById[track.id] else defaultLoudness

    override suspend fun featuresEnergy(track: Track): Double =
        featuresById[track.id] ?: defaultFeatures

    override suspend fun shuffleRecs(upcoming: List<Track>, healFrom: Track?): List<Track> {
        shuffleRecsCalls.add(upcoming to healFrom)
        events.add("shuffleRecs:${upcoming.map { it.id }}:${healFrom?.id}")
        return shuffleRecsImpl(upcoming, healFrom)
    }

    override suspend fun recommendations(seeds: List<Track>, limit: Int): List<Track> {
        recommendationsCalls.add(seeds to limit)
        events.add("recommendations:${seeds.map { it.id }}:$limit")
        return recommendationsImpl(seeds, limit)
    }

    override suspend fun radio(seed: Track, count: Int): List<Track> {
        radioCalls.add(seed to count)
        events.add("radio:${seed.id}:$count")
        radioGate?.await()
        radioThrows?.let { throw it }
        return radioTracks
    }

    override suspend fun legacyRadio(seed: Track, count: Int): List<Track> {
        legacyCalls.add(seed to count)
        events.add("legacyRadio:${seed.id}:$count")
        legacyThrows?.let { throw it }
        return legacyTracks
    }

    override suspend fun stationEnded(count: Int, avgRatio: Double) {
        stationEndedCalls.add(count to avgRatio)
        events.add("stationEnded:$count:$avgRatio")
    }

    override suspend fun sessionVibe(): String = vibe

    override suspend fun saveSession(vibe: String, seedIds: List<String>, startedAt: Long, endedAt: Long) {
        savedSessions.add(SavedSession(vibe, seedIds, startedAt, endedAt))
        events.add("saveSession:$vibe:${seedIds.joinToString(",")}:$startedAt:$endedAt")
    }
}

class ManualTimers {
    private var nextId = 1
    val pending = LinkedHashMap<Int, () -> Unit>()
    val setDelays = mutableListOf<Long>()
    val cleared = mutableListOf<Int>()

    fun setTimer(fn: () -> Unit, ms: Long): Any {
        setDelays.add(ms)
        val id = nextId++
        pending[id] = fn
        return id
    }

    fun clearTimer(handle: Any) {
        val id = handle as Int
        cleared.add(id)
        pending.remove(id)
    }

    fun fireNext() {
        val entry = pending.entries.firstOrNull() ?: return
        pending.remove(entry.key)
        entry.value()
    }

    fun fireAll() {
        val fns = pending.values.toList()
        pending.clear()
        fns.forEach { it() }
    }
}

class FakeRangeFetcher : RangeFetcher {
    val calls = mutableListOf<Pair<String, Int>>()
    override suspend fun fetch(url: String, bytes: Int) {
        calls.add(url to bytes)
    }
}

class FakeCrossfadeSurface : CrossfadeSurface {
    val advances = mutableListOf<Triple<Long, Long, Int>>()
    var resets: Int = 0
    override fun advanceCrossfade(positionMs: Long, durationMs: Long, fadeSeconds: Int) {
        advances.add(Triple(positionMs, durationMs, fadeSeconds))
    }

    override fun resetCrossfade() {
        resets += 1
    }
}

class AudioWorld(
    setupFailures: Int = 0,
    appStateInitial: String = "active",
    apiLevel: Int = 34,
    networkKind: NetworkKind = NetworkKind.WIFI,
    dataSaver: Boolean = false,
) {
    var appState: String = appStateInitial
    var clock: Long = 1_000_000L
    var networkKind: NetworkKind = networkKind
    var dataSaver: Boolean = dataSaver
    val toasts = mutableListOf<String>()
    val waits = mutableListOf<Long>()
    var notificationRequests: Int = 0

    val engine = FakePlaybackEngine().apply { setupFailuresRemaining = setupFailures }
    val resolver = FakeStreamResolver()
    val rangeFetcher = FakeRangeFetcher()
    val prewarmScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val prewarmDefaultResolver = PrewarmResolver { null }
    val prewarm = PrewarmManager(
        defaultResolver = prewarmDefaultResolver,
        dataSaverActive = { dataSaver },
        networkKind = { this.networkKind },
        now = { clock },
        rangeFetcher = rangeFetcher,
        scope = prewarmScope,
    )
    val networkState = NetworkKindState(now = { clock }).apply { setForTests(networkKind) }
    val imagePrewarmed = mutableListOf<String>()
    val imagePrewarmScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val imagePrewarm = ImagePrewarmManager(
        dataSaverActive = { dataSaver },
        networkState = networkState,
        prefetcher = ImagePrefetcher { uri ->
            imagePrewarmed.add(uri)
            true
        },
        now = { clock },
        scope = imagePrewarmScope,
    )
    val downloadIndex = MemoryDownloadIndex()
    val builder = PlayableBuilder(resolver, prewarm, downloadIndex, 4, { clock })
    val library = MemoryPlaybackLibraryStore({ clock })
    val mindbeat = FakeMindbeat()
    val kv = MemoryRawKeyValueStore()
    val queueKv = MemoryRawKeyValueStore()
    val queueDeps: QueuePersistenceDeps = object : QueuePersistenceDeps {
        override suspend fun getRaw(key: String): String? = queueKv.getRaw(key)
        override suspend fun setRaw(key: String, value: String) {
            queueKv.setRaw(key, value)
        }

        override fun now(): Long = clock
    }
    val timers = ManualTimers()
    val saverScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val queueSaver = QueueSaver(
        deps = queueDeps,
        scope = saverScope,
        setTimer = { fn, ms -> timers.setTimer(fn, ms) },
        clearTimer = { handle -> timers.clearTimer(handle) },
    )
    val volumeWrites = mutableListOf<Double>()
    val bus = VolumeBus { volumeWrites.add(it) }
    val smartVolume = SmartVolumeController(bus, getPersisted = { null }, persist = {})
    val crossfadePersisted = mutableListOf<Int>()
    val crossfade = CrossfadeEngine(bus, persist = { crossfadePersisted.add(it) })
    val rateStore = MemoryRawKeyValueStore()
    val rate = PlaybackRateController(rateStore, applyRate = { engine.setRate(it) })
    val platform = ControllerPlatform(
        apiLevel = apiLevel,
        requestNotificationPermission = { notificationRequests += 1 },
        toast = { toasts.add(it) },
        waitMs = { waits.add(it) },
    )
    var replayGainDsp: ReplayGainDsp? = null

    val surface = FakeCrossfadeSurface()

    val controller: PlaybackController by lazy {
        PlaybackController(
            engine = engine,
            builder = builder,
            prewarm = prewarm,
            imagePrewarm = imagePrewarm,
            library = library,
            mindbeat = mindbeat,
            queueSaver = queueSaver,
            queueDeps = queueDeps,
            bus = bus,
            smartVolume = smartVolume,
            crossfade = crossfade,
            rate = rate,
            replayGainDsp = replayGainDsp,
            appState = { appState },
            platform = platform,
            now = { clock },
            scope = null,
        )
    }

    val service: PlaybackServiceLogic by lazy {
        PlaybackServiceLogic(
            engine = engine,
            builder = builder,
            resolver = resolver,
            prewarm = prewarm,
            imagePrewarm = imagePrewarm,
            smartVolume = smartVolume,
            bus = bus,
            crossfade = crossfade,
            rate = rate,
            mindbeat = mindbeat,
            library = library,
            kv = kv,
            replayGainDsp = replayGainDsp,
            crossfadeSurface = surface,
            appState = { appState },
        )
    }
}
