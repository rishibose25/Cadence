package com.example.core.ffi

import com.example.playback.DspSettings
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class EngineHandshakeDto(
    @SerialName("engine_name")
    val engineName: String,
    @SerialName("engine_version")
    val engineVersion: String,
    @SerialName("target_arch")
    val targetArch: String,
    @SerialName("page_alignment_bytes")
    val pageAlignmentBytes: Long,
    val greeting: String,
)

@Serializable
data class AudioFormatMetadataDto(
    val codec: String,
    @SerialName("sample_rate_hz")
    val sampleRateHz: Int,
    val channels: Int,
    @SerialName("bits_per_sample")
    val bitsPerSample: Int,
    @SerialName("duration_ms")
    val durationMs: Long,
    @SerialName("is_lossless")
    val isLossless: Boolean,
    @SerialName("replay_gain_db")
    val replayGainDb: Float? = null,
)

@Serializable
data class RustEngineStatusDto(
    @SerialName("is_playing")
    val isPlaying: Boolean = false,
    @SerialName("is_active")
    val isActive: Boolean = false,
    @SerialName("track_id")
    val trackId: String = "",
    @SerialName("position_ms")
    val positionMs: Long = 0L,
    @SerialName("duration_ms")
    val durationMs: Long = 0L,
    @SerialName("output_sample_rate_hz")
    val outputSampleRateHz: Int = 48_000,
    @SerialName("is_exclusive_mode")
    val isExclusiveMode: Boolean = false,
    @SerialName("is_bit_perfect_usb")
    val isBitPerfectUsb: Boolean = false,
    @SerialName("is_resampled")
    val isResampled: Boolean = false,
    @SerialName("quality_badge")
    val qualityBadge: String = "",
    @SerialName("transition_kind")
    val transitionKind: String = "Gapless",
    @SerialName("last_error")
    val lastError: String? = null,
)

@Serializable
data class RustDspConfigDto(
    @SerialName("eq_enabled")
    val eqEnabled: Boolean,
    val preset: String,
    @SerialName("band_gains_db")
    val bandGainsDb: List<Float>,
    @SerialName("bass_boost_db")
    val bassBoostDb: Float,
    @SerialName("preamp_db")
    val preampDb: Float,
    @SerialName("loudness_normalization_enabled")
    val loudnessNormalizationEnabled: Boolean,
    @SerialName("gapless_enabled")
    val gaplessEnabled: Boolean,
    @SerialName("crossfade_ms")
    val crossfadeMs: Int,
    @SerialName("spatial_8d_enabled")
    val spatial8dEnabled: Boolean = false,
    @SerialName("spatial_8d_intensity")
    val spatial8dIntensity: Float = 0.55f,
    @SerialName("spatial_8d_speed_hz")
    val spatial8dSpeedHz: Float = 0.18f,
    @SerialName("dj_mode_enabled")
    val djModeEnabled: Boolean = false,
    @SerialName("dj_transition_ms")
    val djTransitionMs: Int = 6_000,
    @SerialName("dj_bpm_aware_enabled")
    val djBpmAwareEnabled: Boolean = true,
    @SerialName("effects_enabled")
    val effectsEnabled: Boolean = false,
    @SerialName("auto_headroom_enabled")
    val autoHeadroomEnabled: Boolean = true,
    @SerialName("limiter_enabled")
    val limiterEnabled: Boolean = true,
    @SerialName("limiter_ceiling_db")
    val limiterCeilingDb: Float = -0.3f,
    @SerialName("use_system_equalizer")
    val useSystemEqualizer: Boolean = false,
    @SerialName("spatial_8d_period_sec")
    val spatial8dPeriodSec: Float = 14.0f,
    @SerialName("spatial_8d_direction_ccw")
    val spatial8dDirectionCcw: Boolean = false,
    @SerialName("stereo_width")
    val stereoWidth: Float = 1.0f,
    val balance: Float = 0.0f,
    @SerialName("reverb_mode")
    val reverbMode: Int = 0,
    @SerialName("reverb_mix")
    val reverbMix: Float = 0.22f,
    @SerialName("reverb_room_size")
    val reverbRoomSize: Float = 0.55f,
    @SerialName("reverb_damping")
    val reverbDamping: Float = 0.45f,
    @SerialName("delay_enabled")
    val delayEnabled: Boolean = false,
    @SerialName("delay_time_ms")
    val delayTimeMs: Float = 240.0f,
    @SerialName("delay_feedback")
    val delayFeedback: Float = 0.30f,
    @SerialName("delay_mix")
    val delayMix: Float = 0.20f,
    @SerialName("delay_ping_pong")
    val delayPingPong: Boolean = true,
    @SerialName("voice_clarity_enabled")
    val voiceClarityEnabled: Boolean = false,
    @SerialName("voice_clarity_amount")
    val voiceClarityAmount: Float = 0.60f,
    @SerialName("crossfeed_enabled")
    val crossfeedEnabled: Boolean = false,
    @SerialName("crossfeed_amount")
    val crossfeedAmount: Float = 0.45f,
    @SerialName("loudness_enhancer_enabled")
    val loudnessEnhancerEnabled: Boolean = false,
    @SerialName("loudness_enhancer_db")
    val loudnessEnhancerDb: Float = 4.0f,
) {
    companion object {
        fun from(settings: DspSettings): RustDspConfigDto {
            val c = settings.clamped()
            return RustDspConfigDto(
                eqEnabled = c.eqEnabled,
                preset = c.eqPreset.serializedName,
                bandGainsDb = c.bandGainsDb,
                bassBoostDb = c.bassBoostDb,
                preampDb = c.preampDb,
                loudnessNormalizationEnabled = c.loudnessNormalizationEnabled,
                gaplessEnabled = c.gaplessEnabled,
                crossfadeMs = c.crossfadeSeconds * 1_000,
                spatial8dEnabled = c.spatial8dEnabled && !c.systemSpatializerEnabled,
                spatial8dIntensity = c.spatial8dIntensity,
                spatial8dSpeedHz = c.spatial8dSpeedHz,
                djModeEnabled = c.djModeEnabled,
                djTransitionMs = c.djTransitionDurationSeconds * 1_000,
                djBpmAwareEnabled = c.djBpmAwareEnabled,
                effectsEnabled = c.effectsEnabled,
                autoHeadroomEnabled = c.autoHeadroomEnabled,
                limiterEnabled = c.limiterEnabled,
                limiterCeilingDb = c.limiterCeilingDb,
                useSystemEqualizer = c.useSystemEqualizer,
                spatial8dPeriodSec = c.spatial8dPeriodSec,
                spatial8dDirectionCcw = c.spatial8dDirection == com.example.playback.Spatial8dDirection.COUNTER_CLOCKWISE,
                stereoWidth = c.stereoWidth,
                balance = c.balance,
                reverbMode = c.reverbMode.nativeCode,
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
            )
        }
    }
}

@Serializable
private data class RustCommandEnvelope(
    val op: String,
    @SerialName("track_id")
    val trackId: String? = null,
    @SerialName("file_path")
    val filePath: String? = null,
    @SerialName("start_position_ms")
    val startPositionMs: Long? = null,
    @SerialName("preferred_sample_rate_hz")
    val preferredSampleRateHz: Int? = null,
    @SerialName("request_exclusive")
    val requestExclusive: Boolean? = null,
    @SerialName("is_bit_perfect_usb")
    val isBitPerfectUsb: Boolean? = null,
    @SerialName("position_ms")
    val positionMs: Long? = null,
    val config: RustDspConfigDto? = null,
)

sealed interface NativeBridgeResult {
    data class Connected(
        val handshake: EngineHandshakeDto,
        val transport: String,
    ) : NativeBridgeResult

    data class LibraryNotBundled(
        val reason: String,
    ) : NativeBridgeResult

    data class Error(
        val message: String,
    ) : NativeBridgeResult
}

interface CadenceEngineBackend {
    fun helloJson(caller: String): String
    fun probeAudioJson(path: String): String
    fun engineCommandJson(cmdJson: String): String
}

internal interface CadenceNativeLibrary : Library {
    fun cadence_hello_json(caller: String): Pointer?
    fun cadence_probe_audio_json(path: String): Pointer?
    fun cadence_engine_command_json(cmdJson: String): Pointer?
    fun cadence_redact_url_json(rawUrl: String): Pointer?
    fun cadence_verify_profile_pack_json(packJson: String, nowEpochSec: Long): Pointer?
    fun cadence_free_c_string(ptr: Pointer?)
}

/**
 * Bridge to the Rust `cadence-core` native library.
 *
 * Uses generated UniFFI bindings (`uniffi.cadence_core`) when present, with a JNA C-ABI
 * fallback, and safely surfaces `LibraryNotBundled` when `.so` artifacts
 * have not yet been compiled with `cargo-ndk`.
 */
object RustCoreBridge {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    @Volatile
    private var cachedLibrary: CadenceNativeLibrary? = null

    @Volatile
    private var loadAttempted = false

    @Volatile
    private var testEngineBackendOverride: CadenceEngineBackend? = null

    fun setTestEngineBackendOverride(backend: CadenceEngineBackend?) {
        testEngineBackendOverride = backend
    }

    fun isNativeLibraryLoaded(): Boolean = testEngineBackendOverride != null || loadNativeLibrary() != null

    private fun loadNativeLibrary(): CadenceNativeLibrary? {
        if (loadAttempted) return cachedLibrary
        synchronized(this) {
            if (!loadAttempted) {
                loadAttempted = true
                cachedLibrary = runCatching {
                    Native.load("cadence_core", CadenceNativeLibrary::class.java)
                }.getOrNull()
            }
            return cachedLibrary
        }
    }

    fun helloRustCore(caller: String): NativeBridgeResult {
        testEngineBackendOverride?.let { overrideBackend ->
            return try {
                val payload = overrideBackend.helloJson(caller)
                if (payload.contains("\"error\"")) {
                    NativeBridgeResult.Error(payload)
                } else {
                    val handshake = json.decodeFromString<EngineHandshakeDto>(payload)
                    NativeBridgeResult.Connected(
                        handshake = handshake,
                        transport = "Test Backend Override",
                    )
                }
            } catch (err: Throwable) {
                NativeBridgeResult.Error(err.message ?: err::class.java.simpleName)
            }
        }

        tryUniFfiBinding(caller)?.let { return it }

        return try {
            val lib = loadNativeLibrary()
                ?: return NativeBridgeResult.LibraryNotBundled(
                    reason = "libcadence_core.so not found in jniLibs",
                )
            val ptr = lib.cadence_hello_json(caller)
                ?: return NativeBridgeResult.Error("Native library returned null pointer")
            try {
                val payload = ptr.getString(0, "UTF-8")
                if (payload.contains("\"error\"")) {
                    NativeBridgeResult.Error(payload)
                } else {
                    val handshake = json.decodeFromString<EngineHandshakeDto>(payload)
                    NativeBridgeResult.Connected(
                        handshake = handshake,
                        transport = "JNA/C-ABI fallback",
                    )
                }
            } finally {
                lib.cadence_free_c_string(ptr)
            }
        } catch (err: UnsatisfiedLinkError) {
            NativeBridgeResult.LibraryNotBundled(
                reason = err.message ?: "libcadence_core.so not found in jniLibs",
            )
        } catch (err: Throwable) {
            NativeBridgeResult.Error(err.message ?: err::class.java.simpleName)
        }
    }

    fun probeAudioFile(filePath: String): Result<AudioFormatMetadataDto> = runCatching {
        testEngineBackendOverride?.let { overrideBackend ->
            val payload = overrideBackend.probeAudioJson(filePath)
            if (payload.contains("\"error\"")) {
                error(payload)
            }
            return@runCatching json.decodeFromString<AudioFormatMetadataDto>(payload)
        }

        val lib = loadNativeLibrary()
            ?: error("libcadence_core.so not bundled")
        val ptr = lib.cadence_probe_audio_json(filePath)
            ?: error("Native library returned null pointer")
        try {
            val payload = ptr.getString(0, "UTF-8")
            if (payload.contains("\"error\"")) {
                error(payload)
            }
            json.decodeFromString<AudioFormatMetadataDto>(payload)
        } finally {
            lib.cadence_free_c_string(ptr)
        }
    }

    fun redactUrlNativeOrNull(rawUrl: String): String? {
        val lib = loadNativeLibrary() ?: return null
        val ptr = runCatching { lib.cadence_redact_url_json(rawUrl) }.getOrNull() ?: return null
        return try {
            val payload = ptr.getString(0, "UTF-8")
            val match = Regex(""""redacted"\s*:\s*"([^"]*)"""").find(payload)
            match?.groupValues?.getOrNull(1)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { lib.cadence_free_c_string(ptr) }
        }
    }

    fun verifyProfilePackJsonNative(packJson: String, nowEpochSec: Long): Result<Int>? {
        val lib = loadNativeLibrary() ?: return null
        val ptr = runCatching {
            lib.cadence_verify_profile_pack_json(packJson, nowEpochSec)
        }.getOrNull() ?: return null
        return try {
            val payload = ptr.getString(0, "UTF-8")
            if (payload.contains(""""valid":true""")) {
                val ver = Regex(""""pack_version"\s*:\s*(\d+)""").find(payload)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                Result.success(ver)
            } else {
                Result.failure(IllegalArgumentException(payload))
            }
        } finally {
            runCatching { lib.cadence_free_c_string(ptr) }
        }
    }

    fun playLocalFile(
        trackId: String,
        filePath: String,
        startPositionMs: Long,
        preferredSampleRateHz: Int,
        requestExclusive: Boolean,
        isBitPerfectUsb: Boolean,
    ): Result<RustEngineStatusDto> = sendCommand(
        RustCommandEnvelope(
            op = "play",
            trackId = trackId,
            filePath = filePath,
            startPositionMs = startPositionMs,
            preferredSampleRateHz = preferredSampleRateHz,
            requestExclusive = requestExclusive,
            isBitPerfectUsb = isBitPerfectUsb,
        ),
    )

    fun queueNextLocalFile(trackId: String, filePath: String): Result<RustEngineStatusDto> =
        sendCommand(
            RustCommandEnvelope(
                op = "queue_next",
                trackId = trackId,
                filePath = filePath,
            ),
        )

    fun pauseEngine(): Result<RustEngineStatusDto> = sendCommand(RustCommandEnvelope(op = "pause"))

    fun resumeEngine(): Result<RustEngineStatusDto> = sendCommand(RustCommandEnvelope(op = "resume"))

    fun seekEngine(positionMs: Long): Result<RustEngineStatusDto> =
        sendCommand(RustCommandEnvelope(op = "seek", positionMs = positionMs))

    fun stopEngine(): Result<RustEngineStatusDto> = sendCommand(RustCommandEnvelope(op = "stop"))

    fun updateDsp(settings: DspSettings): Result<RustEngineStatusDto> =
        sendCommand(
            RustCommandEnvelope(
                op = "update_dsp",
                config = RustDspConfigDto.from(settings),
            ),
        )

    fun pollStatus(): Result<RustEngineStatusDto> = sendCommand(RustCommandEnvelope(op = "status"))

    private fun sendCommand(cmd: RustCommandEnvelope): Result<RustEngineStatusDto> = runCatching {
        val encoded = json.encodeToString(cmd)
        testEngineBackendOverride?.let { overrideBackend ->
            val payload = overrideBackend.engineCommandJson(encoded)
            if (payload.contains("\"error\"")) {
                error(payload)
            }
            return@runCatching json.decodeFromString<RustEngineStatusDto>(payload)
        }

        val lib = loadNativeLibrary()
            ?: error("libcadence_core.so not bundled")
        val ptr = lib.cadence_engine_command_json(encoded)
            ?: error("Native library returned null pointer")
        try {
            val payload = ptr.getString(0, "UTF-8")
            if (payload.contains("\"error\"")) {
                error(payload)
            }
            json.decodeFromString<RustEngineStatusDto>(payload)
        } finally {
            lib.cadence_free_c_string(ptr)
        }
    }

    private fun tryUniFfiBinding(caller: String): NativeBridgeResult? {
        return try {
            val ktClass = Class.forName("uniffi.cadence_core.Cadence_coreKt")
            val method = ktClass.getMethod("helloRustCore", String::class.java)
            val record = method.invoke(null, caller) ?: return null
            val recordClass = record::class.java
            val handshake = EngineHandshakeDto(
                engineName = recordClass.getMethod("getEngineName").invoke(record) as String,
                engineVersion = recordClass.getMethod("getEngineVersion").invoke(record) as String,
                targetArch = recordClass.getMethod("getTargetArch").invoke(record) as String,
                pageAlignmentBytes = (recordClass.getMethod("getPageAlignmentBytes").invoke(record) as Number).toLong(),
                greeting = recordClass.getMethod("getGreeting").invoke(record) as String,
            )
            NativeBridgeResult.Connected(
                handshake = handshake,
                transport = "UniFFI Kotlin bindings",
            )
        } catch (_: ClassNotFoundException) {
            null
        } catch (err: UnsatisfiedLinkError) {
            NativeBridgeResult.LibraryNotBundled(
                reason = err.message ?: "libcadence_core.so not found in jniLibs",
            )
        } catch (err: Throwable) {
            NativeBridgeResult.Error(err.cause?.message ?: err.message ?: "UniFFI invocation failed")
        }
    }
}
