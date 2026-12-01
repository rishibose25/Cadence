package com.example.diagnostics

import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodecList
import android.os.Build
import com.example.BuildConfig
import com.example.core.ffi.NativeBridgeResult
import com.example.core.ffi.RustCoreBridge
import com.example.playback.AudioOutputCapabilities
import com.example.playback.BatteryOptimizationHelper
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.PlaybackStateBridge
import com.example.updater.ExtractorManager
import com.example.updater.ExtractorStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.time.Instant

@Serializable
data class AudioDecoderInfo(
    val name: String,
    val mimeTypes: List<String>,
    val isHardwareAccelerated: Boolean,
)

@Serializable
data class DiagnosticsReport(
    val generatedAtIso: String,
    val appName: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Int,
    val contractVersion: String,
    val gitCommit: String,
    val buildId: String,
    val signingCertSha256: String,
    val manufacturer: String,
    val deviceModel: String,
    val androidVersion: String,
    val apiLevel: Int,
    val supportedAbis: List<String>,
    val hardwareSampleRateHz: Int,
    val framesPerBuffer: Int,
    val lowLatencyAudio: Boolean,
    val proAudio: Boolean,
    val aaudioSupported: Boolean,
    val bitPerfectUsbSupported: Boolean,
    val usbDacName: String?,
    val rustLibraryBundled: Boolean,
    val rustHandshakeSummary: String,
    val activeAudioRoute: String,
    val activeQualityBadge: String,
    val activeTransport: String,
    val batteryOptimizationExempt: Boolean,
    val extractorStatus: ExtractorStatus,
    val androidAudioDecoders: List<AudioDecoderInfo>,
    val rustSymphoniaCodecs: List<String>,
    val recentLogs: List<CadenceLogEntry>,
)

object DiagnosticsCollector {
    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    val RUST_SYMPHONIA_CODECS = listOf(
        "FLAC (lossless)",
        "ALAC (Apple Lossless)",
        "PCM / WAV (16/24/32-bit, float)",
        "MP3 (MPEG-1/2 Layer III)",
        "AAC (ADTS / MP4)",
        "Ogg Vorbis",
    )

    fun collect(context: Context): DiagnosticsReport {
        val appContext = context.applicationContext
        val audioCaps = AudioOutputCapabilities.inspect(appContext)
        val battery = BatteryOptimizationHelper.inspectStatus(appContext)
        val serviceMeta = PlaybackStateBridge.meta.value
        val rustResult = RustCoreBridge.helloRustCore("Cadence Diagnostics")
        val rustSummary = when (rustResult) {
            is NativeBridgeResult.Connected -> rustResult.handshake.greeting
            is NativeBridgeResult.LibraryNotBundled -> "Unbundled in preview APK (ExoPlayer active)"
            is NativeBridgeResult.Error -> "Error: ${rustResult.message}"
        }
        val extractorStatus = ExtractorManager.inspect(appContext)
        val decoders = queryAudioDecoders()

        return DiagnosticsReport(
            generatedAtIso = Instant.now().toString(),
            appName = "Cadence",
            packageName = appContext.packageName,
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            contractVersion = BuildConfig.CONTRACT_VERSION,
            gitCommit = BuildConfig.GIT_COMMIT,
            buildId = BuildConfig.BUILD_ID,
            signingCertSha256 = readAppSigningSha256(appContext),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            deviceModel = Build.MODEL.orEmpty(),
            androidVersion = Build.VERSION.RELEASE.orEmpty(),
            apiLevel = Build.VERSION.SDK_INT,
            supportedAbis = Build.SUPPORTED_ABIS?.toList() ?: emptyList(),
            hardwareSampleRateHz = audioCaps.hardwareSampleRateHz,
            framesPerBuffer = audioCaps.framesPerBuffer,
            lowLatencyAudio = audioCaps.hasLowLatencyFeature,
            proAudio = audioCaps.hasProAudioFeature,
            aaudioSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1,
            bitPerfectUsbSupported = audioCaps.usbBitPerfectSupported,
            usbDacName = audioCaps.usbDeviceName,
            rustLibraryBundled = audioCaps.rustLibraryBundled,
            rustHandshakeSummary = rustSummary,
            activeAudioRoute = serviceMeta.activeEngineRoute.displayLabel,
            activeQualityBadge = serviceMeta.activeQualityLabel,
            activeTransport = serviceMeta.activeTransportLabel,
            batteryOptimizationExempt = battery.isIgnoringBatteryOptimizations,
            extractorStatus = extractorStatus,
            androidAudioDecoders = decoders,
            rustSymphoniaCodecs = RUST_SYMPHONIA_CODECS,
            recentLogs = CadenceLogger.snapshot(),
        )
    }

    fun formatJson(report: DiagnosticsReport): String = prettyJson.encodeToString(report)

    fun formatReadableText(report: DiagnosticsReport): String = buildString {
        appendLine("=== Cadence Diagnostics Bundle ===")
        appendLine("Generated: ${report.generatedAtIso}")
        appendLine("App: ${report.appName} v${report.versionName} (${report.versionCode})")
        appendLine("Build: commit=${report.gitCommit} buildId=${report.buildId} contract=${report.contractVersion}")
        appendLine("Signing SHA-256: ${report.signingCertSha256}")
        appendLine("Device: ${report.manufacturer} ${report.deviceModel} · Android ${report.androidVersion} (API ${report.apiLevel})")
        appendLine("ABIs: ${report.supportedAbis.joinToString(", ")}")
        appendLine("Audio HAL: ${report.hardwareSampleRateHz} Hz · ${report.framesPerBuffer} frames · AAudio=${report.aaudioSupported} · BitPerfectUSB=${report.bitPerfectUsbSupported}")
        appendLine("Rust FFI: bundled=${report.rustLibraryBundled} · ${report.rustHandshakeSummary}")
        appendLine("Active Path: ${report.activeAudioRoute} · ${report.activeQualityBadge} · ${report.activeTransport}")
        appendLine("Battery Exempt: ${report.batteryOptimizationExempt}")
        appendLine("Extractor: v${report.extractorStatus.version} (schema ${report.extractorStatus.schemaVersion}) verified=${report.extractorStatus.checksumVerified}")
        appendLine("Backend URL: ${PlaybackPreferencesStore.state.value.backendBaseUrl}")
        appendLine()
        appendLine("--- Rust Symphonia Codecs ---")
        report.rustSymphoniaCodecs.forEach { appendLine("  - $it") }
        appendLine()
        appendLine("--- Android MediaCodec Audio Decoders (${report.androidAudioDecoders.size}) ---")
        report.androidAudioDecoders.forEach { dec ->
            appendLine("  - ${dec.name} [${dec.mimeTypes.joinToString(", ")}] hw=${dec.isHardwareAccelerated}")
        }
        appendLine()
        appendLine("--- Recent Sanitized Logs (${report.recentLogs.size}) ---")
        report.recentLogs.forEach { log ->
            appendLine("${log.timestampIso} [${log.level}/${log.tag}] ${log.message}")
        }
    }

    fun queryAudioDecoders(): List<AudioDecoderInfo> {
        return runCatching {
            val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
            codecList.codecInfos
                .filter { !it.isEncoder }
                .mapNotNull { info ->
                    val audioMimes = info.supportedTypes.filter { it.startsWith("audio/", ignoreCase = true) }
                    if (audioMimes.isEmpty()) {
                        null
                    } else {
                        val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            info.isHardwareAccelerated
                        } else {
                            !info.name.startsWith("OMX.google.", ignoreCase = true) &&
                                !info.name.startsWith("c2.android.", ignoreCase = true)
                        }
                        AudioDecoderInfo(
                            name = info.name,
                            mimeTypes = audioMimes.sorted(),
                            isHardwareAccelerated = isHw,
                        )
                    }
                }
                .distinctBy { it.name }
                .sortedBy { it.name }
        }.getOrDefault(emptyList())
    }

    @Suppress("DEPRECATION")
    fun readAppSigningSha256(context: Context): String {
        return runCatching {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val pkgInfo = pm.getPackageInfo(context.packageName, flags)
            val sigBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
                    ?: pkgInfo.signingInfo?.signingCertificateHistory?.firstOrNull()?.toByteArray()
            } else {
                pkgInfo.signatures?.firstOrNull()?.toByteArray()
            } ?: return@runCatching "unavailable"

            sha256Hex(sigBytes)
        }.getOrDefault("unavailable")
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
