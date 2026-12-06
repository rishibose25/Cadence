package com.example.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Real-time ExoPlayer-path PCM processor applying:
 * - Preamp gain (-12..+12 dB)
 * - Loudness normalization target offset when enabled
 * - Crossfade envelope multiplier (0f..1f)
 * - Soft-clipping protection
 */
@OptIn(UnstableApi::class)
class CadenceDspAudioProcessor : BaseAudioProcessor() {

    @Volatile
    private var preampDb: Float = 0f

    @Volatile
    private var loudnessNormEnabled: Boolean = true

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

    private val spatial8d = Spatial8dProcessor()
    private var scratchFloatBuffer: FloatArray = FloatArray(0)

    private var lastAppliedGain: Float = 1f
    private var ditherState: Long = 0x5DEECE66DL

    fun setAudioEffectsBypassed(bypassed: Boolean) {
        if (effectsBypassed != bypassed) {
            effectsBypassed = bypassed
            if (bypassed) {
                spatial8d.reset()
            }
        }
    }

    fun updateDspSettings(settings: DspSettings) {
        val clamped = settings.clamped()
        val prev = currentCombinedLinearGain()
        preampDb = clamped.preampDb
        loudnessNormEnabled = clamped.loudnessNormalizationEnabled
        val spatialConfig = Spatial8dConfig(
            enabled = clamped.spatial8dEnabled && !clamped.bitPerfectUsbRequested,
            intensity = clamped.spatial8dIntensity,
            speedHz = clamped.spatial8dSpeedHz,
        )
        spatial8d.updateConfig(spatialConfig)
        val next = currentCombinedLinearGain()
        if (kotlin.math.abs(next - prev) > 0.01f) {
            triggerGainTransition(prev, next, durationMs = 8)
        }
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

    private fun triggerGainTransition(fromGain: Float, toGain: Float, durationMs: Int = 8) {
        val clampedMs = durationMs.coerceIn(5, 30)
        val rate = inputAudioFormat.sampleRate.takeIf { it > 0 } ?: 48_000
        rampStartGain = fromGain
        rampTargetGain = toGain
        rampTotalFrames = ((rate * clampedMs) / 1000).coerceAtLeast(32)
        rampElapsedFrames = 0
    }

    fun currentCombinedLinearGain(): Float {
        if (effectsBypassed) return 1f
        val rg = if (loudnessNormEnabled) trackLoudnessAdjustmentDb else 0f
        val linear = CrossfadeMath.dbToLinear(preampDb + rg) * crossfadeEnvelopeGain
        return linear.coerceIn(0f, 4f)
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        if (inputAudioFormat.sampleRate > 0) {
            spatial8d.setSampleRate(inputAudioFormat.sampleRate)
        }
        return inputAudioFormat
    }

    override fun onFlush() {
        spatial8d.reset()
        triggerAntiClickRamp(durationMs = 8)
    }

    override fun onReset() {
        spatial8d.reset()
        scratchFloatBuffer = FloatArray(0)
        super.onReset()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val spatialActive = spatial8d.isActive && !effectsBypassed
        val targetGain = currentCombinedLinearGain()
        val isRamping = rampElapsedFrames < rampTotalFrames && rampTotalFrames > 0
        if (!isRamping && kotlin.math.abs(targetGain - lastAppliedGain) > 0.02f) {
            triggerGainTransition(lastAppliedGain, targetGain, durationMs = 8)
        }

        val activeRamp = rampElapsedFrames < rampTotalFrames && rampTotalFrames > 0
        if (!spatialActive && !activeRamp && kotlin.math.abs(targetGain - 1f) < 0.001f) {
            lastAppliedGain = targetGain
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        val out = replaceOutputBuffer(remaining)
        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT -> processPcm16WithRamp(inputBuffer, out, targetGain, channels, spatialActive)
            C.ENCODING_PCM_FLOAT -> processPcmFloatWithRamp(inputBuffer, out, targetGain, channels, spatialActive)
            else -> out.put(inputBuffer)
        }
        lastAppliedGain = targetGain
        out.flip()
    }

    private fun ensureScratchCapacity(sampleCount: Int): FloatArray {
        if (scratchFloatBuffer.size < sampleCount) {
            scratchFloatBuffer = FloatArray(sampleCount)
        }
        return scratchFloatBuffer
    }

    private fun nextSampleMultiplier(steadyGain: Float): Float {
        if (rampElapsedFrames >= rampTotalFrames || rampTotalFrames <= 0) {
            return steadyGain
        }
        rampElapsedFrames += 1
        val t = rampElapsedFrames.toFloat() / rampTotalFrames.toFloat()
        val smooth = 0.5f - 0.5f * kotlin.math.cos(kotlin.math.PI * t).toFloat()
        return if (rampTargetGain == 1f && rampStartGain == 0f) {
            steadyGain * smooth
        } else {
            rampStartGain + (rampTargetGain - rampStartGain) * smooth
        }
    }

    private fun nextTpdf16(): Float {
        ditherState = ditherState xor (ditherState shl 13)
        ditherState = ditherState xor (ditherState ushr 7)
        ditherState = ditherState xor (ditherState shl 17)
        val u1 = ((ditherState ushr 40) and 0xFFFFFFL).toFloat() / 16_777_216f
        ditherState = ditherState xor (ditherState shl 13)
        val u2 = ((ditherState ushr 40) and 0xFFFFFFL).toFloat() / 16_777_216f
        return (u1 - u2) / 32_768f
    }

    private fun processPcm16WithRamp(
        input: ByteBuffer,
        output: ByteBuffer,
        steadyGain: Float,
        channels: Int,
        spatialActive: Boolean,
    ) {
        val src = input.order(ByteOrder.LITTLE_ENDIAN)
        val dst = output.order(ByteOrder.LITTLE_ENDIAN)
        val sampleCount = src.remaining() / 2
        if (sampleCount <= 0) return

        val buf = ensureScratchCapacity(sampleCount)
        var ch = 0
        var frameGain = nextSampleMultiplier(steadyGain)
        for (i in 0 until sampleCount) {
            if (ch == 0) {
                frameGain = nextSampleMultiplier(steadyGain)
            }
            buf[i] = (src.short.toFloat() / 32768f) * frameGain
            ch = (ch + 1) % channels
        }

        if (spatialActive) {
            when (channels) {
                1 -> spatial8d.processMono(buf, sampleCount)
                2 -> spatial8d.processInterleavedStereo(buf, sampleCount)
            }
        }

        for (i in 0 until sampleCount) {
            val limited = CrossfadeMath.softLimit(buf[i]) + nextTpdf16()
            val quantized = (limited * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()
            dst.putShort(quantized)
        }
    }

    private fun processPcmFloatWithRamp(
        input: ByteBuffer,
        output: ByteBuffer,
        steadyGain: Float,
        channels: Int,
        spatialActive: Boolean,
    ) {
        val src = input.order(ByteOrder.LITTLE_ENDIAN)
        val dst = output.order(ByteOrder.LITTLE_ENDIAN)
        val sampleCount = src.remaining() / 4
        if (sampleCount <= 0) return

        val buf = ensureScratchCapacity(sampleCount)
        var ch = 0
        var frameGain = nextSampleMultiplier(steadyGain)
        for (i in 0 until sampleCount) {
            if (ch == 0) {
                frameGain = nextSampleMultiplier(steadyGain)
            }
            buf[i] = src.float * frameGain
            ch = (ch + 1) % channels
        }

        if (spatialActive) {
            when (channels) {
                1 -> spatial8d.processMono(buf, sampleCount)
                2 -> spatial8d.processInterleavedStereo(buf, sampleCount)
            }
        }

        for (i in 0 until sampleCount) {
            dst.putFloat(CrossfadeMath.softLimit(buf[i]))
        }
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
