package com.example.playback

import android.media.AudioDeviceInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.math.ln

const val AUTO_EQ_LICENSE_NOTICE =
    "AutoEq format compatibility attributed to Jaakko Pasanen (AutoEq, MIT License)."

@Serializable
enum class AudioProfileContentKind(val serializedName: String, val label: String) {
    @SerialName("music")
    MUSIC("music", "Music"),

    @SerialName("podcast")
    PODCAST("podcast", "Podcast"),
}

@Serializable
enum class AudioOutputProfileRoute(val serializedName: String, val label: String) {
    @SerialName("speaker")
    SPEAKER("speaker", "Speaker"),

    @SerialName("wired_usb")
    WIRED_USB("wired_usb", "Wired / USB"),

    @SerialName("bluetooth")
    BLUETOOTH("bluetooth", "Bluetooth");

    companion object {
        fun fromDeviceType(deviceType: Int?): AudioOutputProfileRoute = when (deviceType) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID -> BLUETOOTH

            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> WIRED_USB

            else -> SPEAKER
        }

        fun fromCapabilities(caps: AudioOutputCapabilitiesSnapshot): AudioOutputProfileRoute = when {
            caps.isBluetoothOutputActive -> BLUETOOTH
            caps.usbDacConnected -> WIRED_USB
            else -> SPEAKER
        }
    }
}

@Serializable
data class CustomEqPreset(
    val id: String,
    val name: String,
    val bandGainsDb: List<Float>,
    val preampDb: Float = 0f,
    val bassBoostDb: Float = 0f,
    val source: String = "custom",
) {
    fun clamped(): CustomEqPreset = copy(
        id = id.trim().ifBlank { "custom_${name.lowercase().hashCode()}" },
        name = name.trim().ifBlank { "Custom Preset" }.take(40),
        bandGainsDb = List(10) { idx ->
            val v = bandGainsDb.getOrElse(idx) { 0f }
            if (v.isFinite()) v.coerceIn(-12f, 12f) else 0f
        },
        preampDb = if (preampDb.isFinite()) preampDb.coerceIn(-12f, 12f) else 0f,
        bassBoostDb = if (bassBoostDb.isFinite()) bassBoostDb.coerceIn(0f, 12f) else 0f,
    )
}

@Serializable
data class DspProfilePreset(
    val effectsEnabled: Boolean = false,
    val eqEnabled: Boolean = false,
    val eqPreset: String = EqPreset.FLAT.serializedName,
    val bandGainsDb: List<Float> = EqPreset.FLAT.defaultGainsDb(),
    val bassBoostDb: Float = 0f,
    val preampDb: Float = 0f,
    val autoHeadroomEnabled: Boolean = true,
    val limiterEnabled: Boolean = true,
    val limiterCeilingDb: Float = -0.3f,
    val stereoWidth: Float = 1.0f,
    val balance: Float = 0.0f,
    val spatial8dEnabled: Boolean = false,
    val spatial8dIntensity: Float = 0.45f,
    val spatial8dPeriodSec: Float = 14.0f,
    val spatial8dDirection: String = Spatial8dDirection.CLOCKWISE.serializedName,
    val reverbMode: String = ReverbMode.OFF.serializedName,
    val reverbMix: Float = 0.22f,
    val reverbRoomSize: Float = 0.55f,
    val reverbDamping: Float = 0.45f,
    val delayEnabled: Boolean = false,
    val delayTimeMs: Float = 240f,
    val delayFeedback: Float = 0.30f,
    val delayMix: Float = 0.20f,
    val delayPingPong: Boolean = true,
    val voiceClarityEnabled: Boolean = false,
    val voiceClarityAmount: Float = 0.60f,
    val crossfeedEnabled: Boolean = false,
    val crossfeedAmount: Float = 0.45f,
    val loudnessEnhancerEnabled: Boolean = false,
    val loudnessEnhancerDb: Float = 4.0f,
    val systemSpatializerEnabled: Boolean = false,
    val playbackSpeed: Float = 1.0f,
) {
    fun applyTo(base: DspSettings): DspSettings = base.copy(
        effectsEnabled = effectsEnabled,
        eqEnabled = eqEnabled,
        eqPreset = EqPreset.fromSerialized(eqPreset),
        bandGainsDb = bandGainsDb,
        bassBoostDb = bassBoostDb,
        preampDb = preampDb,
        autoHeadroomEnabled = autoHeadroomEnabled,
        limiterEnabled = limiterEnabled,
        limiterCeilingDb = limiterCeilingDb,
        stereoWidth = stereoWidth,
        balance = balance,
        spatial8dEnabled = spatial8dEnabled,
        spatial8dIntensity = spatial8dIntensity,
        spatial8dPeriodSec = spatial8dPeriodSec,
        spatial8dSpeedHz = (1.0f / spatial8dPeriodSec.coerceIn(6f, 30f)),
        spatial8dDirection = Spatial8dDirection.fromSerialized(spatial8dDirection),
        reverbMode = ReverbMode.fromSerialized(reverbMode),
        reverbMix = reverbMix,
        reverbRoomSize = reverbRoomSize,
        reverbDamping = reverbDamping,
        delayEnabled = delayEnabled,
        delayTimeMs = delayTimeMs,
        delayFeedback = delayFeedback,
        delayMix = delayMix,
        delayPingPong = delayPingPong,
        voiceClarityEnabled = voiceClarityEnabled,
        voiceClarityAmount = voiceClarityAmount,
        crossfeedEnabled = crossfeedEnabled,
        crossfeedAmount = crossfeedAmount,
        loudnessEnhancerEnabled = loudnessEnhancerEnabled,
        loudnessEnhancerDb = loudnessEnhancerDb,
        systemSpatializerEnabled = systemSpatializerEnabled,
        playbackSpeed = playbackSpeed,
    ).clamped()

    companion object {
        fun fromDspSettings(dsp: DspSettings): DspProfilePreset {
            val c = dsp.clamped()
            return DspProfilePreset(
                effectsEnabled = c.effectsEnabled,
                eqEnabled = c.eqEnabled,
                eqPreset = c.eqPreset.serializedName,
                bandGainsDb = c.bandGainsDb,
                bassBoostDb = c.bassBoostDb,
                preampDb = c.preampDb,
                autoHeadroomEnabled = c.autoHeadroomEnabled,
                limiterEnabled = c.limiterEnabled,
                limiterCeilingDb = c.limiterCeilingDb,
                stereoWidth = c.stereoWidth,
                balance = c.balance,
                spatial8dEnabled = c.spatial8dEnabled,
                spatial8dIntensity = c.spatial8dIntensity,
                spatial8dPeriodSec = c.spatial8dPeriodSec,
                spatial8dDirection = c.spatial8dDirection.serializedName,
                reverbMode = c.reverbMode.serializedName,
                reverbMix = c.reverbMix,
                reverbRoomSize = c.reverbRoomSize,
                reverbDamping = c.reverbDamping,
                delayEnabled = c.delayEnabled,
                delayTimeMs = c.delayTimeMs,
                delayFeedback = c.delayFeedback,
                delayMix = c.delayMix,
                delayPingPong = c.delayPingPong,
                voiceClarityEnabled = c.voiceClarityEnabled,
                voiceClarityAmount = c.voiceClarityAmount,
                crossfeedEnabled = c.crossfeedEnabled,
                crossfeedAmount = c.crossfeedAmount,
                loudnessEnhancerEnabled = c.loudnessEnhancerEnabled,
                loudnessEnhancerDb = c.loudnessEnhancerDb,
                systemSpatializerEnabled = c.systemSpatializerEnabled,
                playbackSpeed = c.playbackSpeed,
            )
        }

        fun defaultPodcastVoiceProfile(): DspProfilePreset = DspProfilePreset(
            effectsEnabled = true,
            eqEnabled = true,
            eqPreset = EqPreset.PODCAST_VOICE.serializedName,
            bandGainsDb = EqPreset.PODCAST_VOICE.defaultGainsDb(),
            preampDb = EqPreset.PODCAST_VOICE.defaultPreampDb(),
            voiceClarityEnabled = true,
            voiceClarityAmount = 0.65f,
            spatial8dEnabled = false,
            reverbMode = ReverbMode.OFF.serializedName,
            delayEnabled = false,
            playbackSpeed = 1.0f,
        )
    }
}

@Serializable
data class PodcastShowAudioOverride(
    val showId: String,
    val showTitle: String = "",
    val voiceClarityEnabled: Boolean = true,
    val voiceClarityAmount: Float = 0.65f,
    val eqPreset: String = EqPreset.PODCAST_VOICE.serializedName,
    val playbackSpeed: Float = 1.0f,
) {
    fun clamped(): PodcastShowAudioOverride = copy(
        showId = showId.trim(),
        showTitle = showTitle.trim().take(60),
        voiceClarityAmount = if (voiceClarityAmount.isFinite()) voiceClarityAmount.coerceIn(0f, 1f) else 0.65f,
        playbackSpeed = if (playbackSpeed.isFinite()) playbackSpeed.coerceIn(0.5f, 2.0f) else 1.0f,
    )
}

@Serializable
data class AudioEffectsProfileState(
    val customPresets: List<CustomEqPreset> = emptyList(),
    val activeCustomPresetId: String? = null,
    val autoSwitchContentProfile: Boolean = true,
    val autoSwitchDeviceProfile: Boolean = true,
    val activeContentKind: AudioProfileContentKind = AudioProfileContentKind.MUSIC,
    val activeOutputRoute: AudioOutputProfileRoute = AudioOutputProfileRoute.SPEAKER,
    val activeShowId: String? = null,
    val musicProfile: DspProfilePreset? = null,
    val podcastProfile: DspProfilePreset? = null,
    val deviceProfiles: Map<AudioOutputProfileRoute, DspProfilePreset> = emptyMap(),
    val showOverrides: Map<String, PodcastShowAudioOverride> = emptyMap(),
)

/**
 * Resolves effective DSP settings across Music/Podcast profiles, per-output-device profiles
 * (Speaker / Wired-USB / Bluetooth), and per-show podcast overrides without leaking music
 * reverb/8D into podcasts or podcast voice clarity into music.
 */
object AudioProfileResolver {

    fun resolveForContext(
        currentDsp: DspSettings,
        profiles: AudioEffectsProfileState,
        contentKind: AudioProfileContentKind,
        outputRoute: AudioOutputProfileRoute,
        podcastShowId: String? = null,
    ): DspSettings {
        var resolved = currentDsp

        // 1) Per-output-device profile (if auto-switching is enabled and a profile was saved for this route).
        if (profiles.autoSwitchDeviceProfile) {
            profiles.deviceProfiles[outputRoute]?.let { routeProfile ->
                resolved = routeProfile.applyTo(resolved)
            }
        }

        // 2) Music vs. Podcast profile auto-switching.
        if (profiles.autoSwitchContentProfile) {
            when (contentKind) {
                AudioProfileContentKind.MUSIC -> {
                    profiles.musicProfile?.let { musicProf ->
                        resolved = musicProf.applyTo(resolved)
                    } ?: run {
                        // When returning to music with no explicit saved music profile, turn off podcast Voice Clarity.
                        if (profiles.activeContentKind == AudioProfileContentKind.PODCAST && resolved.voiceClarityEnabled) {
                            resolved = resolved.copy(voiceClarityEnabled = false)
                        }
                    }
                }

                AudioProfileContentKind.PODCAST -> {
                    val podProf = profiles.podcastProfile
                    if (podProf != null) {
                        resolved = podProf.applyTo(resolved)
                    } else if (profiles.activeContentKind == AudioProfileContentKind.MUSIC) {
                        // Gently keep speech clean when moving from music with heavy 8D/reverb to a podcast.
                        resolved = resolved.copy(
                            spatial8dEnabled = false,
                            reverbMode = ReverbMode.OFF,
                            delayEnabled = false,
                        )
                    }
                }
            }
        }

        // 3) Per-show podcast audio override (highest priority for podcast episodes).
        if (contentKind == AudioProfileContentKind.PODCAST && !podcastShowId.isNullOrBlank()) {
            profiles.showOverrides[podcastShowId]?.clamped()?.let { show ->
                val preset = EqPreset.fromSerialized(show.eqPreset)
                resolved = resolved.copy(
                    effectsEnabled = true,
                    eqEnabled = preset != EqPreset.FLAT,
                    eqPreset = preset,
                    bandGainsDb = if (preset == EqPreset.CUSTOM) resolved.bandGainsDb else preset.defaultGainsDb(),
                    voiceClarityEnabled = show.voiceClarityEnabled,
                    voiceClarityAmount = show.voiceClarityAmount,
                    playbackSpeed = show.playbackSpeed,
                    spatial8dEnabled = false,
                    reverbMode = ReverbMode.OFF,
                    delayEnabled = false,
                )
            }
        }

        return resolved.clamped()
    }
}

/**
 * Custom EQ Preset & AutoEq JSON / GraphicEQ text importer and exporter.
 *
 * Supports:
 * 1) Cadence Custom Preset JSON (`CustomEqPreset` or list of `CustomEqPreset`).
 * 2) AutoEq JSON (`{"name": "...", "preamp": -5.4, "bands": [{"frequency": 31, "gain": 2.0}, ...]}`
 *    or `{"filters": [{"fc": 105, "gain": 4.2, "q": 0.71, "type": "PK"}, ...]}`).
 * 3) AutoEq / EqualizerAPO `GraphicEQ: 20 -1.2; 25 -0.8; ...` text format.
 */
object EqPresetPortability {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun exportCustomPresetsJson(presets: List<CustomEqPreset>): String =
        json.encodeToString(presets.map { it.clamped() })

    fun exportSinglePresetJson(preset: CustomEqPreset): String =
        json.encodeToString(preset.clamped())

    fun importPresetsOrAutoEq(
        rawInput: String,
        fallbackName: String = "Imported Preset",
    ): Result<List<CustomEqPreset>> {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Preset input is empty."))
        }

        // 1) EqualizerAPO / Wavelet AutoEq GraphicEQ text line
        if (trimmed.contains("GraphicEQ:", ignoreCase = true)) {
            return parseAutoEqGraphicEqText(trimmed, fallbackName).map { listOf(it) }
        }

        // 2) JSON array of Cadence CustomEqPresets
        if (trimmed.startsWith("[")) {
            val decoded = runCatching {
                json.decodeFromString<List<CustomEqPreset>>(trimmed)
            }.getOrNull()
            if (!decoded.isNullOrEmpty()) {
                return Result.success(decoded.map { it.clamped() })
            }
        }

        // 3) Single JSON object: either Cadence CustomEqPreset or AutoEq JSON
        if (trimmed.startsWith("{")) {
            val parsedElement = runCatching { json.parseToJsonElement(trimmed).jsonObject }
                .getOrElse { return Result.failure(IllegalArgumentException("Invalid JSON format: ${it.message}")) }

            // Direct Cadence CustomEqPreset JSON
            if ("bandGainsDb" in parsedElement) {
                return runCatching {
                    listOf(json.decodeFromString<CustomEqPreset>(trimmed).clamped())
                }
            }

            // AutoEq JSON with "bands" or "filters"
            if ("bands" in parsedElement || "filters" in parsedElement) {
                return parseAutoEqJsonObject(parsedElement, fallbackName).map { listOf(it) }
            }

            return Result.failure(
                IllegalArgumentException("JSON must contain 'bandGainsDb', 'bands', or AutoEq 'filters'."),
            )
        }

        return Result.failure(
            IllegalArgumentException("Unsupported format. Paste Cadence JSON, AutoEq JSON, or GraphicEQ text."),
        )
    }

    private fun parseAutoEqJsonObject(
        obj: JsonObject,
        fallbackName: String,
    ): Result<CustomEqPreset> {
        val name = obj["name"]?.jsonPrimitive?.content?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: obj["headphone"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackName

        val preamp = (obj["preamp"] ?: obj["preamp_db"] ?: obj["preampDb"])
            ?.jsonPrimitive?.doubleOrNull?.toFloat()

        val points = mutableListOf<Pair<Double, Double>>()
        val array: JsonArray = obj["bands"]?.jsonArray
            ?: obj["filters"]?.jsonArray
            ?: return Result.failure(IllegalArgumentException("AutoEq JSON is missing 'bands' or 'filters'."))

        for (item in array) {
            val bandObj = runCatching { item.jsonObject }.getOrNull() ?: continue
            val freq = (bandObj["frequency"] ?: bandObj["fc"] ?: bandObj["freq"] ?: bandObj["freq_hz"])
                ?.jsonPrimitive?.doubleOrNull ?: continue
            val gain = (bandObj["gain"] ?: bandObj["gain_db"] ?: bandObj["gainDb"])
                ?.jsonPrimitive?.doubleOrNull ?: continue
            if (freq > 0.0 && freq.isFinite() && gain.isFinite()) {
                points.add(freq to gain)
            }
        }

        if (points.isEmpty()) {
            return Result.failure(IllegalArgumentException("No valid frequency/gain pairs found in AutoEq JSON."))
        }

        val mappedBands = interpolateToIso10Bands(points)
        val safePreamp = preamp ?: computeSafePreamp(mappedBands)
        return Result.success(
            CustomEqPreset(
                id = "autoeq_${name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')}",
                name = name,
                bandGainsDb = mappedBands,
                preampDb = safePreamp,
                bassBoostDb = 0f,
                source = "autoeq",
            ).clamped(),
        )
    }

    private fun parseAutoEqGraphicEqText(
        raw: String,
        fallbackName: String,
    ): Result<CustomEqPreset> {
        val afterColon = raw.substringAfter(":", missingDelimiterValue = "").trim()
        val points = mutableListOf<Pair<Double, Double>>()
        for (segment in afterColon.split(';')) {
            val parts = segment.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (parts.size >= 2) {
                val freq = parts[0].toDoubleOrNull()
                val gain = parts[1].toDoubleOrNull()
                if (freq != null && gain != null && freq > 0.0 && freq.isFinite() && gain.isFinite()) {
                    points.add(freq to gain)
                }
            }
        }
        if (points.isEmpty()) {
            return Result.failure(IllegalArgumentException("GraphicEQ string contained no valid frequency/gain points."))
        }
        val mappedBands = interpolateToIso10Bands(points)
        return Result.success(
            CustomEqPreset(
                id = "autoeq_${fallbackName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')}",
                name = fallbackName,
                bandGainsDb = mappedBands,
                preampDb = computeSafePreamp(mappedBands),
                bassBoostDb = 0f,
                source = "autoeq",
            ).clamped(),
        )
    }

    /**
     * Log-frequency piecewise-linear interpolation mapping arbitrary AutoEq control points
     * onto Cadence's 10 ISO center frequencies (31..16000 Hz).
     */
    internal fun interpolateToIso10Bands(rawPoints: List<Pair<Double, Double>>): List<Float> {
        val sorted = rawPoints.sortedBy { it.first }
        return EQ_BAND_FREQS_HZ.map { targetHz ->
            val target = targetHz.toDouble()
            val exact = sorted.firstOrNull { abs(it.first - target) / target < 0.02 }
            val gain = when {
                exact != null -> exact.second
                target <= sorted.first().first -> sorted.first().second
                target >= sorted.last().first -> sorted.last().second
                else -> {
                    var low = sorted.first()
                    var high = sorted.last()
                    for (idx in 0 until sorted.lastIndex) {
                        if (sorted[idx].first <= target && sorted[idx + 1].first >= target) {
                            low = sorted[idx]
                            high = sorted[idx + 1]
                            break
                        }
                    }
                    val logSpan = ln(high.first) - ln(low.first)
                    if (abs(logSpan) < 1e-9) {
                        low.second
                    } else {
                        val t = (ln(target) - ln(low.first)) / logSpan
                        low.second + (high.second - low.second) * t
                    }
                }
            }
            gain.toFloat().coerceIn(-12f, 12f)
        }
    }

    private fun computeSafePreamp(bands: List<Float>): Float {
        val peakBoost = bands.maxOrNull()?.coerceAtLeast(0f) ?: 0f
        return (-peakBoost).coerceIn(-12f, 0f)
    }
}
