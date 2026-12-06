package com.example.playback

import com.example.data.contract.SourceType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

val EQ_BAND_LABELS = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
val EQ_BAND_FREQS_HZ = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)

@Serializable
enum class EqPreset(val label: String, val serializedName: String) {
    @SerialName("flat")
    FLAT("Flat", "flat"),

    @SerialName("acoustic")
    ACOUSTIC("Acoustic", "acoustic"),

    @SerialName("bass_boost")
    BASS_BOOST("Bass Boost", "bass_boost"),

    @SerialName("classical")
    CLASSICAL("Classical", "classical"),

    @SerialName("dance_electronic")
    DANCE_ELECTRONIC("Dance / Electronic", "dance_electronic"),

    @SerialName("hip_hop")
    HIP_HOP("Hip-Hop", "hip_hop"),

    @SerialName("jazz")
    JAZZ("Jazz", "jazz"),

    @SerialName("podcast_voice")
    PODCAST_VOICE("Podcast / Voice", "podcast_voice"),

    @SerialName("pop")
    POP("Pop", "pop"),

    @SerialName("rock")
    ROCK("Rock", "rock"),

    @SerialName("custom")
    CUSTOM("Custom", "custom");

    val presetId: String
        get() = serializedName

    /**
     * Real, documented 10-band gain vector in dB at standard ISO center frequencies:
     * 31 Hz, 62 Hz, 125 Hz, 250 Hz, 500 Hz, 1 kHz, 2 kHz, 4 kHz, 8 kHz, 16 kHz.
     */
    fun defaultGainsDb(): List<Float> = when (this) {
        FLAT -> listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
        ACOUSTIC -> listOf(3.5f, 3.0f, 2.0f, 0.5f, 1.5f, 2.0f, 2.5f, 3.0f, 2.5f, 1.5f)
        BASS_BOOST -> listOf(5.5f, 4.5f, 3.0f, 1.5f, 0f, 0f, 0.5f, 1.0f, 1.5f, 1.5f)
        CLASSICAL -> listOf(3.0f, 2.5f, 1.5f, 0.5f, -0.5f, 0f, 1.0f, 2.5f, 3.0f, 3.5f)
        DANCE_ELECTRONIC -> listOf(5.0f, 4.0f, 2.0f, -1.0f, -1.5f, 1.5f, 3.0f, 4.0f, 4.5f, 4.0f)
        HIP_HOP -> listOf(6.0f, 5.0f, 2.5f, 1.0f, -0.5f, 1.5f, 2.5f, 2.0f, 3.0f, 3.5f)
        JAZZ -> listOf(2.5f, 2.0f, 1.0f, 1.5f, -0.5f, -0.5f, 1.0f, 2.0f, 2.5f, 3.0f)
        PODCAST_VOICE -> listOf(-4.0f, -2.5f, 0.5f, 2.5f, 3.5f, 4.0f, 3.0f, 1.5f, -1.0f, -2.5f)
        POP -> listOf(-1.5f, 0.5f, 2.0f, 3.0f, 3.5f, 2.5f, 1.5f, 1.0f, 2.0f, 2.5f)
        ROCK -> listOf(4.5f, 3.5f, 1.5f, -1.0f, -1.5f, 1.0f, 2.5f, 3.5f, 4.0f, 4.5f)
        CUSTOM -> listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
    }

    /**
     * Preamp / headroom adjustment in dB to reduce digital clipping risk when boosting bands.
     */
    fun defaultPreampDb(): Float = when (this) {
        FLAT -> 0f
        ACOUSTIC -> -3.0f
        BASS_BOOST -> -5.0f
        CLASSICAL -> -3.0f
        DANCE_ELECTRONIC -> -4.5f
        HIP_HOP -> -5.0f
        JAZZ -> -2.5f
        PODCAST_VOICE -> -3.0f
        POP -> -3.0f
        ROCK -> -4.0f
        CUSTOM -> 0f
    }

    companion object {
        @JvmField
        val ELECTRONIC = DANCE_ELECTRONIC

        @JvmField
        val VOCAL = PODCAST_VOICE

        fun fromSerialized(name: String): EqPreset = when (name.lowercase()) {
            "electronic" -> DANCE_ELECTRONIC
            "vocal" -> PODCAST_VOICE
            "late_night" -> JAZZ
            else -> entries.firstOrNull { it.serializedName.equals(name, ignoreCase = true) } ?: FLAT
        }
    }
}

data class DspSettings(
    val eqEnabled: Boolean = false,
    val eqPreset: EqPreset = EqPreset.FLAT,
    val bandGainsDb: List<Float> = EqPreset.FLAT.defaultGainsDb(),
    val bassBoostDb: Float = 0f,
    val preampDb: Float = 0f,
    val loudnessNormalizationEnabled: Boolean = true,
    val gaplessEnabled: Boolean = true,
    val crossfadeSeconds: Int = 0,
    val bitPerfectUsbRequested: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val playbackPitch: Float = 1.0f,
    val spatial8dEnabled: Boolean = false,
    val spatial8dIntensity: Float = Spatial8dConfig.DEFAULT_INTENSITY,
    val spatial8dSpeedHz: Float = Spatial8dConfig.DEFAULT_SPEED_HZ,
    val djModeEnabled: Boolean = false,
    val djTransitionDurationSeconds: Int = 6,
    val djBpmAwareEnabled: Boolean = true,
) {
    fun clamped(): DspSettings = copy(
        bandGainsDb = List(10) { idx ->
            bandGainsDb.getOrElse(idx) { 0f }.coerceIn(-12f, 12f)
        },
        bassBoostDb = bassBoostDb.coerceIn(0f, 12f),
        preampDb = preampDb.coerceIn(-12f, 12f),
        crossfadeSeconds = crossfadeSeconds.coerceIn(0, 12),
        playbackSpeed = playbackSpeed.coerceIn(0.5f, 2.0f),
        playbackPitch = playbackPitch.coerceIn(0.5f, 1.5f),
        spatial8dIntensity = spatial8dIntensity.coerceIn(0f, 1f),
        spatial8dSpeedHz = spatial8dSpeedHz.coerceIn(Spatial8dConfig.MIN_SPEED_HZ, Spatial8dConfig.MAX_SPEED_HZ),
        djTransitionDurationSeconds = djTransitionDurationSeconds.coerceIn(2, 12),
    )

    fun resetSpatial8d(): DspSettings = copy(
        spatial8dEnabled = false,
        spatial8dIntensity = Spatial8dConfig.DEFAULT_INTENSITY,
        spatial8dSpeedHz = Spatial8dConfig.DEFAULT_SPEED_HZ,
    )

    fun resetDjMode(): DspSettings = copy(
        djModeEnabled = false,
        djTransitionDurationSeconds = 6,
        djBpmAwareEnabled = true,
    )
}

enum class AudioEngineRoute(val displayLabel: String) {
    EXOPLAYER_STREAM("ExoPlayer · System EQ"),
    EXOPLAYER_LOCAL_FALLBACK("ExoPlayer · Local Preview"),
    RUST_SYMPHONIA_OBOE("Rust Symphonia → Oboe"),
}

enum class TransitionKind(val label: String) {
    GAPLESS("Gapless"),
    CROSSFADE("Crossfade"),
    DJ_CROSSFADE("DJ Crossfade"),
    EXCLUSIVE_FADE("Exclusive Fade"),
    TRANSCODED("Transcoded"),
}

data class AudioOutputCapabilitiesSnapshot(
    val apiLevel: Int,
    val hardwareSampleRateHz: Int,
    val framesPerBuffer: Int,
    val hasLowLatencyFeature: Boolean,
    val hasProAudioFeature: Boolean,
    val usbDacConnected: Boolean,
    val usbBitPerfectSupported: Boolean,
    val usbDeviceName: String?,
    val rustLibraryBundled: Boolean,
    val isBluetoothOutputActive: Boolean = false,
) {
    fun outputPathSummary(): String = when {
        isBluetoothOutputActive -> "Bluetooth (re-encoded)"
        apiLevel >= 34 && usbBitPerfectSupported -> "USB DAC Bit-Perfect (API 34+)"
        hasProAudioFeature || hasLowLatencyFeature -> "AAudio Low-Latency (${hardwareSampleRateHz} Hz)"
        else -> "AAudio Shared (${hardwareSampleRateHz} Hz Resampled)"
    }
}

object AudioPathRouter {
    private val losslessExtensions = setOf("flac", "alac", "wav", "aif", "aiff")
    private val experimentalRustExtensions = setOf("flac", "alac", "wav", "aif", "aiff", "opus", "ogg", "oga", "mp3")

    fun isLocalLosslessCandidate(trackId: String, resolvedUriString: String): Boolean {
        if (trackId == "sample:t5" || trackId == "sample:t8") {
            return true
        }
        val lower = resolvedUriString.lowercase().substringBefore('?')
        val ext = lower.substringAfterLast('.', "")
        if (trackId.startsWith("local:")) {
            return ext.isBlank() || ext in losslessExtensions
        }
        val isLocalScheme = lower.startsWith("file://") || lower.startsWith("/") || lower.startsWith("content://")
        return isLocalScheme && ext in losslessExtensions
    }

    fun isLocalFileUri(resolvedUriString: String): Boolean {
        val lower = resolvedUriString.lowercase().substringBefore('?')
        return lower.startsWith("file://") || lower.startsWith("/") || lower.startsWith("content://")
    }

    fun selectRoute(
        trackId: String,
        resolvedUriString: String,
        rustNativeLoaded: Boolean,
        experimentalRustForAllFormats: Boolean = false,
    ): AudioEngineRoute {
        val localLossless = isLocalLosslessCandidate(trackId, resolvedUriString)
        val ext = resolvedUriString.lowercase().substringBefore('?').substringAfterLast('.', "")
        val experimentalRustMatch = experimentalRustForAllFormats &&
            rustNativeLoaded &&
            isLocalFileUri(resolvedUriString) &&
            ext in experimentalRustExtensions

        return when {
            (localLossless && rustNativeLoaded) || experimentalRustMatch -> AudioEngineRoute.RUST_SYMPHONIA_OBOE
            localLossless -> AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK
            else -> AudioEngineRoute.EXOPLAYER_STREAM
        }
    }
}

object CrossfadeMath {
    fun equalPowerGains(progress: Float): Pair<Float, Float> {
        val p = progress.coerceIn(0f, 1f)
        val angle = p * (PI / 2.0)
        return cos(angle).toFloat() to sin(angle).toFloat()
    }

    fun dbToLinear(db: Float): Float = 10f.pow(db.coerceIn(-24f, 12f) / 20f)

    fun softLimit(sample: Float): Float = when {
        !sample.isFinite() -> 0f
        sample > 0.95f -> 0.95f + 0.05f * tanh((sample - 0.95f) / 0.05f)
        sample < -0.95f -> -0.95f - 0.05f * tanh((-sample - 0.95f) / 0.05f)
        else -> sample
    }
}

object QualityBadgeFormatter {
    fun formatLocalOrNative(
        codec: String,
        bitsPerSample: Int,
        sourceSampleRateHz: Int,
        outputSampleRateHz: Int,
        apiLevel: Int,
        isBitPerfectUsbActive: Boolean,
        isLossless: Boolean,
        viaRustOboe: Boolean,
        isBluetoothOutput: Boolean = false,
        transitionLabel: String? = null,
    ): String {
        val cleanCodec = codec.uppercase().ifBlank { "PCM" }
        val srcKhz = formatKhz(sourceSampleRateHz)
        val spec = if (bitsPerSample > 0) "$bitsPerSample/$srcKhz" else "${srcKhz}k"

        // Bit-perfect USB DAC output is strictly gated to Android 14+ (API 34+) and never over Bluetooth.
        val base = if (!isBluetoothOutput && apiLevel >= 34 && isLossless && isBitPerfectUsbActive && sourceSampleRateHz == outputSampleRateHz) {
            "$cleanCodec $spec · Bit-Perfect"
        } else if (outputSampleRateHz > 0 && sourceSampleRateHz != outputSampleRateHz) {
            val outKhz = formatKhz(outputSampleRateHz)
            "$cleanCodec $spec → Resampled ${outKhz}k"
        } else if (viaRustOboe) {
            if (isLossless) "$cleanCodec $spec · Oboe" else "$cleanCodec ${srcKhz}k · Oboe"
        } else {
            "$cleanCodec ${srcKhz}k · Resampled"
        }

        val withTransition = if (!transitionLabel.isNullOrBlank()) "$base · $transitionLabel" else base
        return if (isBluetoothOutput) "$withTransition · Bluetooth (re-encoded)" else withTransition
    }

    fun formatUnifiedBadge(
        codec: String?,
        bitrateKbps: Int?,
        bitsPerSample: Int?,
        sampleRateHz: Int?,
        pathLabel: String,
        transition: TransitionKind,
        isBluetoothOutput: Boolean,
        isTranscoded: Boolean = false,
    ): String {
        val cleanCodec = when {
            codec.equals("opus", ignoreCase = true) -> "Opus"
            codec.equals("he-aac", ignoreCase = true) -> "HE-AAC"
            codec.equals("aac", ignoreCase = true) || codec.equals("mp4a", ignoreCase = true) -> "AAC"
            codec.isNullOrBlank() -> "Audio"
            else -> codec.uppercase()
        }
        val detail = when {
            bitsPerSample != null && bitsPerSample > 0 && sampleRateHz != null && sampleRateHz > 0 ->
                "$bitsPerSample/${formatKhz(sampleRateHz)}"
            bitrateKbps != null && bitrateKbps > 0 -> "${bitrateKbps}k"
            sampleRateHz != null && sampleRateHz > 0 -> "${formatKhz(sampleRateHz)}k"
            else -> ""
        }
        val head = if (detail.isNotEmpty()) "$cleanCodec $detail" else cleanCodec
        val state = if (isTranscoded) TransitionKind.TRANSCODED.label else transition.label
        val core = "$head · $pathLabel · $state"
        return if (isBluetoothOutput) "$core · Bluetooth (re-encoded)" else core
    }

    fun formatRemote(
        source: SourceType,
        codec: String?,
        bitrateKbps: Int?,
        fallbackLabel: String,
    ): String = StreamQualityPolicy.formatQualityLabel(
        source = source,
        codec = codec,
        bitrateKbps = bitrateKbps,
        fallbackLabel = fallbackLabel,
    )

    private fun formatKhz(rateHz: Int): String {
        if (rateHz <= 0) return "48"
        return if (rateHz % 1000 == 0) {
            (rateHz / 1000).toString()
        } else {
            val tenths = ((rateHz / 100.0) + 0.5).toInt() / 10.0
            tenths.toString()
        }
    }
}
