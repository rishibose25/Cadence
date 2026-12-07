package com.example.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.SpeakerGroup
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.lyrics.LyricsParser
import com.example.playback.AudioEngineRoute
import com.example.playback.AudioOutputCapabilitiesSnapshot
import com.example.playback.ClipProvider
import com.example.playback.DspSettings
import com.example.playback.EqPreset
import com.example.playback.PlaybackError
import com.example.ui.model.AnimatedClipMode
import com.example.ui.model.RepeatMode
import com.example.ui.model.SleepTimerMode
import com.example.ui.model.SleepTimerState
import com.example.ui.model.UiTrack
import com.example.ui.model.formatSeconds
import com.example.ui.viewmodel.LyricsUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FullPlayerOverlay(
    track: UiTrack,
    queue: List<UiTrack>,
    currentTrackIndex: Int,
    isPlaying: Boolean,
    progressSeconds: Int,
    progressMs: Long = progressSeconds * 1000L,
    isLiked: Boolean,
    repeatMode: RepeatMode,
    autoplayEnabled: Boolean = false,
    sleepTimer: SleepTimerState = SleepTimerState(),
    lyricsState: LyricsUiState = LyricsUiState.Idle,
    accentColor: Color,
    isQueueSheetOpen: Boolean,
    isDspSheetOpen: Boolean,
    isLyricsSheetOpen: Boolean = false,
    isSleepTimerSheetOpen: Boolean = false,
    activeQualityLabel: String,
    activeTransportLabel: String,
    activeEngineRoute: AudioEngineRoute,
    dspSettings: DspSettings,
    audioCapabilities: AudioOutputCapabilitiesSnapshot,
    playbackError: PlaybackError?,
    retryAttempt: Int,
    onCollapse: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Int) -> Unit,
    onSeekToMs: (Long) -> Unit = { onSeek((it / 1000L).toInt()) },
    onToggleLike: () -> Unit,
    onCycleRepeat: () -> Unit,
    onToggleQueueSheet: (Boolean) -> Unit,
    onToggleDspSheet: (Boolean) -> Unit,
    onToggleLyricsSheet: (Boolean) -> Unit = {},
    onRefreshLyrics: () -> Unit = {},
    onToggleSleepTimerSheet: (Boolean) -> Unit = {},
    onSetSleepTimer: (Int, Boolean) -> Unit = { _, _ -> },
    onCancelSleepTimer: () -> Unit = {},
    onStartRadio: () -> Unit = {},
    onToggleAutoplay: (Boolean) -> Unit = {},
    onSelectQueueTrack: (UiTrack) -> Unit,
    onMoveQueueItem: (Int, Int) -> Unit,
    onRemoveQueueItem: (Int) -> Unit,
    onClearQueue: () -> Unit,
    onOpenTrackDetail: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onRetryPlayback: () -> Unit,
    onClearCacheAndRetryPlayback: () -> Unit = onRetryPlayback,
    onDismissError: () -> Unit,
    onToggleEq: (Boolean) -> Unit,
    onSelectEqPreset: (EqPreset) -> Unit,
    onEqBandGainChange: (Int, Float) -> Unit,
    onBassBoostChange: (Float) -> Unit,
    onPreampChange: (Float) -> Unit,
    onToggleGapless: (Boolean) -> Unit,
    onCrossfadeChange: (Int) -> Unit,
    onToggleLoudnessNorm: (Boolean) -> Unit,
    onToggleBitPerfectUsb: (Boolean) -> Unit,
    onSpeedChange: (Float) -> Unit = {},
    onPitchChange: (Float) -> Unit = {},
    onResetSpeedPitch: () -> Unit = {},
    onToggleSpatial8d: (Boolean) -> Unit = {},
    onSpatial8dIntensityChange: (Float) -> Unit = {},
    onSpatial8dSpeedChange: (Float) -> Unit = {},
    onResetSpatial8d: () -> Unit = {},
    onToggleDjMode: (Boolean) -> Unit = {},
    onDjDurationChange: (Int) -> Unit = {},
    onToggleDjBpmAware: (Boolean) -> Unit = {},
    onResetDjMode: () -> Unit = {},
    reducedMotion: Boolean = false,
    animatedClipMode: AnimatedClipMode = AnimatedClipMode.OFF,
    animatedClipAudioSync: Boolean = false,
    offlineModeEnabled: Boolean = false,
    clipProvider: ClipProvider? = null,
    activeOutputDeviceLabel: String? = null,
    hasSelectedOutputDevice: Boolean = false,
    onOpenOutputPicker: () -> Unit = {},
    eqStatusSummary: String = "",
    effectsProfiles: com.example.playback.AudioEffectsProfileState = com.example.playback.AudioEffectsProfileState(),
    effectsCallbacks: EffectsSheetCallbacks? = null,
    modifier: Modifier = Modifier,
) {
    BackHandler {
        if (isLyricsSheetOpen) {
            onToggleLyricsSheet(false)
        } else {
            onCollapse()
        }
    }
    val context = LocalContext.current
    val isMetadataOnly = track.isMetadataOnly
    val lyricsMotion = remember(reducedMotion) { LyricsMotionSpec.fromReducedMotion(reducedMotion) }

    val baseSurface = MaterialTheme.colorScheme.surface
    val surfaceLow = MaterialTheme.colorScheme.surfaceContainerLow
    val animatedTint by animateColorAsState(
        targetValue = lerp(baseSurface, accentColor, 0.32f),
        animationSpec = tween(durationMillis = lyricsMotion.screenTransitionMs),
        label = "playerTint",
    )
    val dockColor = lerp(surfaceLow, animatedTint, 0.35f)
    val buttonTint = MaterialTheme.colorScheme.primary

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(animatedTint, baseSurface),
                ),
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                IconButton(
                    onClick = onCollapse,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("full_player_collapse"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ExpandMore,
                        contentDescription = stringResource(R.string.cd_collapse_player),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.75f),
                    ) {
                        val badgeText = when {
                            isMetadataOnly -> stringResource(R.string.metadata_only_badge)
                            retryAttempt > 0 -> stringResource(R.string.playback_retrying_status, retryAttempt)
                            else -> {
                                val effectiveLabel = activeQualityLabel.ifBlank { track.qualityLabel }
                                "$effectiveLabel · $activeTransportLabel"
                            }
                        }
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                                .testTag("full_player_quality_badge"),
                        )
                    }
                    if (sleepTimer.isActive) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .clickable { onToggleSleepTimerSheet(true) }
                                .testTag("full_player_sleep_badge"),
                        ) {
                            val sleepLabel = when (sleepTimer.mode) {
                                SleepTimerMode.COUNTDOWN -> stringResource(
                                    R.string.sleep_timer_remaining_fmt,
                                    formatSeconds(sleepTimer.remainingSeconds),
                                )
                                SleepTimerMode.END_OF_TRACK -> stringResource(R.string.sleep_timer_end_of_track)
                                SleepTimerMode.OFF -> ""
                            }
                            Text(
                                text = sleepLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }

                if (dspSettings.playbackSpeed != 1.0f || dspSettings.playbackPitch != 1.0f) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable { onToggleDspSheet(true) }
                            .testTag("full_player_speed_badge"),
                    ) {
                        Text(
                            text = stringResource(R.string.speed_pill_fmt, dspSettings.playbackSpeed),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.size(48.dp))
                }
            }

            if (playbackError != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 4.dp)
                        .testTag("full_player_error_banner"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = playbackError.userMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        if (playbackError.canClearCacheAndRetry) {
                            TextButton(
                                onClick = onClearCacheAndRetryPlayback,
                                modifier = Modifier.testTag("full_player_clear_cache_retry_button"),
                            ) {
                                Text(stringResource(R.string.action_clear_cache_retry))
                            }
                        } else if (playbackError.canRetry) {
                            TextButton(
                                onClick = onRetryPlayback,
                                modifier = Modifier.testTag("full_player_retry_button"),
                            ) {
                                Text(stringResource(R.string.action_retry))
                            }
                        } else if (track.id.startsWith("ytm:") || track.id.startsWith("yt:") || playbackError is PlaybackError.UnsupportedSource) {
                            TextButton(
                                onClick = {
                                    val vid = track.id.removePrefix("ytm:").removePrefix("yt:")
                                    runCatching {
                                        val intent = Intent(
                                            Intent.ACTION_VIEW,
                                            Uri.parse("https://www.youtube.com/watch?v=$vid"),
                                        )
                                        context.startActivity(intent)
                                    }
                                },
                                modifier = Modifier.testTag("full_player_open_youtube_button"),
                            ) {
                                Text("YouTube")
                            }
                        } else if (queue.size > 1) {
                            TextButton(
                                onClick = {
                                    onDismissError()
                                    onNext()
                                },
                                modifier = Modifier.testTag("full_player_error_skip_button"),
                            ) {
                                Text(stringResource(R.string.action_skip_track))
                            }
                        }
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.cd_dismiss_error),
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }

            if (isMetadataOnly && playbackError == null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 4.dp)
                        .testTag("full_player_metadata_only_banner"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.metadata_only_detail_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                val watchUrl = track.youtubeWatchUrl() ?: return@TextButton
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)))
                                }
                            },
                            modifier = Modifier.testTag("full_player_metadata_open_youtube"),
                        ) {
                            Text(stringResource(R.string.metadata_only_open_youtube))
                        }
                    }
                }
            }

            AnimatedContent(
                targetState = isLyricsSheetOpen,
                transitionSpec = {
                    val dur = lyricsMotion.screenTransitionMs
                    if (dur == 0) {
                        fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                    } else if (targetState) {
                        (fadeIn(tween(dur, easing = FastOutSlowInEasing)) +
                            slideInVertically(tween(dur, easing = FastOutSlowInEasing)) { it / 16 }) togetherWith
                            (fadeOut(tween(dur / 2)) +
                                slideOutVertically(tween(dur, easing = FastOutSlowInEasing)) { -it / 24 })
                    } else {
                        (fadeIn(tween(dur, easing = FastOutSlowInEasing)) +
                            slideInVertically(tween(dur, easing = FastOutSlowInEasing)) { -it / 24 }) togetherWith
                            (fadeOut(tween(dur / 2)) +
                                slideOutVertically(tween(dur, easing = FastOutSlowInEasing)) { it / 16 })
                    }
                },
                label = "player_lyrics_stage_transition",
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
            ) { showingLyrics ->
                if (showingLyrics) {
                    val parsedDoc = (lyricsState as? LyricsUiState.Available)?.document
                    val lyricsLoading = lyricsState is LyricsUiState.Loading || lyricsState is LyricsUiState.Idle
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        SyncedLyricsStage(
                            track = track,
                            lyricsDocument = parsedDoc,
                            isLoading = lyricsLoading,
                            isPlaying = isPlaying,
                            progressMs = progressMs,
                            progressSeconds = progressSeconds,
                            durationSeconds = track.durationSeconds.coerceAtLeast(1),
                            reducedMotion = reducedMotion,
                            onCloseLyrics = { onToggleLyricsSheet(false) },
                            onRefreshLyrics = onRefreshLyrics,
                            onSeekToSeconds = onSeek,
                            onTogglePlayPause = onTogglePlayPause,
                            onSkipPrevious = onPrevious,
                            onSkipNext = onNext,
                        )
                    }
                } else {
                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                        val isWide = maxWidth >= 600.dp
                        if (isWide) {
                            Row(
                                modifier = Modifier.fillMaxSize(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(32.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (clipProvider != null && animatedClipMode != AnimatedClipMode.OFF) {
                                        DecorativeClipArtwork(
                                            track = track,
                                            isAudioPlaying = isPlaying,
                                            audioPositionMs = progressMs,
                                            clipMode = animatedClipMode,
                                            audioSyncEnabled = animatedClipAudioSync,
                                            offlineModeEnabled = offlineModeEnabled,
                                            clipProvider = clipProvider,
                                            contentDescription = stringResource(R.string.cd_album_artwork, track.title),
                                            modifier = Modifier
                                                .widthIn(max = 360.dp)
                                                .aspectRatio(1f),
                                            shape = RoundedCornerShape(14.dp),
                                        )
                                    } else {
                                        ArtworkView(
                                            artworkRes = track.artworkRes,
                                            artworkUrl = track.artworkUrl,
                                            contentDescription = stringResource(R.string.cd_album_artwork, track.title),
                                            modifier = Modifier
                                                .widthIn(max = 360.dp)
                                                .aspectRatio(1f),
                                            shape = RoundedCornerShape(14.dp),
                                        )
                                    }
                                }

                                PlayerControlsSection(
                                    track = track,
                                    isPlaying = isPlaying,
                                    progressSeconds = progressSeconds,
                                    isLiked = isLiked,
                                    repeatMode = repeatMode,
                                    buttonTint = buttonTint,
                                    playbackEnabled = !isMetadataOnly,
                                    onTogglePlayPause = onTogglePlayPause,
                                    onPrevious = onPrevious,
                                    onNext = onNext,
                                    onSeek = onSeek,
                                    onToggleLike = onToggleLike,
                                    onCycleRepeat = onCycleRepeat,
                                    onOpenArtist = { onOpenArtist(track.artistId) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        } else {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.SpaceEvenly,
                            ) {
                                if (clipProvider != null && animatedClipMode != AnimatedClipMode.OFF) {
                                    DecorativeClipArtwork(
                                        track = track,
                                        isAudioPlaying = isPlaying,
                                        audioPositionMs = progressMs,
                                        clipMode = animatedClipMode,
                                        audioSyncEnabled = animatedClipAudioSync,
                                        offlineModeEnabled = offlineModeEnabled,
                                        clipProvider = clipProvider,
                                        contentDescription = stringResource(R.string.cd_album_artwork, track.title),
                                        modifier = Modifier
                                            .fillMaxWidth(0.84f)
                                            .widthIn(max = 340.dp)
                                            .aspectRatio(1f),
                                        shape = RoundedCornerShape(12.dp),
                                    )
                                } else {
                                    ArtworkView(
                                        artworkRes = track.artworkRes,
                                        artworkUrl = track.artworkUrl,
                                        contentDescription = stringResource(R.string.cd_album_artwork, track.title),
                                        modifier = Modifier
                                            .fillMaxWidth(0.84f)
                                            .widthIn(max = 340.dp)
                                            .aspectRatio(1f),
                                        shape = RoundedCornerShape(12.dp),
                                    )
                                }

                                PlayerControlsSection(
                                    track = track,
                                    isPlaying = isPlaying,
                                    progressSeconds = progressSeconds,
                                    isLiked = isLiked,
                                    repeatMode = repeatMode,
                                    buttonTint = buttonTint,
                                    playbackEnabled = !isMetadataOnly,
                                    onTogglePlayPause = onTogglePlayPause,
                                    onPrevious = onPrevious,
                                    onNext = onNext,
                                    onSeek = onSeek,
                                    onToggleLike = onToggleLike,
                                    onCycleRepeat = onCycleRepeat,
                                    onOpenArtist = { onOpenArtist(track.artistId) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }

            Surface(
                color = dockColor,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    IconButton(
                        onClick = { onToggleDspSheet(true) },
                        enabled = !isMetadataOnly,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("full_player_dsp_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.GraphicEq,
                            contentDescription = stringResource(R.string.cd_equalizer),
                            tint = if (!isMetadataOnly && (dspSettings.eqEnabled || dspSettings.spatial8dEnabled || dspSettings.djModeEnabled || dspSettings.playbackSpeed != 1.0f || dspSettings.playbackPitch != 1.0f)) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onBackground
                            },
                        )
                    }

                    IconButton(
                        onClick = { onToggleSleepTimerSheet(true) },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("full_player_sleep_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Bedtime,
                            contentDescription = stringResource(R.string.cd_sleep_timer),
                            tint = if (sleepTimer.isActive) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onBackground
                            },
                        )
                    }

                    IconButton(
                        onClick = { onToggleLyricsSheet(!isLyricsSheetOpen) },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("full_player_lyrics_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lyrics,
                            contentDescription = stringResource(R.string.cd_lyrics),
                            tint = if (isLyricsSheetOpen) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onBackground
                            },
                        )
                    }

                    if (!track.isPodcastEpisode) {
                        IconButton(
                            onClick = onStartRadio,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("full_player_radio_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Radio,
                                contentDescription = stringResource(R.string.action_start_radio),
                                tint = if (autoplayEnabled) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onBackground
                                },
                            )
                        }
                    }

                    IconButton(
                        onClick = onOpenOutputPicker,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("full_player_output_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SpeakerGroup,
                            contentDescription = stringResource(R.string.cd_audio_output),
                            tint = if (hasSelectedOutputDevice) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onBackground
                            },
                        )
                    }

                    IconButton(
                        onClick = { onToggleQueueSheet(true) },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("full_player_queue_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.QueueMusic,
                            contentDescription = stringResource(R.string.cd_queue),
                            tint = MaterialTheme.colorScheme.onBackground,
                        )
                    }

                    IconButton(
                        onClick = { onOpenTrackDetail(track.id) },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("full_player_more_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreHoriz,
                            contentDescription = stringResource(R.string.cd_more_options),
                            tint = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                }
            }
        }

        if (isQueueSheetOpen) {
            ModalBottomSheet(
                onDismissRequest = { onToggleQueueSheet(false) },
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.section_queue),
                            style = MaterialTheme.typography.titleLarge,
                        )
                        if (queue.isNotEmpty()) {
                            TextButton(
                                onClick = onClearQueue,
                                modifier = Modifier.testTag("queue_clear_button"),
                            ) {
                                Text(stringResource(R.string.action_clear_queue))
                            }
                        }
                    }
                    if (queue.isEmpty()) {
                        Text(
                            text = stringResource(R.string.queue_empty_message),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 24.dp),
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(360.dp),
                        ) {
                            itemsIndexed(queue, key = { idx, item -> "${idx}_${item.id}" }) { idx, item ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(modifier = Modifier.weight(1f)) {
                                        TrackRowItem(
                                            track = item,
                                            isCurrent = idx == currentTrackIndex,
                                            showDuration = false,
                                            onClick = {
                                                onSelectQueueTrack(item)
                                                onToggleQueueSheet(false)
                                            },
                                        )
                                    }
                                    IconButton(
                                        onClick = { onMoveQueueItem(idx, idx - 1) },
                                        enabled = idx > 0,
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("queue_move_up_$idx"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.KeyboardArrowUp,
                                            contentDescription = stringResource(R.string.cd_move_queue_up),
                                        )
                                    }
                                    IconButton(
                                        onClick = { onMoveQueueItem(idx, idx + 1) },
                                        enabled = idx < queue.lastIndex,
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("queue_move_down_$idx"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.KeyboardArrowDown,
                                            contentDescription = stringResource(R.string.cd_move_queue_down),
                                        )
                                    }
                                    IconButton(
                                        onClick = { onRemoveQueueItem(idx) },
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("queue_remove_$idx"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = stringResource(R.string.cd_remove_from_queue),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (isDspSheetOpen) {
            BackHandler { onToggleDspSheet(false) }
            val resolvedCallbacks = effectsCallbacks ?: EffectsSheetCallbacks(
                onToggleEq = onToggleEq,
                onSelectPreset = onSelectEqPreset,
                onBandGainChange = onEqBandGainChange,
                onBassBoostChange = onBassBoostChange,
                onPreampChange = onPreampChange,
                onToggleGapless = onToggleGapless,
                onCrossfadeChange = onCrossfadeChange,
                onToggleLoudnessNorm = onToggleLoudnessNorm,
                onToggleBitPerfect = onToggleBitPerfectUsb,
                onToggleAutoplay = onToggleAutoplay,
                onSpeedChange = onSpeedChange,
                onPitchChange = onPitchChange,
                onResetSpeedPitch = onResetSpeedPitch,
                onToggleSpatial8d = onToggleSpatial8d,
                onSpatial8dIntensityChange = onSpatial8dIntensityChange,
                onResetSpatial8d = onResetSpatial8d,
                onToggleDjMode = onToggleDjMode,
                onDjDurationChange = onDjDurationChange,
                onToggleDjBpmAware = onToggleDjBpmAware,
                onResetDjMode = onResetDjMode,
                onOpenOutputPicker = {
                    onToggleDspSheet(false)
                    onOpenOutputPicker()
                },
            )
            ModalBottomSheet(
                onDismissRequest = { onToggleDspSheet(false) },
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                FullPlayerEffectsSheet(
                    dsp = dspSettings,
                    profiles = effectsProfiles,
                    activeRoute = activeEngineRoute,
                    activeQualityLabel = activeQualityLabel.ifBlank { track.qualityLabel },
                    capabilities = audioCapabilities,
                    callbacks = resolvedCallbacks.copy(
                        onOpenOutputPicker = {
                            onToggleDspSheet(false)
                            onOpenOutputPicker()
                        },
                    ),
                    autoplayEnabled = autoplayEnabled,
                    effectsDisabled = isMetadataOnly,
                    isPodcastEpisode = track.isPodcastEpisode,
                    currentShowId = track.albumId.takeIf { track.isPodcastEpisode && it.isNotBlank() },
                    currentShowTitle = if (track.isPodcastEpisode) track.albumTitle else "",
                    activeOutputDeviceLabel = activeOutputDeviceLabel,
                    eqStatusSummary = eqStatusSummary,
                    reducedMotion = reducedMotion,
                )
            }
        }

        if (isSleepTimerSheetOpen) {
            BackHandler { onToggleSleepTimerSheet(false) }
            ModalBottomSheet(
                onDismissRequest = { onToggleSleepTimerSheet(false) },
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                SleepTimerSheetContent(
                    sleepTimer = sleepTimer,
                    onSetTimer = onSetSleepTimer,
                    onCancelTimer = onCancelSleepTimer,
                )
            }
        }
    }
}

@Composable
private fun LyricsSheetContent(
    track: UiTrack,
    lyricsState: LyricsUiState,
    progressMs: Long,
    onSeekToMs: (Long) -> Unit,
    onRefresh: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.lyrics_title),
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = "${track.title} · ${track.artistName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (lyricsState is LyricsUiState.Available) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        text = lyricsState.document.source.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            IconButton(
                onClick = onRefresh,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("lyrics_refresh_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.lyrics_refresh),
                )
            }
        }

        when (lyricsState) {
            LyricsUiState.Idle,
            LyricsUiState.Loading -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    Spacer(modifier = Modifier.size(12.dp))
                    Text(
                        text = stringResource(R.string.lyrics_loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            is LyricsUiState.Empty -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.lyrics_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    OutlinedButton(onClick = onRefresh) {
                        Text(stringResource(R.string.lyrics_refresh))
                    }
                }
            }

            is LyricsUiState.Available -> {
                val doc = lyricsState.document
                if (doc.isSynced) {
                    Text(
                        text = stringResource(R.string.lyrics_tap_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val activeIndex = remember(doc, progressMs) {
                    if (doc.isSynced) LyricsParser.findActiveLineIndex(doc.lines, progressMs) else -1
                }
                val listState = rememberLazyListState()
                LaunchedEffect(activeIndex) {
                    if (activeIndex >= 0) {
                        listState.animateScrollToItem((activeIndex - 2).coerceAtLeast(0))
                    }
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(380.dp)
                        .testTag("lyrics_list"),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(doc.lines, key = { idx, line -> "${idx}_${line.timestampMs}" }) { idx, line ->
                        val isActive = idx == activeIndex
                        val ts = line.timestampMs
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .then(
                                    if (ts != null) {
                                        Modifier.clickable { onSeekToMs(ts) }
                                    } else {
                                        Modifier
                                    },
                                )
                                .background(
                                    if (isActive) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                    } else {
                                        Color.Transparent
                                    },
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                .testTag("lyrics_line_$idx"),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            if (ts != null) {
                                Text(
                                    text = formatSeconds((ts / 1000L).toInt()),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isActive) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                            Text(
                                text = line.text,
                                style = if (isActive) {
                                    MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                                } else {
                                    MaterialTheme.typography.bodyLarge
                                },
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onBackground.copy(alpha = if (doc.isSynced) 0.72f else 0.92f)
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SleepTimerSheetContent(
    sleepTimer: SleepTimerState,
    onSetTimer: (minutes: Int, endOfTrack: Boolean) -> Unit,
    onCancelTimer: () -> Unit,
) {
    var customMinutes by remember { mutableIntStateOf(20) }
    val presets = listOf(15, 30, 45, 60)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = stringResource(R.string.sleep_timer_title),
            style = MaterialTheme.typography.titleLarge,
        )

        if (sleepTimer.isActive) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = when (sleepTimer.mode) {
                            SleepTimerMode.COUNTDOWN -> stringResource(
                                R.string.sleep_timer_remaining_fmt,
                                formatSeconds(sleepTimer.remainingSeconds),
                            )
                            SleepTimerMode.END_OF_TRACK -> stringResource(R.string.sleep_timer_end_of_track)
                            SleepTimerMode.OFF -> stringResource(R.string.sleep_timer_off)
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    TextButton(
                        onClick = onCancelTimer,
                        modifier = Modifier.testTag("sleep_timer_cancel_button"),
                    ) {
                        Text(stringResource(R.string.sleep_timer_cancel))
                    }
                }
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            presets.forEach { mins ->
                FilterChip(
                    selected = sleepTimer.mode == SleepTimerMode.COUNTDOWN && sleepTimer.totalMinutes == mins,
                    onClick = { onSetTimer(mins, false) },
                    label = { Text(stringResource(R.string.sleep_timer_minutes_fmt, mins)) },
                    modifier = Modifier.testTag("sleep_timer_preset_$mins"),
                )
            }
            FilterChip(
                selected = sleepTimer.mode == SleepTimerMode.END_OF_TRACK,
                onClick = { onSetTimer(0, true) },
                label = { Text(stringResource(R.string.sleep_timer_end_of_track)) },
                modifier = Modifier.testTag("sleep_timer_eot_chip"),
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.sleep_timer_custom_fmt, customMinutes),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Button(
                    onClick = { onSetTimer(customMinutes, false) },
                    modifier = Modifier.testTag("sleep_timer_custom_button"),
                ) {
                    Text(stringResource(R.string.sleep_timer_start_custom))
                }
            }
            Slider(
                value = customMinutes.toFloat(),
                onValueChange = { customMinutes = (it.toInt() / 5).coerceAtLeast(1) * 5 },
                valueRange = 5f..120f,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("sleep_timer_custom_slider"),
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun PlayerControlsSection(
    track: UiTrack,
    isPlaying: Boolean,
    progressSeconds: Int,
    isLiked: Boolean,
    repeatMode: RepeatMode,
    buttonTint: Color,
    onTogglePlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Int) -> Unit,
    onToggleLike: () -> Unit,
    onCycleRepeat: () -> Unit,
    onOpenArtist: () -> Unit,
    playbackEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val duration = track.durationSeconds.coerceAtLeast(1)

    Column(
        modifier = modifier.widthIn(max = 460.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = track.title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = track.artistName,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .clickable(onClick = onOpenArtist)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )

        Spacer(modifier = Modifier.height(16.dp))

        Slider(
            value = progressSeconds.toFloat().coerceIn(0f, duration.toFloat()),
            onValueChange = { onSeek(it.toInt()) },
            valueRange = 0f..duration.toFloat(),
            enabled = playbackEnabled,
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("full_player_seek_slider"),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = formatSeconds(progressSeconds),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = formatSeconds(duration),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(modifier = Modifier.height(20.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            IconButton(
                onClick = onToggleLike,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("full_player_like_button"),
            ) {
                Icon(
                    imageVector = if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    contentDescription = stringResource(R.string.cd_like),
                    tint = if (isLiked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
            }

            IconButton(
                onClick = onPrevious,
                enabled = playbackEnabled,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("full_player_previous_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipPrevious,
                    contentDescription = stringResource(R.string.cd_previous),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(30.dp),
                )
            }

            FilledIconButton(
                onClick = onTogglePlayPause,
                enabled = playbackEnabled,
                shape = CircleShape,
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = buttonTint,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .size(64.dp)
                    .testTag("full_player_play_pause_button"),
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(
                        if (isPlaying) R.string.cd_pause else R.string.cd_play,
                    ),
                    modifier = Modifier.size(32.dp),
                )
            }

            IconButton(
                onClick = onNext,
                enabled = playbackEnabled,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("full_player_next_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipNext,
                    contentDescription = stringResource(R.string.cd_next),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(30.dp),
                )
            }

            IconButton(
                onClick = onCycleRepeat,
                enabled = playbackEnabled,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("full_player_repeat_button"),
            ) {
                val repeatIcon = when (repeatMode) {
                    RepeatMode.ONE -> Icons.Rounded.RepeatOne
                    RepeatMode.OFF, RepeatMode.ALL -> Icons.Rounded.Repeat
                }
                Icon(
                    imageVector = repeatIcon,
                    contentDescription = stringResource(R.string.cd_repeat),
                    tint = if (repeatMode == RepeatMode.OFF) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
        }
    }
}
