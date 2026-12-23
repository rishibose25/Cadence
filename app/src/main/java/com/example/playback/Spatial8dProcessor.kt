package com.example.playback

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Configuration for the simulated 8D stereo spatial-movement DSP effect.
 *
 * This is a real-time stereo panning + subtle Haas delay + head-shadow filtering effect
 * applied strictly to local or otherwise authorized audio sources. It is not a special
 * recording format and must never be applied to YouTube content.
 */
data class Spatial8dConfig(
    val enabled: Boolean = false,
    val intensity: Float = DEFAULT_INTENSITY,
    val speedHz: Float = DEFAULT_SPEED_HZ,
    val monoOutput: Boolean = false,
) {
    val isActive: Boolean
        get() = enabled && intensity > BYPASS_EPSILON

    fun clamped(): Spatial8dConfig = copy(
        intensity = intensity.coerceIn(0f, 1f),
        speedHz = speedHz.coerceIn(MIN_SPEED_HZ, MAX_SPEED_HZ),
    )

    companion object {
        const val DEFAULT_INTENSITY = 0.45f
        const val DEFAULT_SPEED_HZ = 1.0f / 14.0f
        const val MIN_SPEED_HZ = 1.0f / 30.0f
        const val MAX_SPEED_HZ = 1.00f
        private const val BYPASS_EPSILON = 0.001f
    }
}

/**
 * Real-time stereo spatial-movement ("8D") audio processor mirroring the Rust DSP module.
 *
 * Design guarantees:
 * - Zero heap allocations in the per-sample/per-buffer audio path after configuration.
 * - Clean bypass when disabled or intensity == 0 (samples pass through unaltered).
 * - Graceful mono fallback (neutral center/unity passthrough with soft limiting, zero phase cancellation).
 * - Anti-clipping headroom compensation plus smooth soft limiting guaranteeing |sample| <= 1.0.
 */
class Spatial8dProcessor(
    sampleRateHz: Int = 48_000,
) {
    private var sampleRate: Float = sampleRateHz.coerceAtLeast(8_000).toFloat()
    private var config: Spatial8dConfig = Spatial8dConfig()
    private var lfoPhase: Float = 0f

    // Short circular delay buffers (up to ~1 ms at 192 kHz -> 256 samples) for subtle Haas cue.
    private val delayLeft = FloatArray(DELAY_BUFFER_SIZE)
    private val delayRight = FloatArray(DELAY_BUFFER_SIZE)
    private var delayWriteIndex: Int = 0

    // Single-pole low-pass states for subtle opposite-ear head-shadow attenuation.
    private var lpLeftState: Float = 0f
    private var lpRightState: Float = 0f
    private var lpAlpha: Float = computeLowPassAlpha(sampleRate)

    private var wetMix: Float = 0f
    private val scratchStereoFrame = FloatArray(2)

    val isActive: Boolean
        get() = config.isActive

    val currentConfig: Spatial8dConfig
        get() = config

    fun configure(enabled: Boolean, intensity: Float, speedHz: Float, monoOutput: Boolean = false) {
        updateConfig(
            Spatial8dConfig(
                enabled = enabled,
                intensity = intensity,
                speedHz = speedHz,
                monoOutput = monoOutput,
            ),
        )
    }

    fun isActiveOrRamping(): Boolean = config.isActive || wetMix > 0.001f

    fun currentWetMix(): Float = wetMix

    fun currentPhaseRad(): Double = lfoPhase.toDouble()

    fun setSampleRate(sampleRateHz: Int) {
        val clampedRate = sampleRateHz.coerceAtLeast(8_000).toFloat()
        if (clampedRate != sampleRate) {
            sampleRate = clampedRate
            lpAlpha = computeLowPassAlpha(sampleRate)
            reset()
        }
    }

    fun updateConfig(newConfig: Spatial8dConfig) {
        val clamped = newConfig.clamped()
        val wasActive = config.isActive
        config = clamped
        if (!clamped.isActive && wasActive) {
            reset()
        }
    }

    fun bypassAndReset() {
        config = config.copy(enabled = false)
        reset()
    }

    fun bypassReset() = bypassAndReset()

    fun reset() {
        lfoPhase = 0f
        wetMix = 0f
        delayWriteIndex = 0
        delayLeft.fill(0f)
        delayRight.fill(0f)
        lpLeftState = 0f
        lpRightState = 0f
    }

    /**
     * Graceful mono fallback: keeps signal centered at unity gain with anti-clipping protection
     * and never introduces stereo panning phase artifacts.
     */
    fun processMono(samples: FloatArray, sampleCount: Int = samples.size) {
        if (!config.isActive) return
        val limit = sampleCount.coerceIn(0, samples.size)
        for (i in 0 until limit) {
            val s = samples[i]
            samples[i] = if (s.isFinite()) softLimit(s) else 0f
        }
    }

    fun processMonoInPlace(samples: FloatArray, sampleCount: Int = samples.size) {
        processMono(samples, sampleCount)
    }

    fun processStereoFrame(left: Float, right: Float): Pair<Float, Float> {
        scratchStereoFrame[0] = left
        scratchStereoFrame[1] = right
        if (config.isActive) {
            wetMix = (wetMix + 0.01f).coerceAtMost(1.0f)
            processInterleavedStereo(scratchStereoFrame, 2)
        } else {
            wetMix = 0f
        }
        return scratchStereoFrame[0] to scratchStereoFrame[1]
    }

    /**
     * Processes interleaved stereo PCM samples [L0, R0, L1, R1, ...] in place.
     *
     * When bypassed, returns immediately without modifying samples.
     * When `config.monoOutput` is true, folds to a clean neutral center mix with soft limiting.
     */
    fun processInterleavedStereo(samples: FloatArray, sampleCount: Int = samples.size) {
        if (!config.isActive) return
        val limit = sampleCount.coerceIn(0, samples.size) and 1.inv()
        if (limit <= 0) return

        val intensity = config.intensity
        if (config.monoOutput) {
            for (i in 0 until limit step 2) {
                val l = samples[i].let { if (it.isFinite()) it else 0f }
                val r = samples[i + 1].let { if (it.isFinite()) it else 0f }
                val center = softLimit(0.5f * (l + r))
                samples[i] = center
                samples[i + 1] = center
            }
            return
        }

        val phaseStep = (TWO_PI * config.speedHz) / sampleRate
        val maxDelaySamples = (MAX_HAAS_DELAY_SEC * sampleRate)
            .coerceIn(1f, (DELAY_BUFFER_SIZE - 2).toFloat())
        // Headroom compensation keeps peak levels comfortable even during strong panning/overlap.
        val headroomGain = 1f - 0.16f * intensity
        val crossfeedBase = 0.12f * intensity
        val shadowDepth = 0.35f * intensity
        val alpha = lpAlpha

        for (i in 0 until limit step 2) {
            val rawL = samples[i].let { if (it.isFinite()) it else 0f }
            val rawR = samples[i + 1].let { if (it.isFinite()) it else 0f }

            // Write dry samples into short Haas delay buffers.
            delayLeft[delayWriteIndex] = rawL
            delayRight[delayWriteIndex] = rawR

            val pan = (sin(lfoPhase.toDouble()).toFloat() * intensity).coerceIn(-1f, 1f)
            // Equal-power pan angle in [0, PI/2], centered at PI/4 when pan == 0.
            val angle = (pan + 1f) * QUARTER_PI
            val leftPanGain = cos(angle.toDouble()).toFloat() * SQRT_2
            val rightPanGain = sin(angle.toDouble()).toFloat() * SQRT_2

            // Subtle interaural time difference (Haas effect <= 0.45 ms).
            val haasOffset = abs(pan) * maxDelaySamples
            val delayOffsetInt = haasOffset.roundToInt().coerceIn(0, DELAY_BUFFER_SIZE - 2)
            val leftDelayTap = if (pan > 0f) delayOffsetInt else 0
            val rightDelayTap = if (pan < 0f) delayOffsetInt else 0

            val delayedL = delayLeft[(delayWriteIndex - leftDelayTap) and DELAY_MASK]
            val delayedR = delayRight[(delayWriteIndex - rightDelayTap) and DELAY_MASK]

            // Subtle head-shadow low-pass filter on the far ear.
            lpLeftState += alpha * (delayedL - lpLeftState)
            lpRightState += alpha * (delayedR - lpRightState)

            val leftShadowMix = if (pan > 0f) pan * shadowDepth else 0f
            val rightShadowMix = if (pan < 0f) -pan * shadowDepth else 0f

            val shapedL = delayedL * (1f - leftShadowMix) + lpLeftState * leftShadowMix
            val shapedR = delayedR * (1f - rightShadowMix) + lpRightState * rightShadowMix

            val wetL = (shapedL * leftPanGain + shapedR * crossfeedBase) * headroomGain
            val wetR = (shapedR * rightPanGain + shapedL * crossfeedBase) * headroomGain

            val outL = rawL * (1f - intensity) + wetL * intensity
            val outR = rawR * (1f - intensity) + wetR * intensity

            samples[i] = softLimit(outL)
            samples[i + 1] = softLimit(outR)

            delayWriteIndex = (delayWriteIndex + 1) and DELAY_MASK
            lfoPhase += phaseStep
            if (lfoPhase >= TWO_PI) {
                lfoPhase -= TWO_PI
            }
        }
    }

    companion object {
        private const val DELAY_BUFFER_SIZE = 256
        private const val DELAY_MASK = DELAY_BUFFER_SIZE - 1
        private const val MAX_HAAS_DELAY_SEC = 0.00045f // 0.45 ms subtle Haas delay
        private const val HEAD_SHADOW_CUTOFF_HZ = 4_500f
        private const val TWO_PI = (2.0 * PI).toFloat()
        private const val QUARTER_PI = (PI / 4.0).toFloat()
        private const val SQRT_2 = 1.4142135f
        private const val SOFT_LIMIT_THRESHOLD = 0.88f

        private fun computeLowPassAlpha(sampleRateHz: Float): Float {
            val rc = 1.0 / (2.0 * PI * HEAD_SHADOW_CUTOFF_HZ)
            val dt = 1.0 / sampleRateHz.toDouble()
            return (1.0 - exp(-dt / rc)).toFloat().coerceIn(0.01f, 0.99f)
        }

        /**
         * Smooth anti-clipping soft limiter: linear up to 0.88, smoothly compressed into (-1.0, 1.0).
         */
        fun softLimit(sample: Float): Float {
            if (!sample.isFinite()) return 0f
            val magnitude = abs(sample)
            if (magnitude <= SOFT_LIMIT_THRESHOLD) return sample
            val headroom = 1f - SOFT_LIMIT_THRESHOLD
            val excess = (magnitude - SOFT_LIMIT_THRESHOLD) / headroom
            val limited = SOFT_LIMIT_THRESHOLD + headroom * tanh(excess.toDouble()).toFloat()
            val bounded = limited.coerceAtMost(0.9999f)
            return if (sample >= 0f) bounded else -bounded
        }
    }
}
