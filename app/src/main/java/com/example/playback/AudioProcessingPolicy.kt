package com.example.playback

import kotlin.math.abs

/**
 * Resolved audio processing routing decision enforcing strict mutual exclusion:
 * 1) Cadence unified DSP (`cadence_dsp`) vs. optional Android System Equalizer (never both).
 * 2) Active audio processing (`Processed`) vs. Bit-Perfect USB DAC output (never both).
 * 3) Hardware Audio Offload disabled whenever any audio processing is active so ExoPlayer
 *    routes PCM through `CadenceDspAudioProcessor` instead of bypassing to offload HAL.
 */
data class AudioProcessingDecision(
    val cadenceDspActive: Boolean,
    val systemEqActive: Boolean,
    val disableAudioOffload: Boolean,
    val allowBitPerfectUsb: Boolean,
    val isProcessed: Boolean,
    val activeEngineOwner: String,
)

object AudioProcessingPolicy {

    /**
     * Evaluates deterministic processing ownership for the active track and settings.
     */
    fun evaluate(
        settings: DspSettings,
        effectsAllowedForTrack: Boolean,
        isRustOboeActive: Boolean,
        trackLoudnessOffsetDb: Float = 0f,
    ): AudioProcessingDecision {
        val c = settings.clamped()
        if (!effectsAllowedForTrack) {
            return AudioProcessingDecision(
                cadenceDspActive = false,
                systemEqActive = false,
                disableAudioOffload = false,
                allowBitPerfectUsb = c.bitPerfectUsbRequested,
                isProcessed = false,
                activeEngineOwner = "Bypassed",
            )
        }

        val speedOrPitchModified = abs(c.playbackSpeed - 1.0f) > 0.01f || abs(c.playbackPitch - 1.0f) > 0.01f
        val rgOffsetActive = c.loudnessNormalizationEnabled && abs(trackLoudnessOffsetDb) > 0.05f
        val anyCadenceEffectRequested =
            c.effectsEnabled ||
                c.eqEnabled ||
                c.bassBoostDb > 0.05f ||
                abs(c.preampDb) > 0.05f ||
                c.hasAnyB3EffectActive() ||
                rgOffsetActive

        // Optional "Use system equalizer" is mutually exclusive with Cadence's internal DSP.
        val systemEqActive = c.useSystemEqualizer && !isRustOboeActive && (c.eqEnabled || c.bassBoostDb > 0.05f)
        val cadenceDspActive = !c.useSystemEqualizer && anyCadenceEffectRequested
        val isProcessed = cadenceDspActive || systemEqActive || speedOrPitchModified || c.systemSpatializerEnabled
        val disableAudioOffload = cadenceDspActive || systemEqActive || speedOrPitchModified

        // Bit-Perfect mode and active audio processing are strictly mutually exclusive.
        val allowBitPerfectUsb = c.bitPerfectUsbRequested && !isProcessed

        val owner = when {
            systemEqActive -> "System Equalizer"
            cadenceDspActive && isRustOboeActive -> "Rust DSP (Oboe)"
            cadenceDspActive -> "Cadence DSP (ExoPlayer)"
            speedOrPitchModified -> "Tempo/Pitch"
            else -> "Bit-Exact Bypass"
        }

        return AudioProcessingDecision(
            cadenceDspActive = cadenceDspActive,
            systemEqActive = systemEqActive,
            disableAudioOffload = disableAudioOffload,
            allowBitPerfectUsb = allowBitPerfectUsb,
            isProcessed = isProcessed,
            activeEngineOwner = owner,
        )
    }

    /**
     * Ensures `Processed` badge is shown whenever DSP is active and NEVER coexists with `Bit-Perfect`.
     */
    fun applyProcessedBadgeInvariant(rawBadge: String, isProcessed: Boolean): String {
        val cleaned = rawBadge.trim()
        if (!isProcessed) return cleaned
        val withoutBitPerfect = cleaned
            .replace(" · Bit-Perfect", "")
            .replace("Bit-Perfect", "Resampled")
            .trim()
        return if (withoutBitPerfect.contains("Processed", ignoreCase = true)) {
            withoutBitPerfect
        } else if (withoutBitPerfect.isEmpty()) {
            "Processed"
        } else {
            "$withoutBitPerfect · Processed"
        }
    }
}
