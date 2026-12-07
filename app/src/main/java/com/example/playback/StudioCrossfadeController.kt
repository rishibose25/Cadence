package com.example.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.Spatializer
import android.os.Build
import androidx.annotation.RequiresApi
import com.example.core.ffi.CrossfadeControlEvent
import com.example.core.ffi.CrossfadeNativeBridge
import com.example.core.ffi.FfiSpatialBusConfigDto
import com.example.core.ffi.FfiTransitionPlanRequestDto
import com.example.core.ffi.SpatialOutputRouteMode
import com.example.core.ffi.StudioCrossfadeSettings
import com.example.core.ffi.StudioCrossfadeTelemetry
import com.example.core.ffi.StudioTransitionPlanSummary
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.math.max

/**
 * Process-wide reactive holder for Studio Crossfade user settings (`3..=12 s`,
 * curve law, LR4 crossover, bass policy, optional +/-6% tempo ramp).
 *
 * Clamps all values locally and immediately forwards them off-RT to
 * [CrossfadeNativeBridge.updateSettings].
 */
object StudioCrossfadeSettingsStore {
    private val _state = MutableStateFlow(StudioCrossfadeSettings())
    val state: StateFlow<StudioCrossfadeSettings> = _state.asStateFlow()

    fun update(transform: (StudioCrossfadeSettings) -> StudioCrossfadeSettings): StudioCrossfadeSettings {
        val next = transform(_state.value).clamped()
        _state.value = next
        CrossfadeNativeBridge.updateSettings(next)
        return next
    }

    fun set(settings: StudioCrossfadeSettings): StudioCrossfadeSettings {
        val clamped = settings.clamped()
        _state.value = clamped
        CrossfadeNativeBridge.updateSettings(clamped)
        return clamped
    }

    fun resetDefaults(): StudioCrossfadeSettings = set(StudioCrossfadeSettings())
}

/**
 * Snapshot of Android platform `Spatializer` (API 32+) capabilities and
 * Cadence's resulting spatial bus routing decision (R4).
 *
 * Key R4 invariant: when [platformSpatializerActive] is `true`, Cadence delivers
 * the crossfaded mix in its native channel layout (`PlatformNativeBed`) and
 * NEVER pre-virtualizes, ensuring HRTF / head-tracking state is processed once.
 */
data class SpatializerBusDecision(
    val apiLevel: Int = Build.VERSION.SDK_INT,
    val apiSupported: Boolean = false,
    val isAvailable: Boolean = false,
    val isEnabled: Boolean = false,
    val isHeadTrackerAvailable: Boolean = false,
    val platformSpatializerActive: Boolean = false,
    val spatializedChannelMask: Int = AudioFormat.CHANNEL_OUT_STEREO,
    val busChannels: Int = 2,
    val routeMode: SpatialOutputRouteMode = SpatialOutputRouteMode.SOFTWARE_VIRTUALIZER,
    val statusLabel: String = "Pre-spatializer stereo bus (API < 32)",
)

/**
 * API-guarded Android `Spatializer` monitor (API 32+ / `Build.VERSION_CODES.S_V2`).
 *
 * All references to `android.media.Spatializer` and its state listener are isolated
 * inside [Api32SpatializerAdapter] annotated with `@RequiresApi(Build.VERSION_CODES.S_V2)`
 * so API 28–31 devices never attempt class resolution (`NoClassDefFoundError` impossible).
 */
class SpatializerMonitor(
    context: Context,
    private val sampleRateHz: Int = 48_000,
    private val onDecisionChanged: (SpatializerBusDecision) -> Unit = {},
) : Closeable {
    private val appContext = context.applicationContext
    private val _decision = MutableStateFlow(
        SpatializerBusDecision(apiLevel = Build.VERSION.SDK_INT),
    )
    val decision: StateFlow<SpatializerBusDecision> = _decision.asStateFlow()

    private var activeApi32Registration: Closeable? = null

    fun inspectAndSync(): SpatializerBusDecision {
        val snapshot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
            Api32SpatializerAdapter.inspect(appContext, sampleRateHz)
        } else {
            SpatializerBusDecision(
                apiLevel = Build.VERSION.SDK_INT,
                apiSupported = false,
                platformSpatializerActive = false,
                spatializedChannelMask = AudioFormat.CHANNEL_OUT_STEREO,
                busChannels = 2,
                routeMode = SpatialOutputRouteMode.SOFTWARE_VIRTUALIZER,
                statusLabel = "Pre-spatializer stereo bus (Android API ${Build.VERSION.SDK_INT} < 32)",
            )
        }
        _decision.value = snapshot
        onDecisionChanged(snapshot)
        return snapshot
    }

    fun startListening() {
        inspectAndSync()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2 && activeApi32Registration == null) {
            activeApi32Registration = Api32SpatializerAdapter.registerListener(appContext) {
                inspectAndSync()
            }
        }
    }

    override fun close() {
        runCatching { activeApi32Registration?.close() }
        activeApi32Registration = null
    }
}

@RequiresApi(Build.VERSION_CODES.S_V2)
private object Api32SpatializerAdapter {
    fun inspect(context: Context, sampleRateHz: Int): SpatializerBusDecision {
        val audioManager = context.getSystemService(AudioManager::class.java)
            ?: return SpatializerBusDecision(
                apiLevel = Build.VERSION.SDK_INT,
                apiSupported = true,
                statusLabel = "AudioManager unavailable · Stereo pre-mix bus",
            )
        val spatializer = runCatching { audioManager.spatializer }.getOrNull()
            ?: return SpatializerBusDecision(
                apiLevel = Build.VERSION.SDK_INT,
                apiSupported = true,
                statusLabel = "No hardware Spatializer · Stereo pre-mix bus",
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

        // Official Android Spatial Audio docs require at least CHANNEL_OUT_QUAD
        // (e.g. 5.1 / 7.1) for multichannel spatialization probing.
        val candidateMasks = listOf(
            AudioFormat.CHANNEL_OUT_7POINT1_SURROUND to 8,
            AudioFormat.CHANNEL_OUT_5POINT1 to 6,
            AudioFormat.CHANNEL_OUT_QUAD to 4,
        )
        var chosenMask = AudioFormat.CHANNEL_OUT_STEREO
        var chosenChannels = 2
        var canSpatialize = false

        if (available && enabled) {
            for ((mask, chCount) in candidateMasks) {
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRateHz.coerceIn(8_000, 192_000))
                    .setChannelMask(mask)
                    .build()
                if (runCatching { spatializer.canBeSpatialized(attrs, fmt) }.getOrDefault(false)) {
                    canSpatialize = true
                    chosenMask = mask
                    chosenChannels = chCount
                    break
                }
            }
        }

        val routeMode = if (canSpatialize) {
            SpatialOutputRouteMode.PLATFORM_NATIVE_BED
        } else {
            SpatialOutputRouteMode.SOFTWARE_VIRTUALIZER
        }

        val label = when {
            canSpatialize && headTracker ->
                "Platform Spatializer active (${chosenChannels}ch native bed · Head tracking)"
            canSpatialize ->
                "Platform Spatializer active (${chosenChannels}ch native bed · No pre-virtualization)"
            !available ->
                "Spatializer unavailable on current output · Stereo bus"
            !enabled ->
                "Spatializer off in Android Settings · Stereo bus"
            else ->
                "Spatializer standby (connect compatible headset) · Stereo bus"
        }

        return SpatializerBusDecision(
            apiLevel = Build.VERSION.SDK_INT,
            apiSupported = true,
            isAvailable = available,
            isEnabled = enabled,
            isHeadTrackerAvailable = headTracker,
            platformSpatializerActive = canSpatialize,
            spatializedChannelMask = chosenMask,
            busChannels = chosenChannels,
            routeMode = routeMode,
            statusLabel = label,
        )
    }

    fun registerListener(
        context: Context,
        onStateChanged: () -> Unit,
    ): Closeable? {
        val audioManager = context.getSystemService(AudioManager::class.java) ?: return null
        val spatializer = runCatching { audioManager.spatializer }.getOrNull() ?: return null
        val listener = object : Spatializer.OnSpatializerStateChangedListener {
            override fun onSpatializerEnabledChanged(spat: Spatializer, enabled: Boolean) {
                onStateChanged()
            }

            override fun onSpatializerAvailableChanged(spat: Spatializer, available: Boolean) {
                onStateChanged()
            }
        }
        val executor = Executor { runnable -> runnable.run() }
        val registered = runCatching {
            spatializer.addOnSpatializerStateChangedListener(executor, listener)
            true
        }.getOrDefault(false)
        if (!registered) return null
        return Closeable {
            runCatching { spatializer.removeOnSpatializerStateChangedListener(listener) }
        }
    }
}

/**
 * Asynchronous client returning versioned Python `TransitionHints` JSON (`schema_version == 1`)
 * for a given track [contentId], or `null` when unavailable/offline.
 */
fun interface CrossfadeHintsFetcher {
    suspend fun fetchHintsJson(contentId: String): String?
}

/**
 * Non-blocking async prefetch scheduler for Python `TransitionHints` (R2, R5).
 *
 * - Runs strictly on [ioDispatcher] (never blocks UI or audio callback).
 * - Deduplicates concurrent fetches for the same `contentId`.
 * - Delivers validated JSON straight into [CrossfadeNativeBridge.submitHintsJson].
 * - Swallows transient network/analysis failures cleanly so Rust always falls back
 *   to `PlannedBy::Default` equal-power crossfade with zero playback delay.
 */
class CrossfadeHintsPrefetcher(
    private val fetcher: CrossfadeHintsFetcher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxTrackedIds: Int = 32,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val inFlight = ConcurrentHashMap<String, Job>()
    private val delivered = ConcurrentHashMap.newKeySet<String>()

    /**
     * Prefetch window: start fetching incoming hints at least `(durationSeconds + 20 s)`
     * before the outgoing track ends (minimum 25 s lead time).
     */
    fun shouldTriggerPrefetch(remainingMs: Long, crossfadeDurationSeconds: Int): Boolean {
        val leadMs = max(25_000L, (crossfadeDurationSeconds.coerceIn(3, 12) + 20) * 1_000L)
        return remainingMs in 1L..leadMs
    }

    fun isHintsDelivered(contentId: String): Boolean = delivered.contains(contentId)

    fun prefetchAsync(contentId: String): Job? {
        if (contentId.isBlank() || delivered.contains(contentId)) return null
        inFlight[contentId]?.let { existing ->
            if (existing.isActive) return existing
        }

        val job = scope.launch {
            try {
                val payload = runCatching { fetcher.fetchHintsJson(contentId) }.getOrNull()
                if (!payload.isNullOrBlank()) {
                    val submitted = CrossfadeNativeBridge.submitHintsJson(payload)
                    if (submitted.isSuccess) {
                        if (delivered.size >= maxTrackedIds) {
                            delivered.clear()
                        }
                        delivered.add(contentId)
                    }
                }
            } finally {
                inFlight.remove(contentId)
            }
        }
        inFlight[contentId] = job
        return job
    }

    override fun close() {
        scope.cancel()
        inFlight.clear()
    }
}

/**
 * High-level Android coordinator bridging playback lifecycle, non-blocking hints
 * prefetching, Android `Spatializer` (API 32+) bus routing, and `CrossfadeNativeBridge`.
 */
class StudioCrossfadeController(
    context: Context,
    hintsFetcher: CrossfadeHintsFetcher = CrossfadeHintsFetcher { null },
    private val sampleRateHz: Int = 48_000,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Closeable {
    val spatializerMonitor = SpatializerMonitor(
        context = context,
        sampleRateHz = sampleRateHz,
        onDecisionChanged = { decision ->
            CrossfadeNativeBridge.configureSpatialBus(
                FfiSpatialBusConfigDto(
                    sampleRateHz = sampleRateHz,
                    outputChannels = decision.busChannels,
                    platformSpatializerActive = decision.platformSpatializerActive,
                ),
            )
        },
    )

    val prefetcher = CrossfadeHintsPrefetcher(
        fetcher = hintsFetcher,
        ioDispatcher = ioDispatcher,
    )

    private val _lastPlanSummary = MutableStateFlow<StudioTransitionPlanSummary?>(null)
    val lastPlanSummary: StateFlow<StudioTransitionPlanSummary?> = _lastPlanSummary.asStateFlow()

    fun start() {
        CrossfadeNativeBridge.updateSettings(StudioCrossfadeSettingsStore.state.value)
        spatializerMonitor.startListening()
    }

    fun refreshSpatialBus(): SpatializerBusDecision = spatializerMonitor.inspectAndSync()

    fun onTrackStarted(outgoingContentId: String, nextContentId: String?) {
        prefetcher.prefetchAsync(outgoingContentId)
        if (!nextContentId.isNullOrBlank()) {
            prefetcher.prefetchAsync(nextContentId)
        }
    }

    fun onPlaybackProgress(
        remainingMs: Long,
        nextContentId: String?,
    ) {
        if (nextContentId.isNullOrBlank()) return
        val durationSec = StudioCrossfadeSettingsStore.state.value.durationSeconds
        if (prefetcher.shouldTriggerPrefetch(remainingMs, durationSec)) {
            prefetcher.prefetchAsync(nextContentId)
        }
    }

    /**
     * Plans and arms the upcoming transition immediately on the caller thread
     * (never awaits in-flight Python analysis; missing hints yield `PlannedBy::Default`).
     */
    fun armUpcomingTransition(
        outgoingContentId: String,
        incomingContentId: String,
        outTotalFrames: Long,
        inTotalFrames: Long,
        outChannels: Int = 2,
        inChannels: Int = 2,
        isContinuousMix: Boolean = false,
    ): Result<StudioTransitionPlanSummary> {
        val result = CrossfadeNativeBridge.planAndArmTransition(
            FfiTransitionPlanRequestDto(
                outgoingContentId = outgoingContentId,
                incomingContentId = incomingContentId,
                outTotalFrames = outTotalFrames,
                inTotalFrames = inTotalFrames,
                sampleRateHz = sampleRateHz,
                outChannels = outChannels.coerceIn(1, 16),
                inChannels = inChannels.coerceIn(1, 16),
                isContinuousMix = isContinuousMix,
            ),
        )
        result.getOrNull()?.let { _lastPlanSummary.value = it }
        return result
    }

    fun onPause(): Result<StudioCrossfadeTelemetry> =
        CrossfadeNativeBridge.sendControl(CrossfadeControlEvent.Pause)

    fun onResume(): Result<StudioCrossfadeTelemetry> =
        CrossfadeNativeBridge.sendControl(CrossfadeControlEvent.Resume)

    fun onSeek(): Result<StudioCrossfadeTelemetry> =
        CrossfadeNativeBridge.sendControl(CrossfadeControlEvent.Abort)

    fun onSkipDuringPlayback(): Result<StudioCrossfadeTelemetry> {
        val fastMs = StudioCrossfadeSettingsStore.state.value.clamped().fastSkipFadeMs
        return CrossfadeNativeBridge.sendControl(CrossfadeControlEvent.FastSkip(fastMs))
    }

    fun acknowledgeCompleted(): Result<StudioCrossfadeTelemetry> =
        CrossfadeNativeBridge.sendControl(CrossfadeControlEvent.AcknowledgeCompleted)

    fun telemetry(): Result<StudioCrossfadeTelemetry> = CrossfadeNativeBridge.telemetry()

    override fun close() {
        spatializerMonitor.close()
        prefetcher.close()
    }
}
