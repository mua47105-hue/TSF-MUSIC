package com.tsf.music.core.audio

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.tsf.music.core.model.Track
import com.tsf.music.core.network.PerfMarks
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.max
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Callback seam between the dual-ExoPlayer engine and the background
 * service / controller. All callbacks land on the application looper.
 */
interface Media3EngineEvents {
    fun onPlaybackError(error: PlaybackException)
    fun onQueueEnded()
    fun onActiveTrackChanged(track: Track?)
    fun onProgress(positionMs: Long, durationMs: Long)
}

private class DspRenderersFactory(
    context: Context,
    private val gain: ReplayGainAudioProcessor,
    private val tap: FftTapAudioProcessor,
) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        val processors = arrayOf<AudioProcessor>(gain, tap)
        return DefaultAudioSink.Builder(context)
            .setAudioProcessors(processors)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .build()
    }
}

/**
 * Production Media3 engine (D21/D26/D28): two ExoPlayer decks each with a
 * real DSP chain (ReplayGain gain+limiter processor followed by the FFT
 * visualizer tap). The active deck owns playback; the secondary deck is
 * prepared at the final fade window so the equal-power dual ramp can hand
 * off gaplessly. The logical queue/state is projected through [state] and
 * [CrossfadePlayerFacade] for the MediaSession.
 */
class Media3PlaybackEngine(
    context: Context,
    private val visualizerTap: VisualizerTap = VisualizerTap(),
    var events: Media3EngineEvents? = null,
) : PlaybackEngine, ReplayGainDsp, CrossfadeSurface {

    private enum class Deck { A, B }

    private val appContext: Context = context.applicationContext
    private val mainLooper: Looper = Looper.getMainLooper()
    private val mainHandler = Handler(mainLooper)
    private val gainA = ReplayGainAudioProcessor()
    private val gainB = ReplayGainAudioProcessor()
    private val gainDsp = object : ReplayGainDsp {
        override fun setReplayGainFactor(factor: Double) {
            gainA.setReplayGainFactor(factor)
            gainB.setReplayGainFactor(factor)
        }
    }

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    private val playerA: ExoPlayer = buildDeck(gainA, visualizerTap)
    private val playerB: ExoPlayer = buildDeck(gainB, visualizerTap)

    private var activeDeck: Deck = Deck.A
    private val activePlayer: ExoPlayer
        get() = if (activeDeck == Deck.A) playerA else playerB
    private val secondaryPlayer: ExoPlayer
        get() = if (activeDeck == Deck.A) playerB else playerA

    private var queue: MutableList<Track> = ArrayList()
    private var activeIndex: Int = -1
    private var queueEndNotified: Boolean = false
    private var handlingEnd: Boolean = false
    private var busVolume: Double = 1.0
    private var rampOutGain: Double = 1.0
    private var rampInGain: Double = 0.0
    private var fadeActive: Boolean = false
    private var fadeTargetIndex: Int? = null
    private val coordinator = DualCrossfadeCoordinator()

    private val _state = MutableStateFlow(EngineState())
    override val state: StateFlow<EngineState> = _state

    var onStateChanged: (() -> Unit)? = null

    init {
        attachDeck(playerA, Deck.A)
        attachDeck(playerB, Deck.B)
        applyDeckVolumes()
        publish()
    }

    private fun buildDeck(gain: ReplayGainAudioProcessor, tap: VisualizerTap): ExoPlayer {
        val tapProcessor = FftTapAudioProcessor { bytes -> tap.pushPcm16(bytes) }
        val factory = DspRenderersFactory(appContext, gain, tapProcessor)
        val player = ExoPlayer.Builder(appContext, factory)
            .setLooper(mainLooper)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        return player
    }

    private fun attachDeck(player: ExoPlayer, deck: Deck) {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (deck != activeDeck) return
                when (playbackState) {
                    Player.STATE_ENDED -> handleActiveEnded()
                    else -> {
                        _state.value = _state.value.copy(
                            isPlaying = player.isPlaying || (player.playWhenReady && playbackState != Player.STATE_IDLE),
                        )
                        publish()
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (deck != activeDeck) return
                _state.value = _state.value.copy(isPlaying = isPlaying)
                // F32/[TSF-PERF]: fires on every pause/resume→playing
                // transition (port of PlayerProvider.tsx:415); the lab
                // pairs it with the preceding play-request/skip-request to
                // measure time-to-audio and skip latency.
                if (isPlaying) {
                    PerfMarks.mark(
                        "audio-playing",
                        queue.getOrNull(activeIndex)?.id.orEmpty(),
                    )
                }
                publish()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (deck != activeDeck) return
                _state.value = _state.value.copy(isPlaying = false)
                publish()
                events?.onPlaybackError(error)
            }
        })
    }

    private suspend fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == mainLooper) return block()
        return kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            mainHandler.post {
                try {
                    cont.resume(block())
                } catch (t: Throwable) {
                    rethrowCancellation(t)
                    cont.resumeWithException(t)
                }
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == mainLooper) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun trackUri(track: Track): String? =
        track.localUri?.takeIf { it.isNotBlank() } ?: track.streamUrl?.takeIf { it.isNotBlank() }

    internal fun mediaItemFor(track: Track): MediaItem {
        val builder = MediaItem.Builder()
            .setMediaId(track.id)
        val uri = trackUri(track)
        if (uri != null) builder.setUri(uri)
        val meta = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
        if (!track.album.isNullOrBlank()) meta.setAlbumTitle(track.album)
        if (track.artwork.isNotBlank()) meta.setArtworkUri(Uri.parse(track.artwork))
        if (track.duration > 0.0 && track.duration.isFinite()) {
            meta.setDurationMs((track.duration * 1000.0).toLong())
        }
        builder.setMediaMetadata(meta.build())
        return builder.build()
    }

    private fun trackDurationMs(track: Track?): Long =
        if (track != null && track.duration > 0.0 && track.duration.isFinite()) {
            (track.duration * 1000.0).toLong()
        } else {
            0L
        }

    private fun loadInto(player: ExoPlayer, track: Track, positionMs: Long, autoPlay: Boolean) {
        val item = mediaItemFor(track)
        player.setMediaItem(item)
        player.prepare()
        if (positionMs > 0L) player.seekTo(positionMs)
        player.playWhenReady = autoPlay
        if (autoPlay) player.play()
    }

    private fun publish() {
        onStateChanged?.invoke()
    }

    private fun applyDeckVolumes() {
        if (fadeActive) {
            activePlayer.volume = (busVolume * rampOutGain).coerceIn(0.0, 1.0).toFloat()
            secondaryPlayer.volume = (busVolume * rampInGain).coerceIn(0.0, 1.0).toFloat()
        } else {
            activePlayer.volume = busVolume.coerceIn(0.0, 1.0).toFloat()
            secondaryPlayer.volume = 0f
        }
    }

    private fun applyDualGains(gainOut: Double, gainIn: Double) {
        rampOutGain = gainOut
        rampInGain = gainIn
        applyDeckVolumes()
    }

    private fun publishQueueState(extra: EngineState.() -> EngineState = { this }) {
        val active = queue.getOrNull(activeIndex)
        _state.value = _state.value.copy(
            queue = queue.toList(),
            activeIndex = activeIndex,
            activeId = active?.id,
            durationMs = trackDurationMs(active),
        ).extra()
        publish()
    }

    override fun setReplayGainFactor(factor: Double) {
        gainDsp.setReplayGainFactor(factor)
    }

    fun applyBusVolume(volume: Double) {
        runOnMain {
            busVolume = if (volume.isFinite()) max(0.0, volume) else 1.0
            applyDeckVolumes()
            _state.value = _state.value.copy(volume = busVolume)
            publish()
        }
    }

    override suspend fun setup(): Result<Unit> = onMain {
        Result.success(Unit)
    }

    override suspend fun setQueue(queue: List<Track>, startIndex: Int, startPositionMs: Long): Int = onMain {
        resetFadeInternal()
        this.queue = queue.toMutableList()
        val list = this.queue
        queueEndNotified = false
        if (list.isEmpty()) {
            activeIndex = -1
            activePlayer.stop()
            activePlayer.clearMediaItems()
            secondaryPlayer.stop()
            secondaryPlayer.clearMediaItems()
            _state.value = EngineState(repeatMode = _state.value.repeatMode, rate = _state.value.rate, volume = busVolume)
            publish()
            return@onMain 0
        }
        val idx = startIndex.coerceIn(0, list.size - 1)
        activeIndex = idx
        val track = list[idx]
        loadInto(activePlayer, track, max(0L, startPositionMs), autoPlay = false)
        _state.value = _state.value.copy(
            queue = list.toList(),
            activeIndex = idx,
            activeId = track.id,
            isPlaying = false,
            positionMs = max(0L, startPositionMs),
            durationMs = trackDurationMs(track),
        )
        publish()
        list.size
    }

    override suspend fun addToQueue(track: Track, index: Int): Boolean = onMain {
        if (track.id.isEmpty()) return@onMain false
        resetFadeInternal()
        val wasEmpty = queue.isEmpty()
        val insertAt = if (index < 0 || index > queue.size) queue.size else index
        queue.add(insertAt, track)
        if (!wasEmpty && activeIndex >= insertAt) activeIndex += 1
        if (wasEmpty) activeIndex = -1
        publishQueueState()
        true
    }

    override suspend fun removeAt(index: Int): Boolean = onMain {
        if (index !in queue.indices) return@onMain false
        resetFadeInternal()
        val wasPlaying = _state.value.isPlaying
        val wasActive = index == activeIndex
        queue.removeAt(index)
        if (queue.isEmpty()) {
            activeIndex = -1
            activePlayer.stop()
            activePlayer.clearMediaItems()
            _state.value = _state.value.copy(
                queue = emptyList(),
                activeIndex = -1,
                activeId = null,
                isPlaying = false,
            )
            publish()
            // #152: removing the last row changes active → null through the
            // same active-track transition contract as other switches.
            if (wasActive) events?.onActiveTrackChanged(null)
            return@onMain true
        }
        if (wasActive) {
            val nextIdx = index.coerceAtMost(queue.lastIndex)
            activeIndex = nextIdx
            loadInto(activePlayer, queue[nextIdx], 0L, autoPlay = wasPlaying)
        } else if (index < activeIndex) {
            activeIndex -= 1
        }
        publishQueueState()
        // #152: removing the active row switches playback to the next row;
        // emit its active-track transition so listeners/transitions instrument
        // the new track (finished/started, DSP, recents, prewarm).
        if (wasActive) events?.onActiveTrackChanged(queue.getOrNull(activeIndex))
        true
    }

    internal suspend fun moveMediaItem(from: Int, to: Int): Boolean = onMain {
        if (from !in queue.indices || to !in queue.indices || from == to) return@onMain false
        resetFadeInternal()
        val activeId = queue.getOrNull(activeIndex)?.id
        val moved = queue.removeAt(from)
        queue.add(to, moved)
        if (activeId != null) {
            activeIndex = queue.indexOfFirst { it.id == activeId }
        }
        publishQueueState()
        true
    }

    override suspend fun getQueue(): List<Track> = _state.value.queue

    override suspend fun getActiveIndex(): Int? = _state.value.activeIndex.takeIf { it in _state.value.queue.indices }

    override suspend fun getActiveTrack(): Track? {
        val s = _state.value
        return s.queue.getOrNull(s.activeIndex)
    }

    override suspend fun getPositionMs(): Long = onMain {
        val p = activePlayer.currentPosition.coerceAtLeast(0L)
        _state.value = _state.value.copy(positionMs = p)
        p
    }

    override suspend fun getDurationMs(): Long = onMain {
        val d = activePlayer.duration
        val dur = if (d != C.TIME_UNSET && d > 0L) d else trackDurationMs(queue.getOrNull(activeIndex))
        _state.value = _state.value.copy(durationMs = dur)
        dur
    }

    suspend fun pollProgress(): Pair<Long, Long> = onMain {
        val active = queue.getOrNull(activeIndex)
        val pos = activePlayer.currentPosition.coerceAtLeast(0L)
        val rawDuration = activePlayer.duration
        val dur = if (rawDuration != C.TIME_UNSET && rawDuration > 0L) rawDuration else trackDurationMs(active)
        val playing = activePlayer.isPlaying || activePlayer.playWhenReady
        _state.value = _state.value.copy(
            positionMs = pos,
            durationMs = dur,
            isPlaying = playing,
        )
        publish()
        events?.onProgress(pos, dur)
        pos to dur
    }

    override suspend fun play() {
        onMain {
            if (queue.isEmpty() || activeIndex !in queue.indices) return@onMain
            queueEndNotified = false
            val player = activePlayer
            if (player.playbackState == Player.STATE_ENDED) {
                val next = if (activeIndex + 1 < queue.size) {
                    activeIndex + 1
                } else if (_state.value.repeatMode == RepeatMode.QUEUE) {
                    0
                } else {
                    activeIndex
                }
                loadTrackAndPlay(next, 0L)
            } else if (player.currentMediaItem == null) {
                loadTrackAndPlay(activeIndex, _state.value.positionMs)
            } else {
                player.play()
                _state.value = _state.value.copy(isPlaying = true)
                publish()
            }
        }
    }

    override suspend fun pause() {
        onMain {
            // #163: an in-flight crossfade may already be playing the
            // secondary deck. Abort/reset the fade (pausing, stopping and
            // clearing the secondary + zeroing its ramp gain) before pausing
            // the active deck so isPlaying=false matches audible output and a
            // later play() resumes only the active track.
            resetFadeInternal()
            activePlayer.pause()
            _state.value = _state.value.copy(isPlaying = false)
            publish()
        }
    }

    override suspend fun skipToNext() {
        onMain {
            if (queue.isEmpty()) return@onMain
            val next = if (activeIndex + 1 < queue.size) {
                activeIndex + 1
            } else if (_state.value.repeatMode == RepeatMode.QUEUE) {
                0
            } else {
                return@onMain
            }
            loadTrackAndPlay(next, 0L)
        }
    }

    override suspend fun skipToPrevious() {
        onMain {
            if (queue.isEmpty()) return@onMain
            val prev = if (activeIndex > 0) {
                activeIndex - 1
            } else if (_state.value.repeatMode == RepeatMode.QUEUE) {
                queue.lastIndex
            } else {
                0
            }
            loadTrackAndPlay(prev, 0L)
        }
    }

    override suspend fun seekTo(positionMs: Long) {
        onMain {
            resetFadeInternal()
            val at = max(0L, positionMs)
            activePlayer.seekTo(at)
            _state.value = _state.value.copy(positionMs = at)
            publish()
        }
    }

    override suspend fun setRate(rate: Double) {
        onMain {
            val safe = if (rate.isFinite() && rate > 0.0) rate else 1.0
            val params = PlaybackParameters(safe.toFloat(), 1.0f)
            playerA.playbackParameters = params
            playerB.playbackParameters = params
            _state.value = _state.value.copy(rate = safe)
            publish()
        }
    }

    override suspend fun setVolume(volume: Double) {
        onMain {
            busVolume = if (volume.isFinite()) volume.coerceIn(0.0, 1.0) else 1.0
            applyDeckVolumes()
            _state.value = _state.value.copy(volume = busVolume)
            publish()
        }
    }

    override suspend fun setRepeatMode(mode: RepeatMode) {
        onMain {
            // #155: cycling to repeat-one mid-fade must disarm the armed
            // next-row handoff instead of letting it complete on a later tick.
            if (mode == RepeatMode.TRACK && fadeActive) resetFadeInternal()
            _state.value = _state.value.copy(repeatMode = mode)
            val media3Mode = if (mode == RepeatMode.TRACK) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            playerA.repeatMode = media3Mode
            playerB.repeatMode = media3Mode
            publish()
        }
    }

    override suspend fun replaceCurrentAndPlay(track: Track, url: String): Boolean = onMain {
        if (activeIndex !in queue.indices) return@onMain false
        resetFadeInternal()
        val merged = if (track.streamUrl.isNullOrBlank()) track.copy(streamUrl = url) else track
        queue[activeIndex] = merged
        queueEndNotified = false
        loadInto(activePlayer, merged, 0L, autoPlay = true)
        _state.value = _state.value.copy(
            queue = queue.toList(),
            activeId = merged.id,
            isPlaying = true,
            positionMs = 0L,
            durationMs = trackDurationMs(merged),
        )
        publish()
        events?.onActiveTrackChanged(merged)
        true
    }

    @Volatile
    var released: Boolean = false
        private set

    fun release() {
        released = true
        runOnMain {
            resetFadeInternal()
            playerA.release()
            playerB.release()
        }
    }

    internal fun trackForId(id: String): Track? = queue.firstOrNull { it.id == id }

    private fun loadTrackAndPlay(index: Int, positionMs: Long) {
        if (index !in queue.indices) return
        resetFadeInternal()
        activeIndex = index
        val track = queue[index]
        loadInto(activePlayer, track, positionMs, autoPlay = true)
        queueEndNotified = false
        _state.value = _state.value.copy(
            queue = queue.toList(),
            activeIndex = index,
            activeId = track.id,
            isPlaying = true,
            positionMs = positionMs,
            durationMs = trackDurationMs(track),
        )
        publish()
        events?.onActiveTrackChanged(track)
    }

    private fun handleActiveEnded() {
        if (handlingEnd) return
        handlingEnd = true
        try {
            val mode = _state.value.repeatMode
            // #155: repeat-one always repeats the active row; a stale fade
            // (e.g. mode changed at the very end) must never hand off first.
            if (mode == RepeatMode.TRACK) {
                if (fadeActive) resetFadeInternal()
                activePlayer.seekTo(0L)
                activePlayer.play()
                return
            }
            if (fadeActive) {
                completeHandoff()
                return
            }
            val next = when {
                activeIndex + 1 < queue.size -> activeIndex + 1
                mode == RepeatMode.QUEUE && queue.isNotEmpty() -> 0
                else -> -1
            }
            if (next >= 0) {
                loadTrackAndPlay(next, 0L)
            } else {
                _state.value = _state.value.copy(isPlaying = false)
                publish()
                if (!queueEndNotified) {
                    queueEndNotified = true
                    events?.onQueueEnded()
                }
            }
        } finally {
            handlingEnd = false
        }
    }

    override fun advanceCrossfade(positionMs: Long, durationMs: Long, fadeSeconds: Int) {
        runOnMain {
            if (fadeSeconds <= 0 || queue.isEmpty() || activeIndex !in queue.indices) {
                if (fadeActive) resetFadeInternal()
                return@runOnMain
            }
            val fadeMs = fadeSeconds * 1000.0
            val remaining = durationMs - positionMs
            if (durationMs <= 0L || remaining <= 0L) return@runOnMain
            if (remaining > fadeMs) {
                if (fadeActive) resetFadeInternal()
                return@runOnMain
            }
            // #155: repeat-one repeats the active row (via handleActiveEnded).
            // Never select/load another queue row into the secondary deck.
            if (_state.value.repeatMode == RepeatMode.TRACK) {
                if (fadeActive) resetFadeInternal()
                return@runOnMain
            }
            val nextIdx = when {
                activeIndex + 1 < queue.size -> activeIndex + 1
                _state.value.repeatMode == RepeatMode.QUEUE && queue.size > 1 -> 0
                else -> -1
            }
            if (nextIdx < 0) return@runOnMain
            if (!fadeActive || fadeTargetIndex != nextIdx) {
                if (fadeActive) resetFadeInternal()
                coordinator.begin()
                fadeActive = true
                fadeTargetIndex = nextIdx
                val nextTrack = queue[nextIdx]
                loadInto(secondaryPlayer, nextTrack, 0L, autoPlay = false)
                secondaryPlayer.playWhenReady = true
                secondaryPlayer.play()
            }
            val progress = (1.0 - remaining / fadeMs).coerceIn(0.0, 1.0)
            val gains = coordinator.advance(progress)
            applyDualGains(gains.gainA, gains.gainB)
            if (coordinator.handoffComplete) {
                completeHandoff()
            }
        }
    }

    private fun completeHandoff() {
        val target = fadeTargetIndex ?: return
        if (target !in queue.indices) {
            resetFadeInternal()
            return
        }
        val oldPlayer = activePlayer
        val newPlayer = secondaryPlayer
        val newDeck = if (activeDeck == Deck.A) Deck.B else Deck.A
        activeDeck = newDeck
        activeIndex = target
        val track = queue[target]
        fadeActive = false
        fadeTargetIndex = null
        coordinator.reset()
        rampOutGain = 1.0
        rampInGain = 0.0
        oldPlayer.pause()
        oldPlayer.stop()
        oldPlayer.clearMediaItems()
        newPlayer.playWhenReady = true
        applyDeckVolumes()
        _state.value = _state.value.copy(
            queue = queue.toList(),
            activeIndex = activeIndex,
            activeId = track.id,
            isPlaying = true,
            positionMs = 0L,
            durationMs = trackDurationMs(track),
        )
        publish()
        events?.onActiveTrackChanged(track)
    }

    private fun resetFadeInternal() {
        if (fadeActive || fadeTargetIndex != null) {
            if (!isActivePlayer(secondaryPlayer)) {
                secondaryPlayer.pause()
                secondaryPlayer.stop()
                secondaryPlayer.clearMediaItems()
            }
        }
        fadeActive = false
        fadeTargetIndex = null
        coordinator.reset()
        rampOutGain = 1.0
        rampInGain = 0.0
        applyDeckVolumes()
    }

    private fun isActivePlayer(player: ExoPlayer): Boolean = player === activePlayer

    internal suspend fun jumpTo(index: Int, positionMs: Long) {
        onMain {
            if (index !in queue.indices) return@onMain
            loadTrackAndPlay(index, max(0L, positionMs))
        }
    }

    override fun resetCrossfade() {
        runOnMain { resetFadeInternal() }
    }
}
