package com.example.playback

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.util.Log
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Attaches Android's hardware/system AudioEffect Equalizer & BassBoost to ExoPlayer's audioSessionId
 * so the ExoPlayer path honors user EQ presets, 10-band curves, and bass boost cleanly.
 */
class SystemEqualizerController {
    private var attachedSessionId: Int = 0
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null

    fun attachToSession(audioSessionId: Int, settings: DspSettings) {
        if (audioSessionId <= 0) return
        if (attachedSessionId == audioSessionId && equalizer != null) {
            applySettings(settings)
            return
        }
        release()
        attachedSessionId = audioSessionId

        runCatching {
            equalizer = Equalizer(0, audioSessionId)
        }.onFailure { err ->
            Log.w(TAG, "System Equalizer unavailable for session $audioSessionId: ${err.message}")
            equalizer = null
        }

        runCatching {
            bassBoost = BassBoost(0, audioSessionId)
        }.onFailure { err ->
            Log.w(TAG, "System BassBoost unavailable for session $audioSessionId: ${err.message}")
            bassBoost = null
        }

        applySettings(settings)
    }

    fun applySettings(settings: DspSettings) {
        val clamped = settings.clamped()

        equalizer?.let { eq ->
            runCatching {
                eq.enabled = clamped.eqEnabled
                if (clamped.eqEnabled) {
                    val bands = eq.numberOfBands.toInt()
                    val levelRange = eq.bandLevelRange
                    val minMb = levelRange[0].toInt()
                    val maxMb = levelRange[1].toInt()

                    for (band in 0 until bands) {
                        val centerHz = eq.getCenterFreq(band.toShort()) / 1000
                        val targetDb = interpolateTenBandGainDb(centerHz, clamped.bandGainsDb)
                        val targetMb = (targetDb * 100f).roundToInt().coerceIn(minMb, maxMb).toShort()
                        eq.setBandLevel(band.toShort(), targetMb)
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed applying system EQ bands: ${err.message}")
            }
        }

        bassBoost?.let { bb ->
            runCatching {
                val active = clamped.eqEnabled && clamped.bassBoostDb > 0.1f
                bb.enabled = active
                if (active && bb.strengthSupported) {
                    // Map 0..12 dB -> 0..1000 per Android BassBoost strength contract
                    val strength = ((clamped.bassBoostDb / 12f) * 1000f)
                        .roundToInt()
                        .coerceIn(0, 1000)
                        .toShort()
                    bb.setStrength(strength)
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed applying system BassBoost: ${err.message}")
            }
        }
    }

    fun release() {
        runCatching { equalizer?.release() }
        runCatching { bassBoost?.release() }
        equalizer = null
        bassBoost = null
        attachedSessionId = 0
    }

    companion object {
        private const val TAG = "SystemEqController"

        /**
         * Maps any system Equalizer center frequency (typically 5 bands: 60Hz..14kHz)
         * onto our 10-band EQ curve via nearest-neighbor weighted lookup.
         */
        fun interpolateTenBandGainDb(centerHz: Int, tenBandsDb: List<Float>): Float {
            if (tenBandsDb.isEmpty()) return 0f
            var bestIdx = 0
            var bestDist = Int.MAX_VALUE
            for (i in EQ_BAND_FREQS_HZ.indices) {
                val dist = abs(EQ_BAND_FREQS_HZ[i] - centerHz)
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = i
                }
            }
            return tenBandsDb.getOrElse(bestIdx) { 0f }
        }
    }
}
