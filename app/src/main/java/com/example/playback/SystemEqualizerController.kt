package com.example.playback

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.util.Log
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Abstraction over Android's hardware/system AudioEffect Equalizer & BassBoost so unit tests
 * can verify band mapping, availability reporting, and anti-double-EQ bypass without a device.
 */
interface SystemEqHardwareEffect {
    val numberOfBands: Int
    val bandLevelRangeMb: Pair<Int, Int>
    var enabled: Boolean
    fun getCenterFreqHz(bandIndex: Int): Int
    fun setBandLevelMb(bandIndex: Int, levelMb: Short)
    fun setBassBoost(enabled: Boolean, strength: Short)
    fun release()
}

interface SystemEqHardwareFactory {
    fun createForSession(audioSessionId: Int): SystemEqHardwareEffect
}

private class AndroidSystemEqHardwareEffect(
    audioSessionId: Int,
) : SystemEqHardwareEffect {
    private val equalizer: Equalizer = Equalizer(0, audioSessionId)
    private val bassBoost: BassBoost? = runCatching { BassBoost(0, audioSessionId) }
        .onFailure { err ->
            runCatching { Log.w("SystemEqController", "System BassBoost unavailable for session $audioSessionId: ${err.message}") }
        }
        .getOrNull()

    override val numberOfBands: Int
        get() = equalizer.numberOfBands.toInt()

    override val bandLevelRangeMb: Pair<Int, Int>
        get() {
            val range = equalizer.bandLevelRange
            return range[0].toInt() to range[1].toInt()
        }

    override var enabled: Boolean
        get() = equalizer.enabled
        set(value) {
            equalizer.enabled = value
        }

    override fun getCenterFreqHz(bandIndex: Int): Int =
        equalizer.getCenterFreq(bandIndex.toShort()) / 1000

    override fun setBandLevelMb(bandIndex: Int, levelMb: Short) {
        equalizer.setBandLevel(bandIndex.toShort(), levelMb)
    }

    override fun setBassBoost(enabled: Boolean, strength: Short) {
        val bb = bassBoost ?: return
        runCatching {
            bb.enabled = enabled
            if (enabled && bb.strengthSupported) {
                bb.setStrength(strength)
            }
        }.onFailure { err ->
            runCatching { Log.w("SystemEqController", "Failed applying system BassBoost: ${err.message}") }
        }
    }

    override fun release() {
        runCatching { equalizer.release() }
        runCatching { bassBoost?.release() }
    }
}

private object DefaultAndroidSystemEqHardwareFactory : SystemEqHardwareFactory {
    override fun createForSession(audioSessionId: Int): SystemEqHardwareEffect =
        AndroidSystemEqHardwareEffect(audioSessionId)
}

/**
 * Attaches Android's hardware/system AudioEffect Equalizer & BassBoost to ExoPlayer's audioSessionId
 * so the ExoPlayer path honors user EQ presets, 10-band curves, and bass boost cleanly.
 */
data class SystemEqStatus(
    val isAvailable: Boolean = false,
    val isEnabled: Boolean = false,
    val presetApplied: EqPreset = EqPreset.FLAT,
    val supportedBandsCount: Int = 0,
    val unsupportedBandsCount: Int = 0,
    val unsupportedReason: String? = null,
) {
    fun summaryLabel(): String = when {
        !isAvailable -> unsupportedReason ?: "System EQ Unavailable"
        !isEnabled -> "System EQ Bypassed (${presetApplied.label})"
        else -> "System EQ Active (${presetApplied.label} · $supportedBandsCount/10 hardware bands)"
    }
}

class SystemEqualizerController(
    private val hardwareFactory: SystemEqHardwareFactory = DefaultAndroidSystemEqHardwareFactory,
) {
    private var attachedSessionId: Int = 0
    private var effect: SystemEqHardwareEffect? = null

    var currentStatus: SystemEqStatus = SystemEqStatus()
        private set

    fun attachToSession(audioSessionId: Int, settings: DspSettings) {
        if (audioSessionId <= 0) {
            release()
            currentStatus = SystemEqStatus(
                isAvailable = false,
                isEnabled = false,
                unsupportedReason = "System EQ Unavailable (invalid audio session)",
            )
            return
        }
        if (attachedSessionId == audioSessionId && effect != null) {
            applySettings(settings)
            return
        }
        release()
        attachedSessionId = audioSessionId

        runCatching {
            effect = hardwareFactory.createForSession(audioSessionId)
        }.onFailure { err ->
            runCatching { Log.w(TAG, "System Equalizer unavailable for session $audioSessionId: ${err.message}") }
            effect = null
        }

        applySettings(settings)
    }

    fun applySettings(settings: DspSettings) {
        val clamped = settings.clamped()
        val eq = effect
        if (eq == null) {
            currentStatus = SystemEqStatus(
                isAvailable = false,
                isEnabled = false,
                presetApplied = clamped.eqPreset,
                unsupportedReason = "System EQ Unavailable on this device",
            )
            return
        }

        var supportedBands = 0
        runCatching {
            eq.enabled = clamped.eqEnabled
            supportedBands = eq.numberOfBands
            if (clamped.eqEnabled) {
                val (minMb, maxMb) = eq.bandLevelRangeMb
                for (band in 0 until supportedBands) {
                    val centerHz = eq.getCenterFreqHz(band)
                    val targetDb = interpolateTenBandGainDb(centerHz, clamped.bandGainsDb)
                    val targetMb = (targetDb * 100f).roundToInt().coerceIn(minMb, maxMb).toShort()
                    eq.setBandLevelMb(band, targetMb)
                }
            }
            val bassActive = clamped.eqEnabled && clamped.bassBoostDb > 0.1f
            val strength = if (bassActive) {
                // Map 0..12 dB -> 0..1000 per Android BassBoost strength contract
                ((clamped.bassBoostDb / 12f) * 1000f)
                    .roundToInt()
                    .coerceIn(0, 1000)
                    .toShort()
            } else {
                0
            }
            eq.setBassBoost(enabled = bassActive, strength = strength)

            currentStatus = SystemEqStatus(
                isAvailable = true,
                isEnabled = clamped.eqEnabled,
                presetApplied = clamped.eqPreset,
                supportedBandsCount = supportedBands,
                unsupportedBandsCount = (10 - supportedBands).coerceAtLeast(0),
            )
        }.onFailure { err ->
            runCatching { Log.w(TAG, "Failed applying system EQ bands: ${err.message}") }
            currentStatus = SystemEqStatus(
                isAvailable = false,
                isEnabled = false,
                presetApplied = clamped.eqPreset,
                unsupportedReason = "System EQ error: ${err.message}",
            )
        }
    }

    fun suspendForExternalDsp(preset: EqPreset) {
        effect?.let { eq ->
            runCatching {
                eq.enabled = false
                eq.setBassBoost(enabled = false, strength = 0)
            }
        }
        currentStatus = currentStatus.copy(
            isEnabled = false,
            presetApplied = preset,
        )
    }

    fun release() {
        runCatching { effect?.release() }
        effect = null
        attachedSessionId = 0
        currentStatus = SystemEqStatus()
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
