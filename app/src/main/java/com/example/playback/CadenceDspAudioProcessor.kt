package com.example.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.example.core.ffi.DspDirectBackend
import com.example.core.ffi.JniRustDspBackend
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Unified ExoPlayer Media3 `AudioProcessor` executing `cadence_dsp` via thin direct-`ByteBuffer`
 * JNI (`JniRustDspBackend`) when `libcadence_core.so` is bundled, or the zero-allocation
 * `JvmParityDspBackend` fallback when native binaries are absent.
 *
 * Guarantees:
 * - Zero per-buffer heap allocations in `queueInput` (operates in-place on Media3's reusable
 *   direct output `ByteBuffer`).
 * - Supports both `C.ENCODING_PCM_16BIT` and `C.ENCODING_PCM_FLOAT`, mono and stereo.
 * - Flushes filter delay lines and limiter envelope automatically on seek, track change,
 *   and format reconfiguration (`onConfigure` / `onFlush`).
 * - Bit-exact pass-through when effects are bypassed and no ramp/envelope is active.
 */
@OptIn(UnstableApi::class)
class CadenceDspAudioProcessor(
    private val backend: DspDirectBackend = JniRustDspBackend.tryCreate() ?: JvmParityDspBackend(),
) : BaseAudioProcessor() {

    val activeBackendName: String
        get() = backend.backendName

    @Volatile
    private var lastSettings: DspSettings = DspSettings()

    @Volatile
    private var trackLoudnessAdjustmentDb: Float = 0f

    @Volatile
    private var crossfadeEnvelopeGain: Float = 1f

    @Volatile
    private var rampStartGain: Float = 1f

    @Volatile
    private var rampTargetGain: Float = 1f

    @Volatile
    private var rampTotalFrames: Int = 0

    @Volatile
    private var rampElapsedFrames: Int = 0

    @Volatile
    private var effectsBypassed: Boolean = false

    private val bandGainsScratch = FloatArray(10)
    private var scratchFloatBuffer: FloatArray = FloatArray(0)

    fun setAudioEffectsBypassed(bypassed: Boolean) {
        if (effectsBypassed != bypassed) {
            effectsBypassed = bypassed
            pushParamsToBackend()
        }
    }

    fun updateDspSettings(settings: DspSettings) {
        val clamped = settings.clamped()
        lastSettings = clamped
        pushParamsToBackend()
    }

    /**
     * Fallback loudness chain:
     * 1) Explicit track ReplayGain dB
     * 2) Stream `loudness_db` offset normalized against -14 LUFS target
     * 3) EBU R128 / RMS fallback adjustment when supplied
     */
    fun setTrackLoudnessChain(
        replayGainDb: Float? = null,
        streamLoudnessDb: Float? = null,
        r128FallbackDb: Float? = null,
    ) {
        val resolved = when {
            replayGainDb != null && replayGainDb.isFinite() -> replayGainDb
            streamLoudnessDb != null && streamLoudnessDb.isFinite() -> (-14f - streamLoudnessDb).coerceIn(-12f, 6f)
            r128FallbackDb != null && r128FallbackDb.isFinite() -> r128FallbackDb.coerceIn(-12f, 6f)
            else -> 0f
        }
        trackLoudnessAdjustmentDb = resolved.coerceIn(-18f, 12f)
        pushParamsToBackend()
    }

    fun setTrackReplayGainDb(db: Float?) {
        setTrackLoudnessChain(replayGainDb = db)
    }

    fun setCrossfadeEnvelopeGain(gain: Float) {
        crossfadeEnvelopeGain = gain.coerceIn(0f, 1f)
    }

    fun triggerAntiClickRamp(durationMs: Int = 8) {
        val clampedMs = durationMs.coerceIn(5, 30)
        val rate = inputAudioFormat.sampleRate.takeIf { it > 0 } ?: 48_000
        rampStartGain = 0f
        rampTargetGain = 1f
        rampTotalFrames = ((rate * clampedMs) / 1000).coerceAtLeast(32)
        rampElapsedFrames = 0
    }

    /** Thread-safe flush request (used on seek / track transitions). */
    fun flushDspState() {
        backend.requestFlush()
    }

    fun isDspProcessingActive(): Boolean =
        !effectsBypassed && backend.isProcessingActive()

    fun currentAutoHeadroomDb(): Double = backend.currentAutoHeadroomDb()

    fun currentCombinedLinearGain(): Float {
        if (effectsBypassed || lastSettings.useSystemEqualizer) return 1f
        val rg = if (lastSettings.loudnessNormalizationEnabled) trackLoudnessAdjustmentDb else 0f
        val linear = CrossfadeMath.dbToLinear(lastSettings.preampDb + rg) * crossfadeEnvelopeGain
        return linear.coerceIn(0f, 4f)
    }

    /** Releases native JNI handle when the owning playback service is destroyed. */
    fun releaseNativeResources() {
        backend.release()
    }

    private fun pushParamsToBackend() {
        val s = lastSettings
        if (effectsBypassed || s.useSystemEqualizer) {
            for (i in 0 until 10) bandGainsScratch[i] = 0f
            backend.updateEffects(
                stereoWidth = 1.0f,
                balance = 0.0f,
                spatial8dEnabled = false,
                spatial8dPeriodSec = 14.0f,
                spatial8dDepth = 0.0f,
                spatial8dDirectionCcw = false,
                reverbModeOrdinal = ReverbMode.OFF.nativeCode,
                reverbMix = 0f,
                reverbRoomSize = 0.55f,
                reverbDamping = 0.45f,
                delayEnabled = false,
                delayTimeMs = 240f,
                delayFeedback = 0.30f,
                delayMix = 0f,
                delayPingPong = true,
                voiceClarityEnabled = false,
                voiceClarityAmount = 0f,
                crossfeedEnabled = false,
                crossfeedAmount = 0f,
                loudnessEnhancerEnabled = false,
                loudnessEnhancerDb = 0f,
            )
            backend.updateParams(
                effectsEnabled = false,
                eqEnabled = false,
                preampDb = 0f,
                bassBoostDb = 0f,
                autoHeadroomEnabled = s.autoHeadroomEnabled,
                limiterEnabled = s.limiterEnabled,
                limiterCeilingDb = s.limiterCeilingDb,
                crossfadeMs = 12f,
                bandGainsDb = bandGainsScratch,
            )
            return
        }

        val rgDb = if (s.loudnessNormalizationEnabled) trackLoudnessAdjustmentDb else 0f
        val effectivePreampDb = (s.preampDb + rgDb).coerceIn(-18f, 12f)
        val hasB3 = s.hasAnyB3EffectActive()
        val masterActive = s.effectsEnabled ||
            s.eqEnabled ||
            s.bassBoostDb > 0.05f ||
            abs(effectivePreampDb) > 0.05f ||
            hasB3

        for (i in 0 until 10) {
            bandGainsScratch[i] = s.bandGainsDb.getOrElse(i) { 0f }
        }
        backend.updateEffects(
            stereoWidth = s.stereoWidth,
            balance = s.balance,
            spatial8dEnabled = s.spatial8dEnabled && !s.systemSpatializerEnabled,
            spatial8dPeriodSec = s.spatial8dPeriodSec,
            spatial8dDepth = s.spatial8dIntensity,
            spatial8dDirectionCcw = s.spatial8dDirection == Spatial8dDirection.COUNTER_CLOCKWISE,
            reverbModeOrdinal = s.reverbMode.nativeCode,
            reverbMix = s.reverbMix,
            reverbRoomSize = s.reverbRoomSize,
            reverbDamping = s.reverbDamping,
            delayEnabled = s.delayEnabled,
            delayTimeMs = s.delayTimeMs,
            delayFeedback = s.delayFeedback,
            delayMix = s.delayMix,
            delayPingPong = s.delayPingPong,
            voiceClarityEnabled = s.voiceClarityEnabled,
            voiceClarityAmount = s.voiceClarityAmount,
            crossfeedEnabled = s.crossfeedEnabled,
            crossfeedAmount = s.crossfeedAmount,
            loudnessEnhancerEnabled = s.loudnessEnhancerEnabled,
            loudnessEnhancerDb = s.loudnessEnhancerDb,
        )
        backend.updateParams(
            effectsEnabled = masterActive,
            eqEnabled = s.eqEnabled,
            preampDb = effectivePreampDb,
            bassBoostDb = s.bassBoostDb,
            autoHeadroomEnabled = s.autoHeadroomEnabled,
            limiterEnabled = s.limiterEnabled,
            limiterCeilingDb = s.limiterCeilingDb,
            crossfadeMs = 12f,
            bandGainsDb = bandGainsScratch,
        )
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if ((inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
                inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) ||
            inputAudioFormat.channelCount !in 1..2 ||
            inputAudioFormat.sampleRate !in 8_000..384_000
        ) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        backend.reconfigure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        pushParamsToBackend()
        return inputAudioFormat
    }

    override fun onFlush() {
        backend.flush()
        rampTotalFrames = 0
        rampElapsedFrames = 0
    }

    override fun onReset() {
        backend.flush()
        rampTotalFrames = 0
        rampElapsedFrames = 0
        scratchFloatBuffer = FloatArray(0)
        super.onReset()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        // BaseAudioProcessor.replaceOutputBuffer returns a reusable direct ByteBuffer
        // (zero per-buffer allocation once capacity is established).
        val out = replaceOutputBuffer(remaining)
        out.put(inputBuffer)
        out.flip()

        val byteOffset = out.position()
        val byteLength = out.remaining()

        // 1) Unified cadence_dsp stage (EQ + bass boost + voice clarity + loudness enhancer +
        // width/balance + crossfeed/8D + delay + reverb + final PeakLimiter + smooth bypass)
        // runs directly in-place on the direct ByteBuffer via JNI or zero-alloc JVM parity backend.
        if (backend.isProcessingActive()) {
            when (inputAudioFormat.encoding) {
                C.ENCODING_PCM_16BIT -> backend.processI16DirectInPlace(out, byteOffset, byteLength)
                C.ENCODING_PCM_FLOAT -> backend.processF32DirectInPlace(out, byteOffset, byteLength)
            }
        }

        // 2) Optional crossfade / anti-click envelope stage (only during track crossfades).
        val envelopeActive = abs(crossfadeEnvelopeGain - 1f) > 0.001f
        val rampActive = rampElapsedFrames < rampTotalFrames && rampTotalFrames > 0
        if (!envelopeActive && !rampActive) {
            return
        }

        val channels = inputAudioFormat.channelCount.coerceIn(1, 2)
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT -> applySecondaryStageI16InPlace(out, byteOffset, byteLength, channels)
            C.ENCODING_PCM_FLOAT -> applySecondaryStageF32InPlace(out, byteOffset, byteLength, channels)
        }
    }

    private fun ensureScratchCapacity(sampleCount: Int): FloatArray {
        if (scratchFloatBuffer.size < sampleCount) {
            scratchFloatBuffer = FloatArray(sampleCount)
        }
        return scratchFloatBuffer
    }

    private fun nextEnvelopeMultiplier(): Float {
        val env = crossfadeEnvelopeGain
        if (rampElapsedFrames >= rampTotalFrames || rampTotalFrames <= 0) {
            return env
        }
        rampElapsedFrames += 1
        val t = rampElapsedFrames.toFloat() / rampTotalFrames.toFloat()
        val smooth = 0.5f - 0.5f * cos(kotlin.math.PI * t).toFloat()
        val ramp = rampStartGain + (rampTargetGain - rampStartGain) * smooth
        return env * ramp
    }

    private fun applySecondaryStageI16InPlace(
        buffer: ByteBuffer,
        byteOffset: Int,
        byteLength: Int,
        channels: Int,
    ) {
        val sampleCount = byteLength / 2
        if (sampleCount <= 0) return
        val savedOrder = buffer.order()
        buffer.order(ByteOrder.LITTLE_ENDIAN)

        val buf = ensureScratchCapacity(sampleCount)
        var ch = 0
        var frameGain = 1f
        for (i in 0 until sampleCount) {
            if (ch == 0) frameGain = nextEnvelopeMultiplier()
            buf[i] = (buffer.getShort(byteOffset + i * 2).toFloat() / 32768f) * frameGain
            ch = if (channels == 1) 0 else 1 - ch
        }

        for (i in 0 until sampleCount) {
            val limited = CrossfadeMath.softLimit(buf[i])
            val quantized = (limited * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()
            buffer.putShort(byteOffset + i * 2, quantized)
        }
        buffer.order(savedOrder)
    }

    private fun applySecondaryStageF32InPlace(
        buffer: ByteBuffer,
        byteOffset: Int,
        byteLength: Int,
        channels: Int,
    ) {
        val sampleCount = byteLength / 4
        if (sampleCount <= 0) return
        val savedOrder = buffer.order()
        buffer.order(ByteOrder.LITTLE_ENDIAN)

        val buf = ensureScratchCapacity(sampleCount)
        var ch = 0
        var frameGain = 1f
        for (i in 0 until sampleCount) {
            if (ch == 0) frameGain = nextEnvelopeMultiplier()
            buf[i] = buffer.getFloat(byteOffset + i * 4) * frameGain
            ch = if (channels == 1) 0 else 1 - ch
        }

        for (i in 0 until sampleCount) {
            buffer.putFloat(byteOffset + i * 4, CrossfadeMath.softLimit(buf[i]))
        }
        buffer.order(savedOrder)
    }

    companion object {
        fun processPcm16(input: ByteBuffer, output: ByteBuffer, linearGain: Float) {
            val src = input.order(ByteOrder.LITTLE_ENDIAN)
            val dst = output.order(ByteOrder.LITTLE_ENDIAN)
            while (src.remaining() >= 2) {
                val sampleNorm = src.short.toFloat() / 32768f
                val limited = CrossfadeMath.softLimit(sampleNorm * linearGain)
                val quantized = (limited * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()
                dst.putShort(quantized)
            }
        }

        fun processPcmFloat(input: ByteBuffer, output: ByteBuffer, linearGain: Float) {
            val src = input.order(ByteOrder.LITTLE_ENDIAN)
            val dst = output.order(ByteOrder.LITTLE_ENDIAN)
            while (src.remaining() >= 4) {
                val sample = src.float
                dst.putFloat(CrossfadeMath.softLimit(sample * linearGain))
            }
        }
    }
}
