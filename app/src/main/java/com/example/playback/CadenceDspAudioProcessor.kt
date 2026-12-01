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
    private var trackReplayGainDb: Float = 0f

    @Volatile
    private var crossfadeEnvelopeGain: Float = 1f

    fun updateDspSettings(settings: DspSettings) {
        preampDb = settings.preampDb.coerceIn(-12f, 12f)
        loudnessNormEnabled = settings.loudnessNormalizationEnabled
    }

    fun setTrackReplayGainDb(db: Float?) {
        trackReplayGainDb = (db ?: 0f).coerceIn(-18f, 12f)
    }

    fun setCrossfadeEnvelopeGain(gain: Float) {
        crossfadeEnvelopeGain = gain.coerceIn(0f, 1f)
    }

    fun currentCombinedLinearGain(): Float {
        val rg = if (loudnessNormEnabled) trackReplayGainDb else 0f
        val linear = CrossfadeMath.dbToLinear(preampDb + rg) * crossfadeEnvelopeGain
        return linear.coerceIn(0f, 4f)
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val gain = currentCombinedLinearGain()
        if (kotlin.math.abs(gain - 1f) < 0.001f) {
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        val out = replaceOutputBuffer(remaining)
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT -> processPcm16(inputBuffer, out, gain)
            C.ENCODING_PCM_FLOAT -> processPcmFloat(inputBuffer, out, gain)
            else -> out.put(inputBuffer)
        }
        out.flip()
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
