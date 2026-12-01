package com.example.ui.components

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.example.data.local.CacheManager
import com.example.data.remote.BackendClientFactory
import com.example.playback.ClipLifecyclePolicy
import com.example.playback.ClipPolicyInput
import com.example.playback.ClipProvider
import com.example.ui.model.AnimatedClipMode
import com.example.ui.model.ClipResolutionInfo
import com.example.ui.model.UiTrack
import kotlinx.coroutines.delay

/**
 * Decorative video-only muted clip surface for FullPlayerOverlay.
 *
 * Strictly owns an isolated UI ExoPlayer with:
 * - Zero audio focus (`handleAudioFocus = false`)
 * - Audio track disabled (`C.TRACK_TYPE_AUDIO` disabled) and `volume = 0f`
 * - No MediaSession attachment
 * - Immediate release on collapse, ON_PAUSE/ON_STOP, screen-off, Battery Saver, Data Saver, or Reduce Motion.
 * - Crossfades seamlessly back to static `ArtworkView` if unavailable or on error.
 */
@OptIn(UnstableApi::class)
@Composable
fun DecorativeClipArtwork(
    track: UiTrack,
    isAudioPlaying: Boolean,
    audioPositionMs: Long,
    clipMode: AnimatedClipMode,
    audioSyncEnabled: Boolean,
    offlineModeEnabled: Boolean,
    clipProvider: ClipProvider,
    contentDescription: String,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(12.dp),
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isAppInForeground by remember {
        mutableStateOf(
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
        )
    }
    var deviceEnv by remember {
        mutableStateOf(ClipLifecyclePolicy.readEnvironment(context))
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isAppInForeground = true
                    deviceEnv = ClipLifecyclePolicy.readEnvironment(context)
                }
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP -> {
                    isAppInForeground = false
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        val screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        deviceEnv = deviceEnv.copy(isScreenOn = false)
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        deviceEnv = ClipLifecyclePolicy.readEnvironment(context)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        context.registerReceiver(screenReceiver, filter)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { context.unregisterReceiver(screenReceiver) }
        }
    }

    val decision = remember(
        clipMode,
        isAppInForeground,
        deviceEnv,
        offlineModeEnabled,
        track.id,
        track.isPodcastEpisode,
    ) {
        ClipLifecyclePolicy.evaluate(
            ClipPolicyInput(
                clipMode = clipMode,
                isFullPlayerVisible = true,
                isAppInForeground = isAppInForeground,
                isScreenOn = deviceEnv.isScreenOn,
                isOfflineMode = offlineModeEnabled,
                isPodcastEpisode = track.isPodcastEpisode,
                isMeteredNetwork = deviceEnv.isMeteredNetwork,
                isBatterySaverActive = deviceEnv.isBatterySaverActive,
                isDataSaverEnabled = deviceEnv.isDataSaverEnabled,
                isReduceMotionEnabled = deviceEnv.isReduceMotionEnabled,
            ),
        )
    }

    var resolvedClip by remember(track.id) { mutableStateOf<ClipResolutionInfo?>(null) }
    var clipFailed by remember(track.id) { mutableStateOf(false) }
    var firstFrameRendered by remember(track.id) { mutableStateOf(false) }

    LaunchedEffect(track.id, decision.allowed, decision.maxHeight) {
        resolvedClip = null
        clipFailed = false
        firstFrameRendered = false
        if (decision.allowed) {
            resolvedClip = clipProvider.resolveClip(track, decision.maxHeight)
        }
    }

    val activeClip = resolvedClip?.takeIf { decision.allowed && !clipFailed }

    var clipPlayer by remember { mutableStateOf<ExoPlayer?>(null) }

    DisposableEffect(activeClip?.clipUrl) {
        val clipInfo = activeClip
        if (clipInfo == null) {
            clipPlayer?.release()
            clipPlayer = null
            firstFrameRendered = false
            onDispose { }
        } else {
            val httpFactory = OkHttpDataSource.Factory(BackendClientFactory.sharedOkHttpClient)
                .setUserAgent("CadenceAndroidClip/0.1.0")
            val upstream = DefaultDataSource.Factory(context, httpFactory)
            val clipDataSourceFactory = CacheManager.buildClipCacheDataSourceFactory(
                context = context,
                upstreamFactory = upstream,
            )

            val player = ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(clipDataSourceFactory))
                .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ false)
                .build()
                .apply {
                    volume = 0f
                    repeatMode = Player.REPEAT_MODE_ONE
                    trackSelectionParameters = TrackSelectionParameters.Builder(context)
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                        .build()
                    val clipping = MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(clipInfo.loopStartMs.coerceAtLeast(0L))
                        .setEndPositionMs(clipInfo.loopEndMs.coerceAtLeast(clipInfo.loopStartMs + 1000L))
                        .build()
                    val item = MediaItem.Builder()
                        .setUri(clipInfo.clipUrl)
                        .setMediaId("clip_${clipInfo.trackId}")
                        .setClippingConfiguration(clipping)
                        .build()
                    setMediaItem(item)
                    prepare()
                    playWhenReady = isAudioPlaying
                }

            val listener = object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    firstFrameRendered = true
                }

                override fun onPlayerError(error: PlaybackException) {
                    clipFailed = true
                }
            }
            player.addListener(listener)
            clipPlayer = player

            onDispose {
                player.removeListener(listener)
                player.setVideoTextureView(null)
                player.release()
                if (clipPlayer === player) {
                    clipPlayer = null
                }
                firstFrameRendered = false
            }
        }
    }

    LaunchedEffect(clipPlayer, isAudioPlaying, decision.allowed) {
        val player = clipPlayer ?: return@LaunchedEffect
        player.playWhenReady = isAudioPlaying && decision.allowed
    }

    LaunchedEffect(clipPlayer, audioSyncEnabled, isAudioPlaying, activeClip) {
        val player = clipPlayer ?: return@LaunchedEffect
        val clipInfo = activeClip ?: return@LaunchedEffect
        if (!audioSyncEnabled) return@LaunchedEffect
        while (isAudioPlaying && player === clipPlayer) {
            val targetSeek = ClipLifecyclePolicy.computeSyncSeekTargetMs(
                audioPositionMs = audioPositionMs,
                clipPositionMs = player.currentPosition,
                loopStartMs = clipInfo.loopStartMs,
                loopEndMs = clipInfo.loopEndMs,
            )
            if (targetSeek != null) {
                player.seekTo(targetSeek)
            }
            delay(500L)
        }
    }

    Box(
        modifier = modifier.clip(shape),
    ) {
        ArtworkView(
            artworkRes = track.artworkRes,
            artworkUrl = track.artworkUrl,
            contentDescription = contentDescription,
            modifier = Modifier.fillMaxSize(),
            shape = shape,
        )

        val player = clipPlayer
        if (player != null && decision.allowed && !clipFailed) {
            AnimatedVisibility(
                visible = firstFrameRendered,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize(),
            ) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).also { tv ->
                            player.setVideoTextureView(tv)
                        }
                    },
                    update = { tv ->
                        player.setVideoTextureView(tv)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}
