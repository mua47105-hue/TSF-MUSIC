package com.tsf.music.core.audio

import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/** Main-looper-backed coroutine dispatcher (no coroutines-android dependency). */
internal class HandlerDispatcher(private val handler: Handler) : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        handler.post(block)
    }
}

private data class TrackUid(val id: String, val index: Int)

/**
 * Stable MediaSession-facing player (D21): projects the dual-ExoPlayer
 * engine's logical queue/position/state into a single [Player] identity
 * that never swaps under Media3. During a crossfade the facade keeps
 * reporting the outgoing track until the gapless handoff completes, then
 * presents the incoming track at position 0 on the very next state read.
 */
class CrossfadePlayerFacade(
    private val engine: Media3PlaybackEngine,
) : SimpleBasePlayer(Looper.getMainLooper()) {
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + HandlerDispatcher(handler))

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    private val commands: Player.Commands = Player.Commands.Builder()
        .addAllCommands()
        .build()

    init {
        engine.onStateChanged = { invalidateState() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun voidFuture(): ListenableFuture<Void> =
        Futures.immediateVoidFuture() as ListenableFuture<Void>

    private fun fire(block: suspend () -> Unit): ListenableFuture<Void> {
        scope.launch {
            try {
                block()
            } catch (t: Throwable) {
                rethrowCancellation(t)
                Unit
            } finally {
                invalidateState()
            }
        }
        return voidFuture()
    }

    override fun getState(): State {
        val es = engine.state.value
        val builder = State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(es.isPlaying, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (es.queue.isEmpty() || es.activeIndex !in es.queue.indices) Player.STATE_IDLE else Player.STATE_READY)
            .setRepeatMode(
                when (es.repeatMode) {
                    RepeatMode.TRACK -> Player.REPEAT_MODE_ONE
                    RepeatMode.QUEUE -> Player.REPEAT_MODE_ALL
                    RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                },
            )
            .setShuffleModeEnabled(false)
            .setIsLoading(false)
            .setSeekBackIncrementMs(5_000L)
            .setSeekForwardIncrementMs(5_000L)
            .setMaxSeekToPreviousPositionMs(3_000L)
            .setPlaybackParameters(PlaybackParameters(es.rate.toFloat()))
            .setAudioAttributes(audioAttributes)
            .setVolume(es.volume.coerceIn(0.0, 1.0).toFloat())
        val items = es.queue.mapIndexed { index, track ->
            val mediaItem = engine.mediaItemFor(track)
            val durationMs = if (track.duration > 0.0 && track.duration.isFinite()) {
                (track.duration * 1000.0).toLong()
            } else {
                C.TIME_UNSET
            }
            val itemBuilder = MediaItemData.Builder(TrackUid(track.id, index))
                .setMediaItem(mediaItem)
                .setMediaMetadata(mediaItem.mediaMetadata)
                .setIsSeekable(true)
                .setIsDynamic(false)
            if (durationMs != C.TIME_UNSET) itemBuilder.setDurationUs(durationMs * 1000L)
            itemBuilder.build()
        }
        builder.setPlaylist(items)
        if (es.queue.isEmpty()) {
            builder.setCurrentMediaItemIndex(0)
            builder.setContentPositionMs(0L)
        } else {
            val idx = es.activeIndex.coerceIn(0, es.queue.lastIndex)
            builder.setCurrentMediaItemIndex(idx)
            builder.setContentPositionMs(es.positionMs.coerceAtLeast(0L))
        }
        return builder.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<Void> =
        fire {
            if (playWhenReady) engine.play() else engine.pause()
        }

    override fun handlePrepare(): ListenableFuture<Void> =
        fire { engine.setup() }

    override fun handleStop(): ListenableFuture<Void> =
        fire { engine.pause() }

    override fun handleRelease(): ListenableFuture<Void> =
        voidFuture()

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<Void> =
        fire {
            val active = engine.state.value.activeIndex
            if (mediaItemIndex >= 0 && mediaItemIndex != active) {
                engine.jumpTo(mediaItemIndex, positionMs)
            } else {
                engine.seekTo(positionMs)
            }
        }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<Void> =
        fire {
            val mode = when (repeatMode) {
                Player.REPEAT_MODE_ONE -> RepeatMode.TRACK
                Player.REPEAT_MODE_ALL -> RepeatMode.QUEUE
                else -> RepeatMode.OFF
            }
            engine.setRepeatMode(mode)
        }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<Void> =
        voidFuture()

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<Void> =
        fire { engine.setRate(playbackParameters.speed.toDouble()) }

    override fun handleSetVolume(volume: Float): ListenableFuture<Void> =
        fire { engine.setVolume(volume.toDouble()) }
}
