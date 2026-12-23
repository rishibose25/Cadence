package com.example.ui.components

import kotlin.math.abs
import kotlin.math.sign

enum class MiniPlayerSwipeAction {
    NONE,
    NEXT,
    PREVIOUS,
    EXPAND,
}

/**
 * Pure gesture classification helpers for MiniPlayerBar so swipe direction, thresholds,
 * and tactile rubber-band resistance can be unit-tested deterministically.
 */
object MiniPlayerGestures {
    fun classifyHorizontalSwipe(
        totalDragPx: Float,
        thresholdPx: Float,
    ): MiniPlayerSwipeAction {
        if (thresholdPx <= 0f) return MiniPlayerSwipeAction.NONE
        return when {
            totalDragPx <= -thresholdPx -> MiniPlayerSwipeAction.NEXT
            totalDragPx >= thresholdPx -> MiniPlayerSwipeAction.PREVIOUS
            else -> MiniPlayerSwipeAction.NONE
        }
    }

    fun classifyVerticalSwipe(
        totalDragPx: Float,
        thresholdPx: Float,
    ): MiniPlayerSwipeAction {
        if (thresholdPx <= 0f) return MiniPlayerSwipeAction.NONE
        return if (totalDragPx <= -thresholdPx) {
            MiniPlayerSwipeAction.EXPAND
        } else {
            MiniPlayerSwipeAction.NONE
        }
    }

    /**
     * Smooth asymptotic rubber-band resistance curve for horizontal drag feedback.
     */
    fun rubberBandOffset(
        rawDragPx: Float,
        maxVisualOffsetPx: Float,
    ): Float {
        if (maxVisualOffsetPx <= 0f || rawDragPx == 0f) return 0f
        val absDrag = abs(rawDragPx)
        val damped = maxVisualOffsetPx * (absDrag / (absDrag + maxVisualOffsetPx * 1.4f))
        return damped * rawDragPx.sign
    }
}
