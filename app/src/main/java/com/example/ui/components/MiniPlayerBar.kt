package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.model.UiTrack
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun MiniPlayerBar(
    track: UiTrack,
    isPlaying: Boolean,
    progressSeconds: Int,
    onExpand: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    isLiked: Boolean = false,
    onToggleLike: (() -> Unit)? = null,
    onPrevious: (() -> Unit)? = null,
    accentColor: Color? = null,
    reducedMotion: Boolean = false,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val horizontalThresholdPx = with(density) { 64.dp.toPx() }
    val verticalExpandThresholdPx = with(density) { 44.dp.toPx() }
    val maxVisualOffsetPx = with(density) { 52.dp.toPx() }

    val baseSurface = MaterialTheme.colorScheme.surfaceContainer
    val targetSurface = if (accentColor != null) {
        lerp(baseSurface, accentColor, 0.14f)
    } else {
        baseSurface
    }
    val surfaceColor by animateColorAsState(
        targetValue = targetSurface,
        animationSpec = tween(durationMillis = if (reducedMotion) 0 else 320),
        label = "mini_player_surface",
    )

    val progress = if (track.durationSeconds > 0) {
        (progressSeconds.toFloat() / track.durationSeconds.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    var rawDragX by remember { mutableFloatStateOf(0f) }
    var rawDragY by remember { mutableFloatStateOf(0f) }
    val visualOffsetX = remember { Animatable(0f) }

    val likePopScale by animateFloatAsState(
        targetValue = if (isLiked) 1.0f else 0.96f,
        animationSpec = if (reducedMotion) {
            tween(0)
        } else {
            spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium)
        },
        label = "mini_player_like_scale",
    )

    LaunchedEffect(track.id) {
        rawDragX = 0f
        if (!reducedMotion) {
            visualOffsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
        } else {
            visualOffsetX.snapTo(0f)
        }
    }

    val peekAction = MiniPlayerGestures.classifyHorizontalSwipe(rawDragX, horizontalThresholdPx)
    val peekAlpha = (abs(rawDragX) / horizontalThresholdPx).coerceIn(0f, 1f)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .background(surfaceColor)
            .navigationBarsPadding()
            .pointerInput(track.id, onNext, onPrevious, horizontalThresholdPx) {
                detectHorizontalDragGestures(
                    onDragStart = { rawDragX = 0f },
                    onDragCancel = {
                        rawDragX = 0f
                        scope.launch {
                            if (reducedMotion) visualOffsetX.snapTo(0f)
                            else visualOffsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                        }
                    },
                    onDragEnd = {
                        when (MiniPlayerGestures.classifyHorizontalSwipe(rawDragX, horizontalThresholdPx)) {
                            MiniPlayerSwipeAction.NEXT -> onNext()
                            MiniPlayerSwipeAction.PREVIOUS -> onPrevious?.invoke()
                            else -> Unit
                        }
                        rawDragX = 0f
                        scope.launch {
                            if (reducedMotion) visualOffsetX.snapTo(0f)
                            else visualOffsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                        }
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        rawDragX += dragAmount
                        val damped = MiniPlayerGestures.rubberBandOffset(rawDragX, maxVisualOffsetPx)
                        scope.launch { visualOffsetX.snapTo(damped) }
                    },
                )
            }
            .pointerInput(track.id, onExpand, verticalExpandThresholdPx) {
                detectVerticalDragGestures(
                    onDragStart = { rawDragY = 0f },
                    onDragCancel = { rawDragY = 0f },
                    onDragEnd = {
                        if (MiniPlayerGestures.classifyVerticalSwipe(rawDragY, verticalExpandThresholdPx) ==
                            MiniPlayerSwipeAction.EXPAND
                        ) {
                            onExpand()
                        }
                        rawDragY = 0f
                    },
                    onVerticalDrag = { change, dragAmount ->
                        if (dragAmount < 0f || rawDragY < 0f) {
                            change.consume()
                            rawDragY += dragAmount
                        }
                    },
                )
            }
            .clickable(onClick = onExpand)
            .testTag("mini_player_bar"),
        color = surfaceColor,
        tonalElevation = 4.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
            )
            Box(modifier = Modifier.fillMaxWidth()) {
                // Subtle directional peek cues during horizontal swipe
                if (peekAlpha > 0.1f && rawDragX > 0f && onPrevious != null) {
                    Icon(
                        imageVector = Icons.Rounded.SkipPrevious,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(
                            alpha = if (peekAction == MiniPlayerSwipeAction.PREVIOUS) 1f else peekAlpha * 0.6f,
                        ),
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 16.dp)
                            .size(24.dp),
                    )
                }
                if (peekAlpha > 0.1f && rawDragX < 0f) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(
                            alpha = if (peekAction == MiniPlayerSwipeAction.NEXT) 1f else peekAlpha * 0.6f,
                        ),
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 16.dp)
                            .size(24.dp),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .offset { IntOffset(x = visualOffsetX.value.roundToInt(), y = 0) }
                        .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ArtworkView(
                        artworkRes = track.artworkRes,
                        artworkUrl = track.artworkUrl,
                        contentDescription = stringResource(R.string.cd_album_artwork, track.title),
                        modifier = Modifier.size(44.dp),
                        shape = RoundedCornerShape(8.dp),
                    )

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = track.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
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

                    if (onToggleLike != null) {
                        val likeStateDesc = stringResource(
                            if (isLiked) R.string.mini_player_liked_state else R.string.mini_player_not_liked_state,
                        )
                        IconButton(
                            onClick = onToggleLike,
                            modifier = Modifier
                                .size(48.dp)
                                .semantics { stateDescription = likeStateDesc }
                                .testTag("mini_player_like"),
                        ) {
                            Icon(
                                imageVector = if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                contentDescription = stringResource(R.string.cd_like),
                                tint = if (isLiked) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.graphicsLayer {
                                    scaleX = likePopScale
                                    scaleY = likePopScale
                                },
                            )
                        }
                    }

                    IconButton(
                        onClick = onTogglePlayPause,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("mini_player_play_pause"),
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = stringResource(
                                if (isPlaying) R.string.cd_pause else R.string.cd_play,
                            ),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }

                    IconButton(
                        onClick = onNext,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("mini_player_next"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SkipNext,
                            contentDescription = stringResource(R.string.cd_next),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}
