package com.example.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.data.contract.SourceType
import com.example.data.contract.StreamQuality
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

enum class NetworkTransport(val label: String) {
    WIFI_UNMETERED("Wi-Fi"),
    MOBILE_METERED("Mobile"),
    OFFLINE("Offline"),
}

data class AudioStreamCandidate(
    val url: String,
    val mimeType: String,
    val bitrateKbps: Int,
    val codec: String,
    val isAudioOnly: Boolean = true,
)

data class BackoffPolicy(
    val initialDelayMs: Long = 500L,
    val multiplier: Double = 2.5,
    val maxDelayMs: Long = 8_000L,
    val maxAttempts: Int = 3,
    val maxRetryAfterSeconds: Long = 300L,
) {
    fun delayForAttempt(attemptIndex: Int): Long {
        if (attemptIndex <= 0) return initialDelayMs
        val scaled = initialDelayMs * multiplier.pow(attemptIndex.toDouble())
        return min(maxDelayMs, scaled.toLong())
    }

    fun delayWithJitterForAttempt(
        attemptIndex: Int,
        retryAfterSeconds: Long? = null,
        jitterRatio: Double = 0.2,
        randomUnit: Double = Random.nextDouble(),
    ): Long {
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            val boundedSeconds = min(retryAfterSeconds, maxRetryAfterSeconds)
            return min(maxDelayMs, boundedSeconds * 1_000L)
        }
        val base = delayForAttempt(attemptIndex)
        val clampedRatio = jitterRatio.coerceIn(0.0, 0.5)
        val factor = 1.0 + ((randomUnit.coerceIn(0.0, 1.0) * 2.0 - 1.0) * clampedRatio)
        return max(0L, min(maxDelayMs, (base * factor).toLong()))
    }

    fun parseRetryAfterSeconds(rawHeader: String?): Long? {
        val parsed = rawHeader?.trim()?.toLongOrNull() ?: return null
        if (parsed <= 0L) return null
        return min(parsed, maxRetryAfterSeconds)
    }
}

object UrlExpiryEvaluator {
    private const val PROACTIVE_REFRESH_BUFFER_MS = 5 * 60 * 1_000L

    fun isExpiredOrExpiringSoon(
        expiresAtEpochMs: Long?,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (expiresAtEpochMs == null) return false
        return nowEpochMs + PROACTIVE_REFRESH_BUFFER_MS >= expiresAtEpochMs
    }
}

object StreamQualityPolicy {
    fun currentTransport(context: Context): NetworkTransport {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkTransport.OFFLINE
        val network = cm.activeNetwork ?: return NetworkTransport.OFFLINE
        val caps = cm.getNetworkCapabilities(network) ?: return NetworkTransport.OFFLINE
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return NetworkTransport.OFFLINE
        }
        val isUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        return if (isUnmetered) NetworkTransport.WIFI_UNMETERED else NetworkTransport.MOBILE_METERED
    }

    fun maxBitrateKbpsFor(quality: StreamQuality): Int = when (quality) {
        StreamQuality.LOW -> 72
        StreamQuality.NORMAL -> 136
        StreamQuality.HIGH -> 200
        StreamQuality.BEST -> Int.MAX_VALUE
    }

    /**
     * Selects the highest-quality strictly audio-only format within the requested bitrate ceiling.
     * Never returns video/muxed candidates.
     */
    fun selectAudioCandidate(
        candidates: List<AudioStreamCandidate>,
        targetQuality: StreamQuality,
    ): AudioStreamCandidate? {
        val audioOnly = candidates.filter {
            it.isAudioOnly && it.mimeType.startsWith("audio/", ignoreCase = true)
        }
        if (audioOnly.isEmpty()) return null

        val ceiling = maxBitrateKbpsFor(targetQuality)
        val sortedDesc = audioOnly.sortedWith(
            compareByDescending<AudioStreamCandidate> { it.bitrateKbps }
                .thenByDescending { it.codec.equals("opus", ignoreCase = true) },
        )
        return sortedDesc.firstOrNull { it.bitrateKbps <= ceiling } ?: sortedDesc.last()
    }

    /**
     * Formats an honest quality label for UI display.
     * YouTube Music has no lossless tier and is never labeled as lossless/Hi-Res.
     */
    fun formatQualityLabel(
        source: SourceType,
        codec: String?,
        bitrateKbps: Int?,
        fallbackLabel: String,
    ): String {
        if (source == SourceType.YOUTUBE_MUSIC) {
            val cleanCodec = when {
                codec.equals("opus", ignoreCase = true) -> "Opus"
                codec.equals("aac", ignoreCase = true) ||
                    codec.equals("mp4a", ignoreCase = true) -> "AAC"
                codec.isNullOrBlank() -> null
                else -> codec.uppercase()
            }
            return when {
                cleanCodec != null && bitrateKbps != null -> "$cleanCodec ${bitrateKbps}k"
                bitrateKbps != null -> "Audio ${bitrateKbps}k"
                else -> fallbackLabel
            }
        }
        return fallbackLabel
    }
}
