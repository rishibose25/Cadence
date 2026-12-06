package com.example.playback

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Policy gate ensuring custom DSP effects (8D spatial movement, EQ, DJ transitions)
 * are applied strictly to local or otherwise authorized audio sources and NEVER
 * to YouTube metadata-only items.
 */
object AudioEffectsPolicy {
    fun isYouTubeMetadataOnlyId(trackId: String?): Boolean {
        if (trackId.isNullOrBlank()) return false
        return trackId.startsWith("ytm:") || trackId.startsWith("yt:")
    }

    fun areAudioEffectsAllowed(trackId: String?): Boolean {
        return !isYouTubeMetadataOnlyId(trackId)
    }
}

enum class DjTransitionMode(val label: String) {
    NORMAL("Normal"),
    CROSSFADE("Crossfade"),
    BPM_AWARE("BPM-Aware"),
}

data class TempoEstimate(
    val bpm: Float,
    val confidence: Float,
) {
    val isReliable: Boolean
        get() = bpm.isFinite() &&
            confidence.isFinite() &&
            bpm in MIN_RELIABLE_BPM..MAX_RELIABLE_BPM &&
            confidence >= MIN_RELIABLE_CONFIDENCE

    companion object {
        const val MIN_RELIABLE_BPM = 60f
        const val MAX_RELIABLE_BPM = 200f
        const val MIN_RELIABLE_CONFIDENCE = 0.65f
    }
}

data class DjTransitionPlan(
    val effectiveMode: DjTransitionMode,
    val durationMs: Long,
    val beatMatched: Boolean,
    val playbackRateRatio: Float,
    val fallbackReason: String? = null,
)

/**
 * Plans DJ transitions honestly:
 * - Normal mode disables DJ transitions.
 * - Crossfade mode provides a smooth equal-power baseline.
 * - BPM-aware alignment is used ONLY when both tracks have reliable tempo estimates within
 *   a safe tempo ratio (0.92..1.08); otherwise falls back cleanly to regular crossfade and
 *   explicitly reports beatMatched = false.
 */
object DjTransitionPlanner {
    const val MIN_DURATION_MS = 2_000L
    const val MAX_DURATION_MS = 12_000L
    const val DEFAULT_DURATION_MS = 6_000L
    const val MIN_SAFE_TEMPO_RATIO = 0.92f
    const val MAX_SAFE_TEMPO_RATIO = 1.08f

    fun plan(
        requestedMode: DjTransitionMode,
        durationMs: Long,
        outgoingTempo: TempoEstimate?,
        incomingTempo: TempoEstimate?,
    ): DjTransitionPlan {
        if (requestedMode == DjTransitionMode.NORMAL || durationMs <= 0L) {
            return DjTransitionPlan(
                effectiveMode = DjTransitionMode.NORMAL,
                durationMs = 0L,
                beatMatched = false,
                playbackRateRatio = 1f,
                fallbackReason = null,
            )
        }

        val clampedDuration = durationMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)
        if (requestedMode == DjTransitionMode.CROSSFADE) {
            return DjTransitionPlan(
                effectiveMode = DjTransitionMode.CROSSFADE,
                durationMs = clampedDuration,
                beatMatched = false,
                playbackRateRatio = 1f,
                fallbackReason = null,
            )
        }

        if (outgoingTempo == null || incomingTempo == null) {
            return DjTransitionPlan(
                effectiveMode = DjTransitionMode.CROSSFADE,
                durationMs = clampedDuration,
                beatMatched = false,
                playbackRateRatio = 1f,
                fallbackReason = "Tempo metadata unavailable; using smooth equal-power crossfade.",
            )
        }

        if (!outgoingTempo.isReliable || !incomingTempo.isReliable) {
            return DjTransitionPlan(
                effectiveMode = DjTransitionMode.CROSSFADE,
                durationMs = clampedDuration,
                beatMatched = false,
                playbackRateRatio = 1f,
                fallbackReason = "Tempo confidence too low; using smooth equal-power crossfade.",
            )
        }

        val ratio = incomingTempo.bpm / outgoingTempo.bpm
        if (!ratio.isFinite() || ratio < MIN_SAFE_TEMPO_RATIO || ratio > MAX_SAFE_TEMPO_RATIO) {
            return DjTransitionPlan(
                effectiveMode = DjTransitionMode.CROSSFADE,
                durationMs = clampedDuration,
                beatMatched = false,
                playbackRateRatio = 1f,
                fallbackReason = "Track tempos differ too widely for beat alignment; using smooth crossfade.",
            )
        }

        // Quantize transition length to whole beats of the outgoing track within safe bounds.
        val beatMs = (60_000f / outgoingTempo.bpm).coerceAtLeast(250f)
        val beats = ((clampedDuration.toFloat() / beatMs) + 0.5f).toInt().coerceAtLeast(4)
        val alignedDurationMs = (beats * beatMs).toLong().coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)

        return DjTransitionPlan(
            effectiveMode = DjTransitionMode.BPM_AWARE,
            durationMs = alignedDurationMs,
            beatMatched = true,
            playbackRateRatio = ratio.coerceIn(MIN_SAFE_TEMPO_RATIO, MAX_SAFE_TEMPO_RATIO),
            fallbackReason = null,
        )
    }
}

sealed interface DjTransitionState {
    data object Idle : DjTransitionState

    data class Active(
        val outgoingTrackId: String,
        val incomingTrackId: String?,
        val plan: DjTransitionPlan,
        val progress: Float,
        val outgoingGain: Float,
        val incomingGain: Float,
    ) : DjTransitionState
}

/**
 * State machine managing DJ transition envelopes and guaranteeing immediate cancellation/reset
 * on user seek, skip, pause, or track change so gain envelopes never get stuck.
 */
class DjTransitionStateMachine {
    var state: DjTransitionState = DjTransitionState.Idle
        private set

    val currentOutgoingGain: Float
        get() = when (val current = state) {
            is DjTransitionState.Idle -> 1f
            is DjTransitionState.Active -> current.outgoingGain
        }

    fun evaluateTick(
        outgoingTrackId: String?,
        incomingTrackId: String?,
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        isPodcast: Boolean,
        requestedMode: DjTransitionMode,
        requestedDurationMs: Long,
        outgoingTempo: TempoEstimate? = null,
        incomingTempo: TempoEstimate? = null,
    ): DjTransitionState {
        if (!isPlaying ||
            isPodcast ||
            outgoingTrackId.isNullOrBlank() ||
            !AudioEffectsPolicy.areAudioEffectsAllowed(outgoingTrackId) ||
            (incomingTrackId != null && !AudioEffectsPolicy.areAudioEffectsAllowed(incomingTrackId)) ||
            requestedMode == DjTransitionMode.NORMAL ||
            durationMs <= 0L
        ) {
            state = DjTransitionState.Idle
            return state
        }

        val plan = DjTransitionPlanner.plan(
            requestedMode = requestedMode,
            durationMs = requestedDurationMs,
            outgoingTempo = outgoingTempo,
            incomingTempo = incomingTempo,
        )
        if (plan.effectiveMode == DjTransitionMode.NORMAL || plan.durationMs <= 0L) {
            state = DjTransitionState.Idle
            return state
        }

        val remainingMs = (durationMs - positionMs).coerceAtLeast(0L)
        if (remainingMs > plan.durationMs || durationMs <= plan.durationMs + 1_000L) {
            state = DjTransitionState.Idle
            return state
        }

        val progress = (1f - (remainingMs.toFloat() / plan.durationMs.toFloat())).coerceIn(0f, 1f)
        val (outGain, inGain) = DjAudioMixer.equalPowerGains(progress)
        state = DjTransitionState.Active(
            outgoingTrackId = outgoingTrackId,
            incomingTrackId = incomingTrackId,
            plan = plan,
            progress = progress,
            outgoingGain = outGain,
            incomingGain = inGain,
        )
        return state
    }

    fun onUserSeek(): DjTransitionState = cancelAndReset()
    fun onUserSkip(): DjTransitionState = cancelAndReset()
    fun onPause(): DjTransitionState = cancelAndReset()
    fun onTrackChanged(): DjTransitionState = cancelAndReset()

    fun cancelAndReset(): DjTransitionState {
        state = DjTransitionState.Idle
        return state
    }
}

/**
 * Equal-power stereo/mono DJ overlap mixer with headroom protection and smooth soft-limiting
 * to prevent clipping during overlapping transitions.
 */
object DjAudioMixer {
    private const val HALF_PI = (PI / 2.0).toFloat()
    private const val OVERLAP_HEADROOM_GAIN = 0.88f

    fun equalPowerGains(progress: Float): Pair<Float, Float> {
        val p = progress.coerceIn(0f, 1f)
        val outGain = cos((p * HALF_PI).toDouble()).toFloat().coerceIn(0f, 1f)
        val inGain = sin((p * HALF_PI).toDouble()).toFloat().coerceIn(0f, 1f)
        return outGain to inGain
    }

    fun mixOverlapSamples(
        outgoing: FloatArray,
        incoming: FloatArray,
        startProgress: Float,
        endProgress: Float,
    ): FloatArray {
        val count = minOf(outgoing.size, incoming.size)
        val output = FloatArray(count)
        if (count == 0) return output

        val pStart = startProgress.coerceIn(0f, 1f)
        val pEnd = endProgress.coerceIn(0f, 1f)
        val denom = (count - 1).coerceAtLeast(1).toFloat()

        for (i in 0 until count) {
            val t = i.toFloat() / denom
            val p = pStart + (pEnd - pStart) * t
            val (outGain, inGain) = equalPowerGains(p)
            val a = outgoing[i].let { if (it.isFinite()) it else 0f }
            val b = incoming[i].let { if (it.isFinite()) it else 0f }
            val mixed = (a * outGain + b * inGain) * OVERLAP_HEADROOM_GAIN
            output[i] = Spatial8dProcessor.softLimit(mixed)
        }
        return output
    }
}
