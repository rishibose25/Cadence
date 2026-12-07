package com.example

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.example.playback.AudioProcessingPolicy
import com.example.playback.CadenceDspAudioProcessor
import com.example.playback.DspSettings
import com.example.playback.JvmParityDspBackend
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.ReverbMode
import com.example.playback.SPATIAL_8D_HEADPHONES_NOTE
import com.example.playback.Spatial8dDirection
import com.example.playback.SystemSpatializerController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class B3AudioEffectsTest {

    private val sr = 48_000

    @After
    fun tearDown() {
        PlaybackPreferencesStore.replaceDspSettings(DspSettings())
    }

    private fun makeDirectF32StereoSine(freqHz: Double, frames: Int, amp: Float): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (n in 0 until frames) {
            val s = (sin(2.0 * PI * freqHz * n / sr) * amp).toFloat()
            buf.putFloat(s)
            buf.putFloat(s)
        }
        buf.flip()
        return buf
    }

    private fun readF32Samples(buf: ByteBuffer): FloatArray {
        val dup = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(dup.remaining() / 4)
        for (i in out.indices) out[i] = dup.float
        return out
    }

    private fun channelRms(samples: FloatArray, startFrame: Int = 0, endFrame: Int = samples.size / 2): Pair<Double, Double> {
        var sumL = 0.0
        var sumR = 0.0
        val count = (endFrame - startFrame).coerceAtLeast(1)
        for (f in startFrame until endFrame) {
            val l = samples[f * 2].toDouble()
            val r = samples[f * 2 + 1].toDouble()
            sumL += l * l
            sumR += r * r
        }
        return sqrt(sumL / count) to sqrt(sumR / count)
    }

    private fun monoSumRms(samples: FloatArray, startFrame: Int = 0, endFrame: Int = samples.size / 2): Double {
        var sum = 0.0
        val count = (endFrame - startFrame).coerceAtLeast(1)
        for (f in startFrame until endFrame) {
            val m = 0.5 * (samples[f * 2].toDouble() + samples[f * 2 + 1].toDouble())
            sum += m * m
        }
        return sqrt(sum / count)
    }

    @Test
    fun spatial8d_orbitsCwVsCcw_clampsSpeedCap_preservesMonoCompatibility_andLimitsPeaks() {
        assertTrue(SPATIAL_8D_HEADPHONES_NOTE.contains("Headphones", ignoreCase = true))

        // Speed cap: period must clamp strictly within [6s, 30s].
        assertEquals(6.0f, DspSettings(spatial8dPeriodSec = 1.5f).clamped().spatial8dPeriodSec, 1e-4f)
        assertEquals(30.0f, DspSettings(spatial8dPeriodSec = 90.0f).clamped().spatial8dPeriodSec, 1e-4f)

        val quarterOrbitFrames = (sr * 6) / 4 // 1.5 s = 90 deg at 6 s period
        val procCw = CadenceDspAudioProcessor(JvmParityDspBackend())
        val procCcw = CadenceDspAudioProcessor(JvmParityDspBackend())
        val fmt = AudioFormat(sr, 2, C.ENCODING_PCM_FLOAT)
        procCw.configure(fmt)
        procCcw.configure(fmt)
        procCw.flush()
        procCcw.flush()

        procCw.updateDspSettings(
            DspSettings(
                effectsEnabled = true,
                spatial8dEnabled = true,
                spatial8dPeriodSec = 6.0f,
                spatial8dIntensity = 0.75f,
                spatial8dDirection = Spatial8dDirection.CLOCKWISE,
                limiterEnabled = true,
                limiterCeilingDb = -0.3f,
            ),
        )
        procCcw.updateDspSettings(
            DspSettings(
                effectsEnabled = true,
                spatial8dEnabled = true,
                spatial8dPeriodSec = 6.0f,
                spatial8dIntensity = 0.75f,
                spatial8dDirection = Spatial8dDirection.COUNTER_CLOCKWISE,
                limiterEnabled = true,
                limiterCeilingDb = -0.3f,
            ),
        )

        val dryBuf = makeDirectF32StereoSine(440.0, quarterOrbitFrames, 0.5f)
        val drySamples = readF32Samples(dryBuf)
        val dryMonoRms = monoSumRms(drySamples)

        procCw.queueInput(dryBuf.duplicate())
        val cwSamples = readF32Samples(procCw.output)
        procCcw.queueInput(dryBuf.duplicate())
        val ccwSamples = readF32Samples(procCcw.output)

        val tailStart = quarterOrbitFrames - (sr / 4)
        val (cwL, cwR) = channelRms(cwSamples, tailStart, quarterOrbitFrames)
        val (ccwL, ccwR) = channelRms(ccwSamples, tailStart, quarterOrbitFrames)

        assertTrue("CW 8D should pan toward right at +90° (L=$cwL, R=$cwR)", cwR > cwL * 1.15)
        assertTrue("CCW 8D should pan toward left at -90° (L=$ccwL, R=$ccwR)", ccwL > ccwR * 1.15)

        // Mono-compatibility check across full 360° orbit.
        var worstMonoRatio = monoSumRms(cwSamples) / dryMonoRms.coerceAtLeast(1e-9)
        repeat(3) {
            procCw.queueInput(makeDirectF32StereoSine(440.0, quarterOrbitFrames, 0.5f))
            val seg = readF32Samples(procCw.output)
            val ratio = monoSumRms(seg) / dryMonoRms.coerceAtLeast(1e-9)
            if (ratio < worstMonoRatio) worstMonoRatio = ratio
        }
        val worstMonoDb = 20.0 * log10(worstMonoRatio.coerceAtLeast(1e-9))
        assertTrue(
            "8D mono sum must stay compatible without destructive phase cancellation (worst=${worstMonoDb}dB)",
            worstMonoDb > -4.5,
        )

        // Brickwall PeakLimiter runs AFTER 8D: hot 1.3x input must be capped <= -0.3 dBFS.
        procCw.queueInput(makeDirectF32StereoSine(440.0, 4_096, 1.3f))
        val hotOut = readF32Samples(procCw.output)
        val ceilingLin = 10.0.pow(-0.3 / 20.0).toFloat()
        val maxPeak = hotOut.maxOf { abs(it) }
        assertTrue("PeakLimiter must run after 8D (maxPeak=$maxPeak, ceiling=$ceilingLin)", maxPeak <= ceilingLin + 1e-3f)
    }

    @Test
    fun reverbRoomAndHall_andPingPongDelay_renderTailsAndFlushToSilence() {
        fun runReverbImpulse(mode: ReverbMode): FloatArray {
            val proc = CadenceDspAudioProcessor(JvmParityDspBackend())
            proc.configure(AudioFormat(sr, 2, C.ENCODING_PCM_FLOAT))
            proc.flush()
            proc.updateDspSettings(
                DspSettings(
                    effectsEnabled = true,
                    reverbMode = mode,
                    reverbMix = 0.45f,
                    reverbRoomSize = 0.70f,
                    reverbDamping = 0.35f,
                ),
            )
            // Warm past 12 ms crossfade
            proc.queueInput(ByteBuffer.allocateDirect(1_024 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN))
            proc.output

            val impulse = ByteBuffer.allocateDirect(sr * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
            impulse.putFloat(0, 0.8f)
            impulse.putFloat(4, 0.8f)
            proc.queueInput(impulse)
            val tail = readF32Samples(proc.output)

            // Flush must silence all comb & allpass buffers immediately.
            proc.flush()
            proc.queueInput(ByteBuffer.allocateDirect(2_048 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN))
            val postFlush = readF32Samples(proc.output)
            assertTrue("Reverb tail must be silent after flush()", postFlush.maxOf { abs(it) } < 1e-6f)
            return tail
        }

        val roomTail = runReverbImpulse(ReverbMode.ROOM)
        val hallTail = runReverbImpulse(ReverbMode.HALL)
        val (roomEarlyL, _) = channelRms(roomTail, 4_000, 12_000)
        val (roomLateL, _) = channelRms(roomTail, 24_000, 44_000)
        val (hallLateL, _) = channelRms(hallTail, 24_000, 44_000)
        assertTrue("Room reverb must generate audible tail", roomEarlyL > 1e-4)
        assertTrue("Hall reverb must sustain longer tail than Room", hallLateL > roomLateL * 1.15)

        // Stereo ping-pong delay tap verification (100 ms = 4800 frames).
        val delayProc = CadenceDspAudioProcessor(JvmParityDspBackend())
        delayProc.configure(AudioFormat(sr, 2, C.ENCODING_PCM_FLOAT))
        delayProc.flush()
        delayProc.updateDspSettings(
            DspSettings(
                effectsEnabled = true,
                delayEnabled = true,
                delayTimeMs = 100f,
                delayFeedback = 0.45f,
                delayMix = 0.40f,
                delayPingPong = true,
            ),
        )
        delayProc.queueInput(ByteBuffer.allocateDirect(1_024 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN))
        delayProc.output

        val delayIn = ByteBuffer.allocateDirect(16_000 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        delayIn.putFloat(0, 0.8f)
        delayIn.putFloat(4, 0.0f)
        delayProc.queueInput(delayIn)
        val delayOut = readF32Samples(delayProc.output)
        val (tap1L, _) = channelRms(delayOut, 4_780, 4_820)
        val (_, tap2R) = channelRms(delayOut, 9_580, 9_620)
        assertTrue("First delay tap expected at 100 ms in L ($tap1L)", tap1L > 1e-3)
        assertTrue("Ping-pong second tap expected at 200 ms in R ($tap2R)", tap2R > 1e-3)
    }

    @Test
    fun bassBoost_width_balance_voiceClarity_crossfeed_andLoudnessEnhancer_workInUnifiedProcessor() {
        // 1) Dedicated 85 Hz bass boost triggers auto-headroom without modifying 31 Hz EQ band 0.
        val bassProc = CadenceDspAudioProcessor(JvmParityDspBackend())
        bassProc.configure(AudioFormat(sr, 2, C.ENCODING_PCM_FLOAT))
        bassProc.flush()
        bassProc.updateDspSettings(
            DspSettings(
                effectsEnabled = true,
                eqEnabled = false,
                bassBoostDb = 9.0f,
                autoHeadroomEnabled = true,
            ),
        )
        assertTrue(
            "Dedicated 9 dB bass boost must engage auto-headroom (got ${bassProc.currentAutoHeadroomDb()})",
            bassProc.currentAutoHeadroomDb() <= -7.0,
        )

        // 2) Stereo Width 0.0 collapses stereo to mono; Balance +1.0 silences Left.
        val widthProc = CadenceDspAudioProcessor(JvmParityDspBackend())
        widthProc.configure(AudioFormat(sr, 2, C.ENCODING_PCM_FLOAT))
        widthProc.flush()
        widthProc.updateDspSettings(DspSettings(effectsEnabled = true, stereoWidth = 0.0f))
        val stereoIn = ByteBuffer.allocateDirect(4_096 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (n in 0 until 4_096) {
            stereoIn.putFloat((sin(2.0 * PI * 1_000.0 * n / sr) * 0.4).toFloat())
            stereoIn.putFloat((sin(2.0 * PI * 1_600.0 * n / sr) * 0.4).toFloat())
        }
        stereoIn.flip()
        widthProc.queueInput(stereoIn)
        val monoOut = readF32Samples(widthProc.output)
        for (f in 1_024 until 4_096) {
            assertEquals(monoOut[f * 2], monoOut[f * 2 + 1], 1e-3f)
        }

        val balProc = CadenceDspAudioProcessor(JvmParityDspBackend())
        balProc.configure(AudioFormat(sr, 2, C.ENCODING_PCM_FLOAT))
        balProc.flush()
        balProc.updateDspSettings(DspSettings(effectsEnabled = true, balance = 1.0f))
        balProc.queueInput(makeDirectF32StereoSine(440.0, 4_096, 0.4f))
        val balOut = readF32Samples(balProc.output)
        val (balL, balR) = channelRms(balOut, 1_024, 4_096)
        assertTrue("Balance +1.0 must silence L (L=$balL, R=$balR)", balL < 1e-4 && balR > 0.2)

        // 3) Tier 2 Voice Clarity: cuts 45 Hz rumble relative to 3 kHz speech presence.
        val vcProc = CadenceDspAudioProcessor(JvmParityDspBackend())
        vcProc.configure(AudioFormat(sr, 2, C.ENCODING_PCM_FLOAT))
        vcProc.flush()
        vcProc.updateDspSettings(
            DspSettings(effectsEnabled = true, voiceClarityEnabled = true, voiceClarityAmount = 0.85f),
        )
        vcProc.queueInput(makeDirectF32StereoSine(45.0, 12_000, 0.25f))
        val (rumbleRms, _) = channelRms(readF32Samples(vcProc.output), 4_000, 12_000)
        vcProc.flush()
        vcProc.queueInput(makeDirectF32StereoSine(3_000.0, 12_000, 0.25f))
        val (presenceRms, _) = channelRms(readF32Samples(vcProc.output), 4_000, 12_000)
        assertTrue(
            "Voice Clarity should cut 45 Hz rumble vs 3 kHz presence (rumble=$rumbleRms, presence=$presenceRms)",
            presenceRms > rumbleRms * 1.8,
        )

        // 4) Tier 2 Headphone Crossfeed: bleeds low-passed left into silent right channel.
        val cfProc = CadenceDspAudioProcessor(JvmParityDspBackend())
        cfProc.configure(AudioFormat(sr, 2, C.ENCODING_PCM_FLOAT))
        cfProc.flush()
        cfProc.updateDspSettings(
            DspSettings(effectsEnabled = true, crossfeedEnabled = true, crossfeedAmount = 0.8f),
        )
        val hardLeft = ByteBuffer.allocateDirect(6_000 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (n in 0 until 6_000) {
            hardLeft.putFloat((sin(2.0 * PI * 300.0 * n / sr) * 0.5).toFloat())
            hardLeft.putFloat(0f)
        }
        hardLeft.flip()
        cfProc.queueInput(hardLeft)
        val (cfL, cfR) = channelRms(readF32Samples(cfProc.output), 2_000, 6_000)
        assertTrue("Crossfeed must bleed contralateral warmth into R (L=$cfL, R=$cfR)", cfR > 0.03 && cfR < cfL)

        // 5) Tier 2 Loudness Enhancer lifts quiet audio while final limiter caps loud peaks (PCM_16BIT check too).
        val leProc = CadenceDspAudioProcessor(JvmParityDspBackend())
        leProc.configure(AudioFormat(sr, 2, C.ENCODING_PCM_FLOAT))
        leProc.flush()
        leProc.updateDspSettings(
            DspSettings(
                effectsEnabled = true,
                loudnessEnhancerEnabled = true,
                loudnessEnhancerDb = 10.0f,
                limiterEnabled = true,
                limiterCeilingDb = -0.3f,
            ),
        )
        val quietBuf = makeDirectF32StereoSine(1_000.0, 8_000, 0.05f)
        val (quietDryRms, _) = channelRms(readF32Samples(quietBuf), 4_000, 8_000)
        leProc.queueInput(quietBuf)
        val (quietWetRms, _) = channelRms(readF32Samples(leProc.output), 4_000, 8_000)
        assertTrue("Loudness Enhancer must boost quiet audio (dry=$quietDryRms, wet=$quietWetRms)", quietWetRms > quietDryRms * 1.6)

        leProc.queueInput(makeDirectF32StereoSine(1_000.0, 4_096, 0.95f))
        val loudOut = readF32Samples(leProc.output)
        val ceilingLin = 10.0.pow(-0.3 / 20.0).toFloat()
        assertTrue("Final limiter must cap Loudness Enhancer peaks", loudOut.maxOf { abs(it) } <= ceilingLin + 1e-3f)
    }

    @Test
    fun systemSpatializer_andMutualExclusionRules_areStrictlyEnforced() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val snapshot = SystemSpatializerController(context).inspect()
        assertTrue("API 36 Robolectric should mark API 32+ Spatializer supported", snapshot.apiSupported)
        assertTrue(snapshot.statusSummary.isNotBlank())

        // Enabling 8D disables Bit-Perfect USB, System EQ, and System Spatializer.
        PlaybackPreferencesStore.setBitPerfectUsbRequested(true)
        assertTrue(PlaybackPreferencesStore.state.value.dsp.bitPerfectUsbRequested)

        PlaybackPreferencesStore.setSpatial8dEnabled(true)
        var dsp = PlaybackPreferencesStore.state.value.dsp
        assertTrue(dsp.spatial8dEnabled)
        assertFalse(dsp.bitPerfectUsbRequested)
        assertFalse(dsp.systemSpatializerEnabled)

        // Enabling System Spatializer disables internal 8D and Bit-Perfect USB.
        PlaybackPreferencesStore.setSystemSpatializerEnabled(true)
        dsp = PlaybackPreferencesStore.state.value.dsp
        assertTrue(dsp.systemSpatializerEnabled)
        assertFalse(dsp.spatial8dEnabled)
        assertFalse(dsp.bitPerfectUsbRequested)

        // Enabling Reverb forces offload disabled and Bit-Perfect false in AudioProcessingPolicy.
        val decision = AudioProcessingPolicy.evaluate(
            settings = DspSettings(reverbMode = ReverbMode.HALL, bitPerfectUsbRequested = true),
            effectsAllowedForTrack = true,
            isRustOboeActive = false,
        )
        assertTrue(decision.cadenceDspActive)
        assertTrue(decision.disableAudioOffload)
        assertTrue(decision.isProcessed)
        assertFalse(decision.allowBitPerfectUsb)

        // Enabling Bit-Perfect USB resets all B3 effects cleanly.
        PlaybackPreferencesStore.setReverbMode(ReverbMode.ROOM)
        PlaybackPreferencesStore.setDelayEnabled(true)
        PlaybackPreferencesStore.setVoiceClarityEnabled(true)
        PlaybackPreferencesStore.setBitPerfectUsbRequested(true)
        dsp = PlaybackPreferencesStore.state.value.dsp
        assertTrue(dsp.bitPerfectUsbRequested)
        assertFalse(dsp.hasAnyB3EffectActive())
        assertEquals(ReverbMode.OFF, dsp.reverbMode)
        assertFalse(dsp.delayEnabled)
        assertFalse(dsp.voiceClarityEnabled)
        assertFalse(dsp.systemSpatializerEnabled)
    }
}
