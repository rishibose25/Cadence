package com.example.playback

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.example.ui.model.RepeatMode
import com.example.ui.model.UiTrack
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class MediaControllerSnapshot(
    val isConnected: Boolean = false,
    val queue: List<UiTrack> = emptyList(),
    val currentTrackIndex: Int = 0,
    val currentTrack: UiTrack? = null,
    val isPlaying: Boolean = false,
    val progressSeconds: Int = 0,
    val progressMs: Long = 0L,
    val durationSeconds: Int = 0,
    val durationMs: Long = 0L,
    val repeatMode: RepeatMode = RepeatMode.OFF,
)

/**
 * UI-side MediaController facade communicating exclusively via MediaSession to
 * CadencePlaybackService. The UI holds zero ExoPlayer instances.
 */
class PlaybackControllerConnection(
    context: Context,
    private val fallbackTrackLookup: (String) -> UiTrack?,
) {
    private val appContext = context.applicationContext
    private val streamResolver = StreamResolver(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var positionTickerJob: Job? = null

    private val _snapshot = MutableStateFlow(MediaControllerSnapshot())
    val snapshot: StateFlow<MediaControllerSnapshot> = _snapshot.asStateFlow()

    fun connect() {
        if (controllerFuture != null) return
        val token = SessionToken(
            appContext,
            ComponentName(appContext, CadencePlaybackService::class.java),
        )
        val future = MediaController.Builder(appContext, token).buildAsync()
        controllerFuture = future
        scope.launch {
            runCatching { future.await() }
                .onSuccess { mc ->
                    controller = mc
                    mc.addListener(controllerListener)
                    syncFromController(mc)
                    updatePositionTicker(mc.isPlaying)
                    triggerStartPlayingOnLaunchIfReady()
                }
        }
    }

    fun disconnect() {
        positionTickerJob?.cancel()
        positionTickerJob = null
        controller?.removeListener(controllerListener)
        controller = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        _snapshot.update { it.copy(isConnected = false) }
    }

    fun playTracks(tracks: List<UiTrack>, startIndex: Int = 0, startPositionMs: Long = 0L) {
        val playableTracks = tracks.filterNot { it.isMetadataOnly }
        if (playableTracks.isEmpty()) return
        val requestedId = tracks.getOrNull(startIndex.coerceIn(0, tracks.lastIndex))?.id
        val safeIndex = playableTracks.indexOfFirst { it.id == requestedId }
            .takeIf { it >= 0 }
            ?: startIndex.coerceIn(0, playableTracks.lastIndex)
        val mc = controller ?: run {
            connect()
            scope.launch {
                val awaited = runCatching { controllerFuture?.await() }.getOrNull() ?: return@launch
                applyQueueAndPlay(awaited, playableTracks, safeIndex, startPositionMs)
            }
            return
        }
        applyQueueAndPlay(mc, playableTracks, safeIndex, startPositionMs)
    }

    fun enqueueTracks(tracks: List<UiTrack>) {
        val playableTracks = tracks.filterNot { it.isMetadataOnly }
        if (playableTracks.isEmpty()) return
        val mc = controller ?: return
        val existingIds = (0 until mc.mediaItemCount).map { mc.getMediaItemAt(it).mediaId }.toSet()
        val items = playableTracks.filterNot { it.id in existingIds }.map(::toMediaItem)
        if (items.isNotEmpty()) {
            mc.addMediaItems(items)
            syncFromController(mc)
        }
    }

    fun playNext(track: UiTrack) {
        if (track.isMetadataOnly) return
        val mc = controller ?: return
        if (mc.mediaItemCount == 0) {
            applyQueueAndPlay(mc, listOf(track), 0, 0L)
            return
        }
        val insertIndex = (mc.currentMediaItemIndex + 1).coerceIn(0, mc.mediaItemCount)
        mc.addMediaItem(insertIndex, toMediaItem(track))
        syncFromController(mc)
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        val mc = controller ?: return
        if (fromIndex !in 0 until mc.mediaItemCount || toIndex !in 0 until mc.mediaItemCount) return
        if (fromIndex == toIndex) return
        mc.moveMediaItem(fromIndex, toIndex)
        syncFromController(mc)
    }

    fun removeQueueItem(index: Int) {
        val mc = controller ?: return
        if (index !in 0 until mc.mediaItemCount) return
        mc.removeMediaItem(index)
        syncFromController(mc)
    }

    fun clearQueue() {
        val mc = controller ?: return
        mc.clearMediaItems()
        syncFromController(mc)
    }

    fun togglePlayPause() {
        val mc = controller ?: return
        if (mc.isPlaying) {
            mc.pause()
        } else {
            if (mc.playbackState == Player.STATE_IDLE && mc.mediaItemCount > 0) {
                mc.prepare()
            }
            mc.play()
        }
    }

    fun skipNext() {
        val mc = controller ?: return
        if (mc.hasNextMediaItem()) {
            mc.seekToNextMediaItem()
        } else if (mc.mediaItemCount > 0) {
            mc.seekTo(0, 0L)
        }
        mc.play()
    }

    fun skipPrevious() {
        val mc = controller ?: return
        if (mc.currentPosition > 3_000L) {
            mc.seekTo(0L)
        } else if (mc.hasPreviousMediaItem()) {
            mc.seekToPreviousMediaItem()
        } else if (mc.mediaItemCount > 0) {
            mc.seekTo(mc.mediaItemCount - 1, 0L)
        }
    }

    fun seekToSeconds(seconds: Int) {
        seekToMs(seconds.coerceAtLeast(0) * 1_000L)
    }

    fun seekToMs(positionMs: Long) {
        val mc = controller ?: return
        mc.seekTo(positionMs.coerceAtLeast(0L))
        syncFromController(mc)
    }

    fun cycleRepeatMode() {
        val mc = controller ?: return
        val next = when (mc.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        mc.repeatMode = next
        syncFromController(mc)
    }

    fun retryCurrentTrack() {
        val mc = controller ?: return
        mc.sendCustomCommand(
            SessionCommand(CadencePlaybackService.CMD_RETRY_CURRENT_TRACK, Bundle.EMPTY),
            Bundle.EMPTY,
        )
    }

    fun clearCacheAndRetryCurrentTrack() {
        val mc = controller ?: return
        mc.sendCustomCommand(
            SessionCommand(CadencePlaybackService.CMD_CLEAR_CACHE_AND_RETRY, Bundle.EMPTY),
            Bundle.EMPTY,
        )
    }

    fun setSleepTimer(minutes: Int, endOfTrack: Boolean) {
        val mc = controller ?: return
        val args = Bundle().apply {
            putInt(CadencePlaybackService.EXTRA_TIMER_MINUTES, minutes)
            putBoolean(CadencePlaybackService.EXTRA_TIMER_END_OF_TRACK, endOfTrack)
        }
        mc.sendCustomCommand(
            SessionCommand(CadencePlaybackService.CMD_SET_SLEEP_TIMER, Bundle.EMPTY),
            args,
        )
    }

    fun cancelSleepTimer() {
        val mc = controller ?: return
        mc.sendCustomCommand(
            SessionCommand(CadencePlaybackService.CMD_CANCEL_SLEEP_TIMER, Bundle.EMPTY),
            Bundle.EMPTY,
        )
    }

    fun setPreferredAudioOutputDevice(deviceId: Int?) {
        PlaybackPreferencesStore.setPreferredAudioOutputDeviceId(deviceId)
        val mc = controller ?: return
        val args = Bundle().apply {
            putInt(CadencePlaybackService.EXTRA_OUTPUT_DEVICE_ID, deviceId ?: -1)
        }
        mc.sendCustomCommand(
            SessionCommand(CadencePlaybackService.CMD_SET_PREFERRED_OUTPUT_DEVICE, Bundle.EMPTY),
            args,
        )
    }

    fun triggerStartPlayingOnLaunchIfReady() {
        if (!PlaybackPreferencesStore.state.value.startPlayingOnLaunch) return
        val mc = controller ?: return
        mc.sendCustomCommand(
            SessionCommand(CadencePlaybackService.CMD_START_PLAYING_ON_LAUNCH, Bundle.EMPTY),
            Bundle.EMPTY,
        )
    }

    private fun applyQueueAndPlay(
        mc: MediaController,
        tracks: List<UiTrack>,
        startIndex: Int,
        startPositionMs: Long,
    ) {
        val targetTrack = tracks.getOrNull(startIndex)
        if (targetTrack != null) {
            PlaybackStateBridge.prepareForTrack(
                trackId = targetTrack.id,
                initialQualityLabel = targetTrack.qualityLabel,
            )
        } else {
            PlaybackStateBridge.clearError()
        }
        val mediaItems = tracks.map(::toMediaItem)
        mc.setMediaItems(mediaItems, startIndex, startPositionMs.coerceAtLeast(0L))
        mc.prepare()
        mc.play()
        syncFromController(mc)
    }

    private fun toMediaItem(track: UiTrack): MediaItem =
        MediaItemMapper.toMediaItem(track, streamResolver.buildVirtualUri(track.id))

    private fun syncFromController(mc: MediaController) {
        val queue = (0 until mc.mediaItemCount).map { idx ->
            MediaItemMapper.toUiTrack(mc.getMediaItemAt(idx), fallbackTrackLookup)
        }
        val currentIdx = if (queue.isEmpty()) 0 else mc.currentMediaItemIndex.coerceIn(0, queue.lastIndex)
        val currentTrack = queue.getOrNull(currentIdx)
        val rawDurationMs = if (mc.duration > 0L) mc.duration else 0L
        val playerDurationSec = (rawDurationMs / 1_000L).toInt()
        val effectiveDuration = playerDurationSec.takeIf { it > 0 } ?: currentTrack?.durationSeconds ?: 0
        val effectiveDurationMs = rawDurationMs.takeIf { it > 0L } ?: (effectiveDuration * 1_000L)
        val currentPosMs = mc.currentPosition.coerceAtLeast(0L)
        val repeat = when (mc.repeatMode) {
            Player.REPEAT_MODE_ALL -> RepeatMode.ALL
            Player.REPEAT_MODE_ONE -> RepeatMode.ONE
            else -> RepeatMode.OFF
        }

        _snapshot.value = MediaControllerSnapshot(
            isConnected = true,
            queue = queue,
            currentTrackIndex = currentIdx,
            currentTrack = currentTrack,
            isPlaying = mc.isPlaying,
            progressSeconds = (currentPosMs / 1_000L).toInt(),
            progressMs = currentPosMs,
            durationSeconds = effectiveDuration,
            durationMs = effectiveDurationMs,
            repeatMode = repeat,
        )
    }

    private fun updatePositionTicker(isPlaying: Boolean) {
        positionTickerJob?.cancel()
        if (!isPlaying) return
        positionTickerJob = scope.launch {
            while (true) {
                val mc = controller ?: break
                if (!mc.isPlaying) break
                val posMs = mc.currentPosition.coerceAtLeast(0L)
                _snapshot.update { prev ->
                    prev.copy(
                        progressSeconds = (posMs / 1_000L).toInt(),
                        progressMs = posMs,
                    )
                }
                delay(120L)
            }
        }
    }

    private val controllerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            controller?.let(::syncFromController)
            updatePositionTicker(isPlaying)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            controller?.let(::syncFromController)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            mediaItem?.let { item ->
                if (PlaybackStateBridge.meta.value.activeTrackId != item.mediaId) {
                    val mapped = MediaItemMapper.toUiTrack(item, fallbackTrackLookup)
                    PlaybackStateBridge.prepareForTrack(
                        trackId = mapped.id,
                        initialQualityLabel = mapped.qualityLabel,
                    )
                }
            }
            controller?.let(::syncFromController)
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            controller?.let(::syncFromController)
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            controller?.let(::syncFromController)
        }

        override fun onPlayerError(error: PlaybackException) {
            controller?.let(::syncFromController)
        }
    }
}

private suspend fun <T> ListenableFuture<T>.await(): T =
    suspendCancellableCoroutine { continuation ->
        addListener(
            {
                try {
                    continuation.resume(get())
                } catch (e: ExecutionException) {
                    continuation.resumeWithException(e.cause ?: e)
                } catch (t: Throwable) {
                    continuation.resumeWithException(t)
                }
            },
            MoreExecutors.directExecutor(),
        )
        continuation.invokeOnCancellation { cancel(false) }
    }
