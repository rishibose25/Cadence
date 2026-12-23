package com.example

import com.example.playback.CrossfadeMath
import com.example.playback.DjTransitionKind
import com.example.playback.DjTransitionPlanner
import com.example.playback.DspSettings
import com.example.playback.Spatial8dProcessor
import com.example.playback.TempoEstimate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class Spatial8dAndDjTransitionTest {

    @Test
    fun spatial8dEnableDisableAndBypassResetWorksCleanly() {
        val processor = Spatial8dProcessor(sampleRateHz = 48_000)
        processor.configure(enabled = true, intensity = 0.85f, speedHz = 0.50f)

        var lastOut = 0f to 0f
        repeat(1_000) {
            lastOut = processor.processStereoFrame(0.5f, 0.5f)
        }
        assertTrue(processor.isActiveOrRamping())
        assertTrue(processor.currentWetMix() > 0.9f)
        assertTrue(processor.currentPhaseRad() > 0.0)
        assertTrue(lastOut.first.isFinite() && lastOut.second.isFinite())

        processor.bypassReset()
        assertFalse(processor.isActiveOrRamping())
        assertEquals(0f, processor.currentWetMix(), 1e-6f)
        assertEquals(0.0, processor.currentPhaseRad(), 1e-9)

        val passthrough = processor.processStereoFrame(0.35f, -0.25f)
        assertEquals(0.35f, passthrough.first, 1e-4f)
        assertEquals(-0.25f, passthrough.second, 1e-4f)
    }

    @Test
    fun spatial8dMonoFallbackProducesFiniteBoundedOutput() {
        val processor = Spatial8dProcessor(sampleRateHz = 48_000)
        processor.configure(enabled = true, intensity = 1.0f, speedHz = 1.0f)

        val monoBuffer = FloatArray(1024) { idx ->
            if (idx % 2 == 0) 0.8f else -0.8f
        }
        processor.processMonoInPlace(monoBuffer)

        assertTrue(monoBuffer.all { it.isFinite() && it in -1.0f..1.0f })
        assertTrue(monoBuffer.any { abs(it) > 0.1f })
    }

    @Test
    fun spatial8dPreventsClippingOnHotInputAndInvalidNumbers() {
        val processor = Spatial8dProcessor(sampleRateHz = 48_000)
        processor.configure(enabled = true, intensity = 1.0f, speedHz = 0.8f)

        repeat(800) {
            val (l, r) = processor.processStereoFrame(1.4f, -1.4f)
            assertTrue(l.isFinite() && l in -1.0f..1.0f)
            assertTrue(r.isFinite() && r in -1.0f..1.0f)
        }

        val (nanL, nanR) = processor.processStereoFrame(Float.NaN, Float.POSITIVE_INFINITY)
        assertTrue(nanL.isFinite() && nanL in -1.0f..1.0f)
        assertTrue(nanR.isFinite() && nanR in -1.0f..1.0f)
    }

    @Test
    fun dspSettingsNormalPlaybackAndBypassResetHelpersWork() {
        val modified = DspSettings(
            crossfadeSeconds = 8,
            djModeEnabled = true,
            djTransitionDurationSeconds = 10,
            spatial8dEnabled = true,
            spatial8dIntensity = 0.9f,
        )
        assertEquals(10, modified.effectiveCrossfadeSeconds())

        val normal = modified.withNormalPlayback()
        assertFalse(normal.djModeEnabled)
        assertEquals(0, normal.crossfadeSeconds)
        assertEquals(0, normal.effectiveCrossfadeSeconds())

        val bypassed = modified.withSpatial8dBypassReset()
        assertFalse(bypassed.spatial8dEnabled)
    }

    @Test
    fun djPlannerUsesBpmAlignedOnlyWhenTempoIsReliableAndCompatible() {
        val aligned = DjTransitionPlanner.plan(
            djEnabled = true,
            transitionSeconds = 8,
            bpmAlignRequested = true,
            outgoing = TempoEstimate(bpm = 120f, reliable = true),
            incoming = TempoEstimate(bpm = 124f, reliable = true),
        )
        assertEquals(DjTransitionKind.BPM_ALIGNED_CROSSFADE, aligned.kind)
        assertTrue(aligned.beatMatched)
        assertTrue(aligned.durationMs in 1_000L..16_000L)
        assertEquals(500L, aligned.beatOffsetMs)

        val unreliable = DjTransitionPlanner.plan(
            djEnabled = true,
            transitionSeconds = 8,
            bpmAlignRequested = true,
            outgoing = TempoEstimate(bpm = 120f, reliable = true),
            incoming = TempoEstimate(bpm = 122f, reliable = false),
        )
        assertEquals(DjTransitionKind.CROSSFADE, unreliable.kind)
        assertFalse(unreliable.beatMatched)
        assertEquals(8_000L, unreliable.durationMs)

        val missing = DjTransitionPlanner.plan(
            djEnabled = true,
            transitionSeconds = 6,
            bpmAlignRequested = true,
            outgoing = TempoEstimate(bpm = null, reliable = false),
            incoming = TempoEstimate(bpm = 120f, reliable = true),
        )
        assertEquals(DjTransitionKind.CROSSFADE, missing.kind)
        assertFalse(missing.beatMatched)
        assertEquals(6_000L, missing.durationMs)

        val wideGap = DjTransitionPlanner.plan(
            djEnabled = true,
            transitionSeconds = 6,
            bpmAlignRequested = true,
            outgoing = TempoEstimate(bpm = 80f, reliable = true),
            incoming = TempoEstimate(bpm = 150f, reliable = true),
        )
        assertEquals(DjTransitionKind.CROSSFADE, wideGap.kind)
        assertFalse(wideGap.beatMatched)

        val normalPlayback = DjTransitionPlanner.plan(
            djEnabled = false,
            transitionSeconds = 8,
            bpmAlignRequested = true,
            outgoing = TempoEstimate(bpm = 120f, reliable = true),
            incoming = TempoEstimate(bpm = 122f, reliable = true),
        )
        assertEquals(DjTransitionKind.NORMAL_PLAYBACK, normalPlayback.kind)
        assertFalse(normalPlayback.beatMatched)
        assertEquals(0L, normalPlayback.durationMs)
    }

    @Test
    fun equalPowerCrossfadeAndSoftLimitAvoidHeadroomClipping() {
        for (step in 0..20) {
            val progress = step / 20f
            val (outGain, inGain) = CrossfadeMath.equalPowerGains(progress)
            val energy = outGain * outGain + inGain * inGain
            assertEquals(1.0f, energy, 1e-4f)

            val summedSample = CrossfadeMath.softLimit(0.9f * outGain + 0.9f * inGain)
            assertTrue(summedSample in -1.0f..1.0f)
        }
    }
}
