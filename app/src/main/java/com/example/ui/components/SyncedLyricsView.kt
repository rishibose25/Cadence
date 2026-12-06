package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.model.LyricsDocument
import com.example.ui.model.LyricsLine
import com.example.ui.model.UiTrack
import com.example.ui.model.formatSeconds
import kotlinx.coroutines.launch

/**
 * Original dark Material 3 synced lyrics view embedded smoothly inside the full player.
 *
 * Design principles:
 * - Strictly synced to player media position (`progressMs`), never an animation clock.
 * - Restrained motion: gentle fade, slight scale (~1.03x), and primary-tinted accent rail
 *   on the active line while keeping surrounding lines legible.
 * - Word-by-word emphasis ONLY when the lyric source provides explicit word timestamps.
 * - Unsynchronized lyrics display as clean, readable paragraphs with normal scrolling
 *   and zero false karaoke highlighting.
 * - Manual drag pauses automatic follow-scroll without snapping back on release;
 *   a clear "Resume sync" control re-engages gentle follow-scroll.
 * - Respects system reduced-motion settings and NEVER moves TalkBack focus on lyric updates.
 */
@Composable
fun SyncedLyricsStage(
    track: UiTrack,
    lyricsDocument: LyricsDocument?,
    isLoading: Boolean,
    isPlaying: Boolean,
    progressMs: Long,
    progressSeconds: Int,
    durationSeconds: Int,
    reducedMotion: Boolean,
    onCloseLyrics: () -> Unit,
    onRefreshLyrics: () -> Unit,
    onSeekToSeconds: (Int) -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipPrevious: () -> Unit,
    onSkipNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val motion = remember(reducedMotion) { LyricsMotionSpec.fromReducedMotion(reducedMotion) }
    val coordinator = remember { SyncedLyricsStateCoordinator() }
    var viewportState by remember { mutableStateOf(coordinator.state) }
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    val lyricsStageCd = stringResource(R.string.lyrics_stage_cd)
    val activeLineStateLabel = stringResource(R.string.lyrics_active_line_state)

    // Re-sync coordinator cleanly whenever the track or parsed lyrics document changes.
    LaunchedEffect(track.id, lyricsDocument) {
        viewportState = coordinator.onDocumentChanged(track.id, lyricsDocument)
        if (lyricsDocument != null && lyricsDocument.lines.isNotEmpty()) {
            viewportState = coordinator.onPlaybackPositionChanged(progressMs)
        }
    }

    // Drive active lyric line and optional word highlight strictly from player media position.
    LaunchedEffect(progressMs, lyricsDocument) {
        viewportState = coordinator.onPlaybackPositionChanged(progressMs)
    }

    // Detect genuine manual user drags only (never triggered by programmatic auto-scroll).
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    viewportState = coordinator.onUserDragStarted()
                }
                is DragInteraction.Stop,
                is DragInteraction.Cancel,
                -> {
                    viewportState = coordinator.onUserDragEnded()
                }
            }
        }
    }

    // Gently reposition the active line into the upper-middle reading zone when following.
    LaunchedEffect(viewportState.autoScrollTargetIndex, motion.animateScroll) {
        val target = viewportState.autoScrollTargetIndex ?: return@LaunchedEffect
        val doc = lyricsDocument ?: return@LaunchedEffect
        if (target in doc.lines.indices) {
            val anchorIndex = (target - 1).coerceAtLeast(0)
            if (motion.animateScroll) {
                listState.animateScrollToItem(index = anchorIndex, scrollOffset = 0)
            } else {
                listState.scrollToItem(index = anchorIndex, scrollOffset = 0)
            }
        }
        viewportState = coordinator.consumeAutoScrollTarget()
    }

    val surfaceColor = MaterialTheme.colorScheme.surface
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val primaryColor = MaterialTheme.colorScheme.primary
    val isMetadataOnly = track.isMetadataOnly

    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 640.dp)
            .semantics { contentDescription = lyricsStageCd }
            .testTag("synced_lyrics_stage"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Track continuity header with mini artwork, sync mode badge, refresh, and artwork toggle.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ArtworkView(
                artworkRes = track.artworkRes,
                artworkUrl = track.artworkUrl,
                contentDescription = track.title,
                modifier = Modifier.size(48.dp),
                shape = RoundedCornerShape(10.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = track.artistName,
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (lyricsDocument != null && lyricsDocument.lines.isNotEmpty()) {
                        val badgeText = when {
                            viewportState.hasAnyWordTimestamps -> stringResource(R.string.lyrics_badge_word_synced)
                            viewportState.isSynced -> stringResource(R.string.lyrics_badge_line_synced)
                            else -> stringResource(R.string.lyrics_badge_unsynced)
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Text(
                                text = badgeText,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (viewportState.isSynced) primaryColor else onSurfaceVariant,
                                modifier = Modifier
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                    .testTag("lyrics_sync_mode_badge"),
                            )
                        }
                    }
                }
            }
            IconButton(
                onClick = onRefreshLyrics,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("lyrics_refresh_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.lyrics_refresh),
                    tint = onSurface,
                )
            }
            IconButton(
                onClick = onCloseLyrics,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("lyrics_close_to_artwork_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Album,
                    contentDescription = stringResource(R.string.lyrics_close_to_artwork),
                    tint = primaryColor,
                )
            }
        }

        // Main reading viewport with subtle top/bottom edge feathering and floating Resume sync action.
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when {
                isLoading -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(color = primaryColor)
                            Text(
                                text = stringResource(R.string.lyrics_loading),
                                style = MaterialTheme.typography.bodyMedium,
                                color = onSurfaceVariant,
                            )
                        }
                    }
                }

                lyricsDocument == null || lyricsDocument.lines.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(horizontal = 24.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.lyrics_unavailable),
                                style = MaterialTheme.typography.titleMedium,
                                color = onSurface,
                            )
                        }
                    }
                }

                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("lyrics_lazy_list"),
                        contentPadding = PaddingValues(top = 28.dp, bottom = 76.dp),
                        verticalArrangement = Arrangement.spacedBy(
                            if (viewportState.isSynced) 18.dp else 12.dp,
                        ),
                    ) {
                        itemsIndexed(
                            items = lyricsDocument.lines,
                            key = { idx, line -> "${track.id}_${idx}_${line.timestampMs ?: -1L}" },
                        ) { idx, line ->
                            if (viewportState.isSynced) {
                                SyncedLyricLineItem(
                                    index = idx,
                                    line = line,
                                    activeIndex = viewportState.activeLineIndex,
                                    activeWordIndex = if (idx == viewportState.activeLineIndex) {
                                        viewportState.activeWordIndex
                                    } else {
                                        -1
                                    },
                                    motion = motion,
                                    activeStateLabel = activeLineStateLabel,
                                    seekEnabled = !isMetadataOnly && line.timestampMs != null,
                                    onTapLine = { tsMs ->
                                        onSeekToSeconds((tsMs / 1_000L).toInt())
                                        viewportState = coordinator.onResumeFollowRequested()
                                    },
                                )
                            } else {
                                UnsyncedLyricLineItem(
                                    index = idx,
                                    line = line,
                                )
                            }
                        }
                    }
                }
            }

            // Subtle top & bottom gradient scrims for clean Material 3 reading depth.
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(24.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(surfaceColor.copy(alpha = 0.72f), Color.Transparent),
                        ),
                    ),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(32.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, surfaceColor.copy(alpha = 0.85f)),
                        ),
                    ),
            )

            // Explicit Resume sync control when the user scrolls manually.
            androidx.compose.animation.AnimatedVisibility(
                visible = viewportState.showResumeFollowAction && viewportState.isSynced,
                enter = fadeIn(animationSpec = tween(durationMillis = motion.lineEmphasisMs)),
                exit = fadeOut(animationSpec = tween(durationMillis = motion.lineEmphasisMs)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
            ) {
                FilledTonalButton(
                    onClick = {
                        viewportState = coordinator.onResumeFollowRequested()
                        val target = viewportState.autoScrollTargetIndex
                        val doc = lyricsDocument
                        if (target != null && doc != null && target in doc.lines.indices) {
                            coroutineScope.launch {
                                val anchor = (target - 1).coerceAtLeast(0)
                                if (motion.animateScroll) {
                                    listState.animateScrollToItem(anchor)
                                } else {
                                    listState.scrollToItem(anchor)
                                }
                                viewportState = coordinator.consumeAutoScrollTarget()
                            }
                        }
                    },
                    modifier = Modifier.testTag("lyrics_resume_sync_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MyLocation,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = stringResource(R.string.lyrics_resume_sync))
                }
            }
        }

        // Compact persistent playback transport bar so track & position stay controllable.
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val safeDuration = durationSeconds.coerceAtLeast(1)
                Slider(
                    value = progressSeconds.coerceIn(0, safeDuration).toFloat(),
                    onValueChange = { onSeekToSeconds(it.toInt()) },
                    valueRange = 0f..safeDuration.toFloat(),
                    enabled = !isMetadataOnly,
                    colors = SliderDefaults.colors(
                        thumbColor = primaryColor,
                        activeTrackColor = primaryColor,
                        inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("lyrics_transport_scrubber"),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = formatSeconds(progressSeconds),
                        style = MaterialTheme.typography.labelSmall,
                        color = onSurfaceVariant,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        IconButton(
                            onClick = onSkipPrevious,
                            enabled = !isMetadataOnly,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("lyrics_transport_prev_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SkipPrevious,
                                contentDescription = stringResource(R.string.cd_previous),
                                tint = onSurface,
                            )
                        }
                        FilledIconButton(
                            onClick = onTogglePlayPause,
                            enabled = !isMetadataOnly,
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = primaryColor,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            shape = CircleShape,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("lyrics_transport_play_pause_button"),
                        ) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (isPlaying) {
                                    stringResource(R.string.cd_pause)
                                } else {
                                    stringResource(R.string.cd_play)
                                },
                            )
                        }
                        IconButton(
                            onClick = onSkipNext,
                            enabled = !isMetadataOnly,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("lyrics_transport_next_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SkipNext,
                                contentDescription = stringResource(R.string.cd_next),
                                tint = onSurface,
                            )
                        }
                    }
                    Text(
                        text = formatSeconds(durationSeconds),
                        style = MaterialTheme.typography.labelSmall,
                        color = onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SyncedLyricLineItem(
    index: Int,
    line: LyricsLine,
    activeIndex: Int,
    activeWordIndex: Int,
    motion: LyricsMotionSpec,
    activeStateLabel: String,
    seekEnabled: Boolean,
    onTapLine: (Long) -> Unit,
) {
    val isActive = index == activeIndex
    val targetAlpha = lyricLineOpacity(index, activeIndex, isSynced = true)
    val targetScale = if (isActive) motion.activeScale else 1.0f

    val animatedAlpha by animateFloatAsState(
        targetValue = targetAlpha,
        animationSpec = tween(durationMillis = motion.lineEmphasisMs, easing = FastOutSlowInEasing),
        label = "lyric_line_alpha",
    )
    val animatedScale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = tween(durationMillis = motion.lineEmphasisMs, easing = FastOutSlowInEasing),
        label = "lyric_line_scale",
    )
    val animatedTextColor by animateColorAsState(
        targetValue = if (isActive) {
            MaterialTheme.colorScheme.onSurface
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = tween(durationMillis = motion.lineEmphasisMs),
        label = "lyric_line_color",
    )
    val accentRailColor by animateColorAsState(
        targetValue = if (isActive) {
            MaterialTheme.colorScheme.primary
        } else {
            Color.Transparent
        },
        animationSpec = tween(durationMillis = motion.lineEmphasisMs),
        label = "lyric_rail_color",
    )

    val timestampLabel = line.timestampMs?.let { formatSeconds((it / 1_000L).toInt()) }
    val seekCd = timestampLabel?.let { stringResource(R.string.lyrics_tap_to_seek_cd, it) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .then(
                if (seekEnabled && line.timestampMs != null) {
                    Modifier.clickable(onClickLabel = seekCd) { onTapLine(line.timestampMs) }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {
                if (isActive) {
                    stateDescription = activeStateLabel
                }
            }
            .testTag("lyrics_line_$index"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(if (isActive) 28.dp else 18.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(accentRailColor),
        )

        val primaryColor = MaterialTheme.colorScheme.primary
        val onSurface = MaterialTheme.colorScheme.onSurface
        val mutedWordColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)

        if (isActive && line.hasWordTimestamps && activeWordIndex >= 0) {
            val annotated = buildAnnotatedString {
                line.words.forEachIndexed { wordIdx, word ->
                    if (wordIdx > 0) append(' ')
                    val style = when {
                        wordIdx == activeWordIndex -> SpanStyle(
                            color = primaryColor,
                            fontWeight = FontWeight.Bold,
                        )
                        wordIdx < activeWordIndex -> SpanStyle(
                            color = onSurface,
                            fontWeight = FontWeight.SemiBold,
                        )
                        else -> SpanStyle(
                            color = mutedWordColor,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    withStyle(style) {
                        append(word.text)
                    }
                }
            }
            Text(
                text = annotated,
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontSize = 22.sp,
                    lineHeight = 30.sp,
                ),
                modifier = Modifier
                    .weight(1f)
                    .graphicsLayer {
                        alpha = animatedAlpha
                        scaleX = animatedScale
                        scaleY = animatedScale
                        transformOrigin = TransformOrigin(0f, 0.5f)
                    },
            )
        } else {
            Text(
                text = line.text,
                style = if (isActive) {
                    MaterialTheme.typography.headlineSmall.copy(
                        fontSize = 22.sp,
                        lineHeight = 30.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                } else {
                    MaterialTheme.typography.titleMedium.copy(
                        fontSize = 18.sp,
                        lineHeight = 26.sp,
                        fontWeight = FontWeight.Normal,
                    )
                },
                color = animatedTextColor,
                modifier = Modifier
                    .weight(1f)
                    .graphicsLayer {
                        alpha = animatedAlpha
                        scaleX = animatedScale
                        scaleY = animatedScale
                        transformOrigin = TransformOrigin(0f, 0.5f)
                    },
            )
        }
    }
}

@Composable
private fun UnsyncedLyricLineItem(
    index: Int,
    line: LyricsLine,
) {
    Text(
        text = line.text,
        style = MaterialTheme.typography.bodyLarge.copy(
            fontSize = 17.sp,
            lineHeight = 26.sp,
        ),
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.90f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .testTag("lyrics_unsynced_line_$index"),
    )
}
