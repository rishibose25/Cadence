package com.example

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.core.ffi.CrossfadeControlEvent
import com.example.core.ffi.CrossfadeNativeBackend
import com.example.core.ffi.CrossfadeNativeBridge
import com.example.core.ffi.FfiCrossfadeSettingsDto
import com.example.core.ffi.FfiSpatialBusConfigDto
import com.example.core.ffi.FfiTransitionPlanRequestDto
import com.example.core.ffi.LowBandModeOption
import com.example.core.ffi.SpatialOutputRouteMode
import com.example.core.ffi.StudioCrossfadeSettings
import com.example.core.ffi.StudioCrossfadeTelemetry
import com.example.core.ffi.StudioTransitionPlanSummary
import com.example.playback.CrossfadeHintsFetcher
import com.example.playback.SpatializerBusDecision
import com.example.playback.StudioCrossfadeController
import com.example.playback.StudioCrossfadeSettingsStore
import com.example.ui.components.StudioCrossfadeSettingsCard
import com.example.ui.theme.CadenceTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private class RecordingCrossfadeBackend : CrossfadeNativeBackend {
    val recordedSettings = CopyOnWriteArrayList<FfiCrossfadeSettingsDto>()
    val recordedSpatialConfigs = CopyOnWriteArrayList<FfiSpatialBusConfigDto>()
    val recordedHints = CopyOnWriteArrayList<String>()
    val recordedPlanRequests = CopyOnWriteArrayList<FfiTransitionPlanRequestDto>()
    val recordedControls = CopyOnWriteArrayList<CrossfadeControlEvent>()

    override fun updateSettings(settings: FfiCrossfadeSettingsDto): Result<StudioCrossfadeTelemetry> {
        recordedSettings.add(settings)
        return Result.success(telemetrySnapshot())
    }

    override fun configureSpatialBus(config: FfiSpatialBusConfigDto): Result<StudioCrossfadeTelemetry> {
        recordedSpatialConfigs.add(config)
        return Result.success(telemetrySnapshot())
    }

    override fun submitHintsJson(hintsJson: String): Result<String> {
        recordedHints.add(hintsJson)
        val id = Regex(""""content_id"\s*:\s*"([^"]+)"""").find(hintsJson)?.groupValues?.get(1)
            ?: return Result.failure(IllegalArgumentException("missing content_id"))
        return Result.success(id)
    }

    override fun planAndArmTransition(
        request: FfiTransitionPlanRequestDto,
    ): Result<StudioTransitionPlanSummary> {
        recordedPlanRequests.add(request)
        val hasOut = recordedHints.any { it.contains(""""content_id":"${request.outgoingContentId}"""") }
        val hasIn = recordedHints.any { it.contains(""""content_id":"${request.incomingContentId}"""") }
        val lenFrames = (recordedSettings.lastOrNull()?.durationS ?: 6.0).toLong() * request.sampleRateHz
        return Result.success(
            StudioTransitionPlanSummary(
                planId = recordedPlanRequests.size.toLong(),
                startFrameOut = (request.outTotalFrames - lenFrames).coerceAtLeast(0L),
                startFrameIn = 0L,
                lenFrames = if (request.isContinuousMix) 0L else lenFrames,
                skipCrossfade = request.isContinuousMix,
                skipReason = if (request.isContinuousMix) "gapless_or_continuous_mix" else null,
                plannedBy = if (hasOut && hasIn) "hints" else "default",
                curve = "equal_power",
                lowPolicy = if (hasOut && hasIn) "bass_swap" else "full_band",
                beatAligned = hasOut && hasIn,
            ),
        )
    }

    override fun sendControl(event: CrossfadeControlEvent): Result<StudioCrossfadeTelemetry> {
        recordedControls.add(event)
        return Result.success(telemetrySnapshot())
    }

    override fun telemetry(): Result<StudioCrossfadeTelemetry> = Result.success(telemetrySnapshot())

    private fun telemetrySnapshot(): StudioCrossfadeTelemetry {
        val lastBus = recordedSpatialConfigs.lastOrNull() ?: FfiSpatialBusConfigDto()
        return StudioCrossfadeTelemetry(
            state = "armed",
            activePlanId = recordedPlanRequests.size.toLong(),
            cachedHintsCount = recordedHints.size,
            spatialOutputMode = if (lastBus.platformSpatializerActive) {
                SpatialOutputRouteMode.PLATFORM_NATIVE_BED.wireValue
            } else {
                SpatialOutputRouteMode.SOFTWARE_VIRTUALIZER.wireValue
            },
            busChannels = lastBus.outputChannels,
            busSampleRateHz = lastBus.sampleRateHz,
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StudioCrossfadeApi28SafetyTest {

    private lateinit var backend: RecordingCrossfadeBackend

    @Before
    fun setUp() {
        backend = RecordingCrossfadeBackend()
        CrossfadeNativeBridge.setTestBackendOverride(backend)
        StudioCrossfadeSettingsStore.resetDefaults()
    }

    @After
    fun tearDown() {
        CrossfadeNativeBridge.setTestBackendOverride(null)
        CrossfadeNativeBridge.resetLocalFallbackForTesting()
    }

    @Test
    fun api28_spatializerMonitorRunsSafelyWithoutNoClassDefFoundError() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = StudioCrossfadeController(context = context, sampleRateHz = 48_000)
        try {
            controller.start()
            val decision = controller.spatializerMonitor.decision.value
            assertEquals(28, decision.apiLevel)
            assertFalse("API 28 must report Spatializer unsupported", decision.apiSupported)
            assertFalse(decision.platformSpatializerActive)
            assertEquals(2, decision.busChannels)
            assertEquals(SpatialOutputRouteMode.SOFTWARE_VIRTUALIZER, decision.routeMode)

            val lastBus = backend.recordedSpatialConfigs.last()
            assertEquals(48_000, lastBus.sampleRateHz)
            assertEquals(2, lastBus.outputChannels)
            assertFalse(lastBus.platformSpatializerActive)
        } finally {
            controller.close()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StudioCrossfadeAndroidIntegrationTest {

    private lateinit var backend: RecordingCrossfadeBackend

    @Before
    fun setUp() {
        backend = RecordingCrossfadeBackend()
        CrossfadeNativeBridge.setTestBackendOverride(backend)
        StudioCrossfadeSettingsStore.resetDefaults()
    }

    @After
    fun tearDown() {
        CrossfadeNativeBridge.setTestBackendOverride(null)
        CrossfadeNativeBridge.resetLocalFallbackForTesting()
    }

    @Test
    fun settingsClampingEnforcesSpecificationBoundsAndTempoRampDefaultOff() {
        val defaults = StudioCrossfadeSettings()
        assertFalse("WSOLA tempo ramp must be OFF by default", defaults.tempoRampEnabled)
        assertEquals(6, defaults.durationSeconds)
        assertEquals(150f, defaults.crossoverHz, 0.001f)

        val clampedLow = StudioCrossfadeSettings(
            durationSeconds = 1,
            crossoverHz = 40f,
            targetLufs = -50.0,
            silenceTrimDbfs = -120f,
            fastSkipFadeMs = 50,
        ).clamped()
        assertEquals(3, clampedLow.durationSeconds)
        assertEquals(100f, clampedLow.crossoverHz, 0.001f)
        assertEquals(-30.0, clampedLow.targetLufs, 0.001)
        assertEquals(-90f, clampedLow.silenceTrimDbfs, 0.001f)
        assertEquals(300, clampedLow.fastSkipFadeMs)

        val clampedHigh = StudioCrossfadeSettings(
            durationSeconds = 30,
            crossoverHz = 500f,
            targetLufs = 0.0,
            silenceTrimDbfs = -5f,
            fastSkipFadeMs = 3_000,
        ).clamped()
        assertEquals(12, clampedHigh.durationSeconds)
        assertEquals(200f, clampedHigh.crossoverHz, 0.001f)
        assertEquals(-6.0, clampedHigh.targetLufs, 0.001)
        assertEquals(-24f, clampedHigh.silenceTrimDbfs, 0.001f)
        assertEquals(800, clampedHigh.fastSkipFadeMs)

        val nonFinite = StudioCrossfadeSettings(
            crossoverHz = Float.NaN,
            targetLufs = Double.POSITIVE_INFINITY,
            silenceTrimDbfs = Float.NEGATIVE_INFINITY,
        ).clamped()
        assertEquals(150f, nonFinite.crossoverHz, 0.001f)
        assertEquals(-14.0, nonFinite.targetLufs, 0.001)
        assertEquals(-60f, nonFinite.silenceTrimDbfs, 0.001f)
    }

    @Test
    fun api34_spatializerMonitorInspectsAndRegistersSafely() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = StudioCrossfadeController(context = context, sampleRateHz = 48_000)
        try {
            controller.start()
            val decision = controller.spatializerMonitor.decision.value
            assertEquals(34, decision.apiLevel)
            assertTrue("API 34 must enter the API 32+ Spatializer adapter", decision.apiSupported)
            assertTrue(backend.recordedSpatialConfigs.isNotEmpty())
        } finally {
            controller.close()
        }
    }

    @Test
    fun prefetchDeduplicatesAndNeverBlocksDefaultTransitionPlanning() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fetchCount = AtomicInteger(0)
        val slowGate = CompletableDeferred<Unit>()
        val fetcher = CrossfadeHintsFetcher { contentId ->
            fetchCount.incrementAndGet()
            if (contentId == "track_slow_b") {
                slowGate.await()
            }
            """{"schema_version":1,"content_id":"$contentId"}"""
        }

        val controller = StudioCrossfadeController(
            context = context,
            hintsFetcher = fetcher,
            sampleRateHz = 48_000,
            ioDispatcher = Dispatchers.Default,
        )
        try {
            // Prefetch track A and slow track B; duplicate call for track_slow_b must deduplicate.
            val jobA = controller.prefetcher.prefetchAsync("track_fast_a")
            jobA?.join()
            val slowJob1 = controller.prefetcher.prefetchAsync("track_slow_b")
            val slowJob2 = controller.prefetcher.prefetchAsync("track_slow_b")
            assertEquals("Duplicate concurrent prefetch must reuse in-flight job", slowJob1, slowJob2)

            // Arming while track_slow_b is still in flight MUST NOT block and must fall back to default.
            val fallbackPlan = controller.armUpcomingTransition(
                outgoingContentId = "track_fast_a",
                incomingContentId = "track_slow_b",
                outTotalFrames = 48_000L * 180L,
                inTotalFrames = 48_000L * 200L,
            ).getOrThrow()
            assertFalse(fallbackPlan.skipCrossfade)
            assertEquals("default", fallbackPlan.plannedBy)
            assertEquals("equal_power", fallbackPlan.curve)

            // Release slow fetch and wait; subsequent plan uses delivered hints.
            slowGate.complete(Unit)
            slowJob1?.join()
            assertTrue(controller.prefetcher.isHintsDelivered("track_fast_a"))
            assertTrue(controller.prefetcher.isHintsDelivered("track_slow_b"))
            assertEquals(2, fetchCount.get())

            val hintedPlan = controller.armUpcomingTransition(
                outgoingContentId = "track_fast_a",
                incomingContentId = "track_slow_b",
                outTotalFrames = 48_000L * 180L,
                inTotalFrames = 48_000L * 200L,
            ).getOrThrow()
            assertEquals("hints", hintedPlan.plannedBy)
            assertTrue(hintedPlan.beatAligned)

            // Continuous mix skips crossfade cleanly.
            val continuousPlan = controller.armUpcomingTransition(
                outgoingContentId = "track_fast_a",
                incomingContentId = "track_slow_b",
                outTotalFrames = 48_000L * 180L,
                inTotalFrames = 48_000L * 200L,
                isContinuousMix = true,
            ).getOrThrow()
            assertTrue(continuousPlan.skipCrossfade)
            assertEquals("gapless_or_continuous_mix", continuousPlan.skipReason)
        } finally {
            controller.close()
        }
    }

    @Test
    fun lifecycleControlsForwardExpectedCommandsToNativeBridge() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        StudioCrossfadeSettingsStore.update { it.copy(fastSkipFadeMs = 550) }
        val controller = StudioCrossfadeController(context = context)
        try {
            controller.onPause()
            controller.onResume()
            controller.onSeek()
            controller.onSkipDuringPlayback()
            controller.acknowledgeCompleted()

            assertEquals(
                listOf(
                    CrossfadeControlEvent.Pause,
                    CrossfadeControlEvent.Resume,
                    CrossfadeControlEvent.Abort,
                    CrossfadeControlEvent.FastSkip(550),
                    CrossfadeControlEvent.AcknowledgeCompleted,
                ),
                backend.recordedControls.toList(),
            )
        } finally {
            controller.close()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StudioCrossfadeSettingsUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun studioCrossfadeCardTogglesPoliciesAndResetsDefaults() {
        var latestSettings = StudioCrossfadeSettings()

        composeRule.setContent {
            CadenceTheme(dynamicColor = false) {
                var settings by remember { mutableStateOf(StudioCrossfadeSettings()) }
                val spatialDecision = SpatializerBusDecision(
                    apiLevel = 34,
                    apiSupported = true,
                    isAvailable = true,
                    isEnabled = true,
                    platformSpatializerActive = true,
                    busChannels = 6,
                    routeMode = SpatialOutputRouteMode.PLATFORM_NATIVE_BED,
                    statusLabel = "Platform Spatializer active (6ch native bed · No pre-virtualization)",
                )
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    StudioCrossfadeSettingsCard(
                        settings = settings,
                        spatialDecision = spatialDecision,
                        onSettingsChange = { updated ->
                            settings = updated
                            latestSettings = updated
                        },
                        onResetDefaults = {
                            val reset = StudioCrossfadeSettings()
                            settings = reset
                            latestSettings = reset
                        },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("studio_crossfade_card").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_crossfade_duration_value").assertTextContains("6s")
        composeRule.onNodeWithTag("studio_crossfade_spatial_status_badge").assertIsDisplayed()

        // Select Bass Swap low-band policy chip
        composeRule.onNodeWithTag("studio_low_band_chip_bass_swap")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        assertEquals(LowBandModeOption.BASS_SWAP, latestSettings.lowBandMode)

        // Opt in to bounded +/-6% WSOLA tempo ramp
        composeRule.onNodeWithTag("studio_crossfade_tempo_ramp_switch")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        assertTrue(latestSettings.tempoRampEnabled)

        // Reset defaults -> restores AUTO low-band & tempo ramp OFF
        composeRule.onNodeWithTag("studio_crossfade_reset_button")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        assertEquals(LowBandModeOption.AUTO, latestSettings.lowBandMode)
        assertFalse(latestSettings.tempoRampEnabled)

        // Master switch off collapses detail controls cleanly
        composeRule.onNodeWithTag("studio_crossfade_enabled_switch")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        assertFalse(latestSettings.enabled)
    }
}
