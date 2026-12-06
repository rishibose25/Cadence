package com.example

import com.example.playback.AudioEffectsPolicy
import com.example.playback.DjAudioMixer
import com.example.playback.DjTransitionMode
import com.example.playback.DjTransitionPlanner
import com.example.playback.DjTransitionState
import com.example.playback.DjTransitionStateMachine
import com.example.playback.DspSettings
import com.example.playback.Spatial8dConfig
import com.example.playback.Spatial8dProcessor
import com.example.playback.TempoEstimate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class Spatial8dAndDjTransitionTest {

    private fun generateSyntheticStereoSine(
        frames: Int,
        freqHz: Float = 440f,
        sampleRateHz: Int = 48_000,
        amplitude: Float = 0.7f,
    ): FloatArray {
        val out = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * freqHz * i / sampleRateHz) * amplitude).toFloat()
            out[i * 2] = s
            out[i * 2 + 1] = s
        }
        return out
    }

    @Test
    fun spatial8d_bypass_isBitIdentical_andEnableProducesStereoMovement() {
        val processor = Spatial8dProcessor(sampleRateHz = 48_000)
        val dry = generateSyntheticStereoSine(frames = 2048, amplitude = 0.6f)
        val bypassed = dry.copyOf()

        // Default config is disabled -> passthrough must be bit-identical.
        processor.processInterleavedStereo(bypassed)
        assertArrayEquals(dry, bypassed, 0f)

        // Enable 8D spatial movement and process long enough for LFO pan sweep.
        processor.updateConfig(
            Spatial8dConfig(
                enabled = true,
                intensity = 0.85f,
                speedHz = 0.8f,
            ),
        )
        val wet = generateSyntheticStereoSine(frames = 12_000, amplitude = 0.6f)
        processor.processInterleavedStereo(wet)

        var maxChannelDelta = 0f
        for (i in 0 until wet.size step 2) {
            val delta = abs(wet[i] - wet[i + 1])
            if (delta > maxChannelDelta) maxChannelDelta = delta
        }
        assertTrue(
            "Enabled 8D effect should introduce measurable L/R stereo movement (maxDelta=$maxChannelDelta)",
            maxChannelDelta > 0.1f,
        )

        // Bypass & reset must return to clean passthrough.
        processor.bypassAndReset()
        val afterReset = dry.copyOf()
        processor.processInterleavedStereo(afterReset)
        assertArrayEquals(dry, afterReset, 0f)
    }

    @Test
    fun spatial8d_monoFallback_staysCenteredWithoutPhaseArtifacts() {
        val processor = Spatial8dProcessor(sampleRateHz = 48_000)
        processor.updateConfig(
            Spatial8dConfig(
                enabled = true,
                intensity = 1.0f,
                speedHz = 0.75f,
                monoOutput = true,
            ),
        )
        val stereo = generateSyntheticStereoSine(frames = 4096, amplitude = 0.75f)
        processor.processInterleavedStereo(stereo)

        for (i in 0 until stereo.size step 2) {
            assertEquals("Mono fallback must keep L == R", stereo[i], stereo[i + 1], 1e-6f)
            assertTrue(abs(stereo[i]) <= 1.0f)
        }

        // Single-channel mono buffer path should also stay finite and bounded without muting.
        val mono = FloatArray(1024) { idx ->
            (sin(2.0 * PI * 330.0 * idx / 48_000.0) * 0.7).toFloat()
        }
        val expectedEnergy = mono.map { it * it }.average()
        processor.processMono(mono)
        val processedEnergy = mono.map { it * it }.average()
        assertTrue(mono.all { it.isFinite() && abs(it) <= 1.0f })
        assertEquals(expectedEnergy, processedEnergy, 0.02)
    }

    @Test
    fun spatial8d_andDjOverlap_preventClippingOnFullScaleAudio() {
        val processor = Spatial8dProcessor(sampleRateHz = 48_000)
        processor.updateConfig(
            Spatial8dConfig(
                enabled = true,
                intensity = 1.0f,
                speedHz = 1.0f,
            ),
        )
        val hotStereo = generateSyntheticStereoSine(frames = 8192, amplitude = 1.25f)
        processor.processInterleavedStereo(hotStereo)
        assertTrue(
            "8D headroom + soft limiter must keep all samples finite and <= 1.0",
            hotStereo.all { it.isFinite() && abs(it) <= 1.0f },
        )

        val outgoingHot = FloatArray(2048) { 1.0f }
        val incomingHot = FloatArray(2048) { 1.0f }
        val mixed = DjAudioMixer.mixOverlapSamples(
            outgoing = outgoingHot,
            incoming = incomingHot,
            startProgress = 0.0f,
            endProgress = 1.0f,
        )
        assertEquals(2048, mixed.size)
        assertTrue(
            "DJ overlap mix must prevent clipping even on dual full-scale signals",
            mixed.all { it.isFinite() && abs(it) <= 1.0f },
        )
    }

    @Test
    fun djPlanner_usesBpmAwareOnlyWhenReliableAndCompatible_otherwiseFallsBackToCrossfade() {
        val normalPlan = DjTransitionPlanner.plan(
            requestedMode = DjTransitionMode.NORMAL,
            durationMs = 6_000L,
            outgoingTempo = TempoEstimate(124f, 0.92f),
            incomingTempo = TempoEstimate(126f, 0.90f),
        )
        assertEquals(DjTransitionMode.NORMAL, normalPlan.effectiveMode)
        assertEquals(0L, normalPlan.durationMs)
        assertFalse(normalPlan.beatMatched)

        val matchedPlan = DjTransitionPlanner.plan(
            requestedMode = DjTransitionMode.BPM_AWARE,
            durationMs = 6_000L,
            outgoingTempo = TempoEstimate(124f, 0.90f),
            incomingTempo = TempoEstimate(126f, 0.88f),
        )
        assertEquals(DjTransitionMode.BPM_AWARE, matchedPlan.effectiveMode)
        assertTrue(matchedPlan.beatMatched)
        assertTrue(matchedPlan.durationMs in DjTransitionPlanner.MIN_DURATION_MS..DjTransitionPlanner.MAX_DURATION_MS)

        // Missing incoming tempo -> honest fallback to smooth crossfade, beatMatched = false
        val missingPlan = DjTransitionPlanner.plan(
            requestedMode = DjTransitionMode.BPM_AWARE,
            durationMs = 6_000L,
            outgoingTempo = TempoEstimate(124f, 0.90f),
            incomingTempo = null,
        )
        assertEquals(DjTransitionMode.CROSSFADE, missingPlan.effectiveMode)
        assertFalse(missingPlan.beatMatched)
        assertEquals(1f, missingPlan.playbackRateRatio, 1e-6f)
        assertNotNull(missingPlan.fallbackReason)

        // Unreliable confidence -> fallback
        val lowConfidencePlan = DjTransitionPlanner.plan(
            requestedMode = DjTransitionMode.BPM_AWARE,
            durationMs = 6_000L,
            outgoingTempo = TempoEstimate(124f, 0.40f),
            incomingTempo = TempoEstimate(125f, 0.90f),
        )
        assertEquals(DjTransitionMode.CROSSFADE, lowConfidencePlan.effectiveMode)
        assertFalse(lowConfidencePlan.beatMatched)

        // Tempo ratio outside safe 0.92..1.08 range -> fallback
        val wideTempoGapPlan = DjTransitionPlanner.plan(
            requestedMode = DjTransitionMode.BPM_AWARE,
            durationMs = 6_000L,
            outgoingTempo = TempoEstimate(90f, 0.92f),
            incomingTempo = TempoEstimate(140f, 0.92f),
        )
        assertEquals(DjTransitionMode.CROSSFADE, wideTempoGapPlan.effectiveMode)
        assertFalse(wideTempoGapPlan.beatMatched)
    }

    @Test
    fun djStateMachine_tracksCrossfadeTiming_andCancelsCleanlyOnSeekSkipPause() {
        val sm = DjTransitionStateMachine()

        // Before transition window -> Idle, gain == 1f
        val beforeWindow = sm.evaluateTick(
            outgoingTrackId = "local:1",
            incomingTrackId = "local:2",
            positionMs = 100_000L,
            durationMs = 180_000L,
            isPlaying = true,
            isPodcast = false,
            requestedMode = DjTransitionMode.CROSSFADE,
            requestedDurationMs = 6_000L,
        )
        assertTrue(beforeWindow is DjTransitionState.Idle)
        assertEquals(1f, sm.currentOutgoingGain, 1e-5f)

        // Halfway into 6s transition window (3s remaining) -> equal-power ~0.707
        val midTransition = sm.evaluateTick(
            outgoingTrackId = "local:1",
            incomingTrackId = "local:2",
            positionMs = 177_000L,
            durationMs = 180_000L,
            isPlaying = true,
            isPodcast = false,
            requestedMode = DjTransitionMode.CROSSFADE,
            requestedDurationMs = 6_000L,
        )
        assertTrue(midTransition is DjTransitionState.Active)
        val active = midTransition as DjTransitionState.Active
        assertEquals(0.5f, active.progress, 0.02f)
        assertEquals(0.707f, active.outgoingGain, 0.02f)
        assertEquals(0.707f, active.incomingGain, 0.02f)

        // User seek during transition must cancel immediately and restore unity gain.
        assertTrue(sm.onUserSeek() is DjTransitionState.Idle)
        assertEquals(1f, sm.currentOutgoingGain, 1e-5f)

        // Re-enter transition and verify skip & pause also cancel immediately.
        sm.evaluateTick(
            outgoingTrackId = "local:1",
            incomingTrackId = "local:2",
            positionMs = 178_000L,
            durationMs = 180_000L,
            isPlaying = true,
            isPodcast = false,
            requestedMode = DjTransitionMode.CROSSFADE,
            requestedDurationMs = 6_000L,
        )
        assertTrue(sm.state is DjTransitionState.Active)
        assertTrue(sm.onUserSkip() is DjTransitionState.Idle)
        assertEquals(1f, sm.currentOutgoingGain, 1e-5f)

        sm.evaluateTick(
            outgoingTrackId = "local:1",
            incomingTrackId = "local:2",
            positionMs = 178_500L,
            durationMs = 180_000L,
            isPlaying = true,
            isPodcast = false,
            requestedMode = DjTransitionMode.CROSSFADE,
            requestedDurationMs = 6_000L,
        )
        assertTrue(sm.state is DjTransitionState.Active)
        assertTrue(sm.onPause() is DjTransitionState.Idle)
        assertEquals(1f, sm.currentOutgoingGain, 1e-5f)
    }

    @Test
    fun audioEffectsPolicy_blocksYouTubeMetadataOnly_andAllowsLocalAndAuthorizedAudio() {
        assertFalse(AudioEffectsPolicy.areAudioEffectsAllowed("ytm:dQw4w9WgXcQ"))
        assertFalse(AudioEffectsPolicy.areAudioEffectsAllowed("yt:abc123XYZ"))
        assertTrue(AudioEffectsPolicy.areAudioEffectsAllowed("local:track_42"))
        assertTrue(AudioEffectsPolicy.areAudioEffectsAllowed("sample:t5"))
        assertTrue(AudioEffectsPolicy.areAudioEffectsAllowed("rss_ep:show1_ep2"))

        // DJ state machine must also refuse to engage transitions for YouTube IDs.
        val sm = DjTransitionStateMachine()
        val ytTick = sm.evaluateTick(
            outgoingTrackId = "ytm:dQw4w9WgXcQ",
            incomingTrackId = "local:2",
            positionMs = 178_000L,
            durationMs = 180_000L,
            isPlaying = true,
            isPodcast = false,
            requestedMode = DjTransitionMode.CROSSFADE,
            requestedDurationMs = 6_000L,
        )
        assertTrue(ytTick is DjTransitionState.Idle)

        // DspSettings reset helpers must cleanly restore defaults.
        val modified = DspSettings(
            spatial8dEnabled = true,
            spatial8dIntensity = 0.9f,
            spatial8dSpeedHz = 0.6f,
            djModeEnabled = true,
            djTransitionDurationSeconds = 10,
            djBpmAwareEnabled = false,
        )
        val reset8d = modified.resetSpatial8d()
        assertFalse(reset8d.spatial8dEnabled)
        assertEquals(Spatial8dConfig.DEFAULT_INTENSITY, reset8d.spatial8dIntensity, 1e-5f)

        val resetDj = modified.resetDjMode()
        assertFalse(resetDj.djModeEnabled)
        assertEquals(6, resetDj.djTransitionDurationSeconds)
        assertTrue(resetDj.djBpmAwareEnabled)
    }
}
