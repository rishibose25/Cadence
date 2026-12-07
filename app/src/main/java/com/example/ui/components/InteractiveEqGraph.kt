package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.playback.EQ_BAND_LABELS
import kotlin.math.roundToInt

/**
 * Interactive draggable 10-band EQ curve canvas.
 *
 * Uses `DrawScope.size` dynamically (zero hardcoded screen pixel assumptions), supports
 * touch-drag and tap directly on any of the 10 ISO frequency bands (31 Hz..16 kHz),
 * respects reduced-motion preferences, and exposes TalkBack state semantics.
 */
@Composable
fun InteractiveEqGraph(
    bandGainsDb: List<Float>,
    enabled: Boolean,
    reducedMotion: Boolean,
    onBandGainChange: (Int, Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    var activeBandIndex by remember { mutableIntStateOf(-1) }
    val safeGains = remember(bandGainsDb) {
        List(10) { idx -> bandGainsDb.getOrElse(idx) { 0f }.coerceIn(-12f, 12f) }
    }

    val primaryColor = if (enabled) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    }
    val secondaryColor = MaterialTheme.colorScheme.tertiary
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    val zeroLineColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.65f)
    val nodeSurface = MaterialTheme.colorScheme.surfaceContainerHighest
    val graphCd = stringResource(R.string.effects_eq_graph_cd)
    val stateSummary = remember(safeGains, enabled) {
        if (!enabled) {
            "Equalizer bypassed"
        } else {
            EQ_BAND_LABELS.indices.joinToString(", ") { i ->
                val v = ((safeGains[i] * 10f).roundToInt()) / 10f
                val sign = if (v > 0f) "+" else ""
                "${EQ_BAND_LABELS[i]} Hz ${sign}${v} dB"
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                        MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ),
            )
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (activeBandIndex in 0..9) {
                    val v = ((safeGains[activeBandIndex] * 10f).roundToInt()) / 10f
                    val sign = if (v > 0f) "+" else ""
                    "${EQ_BAND_LABELS[activeBandIndex]} Hz · ${sign}${v} dB"
                } else {
                    stringResource(R.string.effects_eq_graph_hint)
                },
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (activeBandIndex in 0..9) FontWeight.SemiBold else FontWeight.Normal,
                color = if (activeBandIndex in 0..9) primaryColor else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "±12 dB",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(176.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.65f))
                .semantics {
                    contentDescription = graphCd
                    stateDescription = stateSummary
                }
                .testTag("interactive_eq_graph")
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectTapGestures { offset ->
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        val padX = w * 0.05f
                        val padY = h * 0.10f
                        val usableW = (w - 2f * padX).coerceAtLeast(1f)
                        val usableH = (h - 2f * padY).coerceAtLeast(1f)
                        val bandIdx = (((offset.x - padX) / usableW) * 9f)
                            .roundToInt()
                            .coerceIn(0, 9)
                        val normY = ((offset.y - padY) / usableH).coerceIn(0f, 1f)
                        val gain = ((1f - normY) * 24f - 12f).coerceIn(-12f, 12f)
                        val snapped = (gain * 2f).roundToInt() / 2f
                        activeBandIndex = bandIdx
                        onBandGainChange(bandIdx, snapped)
                    }
                }
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectDragGestures(
                        onDragStart = { start ->
                            val w = size.width.toFloat().coerceAtLeast(1f)
                            val padX = w * 0.05f
                            val usableW = (w - 2f * padX).coerceAtLeast(1f)
                            activeBandIndex = (((start.x - padX) / usableW) * 9f)
                                .roundToInt()
                                .coerceIn(0, 9)
                        },
                        onDragEnd = { activeBandIndex = -1 },
                        onDragCancel = { activeBandIndex = -1 },
                        onDrag = { change, _ ->
                            change.consume()
                            val pos = change.position
                            val w = size.width.toFloat().coerceAtLeast(1f)
                            val h = size.height.toFloat().coerceAtLeast(1f)
                            val padX = w * 0.05f
                            val padY = h * 0.10f
                            val usableW = (w - 2f * padX).coerceAtLeast(1f)
                            val usableH = (h - 2f * padY).coerceAtLeast(1f)
                            val bandIdx = (((pos.x - padX) / usableW) * 9f)
                                .roundToInt()
                                .coerceIn(0, 9)
                            val normY = ((pos.y - padY) / usableH).coerceIn(0f, 1f)
                            val gain = ((1f - normY) * 24f - 12f).coerceIn(-12f, 12f)
                            val snapped = (gain * 2f).roundToInt() / 2f
                            activeBandIndex = bandIdx
                            onBandGainChange(bandIdx, snapped)
                        },
                    )
                },
        ) {
            Canvas(modifier = Modifier.matchParentSize()) {
                val padX = size.width * 0.05f
                val padY = size.height * 0.10f
                val usableW = (size.width - 2f * padX).coerceAtLeast(1f)
                val usableH = (size.height - 2f * padY).coerceAtLeast(1f)
                val zeroY = padY + usableH * 0.5f

                // Horizontal dB gridlines (+12, +6, 0, -6, -12)
                for (step in 0..4) {
                    val y = padY + usableH * (step / 4f)
                    val isZero = step == 2
                    drawLine(
                        color = if (isZero) zeroLineColor else gridColor,
                        start = Offset(padX, y),
                        end = Offset(size.width - padX, y),
                        strokeWidth = if (isZero) 2f else 1f,
                    )
                }

                // Compute 10 band coordinates
                val points = Array(10) { idx ->
                    val x = padX + usableW * (idx / 9f)
                    val normGain = (safeGains[idx] + 12f) / 24f
                    val y = padY + usableH * (1f - normGain)
                    Offset(x, y)
                }

                // Vertical frequency grid lines
                for (pt in points) {
                    drawLine(
                        color = gridColor,
                        start = Offset(pt.x, padY),
                        end = Offset(pt.x, size.height - padY),
                        strokeWidth = 1f,
                    )
                }

                // Smooth cubic Bezier EQ response curve
                val curvePath = Path().apply {
                    moveTo(points[0].x, points[0].y)
                    for (i in 0 until points.lastIndex) {
                        val p0 = points[i]
                        val p1 = points[i + 1]
                        val midX = (p0.x + p1.x) * 0.5f
                        cubicTo(midX, p0.y, midX, p1.y, p1.x, p1.y)
                    }
                }

                // Filled area between curve and 0 dB line
                val fillPath = Path().apply {
                    addPath(curvePath)
                    lineTo(points.last().x, zeroY)
                    lineTo(points.first().x, zeroY)
                    close()
                }
                drawPath(
                    path = fillPath,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            primaryColor.copy(alpha = 0.28f),
                            secondaryColor.copy(alpha = 0.06f),
                            primaryColor.copy(alpha = 0.18f),
                        ),
                        startY = padY,
                        endY = size.height - padY,
                    ),
                )

                drawPath(
                    path = curvePath,
                    color = primaryColor,
                    style = Stroke(
                        width = 3.5f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )

                // Interactive band handles
                points.forEachIndexed { idx, pt ->
                    val isActive = idx == activeBandIndex
                    if (isActive && !reducedMotion) {
                        drawCircle(
                            color = primaryColor.copy(alpha = 0.28f),
                            radius = 18f,
                            center = pt,
                        )
                    }
                    drawCircle(
                        color = nodeSurface,
                        radius = if (isActive) 10f else 8f,
                        center = pt,
                    )
                    drawCircle(
                        color = primaryColor,
                        radius = if (isActive) 10f else 8f,
                        center = pt,
                        style = Stroke(width = if (isActive) 3.5f else 2.5f),
                    )
                }
            }
        }

        // Frequency axis labels
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            EQ_BAND_LABELS.forEach { label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
