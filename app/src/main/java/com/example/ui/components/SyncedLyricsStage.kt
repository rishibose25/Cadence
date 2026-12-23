package com.example.ui.components

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.lyrics.LyricsParser
import com.example.ui.model.LyricsDocument
import com.example.ui.model.UiTrack
import com.example.ui.model.formatSeconds
import kotlin.math.abs

data class LyricsMotionSpec(
    val screenTransitionMs: Int,
    val lineHighlightMs: Int,
    val scrollAnimationEnabled: Boolean,
    val focusBlurEnabled: Boolean = true,
) {
    /**
     * Computes cinematic depth parameters (alpha, scale, blur radius in dp) for a lyric line
     * relative to the active line distance. Honors [focusBlurEnabled] and reduced motion.
     */
    fun lineDepthStyle(distanceFromActive: Int, isSynced: Boolean): LineDepthStyle {
        if (!isSynced) {
            return LineDepthStyle(alpha = 0.92f, scale = 1.0f, blurRadiusDp = 0f)
        }
        val d = abs(distanceFromActive)
        val alpha = when (d) {
            0 -> 1.0f
            1 -> 0.68f
            2 -> 0.44f
            3 -> 0.30f
            else -> 0.22f
        }
        val scale = when (d) {
            0 -> 1.0f
            1 -> 0.95f
            2 -> 0.91f
            else -> 0.88f
        }
        val blur = if (!focusBlurEnabled) {
            0f
        } else {
            when (d) {
                0 -> 0f
                1 -> 1.2f
                2 -> 2.8f
                else -> 4.2f
            }
        }
        return LineDepthStyle(alpha = alpha, scale = scale, blurRadiusDp = blur)
    }

    companion object {
        fun fromReducedMotion(reducedMotion: Boolean): LyricsMotionSpec = if (reducedMotion) {
            LyricsMotionSpec(
                screenTransitionMs = 0,
                lineHighlightMs = 0,
                scrollAnimationEnabled = false,
                focusBlurEnabled = false,
            )
        } else {
            LyricsMotionSpec(
                screenTransitionMs = 280,
                lineHighlightMs = 240,
                scrollAnimationEnabled = true,
                focusBlurEnabled = true,
            )
        }
    }
}

data class LineDepthStyle(
    val alpha: Float,
    val scale: Float,
    val blurRadiusDp: Float,
)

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
    ambientBackdropActive: Boolean = false,
) {
    val motion = remember(reducedMotion) { LyricsMotionSpec.fromReducedMotion(reducedMotion) }
    var autoFollow by remember(track.id) { mutableStateOf(true) }
    val supportsBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && motion.focusBlurEnabled

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("synced_lyrics_stage"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = track.artistName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (lyricsDocument != null) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                ) {
                    Text(
                        text = stringResource(
                            if (lyricsDocument.isSynced) {
                                R.string.lyrics_badge_line_synced
                            } else {
                                R.string.lyrics_badge_unsynced
                            },
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            IconButton(
                onClick = onRefreshLyrics,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("lyrics_stage_refresh_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.lyrics_refresh),
                )
            }
            IconButton(
                onClick = onCloseLyrics,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("lyrics_stage_close_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.lyrics_close_to_artwork),
                )
            }
        }

        // Cinematic focus-blur lyrics viewport
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            val viewportHeight = maxHeight
            val edgeFadeHeight = (viewportHeight * 0.14f).coerceIn(28.dp, 64.dp)
            val verticalCenterPadding = (viewportHeight * 0.34f).coerceAtLeast(48.dp)

            when {
                isLoading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        Text(
                            text = stringResource(R.string.lyrics_loading),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                lyricsDocument == null || lyricsDocument.lines.isEmpty() -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.lyrics_unavailable),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        OutlinedButton(
                            onClick = onRefreshLyrics,
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        ) {
                            Text(stringResource(R.string.lyrics_refresh))
                        }
                    }
                }

                else -> {
                    val activeIndex = remember(lyricsDocument, progressMs) {
                        if (lyricsDocument.isSynced) {
                            LyricsParser.findActiveLineIndex(lyricsDocument.lines, progressMs)
                        } else {
                            -1
                        }
                    }
                    val listState = rememberLazyListState()
                    val isUserDragging by listState.interactionSource.collectIsDraggedAsState()

                    LaunchedEffect(isUserDragging) {
                        if (isUserDragging && lyricsDocument.isSynced) {
                            autoFollow = false
                        }
                    }

                    // Smoothly center the active line inside the viewport
                    LaunchedEffect(activeIndex, autoFollow, motion.scrollAnimationEnabled) {
                        if (autoFollow && activeIndex >= 0) {
                            val layoutInfo = listState.layoutInfo
                            val visibleItem = layoutInfo.visibleItemsInfo.firstOrNull { it.index == activeIndex }
                            if (visibleItem != null && motion.scrollAnimationEnabled) {
                                val viewportCenter = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2
                                val itemCenter = visibleItem.offset + visibleItem.size / 2
                                val delta = (itemCenter - viewportCenter).toFloat()
                                if (abs(delta) > 4f) {
                                    listState.animateScrollBy(
                                        value = delta,
                                        animationSpec = tween(
                                            durationMillis = motion.screenTransitionMs.coerceAtLeast(180),
                                            easing = FastOutSlowInEasing,
                                        ),
                                    )
                                }
                            } else if (motion.scrollAnimationEnabled) {
                                listState.animateScrollToItem(activeIndex)
                            } else {
                                listState.scrollToItem(activeIndex)
                            }
                        }
                    }

                    val activeLineStateText = stringResource(R.string.lyrics_active_line_state)
                    val bgColor = MaterialTheme.colorScheme.background

                    Box(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .then(
                                    if (ambientBackdropActive) {
                                        Modifier
                                            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                                            .drawWithContent {
                                                drawContent()
                                                drawRect(
                                                    brush = Brush.verticalGradient(
                                                        0.0f to Color.Transparent,
                                                        0.12f to Color.Black,
                                                        0.88f to Color.Black,
                                                        1.0f to Color.Transparent,
                                                    ),
                                                    blendMode = BlendMode.DstIn,
                                                )
                                            }
                                    } else {
                                        Modifier
                                    },
                                )
                                .testTag("lyrics_stage_list"),
                            contentPadding = PaddingValues(
                                top = if (lyricsDocument.isSynced) verticalCenterPadding else 20.dp,
                                bottom = if (lyricsDocument.isSynced) verticalCenterPadding else 20.dp,
                                start = 8.dp,
                                end = 8.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(18.dp),
                        ) {
                            itemsIndexed(
                                items = lyricsDocument.lines,
                                key = { idx, line -> "${idx}_${line.timestampMs}" },
                            ) { idx, line ->
                                val isActive = idx == activeIndex
                                val distance = if (activeIndex >= 0) abs(idx - activeIndex) else 0
                                val targetStyle = remember(distance, lyricsDocument.isSynced, autoFollow, supportsBlur, motion) {
                                    // Unblur gently when the user is browsing manually so every line stays readable
                                    val effectiveBlurEnabled = supportsBlur && autoFollow
                                    val base = motion.lineDepthStyle(distance, lyricsDocument.isSynced)
                                    if (!effectiveBlurEnabled) {
                                        base.copy(
                                            blurRadiusDp = 0f,
                                            alpha = if (!autoFollow && lyricsDocument.isSynced && distance > 0) {
                                                0.78f
                                            } else {
                                                base.alpha
                                            },
                                        )
                                    } else {
                                        base
                                    }
                                }

                                val animDuration = motion.lineHighlightMs
                                val animatedAlpha by animateFloatAsState(
                                    targetValue = targetStyle.alpha,
                                    animationSpec = tween(animDuration, easing = FastOutSlowInEasing),
                                    label = "lyric_alpha",
                                )
                                val animatedScale by animateFloatAsState(
                                    targetValue = targetStyle.scale,
                                    animationSpec = tween(animDuration, easing = FastOutSlowInEasing),
                                    label = "lyric_scale",
                                )
                                val animatedBlur: Dp by animateDpAsState(
                                    targetValue = targetStyle.blurRadiusDp.dp,
                                    animationSpec = tween(animDuration, easing = FastOutSlowInEasing),
                                    label = "lyric_blur",
                                )

                                val ts = line.timestampMs
                                val rowModifier = Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        alpha = animatedAlpha
                                        scaleX = animatedScale
                                        scaleY = animatedScale
                                        transformOrigin = TransformOrigin(0f, 0.5f)
                                    }
                                    .then(
                                        if (supportsBlur && animatedBlur > 0.1.dp) {
                                            Modifier.blur(animatedBlur)
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .clip(RoundedCornerShape(14.dp))
                                    .then(
                                        if (ts != null) {
                                            Modifier.clickable {
                                                autoFollow = true
                                                onSeekToSeconds((ts / 1000L).toInt())
                                            }
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .background(
                                        if (isActive) {
                                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
                                        } else {
                                            Color.Transparent
                                        },
                                    )
                                    .padding(horizontal = 14.dp, vertical = 10.dp)
                                    .semantics {
                                        if (isActive) {
                                            stateDescription = activeLineStateText
                                        }
                                    }
                                    .testTag("lyrics_stage_line_$idx")

                                Row(
                                    modifier = rowModifier,
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Text(
                                        text = line.text,
                                        style = if (isActive) {
                                            MaterialTheme.typography.headlineSmall.copy(
                                                fontWeight = FontWeight.Bold,
                                            )
                                        } else {
                                            MaterialTheme.typography.titleLarge.copy(
                                                fontWeight = FontWeight.Medium,
                                            )
                                        },
                                        color = if (isActive) {
                                            MaterialTheme.colorScheme.onBackground
                                        } else {
                                            MaterialTheme.colorScheme.onBackground.copy(alpha = 0.9f)
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (ts != null && (isActive || !autoFollow)) {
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
                                }
                            }
                        }

                        if (!ambientBackdropActive) {
                            // Top & bottom atmospheric focus scrims for flat opaque backgrounds
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(edgeFadeHeight)
                                    .align(Alignment.TopCenter)
                                    .background(
                                        Brush.verticalGradient(
                                            colors = listOf(bgColor, bgColor.copy(alpha = 0f)),
                                        ),
                                    ),
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(edgeFadeHeight)
                                    .align(Alignment.BottomCenter)
                                    .background(
                                        Brush.verticalGradient(
                                            colors = listOf(bgColor.copy(alpha = 0f), bgColor),
                                        ),
                                    ),
                            )
                        }

                        // Floating resume-sync pill when user scrolls manually
                        androidx.compose.animation.AnimatedVisibility(
                            visible = lyricsDocument.isSynced && !autoFollow,
                            enter = fadeIn(tween(motion.lineHighlightMs)),
                            exit = fadeOut(tween(motion.lineHighlightMs)),
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 8.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shadowElevation = 4.dp,
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 14.dp, end = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.lyrics_follow_paused_hint),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    TextButton(
                                        onClick = { autoFollow = true },
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("lyrics_resume_sync_button"),
                                    ) {
                                        Text(stringResource(R.string.lyrics_resume_sync))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Scrubber and transport controls
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val safeDuration = durationSeconds.coerceAtLeast(1)
            Slider(
                value = progressSeconds.toFloat().coerceIn(0f, safeDuration.toFloat()),
                onValueChange = { onSeekToSeconds(it.toInt()) },
                valueRange = 0f..safeDuration.toFloat(),
                modifier = Modifier.fillMaxWidth(),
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
                    text = formatSeconds(safeDuration),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onSkipPrevious,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipPrevious,
                        contentDescription = stringResource(R.string.cd_previous),
                    )
                }
                Spacer(modifier = Modifier.size(16.dp))
                FilledIconButton(
                    onClick = onTogglePlayPause,
                    modifier = Modifier.size(52.dp),
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(
                            if (isPlaying) R.string.cd_pause else R.string.cd_play,
                        ),
                    )
                }
                Spacer(modifier = Modifier.size(16.dp))
                IconButton(
                    onClick = onSkipNext,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = stringResource(R.string.cd_next),
                    )
                }
            }
        }
    }
}
