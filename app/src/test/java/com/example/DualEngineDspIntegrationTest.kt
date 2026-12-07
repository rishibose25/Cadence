package com.example

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import com.example.core.ffi.DspDirectBackend
import com.example.playback.AudioEngineRoute
import com.example.playback.AudioProcessingPolicy
import com.example.playback.CadenceDspAudioProcessor
import com.example.playback.DspSettings
import com.example.playback.EqPreset
import com.example.playback.JvmParityDspBackend
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.PlaybackStateBridge
import com.example.playback.QualityBadgeFormatter
import com.example.playback.TransitionKind
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Sub-phase B2 verification tests for dual-engine DSP integration:
 * - ExoPlayer `CadenceDspAudioProcessor` with direct-ByteBuffer in-place processing (`f32` & `i16`, mono & stereo).
 * - Zero per-buffer direct ByteBuffer reallocation on repeated `queueInput` calls.
 * - Bit-exact bypass when effects are disabled.
 * - Active 10-band EQ frequency shaping, auto-headroom, and zero-overshoot brickwall peak limiter.
 * - Delay-line and limiter envelope flush on seek (`onFlush` / `flushDspState`) and format change (`onConfigure`).
 * - Strict mutual exclusion: Cadence DSP vs System Equalizer, active processing vs Bit-Perfect USB,
 *   audio offload disable when effects are active, and `"Processed"` vs `"Bit-Perfect"` badge invariants.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DualEngineDspIntegrationTest {

    @Before
    fun resetSharedState() {
        PlaybackPreferencesStore.replaceDspSettings(DspSettings())
        PlaybackStateBridge.reportAudioProcessingState(isProcessed = false, backendLabel = "")
    }

    @After
    fun restoreSharedState() {
        PlaybackPreferencesStore.replaceDspSettings(DspSettings())
        PlaybackStateBridge.reportAudioProcessingState(isProcessed = false, backendLabel = "")
    }

    /**
     * Spy backend delegating to `JvmParityDspBackend` to assert direct-ByteBuffer handoff,
     * reusable direct buffer identity (zero per-buffer reallocation), flush/reconfigure calls,
     * and separation of `onReset()` vs `releaseNativeResources()`.
     */
    private class SpyDirectBackend : DspDirectBackend {
        private val delegate = JvmParityDspBackend()
        val observedBuffers = mutableListOf<ByteBuffer>()
        var f32CallCount = 0
        var i16CallCount = 0
        var flushCount = 0
        var requestFlushCount = 0
        var releaseCount = 0
        var lastReconfiguredRate = 0
        var lastReconfiguredChannels = 0

        override val backendName: String = "Spy Direct Backend"

        override fun reconfigure(sampleRateHz: Int, channels: Int): Boolean {
            lastReconfiguredRate = sampleRateHz
            lastReconfiguredChannels = channels
            return delegate.reconfigure(sampleRateHz, channels)
        }

        override fun updateParams(
            effectsEnabled: Boolean,
            eqEnabled: Boolean,
            preampDb: Float,
            bassBoostDb: Float,
            autoHeadroomEnabled: Boolean,
            limiterEnabled: Boolean,
            limiterCeilingDb: Float,
            crossfadeMs: Float,
            bandGainsDb: FloatArray,
        ) {
            delegate.updateParams(
                effectsEnabled = effectsEnabled,
                eqEnabled = eqEnabled,
                preampDb = preampDb,
                bassBoostDb = bassBoostDb,
                autoHeadroomEnabled = autoHeadroomEnabled,
                limiterEnabled = limiterEnabled,
                limiterCeilingDb = limiterCeilingDb,
                crossfadeMs = crossfadeMs,
                bandGainsDb = bandGainsDb,
            )
        }

        override fun flush() {
            flushCount += 1
            delegate.flush()
        }

        override fun requestFlush() {
            requestFlushCount += 1
            delegate.requestFlush()
        }

        override fun isProcessingActive(): Boolean = delegate.isProcessingActive()

        override fun currentAutoHeadroomDb(): Double = delegate.currentAutoHeadroomDb()

        override fun processF32DirectInPlace(buffer: ByteBuffer, byteOffset: Int, byteLength: Int): Int {
            f32CallCount += 1
            observedBuffers.add(buffer)
            return delegate.processF32DirectInPlace(buffer, byteOffset, byteLength)
        }

        override fun processI16DirectInPlace(buffer: ByteBuffer, byteOffset: Int, byteLength: Int): Int {
            i16CallCount += 1
            observedBuffers.add(buffer)
            return delegate.processI16DirectInPlace(buffer, byteOffset, byteLength)
        }

        override fun release() {
            releaseCount += 1
            delegate.release()
        }
    }

    @Test
    fun exoPlayerProcessorUsesReusableDirectByteBufferForBothPcm16AndFloat() {
        val spy = SpyDirectBackend()
        val processor = CadenceDspAudioProcessor(backend = spy)
        processor.updateDspSettings(
            DspSettings(
                effectsEnabled = true,
                eqEnabled = true,
                bandGainsDb = listOf(0f, 0f, 0f, 0f, 0f, 6f, 0f, 0f, 0f, 0f),
                autoHeadroomEnabled = true,
                limiterEnabled = true,
            ),
        )

        // 1) Stereo PCM 16-bit
        processor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        processor.flush()
        assertEquals(48_000, spy.lastReconfiguredRate)
        assertEquals(2, spy.lastReconfiguredChannels)

        val pcm16Input1 = makeSinePcm16Buffer(frames = 512, channels = 2, sampleRate = 48_000, freqHz = 1000.0, amp = 0.4)
        val pcm16Input2 = makeSinePcm16Buffer(frames = 512, channels = 2, sampleRate = 48_000, freqHz = 1000.0, amp = 0.4)
        processor.queueInput(pcm16Input1)
        val out1 = processor.output
        assertEquals(512 * 2 * 2, out1.remaining())
        out1.position(out1.limit())

        processor.queueInput(pcm16Input2)
        val out2 = processor.output
        assertEquals(512 * 2 * 2, out2.remaining())
        out2.position(out2.limit())

        assertEquals(2, spy.i16CallCount)
        assertTrue("Backend must receive direct ByteBuffer", spy.observedBuffers[0].isDirect)
        assertSame(
            "Media3 BaseAudioProcessor must reuse the same direct ByteBuffer across equal-sized frames (zero per-buffer allocation)",
            spy.observedBuffers[0],
            spy.observedBuffers[1],
        )

        // 2) Mono PCM Float (32-bit)
        spy.observedBuffers.clear()
        processor.configure(AudioFormat(44_100, 1, C.ENCODING_PCM_FLOAT))
        processor.flush()
        assertEquals(44_100, spy.lastReconfiguredRate)
        assertEquals(1, spy.lastReconfiguredChannels)

        val f32Input1 = makeSineFloatBuffer(frames = 256, channels = 1, sampleRate = 44_100, freqHz = 1000.0, amp = 0.4f)
        val f32Input2 = makeSineFloatBuffer(frames = 256, channels = 1, sampleRate = 44_100, freqHz = 1000.0, amp = 0.4f)
        processor.queueInput(f32Input1)
        val fout1 = processor.output
        assertEquals(256 * 4, fout1.remaining())
        fout1.position(fout1.limit())

        processor.queueInput(f32Input2)
        val fout2 = processor.output
        assertEquals(256 * 4, fout2.remaining())
        fout2.position(fout2.limit())

        assertEquals(2, spy.f32CallCount)
        assertTrue("Float path must receive direct ByteBuffer", spy.observedBuffers[0].isDirect)
        assertSame(
            "Float path must reuse the same direct ByteBuffer",
            spy.observedBuffers[0],
            spy.observedBuffers[1],
        )

        // onReset must flush without destroying native handle; releaseNativeResources releases it.
        processor.reset()
        assertEquals(0, spy.releaseCount)
        processor.releaseNativeResources()
        assertEquals(1, spy.releaseCount)
    }

    @Test
    fun bitExactBypassPreservesEveryByteWhenEffectsAreOff() {
        val processor = CadenceDspAudioProcessor(backend = JvmParityDspBackend())
        processor.updateDspSettings(
            DspSettings(
                effectsEnabled = false,
                eqEnabled = false,
                bassBoostDb = 0f,
                preampDb = 0f,
                loudnessNormalizationEnabled = false,
            ),
        )

        // PCM 16-bit stereo
        processor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        processor.flush()
        val srcI16 = makeSinePcm16Buffer(frames = 512, channels = 2, sampleRate = 48_000, freqHz = 440.0, amp = 0.7)
        val expectedI16 = ByteArray(srcI16.remaining()).also { srcI16.duplicate().get(it) }
        processor.queueInput(srcI16)
        val outI16 = processor.output
        val actualI16 = ByteArray(outI16.remaining()).also { outI16.get(it) }
        assertArrayEquals("PCM 16-bit bypass must be bit-exact", expectedI16, actualI16)

        // PCM Float stereo
        processor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()
        val srcF32 = makeSineFloatBuffer(frames = 512, channels = 2, sampleRate = 48_000, freqHz = 440.0, amp = 0.7f)
        val expectedF32 = ByteArray(srcF32.remaining()).also { srcF32.duplicate().get(it) }
        processor.queueInput(srcF32)
        val outF32 = processor.output
        val actualF32 = ByteArray(outF32.remaining()).also { outF32.get(it) }
        assertArrayEquals("PCM Float bypass must be bit-exact", expectedF32, actualF32)
    }

    @Test
    fun activeEqShapesTargetBandWhileAutoHeadroomAndLimiterPreventClipping() {
        val processor = CadenceDspAudioProcessor(backend = JvmParityDspBackend())
        processor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()

        // Boost 1 kHz (+9 dB) and cut 62 Hz (-9 dB), with auto-headroom + -0.3 dB peak limiter.
        processor.updateDspSettings(
            DspSettings(
                effectsEnabled = true,
                eqEnabled = true,
                bandGainsDb = listOf(0f, -9f, 0f, 0f, 0f, 9f, 0f, 0f, 0f, 0f),
                autoHeadroomEnabled = true,
                limiterEnabled = true,
                limiterCeilingDb = -0.3f,
                loudnessNormalizationEnabled = false,
            ),
        )

        assertTrue(
            "Auto-headroom must compute negative attenuation when +9 dB peak is active",
            processor.currentAutoHeadroomDb() <= -8.0,
        )

        // Warm up crossfade (20ms at 48 kHz = 960 frames) and measure RMS at 1 kHz vs 62 Hz
        val rms1k = runToneAndMeasureSteadyRms(processor, freqHz = 1000.0, amp = 0.5f)
        processor.flush()
        val rms62 = runToneAndMeasureSteadyRms(processor, freqHz = 62.0, amp = 0.5f)

        val ratioDb = 20.0 * kotlin.math.log10((rms1k / rms62.coerceAtLeast(1e-6f)).toDouble())
        assertTrue(
            "1 kHz (+9 dB) should be roughly 18 dB louder than 62 Hz (-9 dB), observed $ratioDb dB",
            ratioDb in 14.0..21.0,
        )

        // Drive hot full-scale signal with auto-headroom OFF and +9 dB preamp -> limiter must enforce ceiling
        processor.updateDspSettings(
            DspSettings(
                effectsEnabled = true,
                eqEnabled = true,
                bandGainsDb = listOf(0f, 0f, 0f, 0f, 0f, 6f, 0f, 0f, 0f, 0f),
                preampDb = 6f,
                autoHeadroomEnabled = false,
                limiterEnabled = true,
                limiterCeilingDb = -0.3f,
                loudnessNormalizationEnabled = false,
            ),
        )
        processor.flush()
        val hotBuf = makeSineFloatBuffer(frames = 4096, channels = 2, sampleRate = 48_000, freqHz = 1000.0, amp = 0.95f)
        processor.queueInput(hotBuf)
        val limitedOut = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        var maxPeak = 0f
        while (limitedOut.remaining() >= 4) {
            val s = limitedOut.float
            assertTrue("Output sample must be finite", s.isFinite())
            val a = abs(s)
            if (a > maxPeak) maxPeak = a
        }
        val ceilingLinear = 10.0.pow(-0.3 / 20.0).toFloat()
        assertTrue(
            "Brickwall peak limiter must hold peak ($maxPeak) <= ceiling ($ceilingLinear + tolerance)",
            maxPeak <= ceilingLinear + 0.005f,
        )
    }

    @Test
    fun flushOnSeekAndFormatChangeClearsFilterDelayLinesWithoutRingingBleed() {
        val processor = CadenceDspAudioProcessor(backend = JvmParityDspBackend())
        processor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        processor.updateDspSettings(
            DspSettings(
                effectsEnabled = true,
                eqEnabled = true,
                bandGainsDb = listOf(10f, 8f, 6f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
                autoHeadroomEnabled = true,
                limiterEnabled = true,
                loudnessNormalizationEnabled = false,
            ),
        )
        processor.flush()

        // Excite low-frequency biquad states heavily
        val loudBass = makeSineFloatBuffer(frames = 2048, channels = 2, sampleRate = 48_000, freqHz = 40.0, amp = 0.9f)
        processor.queueInput(loudBass)
        val excited = processor.output
        excited.position(excited.limit())

        // Simulate seek flush -> silence immediately after must be exact zero (zero ringing bleed)
        processor.flushDspState()
        processor.flush()
        val silence1 = ByteBuffer.allocateDirect(512 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        processor.queueInput(silence1)
        val outAfterSeek = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        var maxBleedAfterSeek = 0f
        while (outAfterSeek.remaining() >= 4) {
            maxBleedAfterSeek = maxOf(maxBleedAfterSeek, abs(outAfterSeek.float))
        }
        assertEquals(0f, maxBleedAfterSeek, 1e-7f)

        // Excite again, then reconfigure sample rate (48 kHz -> 96 kHz)
        val loudBass2 = makeSineFloatBuffer(frames = 1024, channels = 2, sampleRate = 48_000, freqHz = 40.0, amp = 0.9f)
        processor.queueInput(loudBass2)
        processor.output.let { it.position(it.limit()) }

        processor.configure(AudioFormat(96_000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()
        val silence2 = ByteBuffer.allocateDirect(512 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        processor.queueInput(silence2)
        val outAfterRateChange = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        var maxBleedAfterRateChange = 0f
        while (outAfterRateChange.remaining() >= 4) {
            maxBleedAfterRateChange = maxOf(maxBleedAfterRateChange, abs(outAfterRateChange.float))
        }
        assertEquals(0f, maxBleedAfterRateChange, 1e-7f)
    }

    @Test
    fun policyEnforcesMutualExclusionOffloadDisableAndProcessedBadgeInvariant() {
        // 1) Default Cadence DSP active -> suspends System EQ, disables audio offload, blocks Bit-Perfect
        val cadenceActive = AudioProcessingPolicy.evaluate(
            settings = DspSettings(
                effectsEnabled = true,
                eqEnabled = true,
                useSystemEqualizer = false,
                bitPerfectUsbRequested = true, // even if stale flag were true, policy blocks Bit-Perfect
            ),
            effectsAllowedForTrack = true,
            isRustOboeActive = false,
        )
        assertTrue(cadenceActive.cadenceDspActive)
        assertFalse(cadenceActive.systemEqActive)
        assertTrue("Offload MUST be disabled when effects are active", cadenceActive.disableAudioOffload)
        assertFalse("Bit-Perfect USB MUST be forbidden when effects are active", cadenceActive.allowBitPerfectUsb)
        assertTrue(cadenceActive.isProcessed)

        // 2) Optional "Use system equalizer" -> disables Cadence internal DSP, enables System EQ on ExoPlayer, disables offload
        val sysEqDecision = AudioProcessingPolicy.evaluate(
            settings = DspSettings(
                effectsEnabled = false,
                eqEnabled = true,
                useSystemEqualizer = true,
                bitPerfectUsbRequested = true,
            ),
            effectsAllowedForTrack = true,
            isRustOboeActive = false,
        )
        assertFalse("Cadence DSP must be off when System EQ is selected", sysEqDecision.cadenceDspActive)
        assertTrue("System EQ must be active on ExoPlayer when selected", sysEqDecision.systemEqActive)
        assertTrue("Offload must be disabled when System EQ is active", sysEqDecision.disableAudioOffload)
        assertFalse(sysEqDecision.allowBitPerfectUsb)
        assertTrue(sysEqDecision.isProcessed)

        // 3) Pure Bit-Perfect USB request with all effects flat/off -> offload allowed, Bit-Perfect allowed, not Processed
        val bitPerfectDecision = AudioProcessingPolicy.evaluate(
            settings = DspSettings(
                effectsEnabled = false,
                eqEnabled = false,
                bassBoostDb = 0f,
                preampDb = 0f,
                useSystemEqualizer = false,
                bitPerfectUsbRequested = true,
                loudnessNormalizationEnabled = false,
            ),
            effectsAllowedForTrack = true,
            isRustOboeActive = true,
        )
        assertFalse(bitPerfectDecision.cadenceDspActive)
        assertFalse(bitPerfectDecision.systemEqActive)
        assertFalse(bitPerfectDecision.disableAudioOffload)
        assertTrue(bitPerfectDecision.allowBitPerfectUsb)
        assertFalse(bitPerfectDecision.isProcessed)

        // 4) QualityBadgeFormatter & PlaybackStateBridge NEVER emit "Bit-Perfect" when isProcessed == true
        val processedLocalBadge = QualityBadgeFormatter.formatLocalOrNative(
            codec = "FLAC",
            bitsPerSample = 24,
            sourceSampleRateHz = 96_000,
            outputSampleRateHz = 96_000,
            apiLevel = 35,
            isBitPerfectUsbActive = true,
            isLossless = true,
            viaRustOboe = true,
            isProcessed = true,
        )
        assertTrue("Active DSP badge must include 'Processed': $processedLocalBadge", processedLocalBadge.contains("Processed"))
        assertFalse("Active DSP badge must NEVER include 'Bit-Perfect': $processedLocalBadge", processedLocalBadge.contains("Bit-Perfect"))

        val processedUnifiedBadge = QualityBadgeFormatter.formatUnifiedBadge(
            codec = "FLAC",
            bitrateKbps = null,
            bitsPerSample = 24,
            sampleRateHz = 96_000,
            pathLabel = "Bit-Perfect",
            transition = TransitionKind.GAPLESS,
            isBluetoothOutput = false,
            isProcessed = true,
        )
        assertTrue(processedUnifiedBadge.contains("Processed"))
        assertFalse(processedUnifiedBadge.contains("Bit-Perfect"))

        PlaybackStateBridge.reportNativeEngineStatus(
            trackId = "local:1",
            qualityLabel = "FLAC 24/96 · Bit-Perfect · Gapless",
            engineRoute = AudioEngineRoute.RUST_SYMPHONIA_OBOE,
            transportLabel = "Local",
        )
        PlaybackStateBridge.reportAudioProcessingState(isProcessed = true, backendLabel = "Rust DSP (Oboe)")
        val bridgeBadge = PlaybackStateBridge.meta.value.activeQualityLabel
        assertTrue("Bridge must display Processed when effects activate: $bridgeBadge", bridgeBadge.contains("Processed"))
        assertFalse("Bridge must strip Bit-Perfect when effects activate: $bridgeBadge", bridgeBadge.contains("Bit-Perfect"))
    }

    @Test
    fun preferencesStoreEnforcesBitPerfectAndSystemEqMutualExclusion() {
        PlaybackPreferencesStore.setBitPerfectUsbRequested(true)
        assertTrue(PlaybackPreferencesStore.state.value.dsp.bitPerfectUsbRequested)
        assertFalse(PlaybackPreferencesStore.state.value.dsp.eqEnabled)
        assertFalse(PlaybackPreferencesStore.state.value.dsp.useSystemEqualizer)

        // Enabling EQ preset clears Bit-Perfect and enables Cadence effects
        PlaybackPreferencesStore.selectEqPreset(EqPreset.ROCK)
        assertTrue(PlaybackPreferencesStore.state.value.dsp.eqEnabled)
        assertTrue(PlaybackPreferencesStore.state.value.dsp.effectsEnabled)
        assertFalse(PlaybackPreferencesStore.state.value.dsp.bitPerfectUsbRequested)

        // Switching to System EQ turns off Cadence effects & Spatial 8D
        PlaybackPreferencesStore.setSpatial8dEnabled(true)
        PlaybackPreferencesStore.setUseSystemEqualizer(true)
        assertTrue(PlaybackPreferencesStore.state.value.dsp.useSystemEqualizer)
        assertFalse(PlaybackPreferencesStore.state.value.dsp.effectsEnabled)
        assertFalse(PlaybackPreferencesStore.state.value.dsp.spatial8dEnabled)
        assertFalse(PlaybackPreferencesStore.state.value.dsp.bitPerfectUsbRequested)

        // Re-enabling Bit-Perfect turns off both System EQ and Cadence EQ/effects
        PlaybackPreferencesStore.setBitPerfectUsbRequested(true)
        assertTrue(PlaybackPreferencesStore.state.value.dsp.bitPerfectUsbRequested)
        assertFalse(PlaybackPreferencesStore.state.value.dsp.useSystemEqualizer)
        assertFalse(PlaybackPreferencesStore.state.value.dsp.eqEnabled)
        assertFalse(PlaybackPreferencesStore.state.value.dsp.effectsEnabled)
    }

    private fun runToneAndMeasureSteadyRms(
        processor: CadenceDspAudioProcessor,
        freqHz: Double,
        amp: Float,
    ): Float {
        // Warm up 2048 frames so 12ms bypass crossfade & biquad settle
        val warmup = makeSineFloatBuffer(frames = 2048, channels = 2, sampleRate = 48_000, freqHz = freqHz, amp = amp)
        processor.queueInput(warmup)
        processor.output.let { it.position(it.limit()) }

        // Measure next 2048 frames
        val measure = makeSineFloatBuffer(frames = 2048, channels = 2, sampleRate = 48_000, freqHz = freqHz, amp = amp)
        processor.queueInput(measure)
        val out = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        var count = 0
        while (out.remaining() >= 4) {
            val s = out.float.toDouble()
            sumSq += s * s
            count += 1
        }
        return if (count == 0) 0f else sqrt(sumSq / count).toFloat()
    }

    private fun makeSinePcm16Buffer(
        frames: Int,
        channels: Int,
        sampleRate: Int,
        freqHz: Double,
        amp: Double,
    ): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (n in 0 until frames) {
            val s = (sin(2.0 * PI * freqHz * n / sampleRate) * amp * 32767.0).toInt()
                .coerceIn(-32768, 32767).toShort()
            for (c in 0 until channels) {
                buf.putShort(s)
            }
        }
        buf.flip()
        return buf
    }

    private fun makeSineFloatBuffer(
        frames: Int,
        channels: Int,
        sampleRate: Int,
        freqHz: Double,
        amp: Float,
    ): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * channels * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (n in 0 until frames) {
            val s = (sin(2.0 * PI * freqHz * n / sampleRate) * amp).toFloat()
            for (c in 0 until channels) {
                buf.putFloat(s)
            }
        }
        buf.flip()
        return buf
    }
}
