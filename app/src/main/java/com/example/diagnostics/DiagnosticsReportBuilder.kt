package com.example.diagnostics

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import com.example.BuildConfig
import com.example.core.ffi.NativeBridgeResult
import com.example.core.ffi.RustCoreBridge
import com.example.data.contract.DataApiHealthDto
import com.example.data.contract.HealthResponseDto
import com.example.playback.AudioEngineRoute
import com.example.playback.AudioOutputCapabilities
import com.example.playback.AudioOutputCapabilitiesSnapshot
import com.example.playback.BatteryOptimizationHelper
import com.example.playback.CodecCapabilityMatrix
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.PlaybackStateBridge
import com.example.playback.ResolutionStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class DataApiDiagnosticsInfo(
    @SerialName("backend_reachable")
    val backendReachable: Boolean,
    val enabled: Boolean = false,
    val configured: Boolean = false,
    @SerialName("provider_status")
    val providerStatus: String = "unreachable",
    @SerialName("circuit_state")
    val circuitState: String = "unknown",
    @SerialName("search_primary")
    val searchPrimary: String = "innertube",
    @SerialName("window_date_pt")
    val windowDatePt: String? = null,
    @SerialName("resets_at_utc")
    val resetsAtUtc: String? = null,
    @SerialName("general_used")
    val generalUsed: Int = 0,
    @SerialName("general_limit")
    val generalLimit: Int = 10000,
    @SerialName("podcast_job_reserved")
    val podcastJobReserved: Int = 1500,
    @SerialName("search_used")
    val searchUsed: Int = 0,
    @SerialName("search_limit")
    val searchLimit: Int = 100,
    @SerialName("search_user_reserved")
    val searchUserReserved: Int = 80,
    @SerialName("last_error")
    val lastError: String? = null,
    @SerialName("last_error_code")
    val lastErrorCode: String? = null,
    @SerialName("last_error_at")
    val lastErrorAt: String? = null,
    @SerialName("metadata_oldest_age_seconds")
    val metadataOldestAgeSeconds: Long? = null,
    @SerialName("metadata_newest_age_seconds")
    val metadataNewestAgeSeconds: Long? = null,
    @SerialName("cached_entries_count")
    val cachedEntriesCount: Int = 0,
) {
    companion object {
        fun fromHealth(health: HealthResponseDto): DataApiDiagnosticsInfo {
            val api: DataApiHealthDto? = health.dataApi
            if (api == null) {
                return DataApiDiagnosticsInfo(
                    backendReachable = true,
                    enabled = false,
                    configured = false,
                    providerStatus = "unconfigured",
                    circuitState = "closed",
                )
            }
            return DataApiDiagnosticsInfo(
                backendReachable = true,
                enabled = api.enabled,
                configured = api.configured,
                providerStatus = api.providerStatus,
                circuitState = api.circuitState,
                searchPrimary = api.searchPrimary,
                windowDatePt = api.quotaEstimate.windowDatePt,
                resetsAtUtc = api.quotaEstimate.resetsAtUtc,
                generalUsed = api.quotaEstimate.generalUsed,
                generalLimit = api.quotaEstimate.generalLimit,
                podcastJobReserved = api.quotaEstimate.podcastJobReserved,
                searchUsed = api.quotaEstimate.searchUsed,
                searchLimit = api.quotaEstimate.searchLimit,
                searchUserReserved = api.quotaEstimate.searchUserReserved,
                lastError = api.lastError?.let { CadenceDiagnosticsLog.redactSensitive(it) },
                lastErrorCode = api.lastErrorCode,
                lastErrorAt = api.lastErrorAt,
                metadataOldestAgeSeconds = api.metadataOldestAgeSeconds,
                metadataNewestAgeSeconds = api.metadataNewestAgeSeconds,
                cachedEntriesCount = api.cachedEntriesCount,
            )
        }

        fun unreachable(errorMessage: String?): DataApiDiagnosticsInfo = DataApiDiagnosticsInfo(
            backendReachable = false,
            enabled = false,
            configured = false,
            providerStatus = "unreachable",
            circuitState = "unknown",
            lastError = errorMessage?.let { CadenceDiagnosticsLog.redactSensitive(it) },
        )
    }
}

@Serializable
data class AudioCodecDiagnostic(
    val name: String,
    @SerialName("mime_type")
    val mimeType: String,
    @SerialName("is_hardware_accelerated")
    val isHardwareAccelerated: Boolean,
    @SerialName("is_software_only")
    val isSoftwareOnly: Boolean,
    @SerialName("max_channels")
    val maxChannels: Int,
)

@Serializable
data class DiagnosticsSnapshot(
    @SerialName("generated_at_ms")
    val generatedAtEpochMs: Long,
    @SerialName("app_version")
    val appVersion: String,
    @SerialName("version_code")
    val versionCode: Int,
    @SerialName("git_commit")
    val gitCommit: String,
    @SerialName("build_id")
    val buildId: String,
    @SerialName("contract_version")
    val contractVersion: String,
    @SerialName("api_level")
    val apiLevel: Int,
    @SerialName("android_release")
    val androidRelease: String,
    val manufacturer: String,
    val model: String,
    @SerialName("supported_abis")
    val supportedAbis: List<String>,
    @SerialName("aaudio_exclusive_supported")
    val aaudioExclusiveSupported: Boolean,
    @SerialName("pro_audio_feature")
    val proAudioFeature: Boolean,
    @SerialName("hardware_sample_rate_hz")
    val hardwareSampleRateHz: Int,
    @SerialName("frames_per_buffer")
    val framesPerBuffer: Int,
    @SerialName("usb_dac_connected")
    val usbDacConnected: Boolean,
    @SerialName("usb_bit_perfect_supported")
    val usbBitPerfectSupported: Boolean,
    @SerialName("usb_device_name")
    val usbDeviceName: String? = null,
    @SerialName("rust_ffi_status")
    val rustFfiStatus: String,
    @SerialName("active_engine_route")
    val activeEngineRoute: String,
    @SerialName("active_quality_label")
    val activeQualityLabel: String,
    @SerialName("battery_optimization_exempt")
    val batteryOptimizationExempt: Boolean,
    @SerialName("extractor_rules_version")
    val extractorRulesVersion: Int,
    @SerialName("accept_codecs")
    val acceptCodecs: String = "",
    @SerialName("symphonia_compiled_codecs")
    val symphoniaCompiledCodecs: List<String> = emptyList(),
    @SerialName("active_transition_label")
    val activeTransitionLabel: String = "Gapless",
    @SerialName("is_bluetooth_output_active")
    val isBluetoothOutputActive: Boolean = false,
    @SerialName("allow_server_transcoding")
    val allowServerTranscoding: Boolean = false,
    @SerialName("experimental_rust_all_formats")
    val experimentalRustAllFormats: Boolean = false,
    @SerialName("resolution_strategy")
    val resolutionStrategy: String = ResolutionStrategy.SERVER_FIRST.serializedName,
    @SerialName("rust_in_flight_dedup_supported")
    val rustInFlightDedupSupported: Boolean = true,
    @SerialName("audio_decoders")
    val audioDecoders: List<AudioCodecDiagnostic>,
    @SerialName("recent_logs")
    val recentLogs: List<String>,
    @SerialName("playback_trace_events")
    val playbackTraceEvents: List<PlaybackTraceEvent> = emptyList(),
    @SerialName("data_api_status")
    val dataApiStatus: DataApiDiagnosticsInfo? = null,
    @SerialName("scrobbling_enabled")
    val scrobblingEnabled: Boolean = false,
    @SerialName("yt_music_sync_enabled")
    val ytMusicSyncEnabled: Boolean = false,
)

object DiagnosticsReportBuilder {
    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    fun inspectAudioDecoders(): List<AudioCodecDiagnostic> {
        return runCatching {
            val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
            codecList.codecInfos
                .asSequence()
                .filter { !it.isEncoder }
                .flatMap { info ->
                    info.supportedTypes
                        .asSequence()
                        .filter { mime -> mime.startsWith("audio/", ignoreCase = true) }
                        .map { mime ->
                            val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull()
                            val maxChannels = caps?.audioCapabilities?.maxInputChannelCount ?: 2
                            val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                info.isHardwareAccelerated
                            } else {
                                !info.name.startsWith("OMX.google.", ignoreCase = true) &&
                                    !info.name.startsWith("c2.android.", ignoreCase = true)
                            }
                            val isSw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                info.isSoftwareOnly
                            } else {
                                info.name.startsWith("OMX.google.", ignoreCase = true) ||
                                    info.name.startsWith("c2.android.", ignoreCase = true)
                            }
                            AudioCodecDiagnostic(
                                name = info.name,
                                mimeType = mime,
                                isHardwareAccelerated = isHw,
                                isSoftwareOnly = isSw,
                                maxChannels = maxChannels,
                            )
                        }
                }
                .distinctBy { "${it.name}:${it.mimeType}" }
                .sortedBy { it.mimeType }
                .toList()
        }.getOrDefault(emptyList())
    }

    fun collect(
        context: Context,
        extractorRulesVersion: Int,
        dataApiStatus: DataApiDiagnosticsInfo? = null,
        scrobblingEnabled: Boolean = false,
        ytMusicSyncEnabled: Boolean = false,
    ): DiagnosticsSnapshot {
        val appContext = context.applicationContext
        val caps: AudioOutputCapabilitiesSnapshot = AudioOutputCapabilities.inspect(appContext)
        val batteryStatus = BatteryOptimizationHelper.inspectStatus(appContext)
        val bridgeMeta = PlaybackStateBridge.meta.value
        val rustResult = RustCoreBridge.helloRustCore("Cadence Diagnostics")
        val rustLabel = when (rustResult) {
            is NativeBridgeResult.Connected ->
                "Connected (${rustResult.transport}, v${rustResult.handshake.engineVersion}, ${rustResult.handshake.pageAlignmentBytes}B page)"
            is NativeBridgeResult.LibraryNotBundled ->
                "Not bundled (${rustResult.reason})"
            is NativeBridgeResult.Error ->
                "Error (${rustResult.message})"
        }
        val activeRouteName = when (bridgeMeta.activeEngineRoute) {
            AudioEngineRoute.RUST_SYMPHONIA_OBOE -> "Rust Symphonia -> Oboe"
            AudioEngineRoute.EXOPLAYER_STREAM -> "ExoPlayer HTTPS Audio"
            AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK -> "ExoPlayer Local Fallback"
        }

        val logs = CadenceDiagnosticsLog.snapshot().map { it.formatLine() }
        val codecMatrix = CodecCapabilityMatrix.inspect(appContext)
        val prefs = PlaybackPreferencesStore.state.value

        return DiagnosticsSnapshot(
            generatedAtEpochMs = System.currentTimeMillis(),
            appVersion = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            gitCommit = BuildConfig.GIT_COMMIT,
            buildId = BuildConfig.BUILD_ID,
            contractVersion = BuildConfig.CONTRACT_VERSION,
            apiLevel = Build.VERSION.SDK_INT,
            androidRelease = Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString(),
            manufacturer = Build.MANUFACTURER ?: "Unknown",
            model = Build.MODEL ?: "Android",
            supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
            aaudioExclusiveSupported = caps.hasLowLatencyFeature,
            proAudioFeature = caps.hasProAudioFeature,
            hardwareSampleRateHz = caps.hardwareSampleRateHz,
            framesPerBuffer = caps.framesPerBuffer,
            usbDacConnected = caps.usbDacConnected,
            usbBitPerfectSupported = caps.usbBitPerfectSupported,
            usbDeviceName = caps.usbDeviceName,
            rustFfiStatus = rustLabel,
            activeEngineRoute = activeRouteName,
            activeQualityLabel = bridgeMeta.activeQualityLabel,
            batteryOptimizationExempt = batteryStatus.isIgnoringBatteryOptimizations,
            extractorRulesVersion = extractorRulesVersion,
            acceptCodecs = codecMatrix.acceptCodecsParam(),
            symphoniaCompiledCodecs = codecMatrix.symphoniaCodecs,
            activeTransitionLabel = bridgeMeta.activeTransitionLabel,
            isBluetoothOutputActive = caps.isBluetoothOutputActive || bridgeMeta.isBluetoothOutputActive,
            allowServerTranscoding = prefs.allowServerTranscoding,
            experimentalRustAllFormats = prefs.rustEngineForAllFormats,
            resolutionStrategy = prefs.resolutionStrategy.serializedName,
            rustInFlightDedupSupported = true,
            audioDecoders = inspectAudioDecoders(),
            recentLogs = logs,
            playbackTraceEvents = PlaybackTrace.snapshot(),
            dataApiStatus = dataApiStatus,
            scrobblingEnabled = scrobblingEnabled,
            ytMusicSyncEnabled = ytMusicSyncEnabled,
        )
    }

    fun formatAgeSeconds(seconds: Long?): String {
        if (seconds == null) return "none"
        return when {
            seconds < 60L -> "${seconds}s"
            seconds < 3600L -> "${seconds / 60L}m ${seconds % 60L}s"
            seconds < 86400L -> "${seconds / 3600L}h ${(seconds % 3600L) / 60L}m"
            else -> "${seconds / 86400L}d ${(seconds % 86400L) / 3600L}h"
        }
    }

    fun serializeBundleJson(snapshot: DiagnosticsSnapshot): String {
        val raw = json.encodeToString(snapshot)
        return CadenceDiagnosticsLog.redactSensitive(raw)
    }

    fun writeDiagnosticsFile(context: Context, snapshot: DiagnosticsSnapshot): File {
        val dir = File(context.applicationContext.filesDir, "diagnostics")
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, "cadence_diagnostics_v${snapshot.appVersion}.json")
        file.writeText(serializeBundleJson(snapshot), Charsets.UTF_8)
        return file
    }
}
