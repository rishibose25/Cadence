package com.example.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.Spatializer
import android.os.Build
import androidx.annotation.RequiresApi

data class SystemSpatializerSnapshot(
    val apiSupported: Boolean = false,
    val isAvailable: Boolean = false,
    val isEnabled: Boolean = false,
    val isHeadTrackerAvailable: Boolean = false,
    val canSpatializeCurrentOutput: Boolean = false,
    val statusSummary: String = "System Spatializer requires Android 12L+ (API 32+)",
)

/**
 * Optional Android 12L+ (API 32+) platform `Spatializer` capability inspector and status helper.
 *
 * Strictly opt-in and mutually exclusive with Cadence's internal 8D spatial processor and
 * Bit-Perfect USB mode. Gracefully returns unsupported on API 28–31 without touching API 32 classes.
 */
class SystemSpatializerController(
    private val context: Context,
) {
    fun inspect(
        sampleRateHz: Int = 48_000,
        channelMask: Int = AudioFormat.CHANNEL_OUT_5POINT1,
    ): SystemSpatializerSnapshot {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S_V2) {
            return SystemSpatializerSnapshot(
                apiSupported = false,
                statusSummary = "System Spatializer requires Android 12L+ (API 32+)",
            )
        }
        return inspectApi32(sampleRateHz, channelMask)
    }

    @RequiresApi(Build.VERSION_CODES.S_V2)
    private fun inspectApi32(
        sampleRateHz: Int,
        channelMask: Int,
    ): SystemSpatializerSnapshot {
        val audioManager = context.getSystemService(AudioManager::class.java)
            ?: return SystemSpatializerSnapshot(
                apiSupported = true,
                statusSummary = "AudioManager unavailable",
            )
        val spatializer = runCatching { audioManager.spatializer }.getOrNull()
            ?: return SystemSpatializerSnapshot(
                apiSupported = true,
                statusSummary = "Device has no hardware Spatializer",
            )

        val level = runCatching { spatializer.immersiveAudioLevel }.getOrDefault(
            Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE,
        )
        val available = runCatching { spatializer.isAvailable }.getOrDefault(false) &&
            level != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE
        val enabled = runCatching { spatializer.isEnabled }.getOrDefault(false)
        val headTracker = runCatching { spatializer.isHeadTrackerAvailable }.getOrDefault(false)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRateHz.coerceIn(8_000, 192_000))
            .setChannelMask(channelMask)
            .build()
        val canSpatialize = available && enabled &&
            runCatching { spatializer.canBeSpatialized(attrs, format) }.getOrDefault(false)

        val summary = when {
            !available -> "System Spatializer unavailable on current output"
            !enabled -> "System Spatializer off in Android settings"
            headTracker && canSpatialize -> "System Spatializer active (head tracking supported)"
            canSpatialize -> "System Spatializer active"
            else -> "System Spatializer enabled (requires multichannel/compatible headset)"
        }

        return SystemSpatializerSnapshot(
            apiSupported = true,
            isAvailable = available,
            isEnabled = enabled,
            isHeadTrackerAvailable = headTracker,
            canSpatializeCurrentOutput = canSpatialize,
            statusSummary = summary,
        )
    }
}
