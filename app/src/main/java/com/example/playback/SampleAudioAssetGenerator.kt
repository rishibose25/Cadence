package com.example.playback

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * Generates clean 16-bit 44.1 kHz stereo PCM WAV audio files for bundled `sample:*` tracks
 * so ExoPlayer executes real audio decoding, MediaSession updates, AudioFocus, and
 * Foreground MediaNotification even before a Python backend is running on localhost.
 */
object SampleAudioAssetGenerator {
    private const val SAMPLE_RATE = 44_100
    private const val CHANNELS = 2
    private const val DURATION_SECONDS = 12

    private const val EXPECTED_WAV_BYTES = 44L + (SAMPLE_RATE * DURATION_SECONDS * CHANNELS * 2).toLong()

    @Synchronized
    fun ensureSampleAudioUri(context: Context, trackId: String): Uri {
        val dir = File(context.filesDir, "sample_audio").apply { mkdirs() }
        val safeName = trackId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val file = File(dir, "$safeName.wav")
        if (!file.exists() || file.length() != EXPECTED_WAV_BYTES) {
            val rootHz = chordRootForTrack(trackId)
            val tmpFile = File(dir, "$safeName.wav.tmp")
            writeAmbientChordWav(file = tmpFile, rootHz = rootHz)
            if (file.exists()) {
                file.delete()
            }
            if (!tmpFile.renameTo(file)) {
                tmpFile.copyTo(file, overwrite = true)
                tmpFile.delete()
            }
        }
        return Uri.fromFile(file)
    }

    private fun chordRootForTrack(trackId: String): Double = when (trackId) {
        "sample:t1" -> 220.00 // A3
        "sample:t2" -> 246.94 // B3
        "sample:t3" -> 261.63 // C4
        "sample:t4" -> 293.66 // D4
        "sample:t5" -> 196.00 // G3
        "sample:t6" -> 329.63 // E4
        "sample:t7" -> 233.08 // Bb3
        else -> 174.61 // F3
    }

    private fun writeAmbientChordWav(file: File, rootHz: Double) {
        val totalFrames = SAMPLE_RATE * DURATION_SECONDS
        val dataBytes = totalFrames * CHANNELS * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(CHANNELS.toShort())
            putInt(SAMPLE_RATE)
            putInt(SAMPLE_RATE * CHANNELS * 2)
            putShort((CHANNELS * 2).toShort())
            putShort(16) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()

        val fifthHz = rootHz * 1.4983
        val octaveHz = rootHz * 2.0
        val fadeFrames = SAMPLE_RATE / 4
        val chunkFrames = 4096
        val pcmBuffer = ByteBuffer.allocate(chunkFrames * CHANNELS * 2).order(ByteOrder.LITTLE_ENDIAN)

        FileOutputStream(file).use { out ->
            out.write(header)
            var frame = 0
            while (frame < totalFrames) {
                val count = minOf(chunkFrames, totalFrames - frame)
                pcmBuffer.clear()
                for (i in 0 until count) {
                    val idx = frame + i
                    val t = idx.toDouble() / SAMPLE_RATE
                    val envIn = if (idx < fadeFrames) idx.toDouble() / fadeFrames else 1.0
                    val envOut = if (idx > totalFrames - fadeFrames) {
                        (totalFrames - idx).toDouble() / fadeFrames
                    } else {
                        1.0
                    }
                    val pulse = 0.72 + 0.28 * sin(2.0 * PI * 0.35 * t)
                    val env = envIn * envOut * pulse * 0.18
                    val left = (
                        sin(2.0 * PI * rootHz * t) * 0.55 +
                            sin(2.0 * PI * fifthHz * t) * 0.30 +
                            sin(2.0 * PI * octaveHz * t) * 0.15
                        ) * env
                    val right = (
                        sin(2.0 * PI * (rootHz * 1.002) * t) * 0.55 +
                            sin(2.0 * PI * (fifthHz * 0.998) * t) * 0.30 +
                            sin(2.0 * PI * octaveHz * t) * 0.15
                        ) * env
                    pcmBuffer.putShort((left * Short.MAX_VALUE).toInt().coerceIn(-32767, 32767).toShort())
                    pcmBuffer.putShort((right * Short.MAX_VALUE).toInt().coerceIn(-32767, 32767).toShort())
                }
                out.write(pcmBuffer.array(), 0, count * CHANNELS * 2)
                frame += count
            }
        }
    }
}
