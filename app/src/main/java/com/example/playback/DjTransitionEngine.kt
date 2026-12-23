package com.example.playback

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

data class TempoEstimate(
    val bpm: Float?,
    val reliable: Boolean,
)

enum class DjTransitionMode {
    NORMAL,
    CROSSFADE,
    BPM_AWARE,
}

enum class DjTransitionKind {
    NORMAL_PLAYBACK,
    CROSSFADE,
    BPM_ALIGNED_CROSSFADE,
}

data class DjTransitionPlan(
    val kind: DjTransitionKind,
    val durationMs: Long,
    val beatMatched: Boolean,
    val beatOffsetMs: Long = 0L,
)

object DjTransitionPlanner {
    private const val MIN_DURATION_SEC = 1
    private const val MAX_DURATION_SEC = 16
    private const val MAX_BPM_RATIO_DELTA = 0.12f

    fun plan(
        djEnabled: Boolean,
        transitionSeconds: Int,
        bpmAlignRequested: Boolean,
        outgoing: TempoEstimate?,
        incoming: TempoEstimate?,
    ): DjTransitionPlan {
        if (!djEnabled) {
            return DjTransitionPlan(
                kind = DjTransitionKind.NORMAL_PLAYBACK,
                durationMs = 0L,
                beatMatched = false,
                beatOffsetMs = 0L,
            )
        }

        val clampedMs = transitionSeconds.coerceIn(MIN_DURATION_SEC, MAX_DURATION_SEC) * 1_000L
        val outBpm = outgoing?.bpm?.takeIf { outgoing.reliable && it.isFinite() && it > 40f && it < 240f }
        val inBpm = incoming?.bpm?.takeIf { incoming.reliable && it.isFinite() && it > 40f && it < 240f }

        if (bpmAlignRequested && outBpm != null && inBpm != null) {
            val deltaRatio = abs(outBpm - inBpm) / max(1f, min(outBpm, inBpm))
            if (deltaRatio <= MAX_BPM_RATIO_DELTA) {
                val beatOffsetMs = (60_000f / outBpm).roundToLong().coerceAtLeast(1L)
                return DjTransitionPlan(
                    kind = DjTransitionKind.BPM_ALIGNED_CROSSFADE,
                    durationMs = clampedMs,
                    beatMatched = true,
                    beatOffsetMs = beatOffsetMs,
                )
            }
        }

        return DjTransitionPlan(
            kind = DjTransitionKind.CROSSFADE,
            durationMs = clampedMs,
            beatMatched = false,
            beatOffsetMs = 0L,
        )
    }
}

sealed interface DjTransitionState {
    data object Idle : DjTransitionState

    data class Active(
        val outgoingTrackId: String,
        val incomingTrackId: String?,
        val progress: Float,
        val outgoingGain: Float,
        val incomingGain: Float,
        val mode: DjTransitionMode,
    ) : DjTransitionState
}

object DjAudioMixer {
    fun equalPowerGains(progress: Float): Pair<Float, Float> =
        CrossfadeMath.equalPowerGains(progress)
}

class DjTransitionStateMachine {
    private var activeOutgoingTrackId: String? = null

    fun evaluateTick(
        outgoingTrackId: String?,
        incomingTrackId: String?,
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        isPodcast: Boolean,
        requestedMode: DjTransitionMode,
        requestedDurationMs: Long,
    ): DjTransitionState {
        if (
            outgoingTrackId.isNullOrBlank() ||
            !isPlaying ||
            isPodcast ||
            requestedMode == DjTransitionMode.NORMAL ||
            requestedDurationMs <= 0L ||
            durationMs <= requestedDurationMs * 2L ||
            !AudioEffectsPolicy.areAudioEffectsAllowed(outgoingTrackId)
        ) {
            cancelAndReset()
            return DjTransitionState.Idle
        }

        val remainingMs = (durationMs - positionMs).coerceAtLeast(0L)
        if (remainingMs > requestedDurationMs) {
            if (activeOutgoingTrackId == outgoingTrackId) {
                activeOutgoingTrackId = null
            }
            return DjTransitionState.Idle
        }

        activeOutgoingTrackId = outgoingTrackId
        val progress = (1f - (remainingMs.toFloat() / requestedDurationMs.toFloat())).coerceIn(0f, 1f)
        val (outGain, inGain) = DjAudioMixer.equalPowerGains(progress)
        return DjTransitionState.Active(
            outgoingTrackId = outgoingTrackId,
            incomingTrackId = incomingTrackId,
            progress = progress,
            outgoingGain = outGain,
            incomingGain = inGain,
            mode = requestedMode,
        )
    }

    fun onPause() = cancelAndReset()

    fun onUserSeek() = cancelAndReset()

    fun onUserSkip() = cancelAndReset()

    fun onTrackChanged() = cancelAndReset()

    fun cancelAndReset() {
        activeOutgoingTrackId = null
    }
}
