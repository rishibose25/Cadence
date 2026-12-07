package com.example.core.ffi

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

enum class CrossfadeCurveOption(val wireValue: String) {
    AUTO("auto"),
    EQUAL_POWER("equal_power"),
    EQUAL_GAIN("equal_gain"),
    COMPROMISE_45DB("compromise_45db"),
}

enum class LowBandModeOption(val wireValue: String) {
    AUTO("auto"),
    BASS_SWAP("bass_swap"),
    SIMPLE_DELAY("simple_delay"),
    FULL_BAND("full_band"),
}

enum class SpatialOutputRouteMode(val wireValue: String) {
    PLATFORM_NATIVE_BED("platform_native_bed"),
    SOFTWARE_VIRTUALIZER("software_virtualizer"),
}

/**
 * User-configurable Studio Crossfade settings crossing Kotlin -> Rust UniFFI/C-ABI.
 * Bounds match `cadence_crossfade` constants (`3..=12 s`, `100..=200 Hz`, `300..=800 ms`).
 */
data class StudioCrossfadeSettings(
    val enabled: Boolean = true,
    val durationSeconds: Int = DEFAULT_DURATION_SECONDS,
    val curveOption: CrossfadeCurveOption = CrossfadeCurveOption.AUTO,
    val lowBandMode: LowBandModeOption = LowBandModeOption.AUTO,
    val crossoverHz: Float = DEFAULT_CROSSOVER_HZ,
    val monoBelowCrossover: Boolean = false,
    val beatAlignEnabled: Boolean = true,
    /** Bounded +/-6% WSOLA tempo ramp; strictly opt-in and OFF by default (R2). */
    val tempoRampEnabled: Boolean = false,
    val targetLufs: Double = DEFAULT_TARGET_LUFS,
    val silenceTrimDbfs: Float = DEFAULT_SILENCE_TRIM_DBFS,
    val fastSkipFadeMs: Int = DEFAULT_FAST_SKIP_MS,
) {
    fun clamped(): StudioCrossfadeSettings = copy(
        durationSeconds = durationSeconds.coerceIn(MIN_DURATION_SECONDS, MAX_DURATION_SECONDS),
        crossoverHz = if (crossoverHz.isFinite()) {
            crossoverHz.coerceIn(MIN_CROSSOVER_HZ, MAX_CROSSOVER_HZ)
        } else {
            DEFAULT_CROSSOVER_HZ
        },
        targetLufs = if (targetLufs.isFinite()) {
            targetLufs.coerceIn(MIN_TARGET_LUFS, MAX_TARGET_LUFS)
        } else {
            DEFAULT_TARGET_LUFS
        },
        silenceTrimDbfs = if (silenceTrimDbfs.isFinite()) {
            silenceTrimDbfs.coerceIn(MIN_SILENCE_TRIM_DBFS, MAX_SILENCE_TRIM_DBFS)
        } else {
            DEFAULT_SILENCE_TRIM_DBFS
        },
        fastSkipFadeMs = fastSkipFadeMs.coerceIn(MIN_FAST_SKIP_MS, MAX_FAST_SKIP_MS),
    )

    fun toFfiDto(): FfiCrossfadeSettingsDto {
        val c = clamped()
        return FfiCrossfadeSettingsDto(
            enabled = c.enabled,
            durationS = c.durationSeconds.toDouble(),
            curveMode = c.curveOption.wireValue,
            lowBandMode = c.lowBandMode.wireValue,
            crossoverHz = c.crossoverHz,
            monoBelowCrossover = c.monoBelowCrossover,
            beatAlignEnabled = c.beatAlignEnabled,
            tempoRampEnabled = c.tempoRampEnabled,
            targetLufs = c.targetLufs,
            silenceTrimDbfs = c.silenceTrimDbfs,
            fastSkipFadeMs = c.fastSkipFadeMs,
        )
    }

    companion object {
        const val MIN_DURATION_SECONDS = 3
        const val MAX_DURATION_SECONDS = 12
        const val DEFAULT_DURATION_SECONDS = 6
        const val MIN_CROSSOVER_HZ = 100f
        const val MAX_CROSSOVER_HZ = 200f
        const val DEFAULT_CROSSOVER_HZ = 150f
        const val MIN_TARGET_LUFS = -30.0
        const val MAX_TARGET_LUFS = -6.0
        const val DEFAULT_TARGET_LUFS = -14.0
        const val MIN_SILENCE_TRIM_DBFS = -90f
        const val MAX_SILENCE_TRIM_DBFS = -24f
        const val DEFAULT_SILENCE_TRIM_DBFS = -60f
        const val MIN_FAST_SKIP_MS = 300
        const val MAX_FAST_SKIP_MS = 800
        const val DEFAULT_FAST_SKIP_MS = 400
    }
}

@Serializable
data class FfiCrossfadeSettingsDto(
    val enabled: Boolean = true,
    @SerialName("duration_s")
    val durationS: Double = 6.0,
    @SerialName("curve_mode")
    val curveMode: String = "auto",
    @SerialName("low_band_mode")
    val lowBandMode: String = "auto",
    @SerialName("crossover_hz")
    val crossoverHz: Float = 150f,
    @SerialName("mono_below_crossover")
    val monoBelowCrossover: Boolean = false,
    @SerialName("beat_align_enabled")
    val beatAlignEnabled: Boolean = true,
    @SerialName("tempo_ramp_enabled")
    val tempoRampEnabled: Boolean = false,
    @SerialName("target_lufs")
    val targetLufs: Double = -14.0,
    @SerialName("silence_trim_dbfs")
    val silenceTrimDbfs: Float = -60f,
    @SerialName("fast_skip_fade_ms")
    val fastSkipFadeMs: Int = 400,
)

@Serializable
data class FfiSpatialBusConfigDto(
    @SerialName("sample_rate_hz")
    val sampleRateHz: Int = 48_000,
    @SerialName("output_channels")
    val outputChannels: Int = 2,
    @SerialName("platform_spatializer_active")
    val platformSpatializerActive: Boolean = false,
)

@Serializable
data class FfiTransitionPlanRequestDto(
    @SerialName("outgoing_content_id")
    val outgoingContentId: String,
    @SerialName("incoming_content_id")
    val incomingContentId: String,
    @SerialName("out_total_frames")
    val outTotalFrames: Long,
    @SerialName("in_total_frames")
    val inTotalFrames: Long,
    @SerialName("sample_rate_hz")
    val sampleRateHz: Int = 48_000,
    @SerialName("out_channels")
    val outChannels: Int = 2,
    @SerialName("in_channels")
    val inChannels: Int = 2,
    @SerialName("is_continuous_mix")
    val isContinuousMix: Boolean = false,
)

@Serializable
data class StudioTransitionPlanSummary(
    @SerialName("plan_id")
    val planId: Long = 0L,
    @SerialName("start_frame_out")
    val startFrameOut: Long = 0L,
    @SerialName("start_frame_in")
    val startFrameIn: Long = 0L,
    @SerialName("len_frames")
    val lenFrames: Long = 0L,
    @SerialName("skip_crossfade")
    val skipCrossfade: Boolean = false,
    @SerialName("skip_reason")
    val skipReason: String? = null,
    @SerialName("planned_by")
    val plannedBy: String = "default",
    val curve: String = "equal_power",
    @SerialName("low_policy")
    val lowPolicy: String = "full_band",
    @SerialName("beat_aligned")
    val beatAligned: Boolean = false,
    @SerialName("anchor_phase_error_ms")
    val anchorPhaseErrorMs: Double? = null,
    @SerialName("duration_shrunk_for_short_track")
    val durationShrunkForShortTrack: Boolean = false,
    @SerialName("gain_out_db")
    val gainOutDb: Float = 0f,
    @SerialName("gain_in_db")
    val gainInDb: Float = 0f,
)

@Serializable
data class StudioCrossfadeTelemetry(
    val state: String = "idle",
    @SerialName("active_plan_id")
    val activePlanId: Long = 0L,
    @SerialName("fade_progress_milli")
    val fadeProgressMilli: Int = 0,
    @SerialName("incoming_underruns")
    val incomingUnderruns: Long = 0L,
    @SerialName("premature_outgoing_eofs")
    val prematureOutgoingEofs: Long = 0L,
    @SerialName("non_finite_sanitized")
    val nonFiniteSanitized: Long = 0L,
    @SerialName("cached_hints_count")
    val cachedHintsCount: Int = 0,
    @SerialName("spatial_output_mode")
    val spatialOutputMode: String = SpatialOutputRouteMode.PLATFORM_NATIVE_BED.wireValue,
    @SerialName("bus_channels")
    val busChannels: Int = 2,
    @SerialName("bus_sample_rate_hz")
    val busSampleRateHz: Int = 48_000,
)

sealed interface CrossfadeControlEvent {
    data object Pause : CrossfadeControlEvent
    data object Resume : CrossfadeControlEvent
    data object Abort : CrossfadeControlEvent
    data class FastSkip(val durationMs: Int = StudioCrossfadeSettings.DEFAULT_FAST_SKIP_MS) : CrossfadeControlEvent
    data object AcknowledgeCompleted : CrossfadeControlEvent
}

@Serializable
private data class CrossfadeCAbiEnvelope(
    val op: String,
    val settings: FfiCrossfadeSettingsDto? = null,
    val config: FfiSpatialBusConfigDto? = null,
    @SerialName("hints_json")
    val hintsJson: String? = null,
    val request: FfiTransitionPlanRequestDto? = null,
    val command: JsonElement? = null,
)

@Serializable
private data class SubmitHintsResponseDto(
    @SerialName("content_id")
    val contentId: String,
)

interface CrossfadeNativeBackend {
    fun updateSettings(settings: FfiCrossfadeSettingsDto): Result<StudioCrossfadeTelemetry>
    fun configureSpatialBus(config: FfiSpatialBusConfigDto): Result<StudioCrossfadeTelemetry>
    fun submitHintsJson(hintsJson: String): Result<String>
    fun planAndArmTransition(request: FfiTransitionPlanRequestDto): Result<StudioTransitionPlanSummary>
    fun sendControl(event: CrossfadeControlEvent): Result<StudioCrossfadeTelemetry>
    fun telemetry(): Result<StudioCrossfadeTelemetry>
}

internal interface CadenceCrossfadeNativeLibrary : Library {
    fun cadence_crossfade_command_json(cmdJson: String): Pointer?
    fun cadence_free_c_string(ptr: Pointer?)
}

/**
 * Non-RT Kotlin <-> Rust Studio Crossfade bridge.
 *
 * Transport priority:
 * 1. Injectable test backend (for deterministic JVM/Robolectric tests without `.so`).
 * 2. JNA C-ABI entrypoint `cadence_crossfade_command_json` inside `libcadence_core.so`
 *    (mirrors the generated UniFFI `crossfade_*` functions in `cadence-core/src/lib.rs`).
 * 3. Safe local fallback when `libcadence_core.so` is not yet bundled in `jniLibs`,
 *    computing deterministic default plans without ever throwing or blocking playback.
 */
object CrossfadeNativeBridge {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var cachedLibrary: CadenceCrossfadeNativeLibrary? = null

    @Volatile
    private var loadAttempted = false

    @Volatile
    private var testBackendOverride: CrossfadeNativeBackend? = null

    private val localFallbackLock = Any()
    private val localPlanCounter = AtomicLong(1L)
    private var localSettings: StudioCrossfadeSettings = StudioCrossfadeSettings()
    private var localSpatialConfig: FfiSpatialBusConfigDto = FfiSpatialBusConfigDto()
    private val localHintsCache: MutableSet<String> = linkedSetOf()
    private var localStateLabel: String = "idle"
    private var localActivePlanId: Long = 0L

    fun setTestBackendOverride(backend: CrossfadeNativeBackend?) {
        testBackendOverride = backend
    }

    fun resetLocalFallbackForTesting() {
        synchronized(localFallbackLock) {
            localSettings = StudioCrossfadeSettings()
            localSpatialConfig = FfiSpatialBusConfigDto()
            localHintsCache.clear()
            localStateLabel = "idle"
            localActivePlanId = 0L
            localPlanCounter.set(1L)
        }
    }

    private fun loadNativeLibrary(): CadenceCrossfadeNativeLibrary? {
        if (loadAttempted) return cachedLibrary
        synchronized(this) {
            if (!loadAttempted) {
                loadAttempted = true
                cachedLibrary = runCatching {
                    Native.load("cadence_core", CadenceCrossfadeNativeLibrary::class.java)
                }.getOrNull()
            }
            return cachedLibrary
        }
    }

    fun updateSettings(settings: StudioCrossfadeSettings): Result<StudioCrossfadeTelemetry> {
        val clamped = settings.clamped()
        val dto = clamped.toFfiDto()
        testBackendOverride?.let { return it.updateSettings(dto) }

        val nativeResult = invokeCAbi(
            CrossfadeCAbiEnvelope(op = "update_settings", settings = dto),
        ) { payload -> json.decodeFromString<StudioCrossfadeTelemetry>(payload) }
        if (nativeResult != null) return nativeResult

        synchronized(localFallbackLock) {
            localSettings = clamped
            return Result.success(buildLocalTelemetryLocked())
        }
    }

    fun configureSpatialBus(config: FfiSpatialBusConfigDto): Result<StudioCrossfadeTelemetry> {
        val sanitized = config.copy(
            sampleRateHz = config.sampleRateHz.coerceIn(8_000, 384_000),
            outputChannels = config.outputChannels.coerceIn(1, 16),
        )
        testBackendOverride?.let { return it.configureSpatialBus(sanitized) }

        val nativeResult = invokeCAbi(
            CrossfadeCAbiEnvelope(op = "configure_spatial_bus", config = sanitized),
        ) { payload -> json.decodeFromString<StudioCrossfadeTelemetry>(payload) }
        if (nativeResult != null) return nativeResult

        synchronized(localFallbackLock) {
            localSpatialConfig = sanitized
            return Result.success(buildLocalTelemetryLocked())
        }
    }

    fun submitHintsJson(hintsJson: String): Result<String> {
        if (hintsJson.isBlank()) {
            return Result.failure(IllegalArgumentException("TransitionHints JSON must not be blank"))
        }
        testBackendOverride?.let { return it.submitHintsJson(hintsJson) }

        val nativeResult = invokeCAbi(
            CrossfadeCAbiEnvelope(op = "submit_hints", hintsJson = hintsJson),
        ) { payload -> json.decodeFromString<SubmitHintsResponseDto>(payload).contentId }
        if (nativeResult != null) return nativeResult

        val match = Regex(""""content_id"\s*:\s*"([^"]+)"""").find(hintsJson)
            ?: return Result.failure(IllegalArgumentException("Missing content_id in TransitionHints JSON"))
        val contentId = match.groupValues[1]
        synchronized(localFallbackLock) {
            localHintsCache.remove(contentId)
            if (localHintsCache.size >= 32) {
                localHintsCache.firstOrNull()?.let { localHintsCache.remove(it) }
            }
            localHintsCache.add(contentId)
        }
        return Result.success(contentId)
    }

    fun planAndArmTransition(request: FfiTransitionPlanRequestDto): Result<StudioTransitionPlanSummary> {
        testBackendOverride?.let { return it.planAndArmTransition(request) }

        val nativeResult = invokeCAbi(
            CrossfadeCAbiEnvelope(op = "plan_and_arm", request = request),
        ) { payload -> json.decodeFromString<StudioTransitionPlanSummary>(payload) }
        if (nativeResult != null) return nativeResult

        return Result.success(computeLocalFallbackPlan(request))
    }

    fun sendControl(event: CrossfadeControlEvent): Result<StudioCrossfadeTelemetry> {
        testBackendOverride?.let { return it.sendControl(event) }

        val encodedEvent = encodeControlEvent(event)
        val nativeResult = invokeCAbi(
            CrossfadeCAbiEnvelope(op = "control", command = encodedEvent),
        ) { payload -> json.decodeFromString<StudioCrossfadeTelemetry>(payload) }
        if (nativeResult != null) return nativeResult

        synchronized(localFallbackLock) {
            localStateLabel = when (event) {
                CrossfadeControlEvent.Abort -> "aborted"
                CrossfadeControlEvent.AcknowledgeCompleted -> "idle"
                CrossfadeControlEvent.Pause,
                CrossfadeControlEvent.Resume,
                is CrossfadeControlEvent.FastSkip,
                -> localStateLabel
            }
            return Result.success(buildLocalTelemetryLocked())
        }
    }

    fun telemetry(): Result<StudioCrossfadeTelemetry> {
        testBackendOverride?.let { return it.telemetry() }

        val nativeResult = invokeCAbi(
            CrossfadeCAbiEnvelope(op = "telemetry"),
        ) { payload -> json.decodeFromString<StudioCrossfadeTelemetry>(payload) }
        if (nativeResult != null) return nativeResult

        synchronized(localFallbackLock) {
            return Result.success(buildLocalTelemetryLocked())
        }
    }

    private fun encodeControlEvent(event: CrossfadeControlEvent): JsonElement = when (event) {
        CrossfadeControlEvent.Pause -> JsonPrimitive("Pause")
        CrossfadeControlEvent.Resume -> JsonPrimitive("Resume")
        CrossfadeControlEvent.Abort -> JsonPrimitive("Abort")
        CrossfadeControlEvent.AcknowledgeCompleted -> JsonPrimitive("AcknowledgeCompleted")
        is CrossfadeControlEvent.FastSkip -> {
            val ms = event.durationMs.coerceIn(
                StudioCrossfadeSettings.MIN_FAST_SKIP_MS,
                StudioCrossfadeSettings.MAX_FAST_SKIP_MS,
            )
            buildJsonObject {
                put("FastSkip", buildJsonObject { put("duration_ms", ms) })
            }
        }
    }

    private fun <T> invokeCAbi(
        envelope: CrossfadeCAbiEnvelope,
        decode: (String) -> T,
    ): Result<T>? {
        val lib = loadNativeLibrary() ?: return null
        return runCatching {
            val encoded = json.encodeToString(envelope)
            val ptr = lib.cadence_crossfade_command_json(encoded)
                ?: error("Native crossfade library returned null pointer")
            try {
                val payload = ptr.getString(0, "UTF-8")
                if (payload.contains(""""error"""")) {
                    error(payload)
                }
                decode(payload)
            } finally {
                lib.cadence_free_c_string(ptr)
            }
        }
    }

    private fun computeLocalFallbackPlan(
        req: FfiTransitionPlanRequestDto,
    ): StudioTransitionPlanSummary = synchronized(localFallbackLock) {
        val planId = localPlanCounter.getAndIncrement()
        val settings = localSettings.clamped()
        val sr = req.sampleRateHz.coerceIn(8_000, 384_000).toLong()
        val minTrackFrames = min(req.outTotalFrames, req.inTotalFrames)
        if (!settings.enabled) {
            return StudioTransitionPlanSummary(
                planId = planId,
                startFrameOut = req.outTotalFrames,
                skipCrossfade = true,
                skipReason = "disabled_by_user",
                plannedBy = "default",
            )
        }
        if (req.isContinuousMix) {
            return StudioTransitionPlanSummary(
                planId = planId,
                startFrameOut = req.outTotalFrames,
                skipCrossfade = true,
                skipReason = "gapless_or_continuous_mix",
                plannedBy = "default",
            )
        }
        if (minTrackFrames < sr) {
            return StudioTransitionPlanSummary(
                planId = planId,
                startFrameOut = req.outTotalFrames,
                skipCrossfade = true,
                skipReason = "track_too_short",
                plannedBy = "default",
            )
        }
        val nominalFrames = settings.durationSeconds.toLong() * sr
        val maxAllowedFrames = max(1L, minTrackFrames / 2L)
        val lenFrames = min(nominalFrames, maxAllowedFrames)
        val shrunk = lenFrames < nominalFrames
        val startOut = max(0L, req.outTotalFrames - lenFrames)
        val hasBothHints = localHintsCache.contains(req.outgoingContentId) &&
            localHintsCache.contains(req.incomingContentId)
        localActivePlanId = planId
        localStateLabel = "armed"
        StudioTransitionPlanSummary(
            planId = planId,
            startFrameOut = startOut,
            startFrameIn = 0L,
            lenFrames = lenFrames,
            skipCrossfade = false,
            plannedBy = if (hasBothHints) "hints" else "default",
            curve = if (settings.curveOption == CrossfadeCurveOption.AUTO) {
                "equal_power"
            } else {
                settings.curveOption.wireValue
            },
            lowPolicy = if (settings.lowBandMode == LowBandModeOption.AUTO) {
                "full_band"
            } else {
                settings.lowBandMode.wireValue
            },
            durationShrunkForShortTrack = shrunk,
        )
    }

    private fun buildLocalTelemetryLocked(): StudioCrossfadeTelemetry = StudioCrossfadeTelemetry(
        state = localStateLabel,
        activePlanId = localActivePlanId,
        cachedHintsCount = localHintsCache.size,
        spatialOutputMode = if (localSpatialConfig.platformSpatializerActive) {
            SpatialOutputRouteMode.PLATFORM_NATIVE_BED.wireValue
        } else {
            SpatialOutputRouteMode.SOFTWARE_VIRTUALIZER.wireValue
        },
        busChannels = localSpatialConfig.outputChannels,
        busSampleRateHz = localSpatialConfig.sampleRateHz,
    )
}
