package com.example.playback

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.util.Log
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Snapshot of the Android/system AudioEffect Equalizer state so the UI can accurately
 * report whether hardware EQ is active, how many bands are mapped, or why it is unavailable.
 */
data class SystemEqStatus(
    val isAvailable: Boolean = false,
    val isEnabled: Boolean = false,
    val presetApplied: EqPreset = EqPreset.FLAT,
    val supportedBandsCount: Int = 0,
    val centerFrequenciesHz: List<Int> = emptyList(),
    val appliedBandLevelsMb: List<Short> = emptyList(),
    val unsupportedBandsCount: Int = 0,
    val unsupportedReason: String? = null,
) {
    fun summaryLabel(): String = when {
        !isAvailable -> unsupportedReason ?: "System EQ unavailable"
        !isEnabled -> "System EQ disabled"
        supportedBandsCount <= 0 -> "System EQ unavailable (0 bands supported)"
        supportedBandsCount < EQ_BAND_FREQS_HZ.size ->
            "System EQ Active (${presetApplied.label} · $supportedBandsCount/${EQ_BAND_FREQS_HZ.size} hardware bands)"
        else -> "System EQ Active (${presetApplied.label} · $supportedBandsCount bands)"
    }
}

/**
 * Lightweight abstraction over Android's AudioEffect Equalizer/BassBoost so playback
 * routing and hardware capability reporting can be verified in JVM unit tests without
 * relying on device audio HALs.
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
    private val bassBoost: BassBoost? = runCatching {
        BassBoost(0, audioSessionId)
    }.onFailure { err ->
        Log.w("SystemEqController", "System BassBoost unavailable for session $audioSessionId: ${err.message}")
    }.getOrNull()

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
            Log.w("SystemEqController", "Failed applying system BassBoost: ${err.message}")
        }
    }

    override fun release() {
        runCatching { equalizer.release() }
        runCatching { bassBoost?.release() }
    }
}

object AndroidSystemEqHardwareFactory : SystemEqHardwareFactory {
    override fun createForSession(audioSessionId: Int): SystemEqHardwareEffect =
        AndroidSystemEqHardwareEffect(audioSessionId)
}

/**
 * Attaches Android's hardware/system AudioEffect Equalizer & BassBoost to ExoPlayer's audioSessionId
 * so the ExoPlayer path honors user EQ presets, 10-band curves, and bass boost cleanly.
 *
 * Accurately detects and reports whether the hardware/session supports the effect and bands,
 * rather than falsely claiming effects are active. Avoids applying EQ twice by isolating
 * system EQ to the ExoPlayer audioSessionId while the Rust path uses its own biquad EQ.
 */
class SystemEqualizerController(
    private val hardwareFactory: SystemEqHardwareFactory = AndroidSystemEqHardwareFactory,
) {
    private var attachedSessionId: Int = 0
    private var hardwareEffect: SystemEqHardwareEffect? = null

    var currentStatus: SystemEqStatus = SystemEqStatus()
        private set

    fun attachToSession(audioSessionId: Int, settings: DspSettings) {
        if (audioSessionId <= 0) {
            currentStatus = SystemEqStatus(
                isAvailable = false,
                isEnabled = false,
                presetApplied = settings.eqPreset,
                unsupportedReason = "Invalid audio session ($audioSessionId)",
            )
            return
        }
        if (attachedSessionId == audioSessionId && hardwareEffect != null) {
            applySettings(settings)
            return
        }
        release()
        attachedSessionId = audioSessionId

        val created = runCatching {
            hardwareFactory.createForSession(audioSessionId)
        }
        hardwareEffect = created.getOrNull()

        if (hardwareEffect == null) {
            val errMsg = created.exceptionOrNull()?.message
            runCatching {
                Log.w(TAG, "System Equalizer unavailable for session $audioSessionId: $errMsg")
            }
            currentStatus = SystemEqStatus(
                isAvailable = false,
                isEnabled = false,
                presetApplied = settings.eqPreset,
                unsupportedReason = errMsg ?: "Device does not support hardware Equalizer effect",
            )
        } else {
            applySettings(settings)
        }
    }

    fun applySettings(settings: DspSettings) {
        val clamped = settings.clamped()
        val effect = hardwareEffect
        if (effect == null) {
            currentStatus = SystemEqStatus(
                isAvailable = false,
                isEnabled = false,
                presetApplied = clamped.eqPreset,
                unsupportedReason = "System Equalizer is not attached or supported on this device",
            )
            return
        }

        runCatching {
            val bands = effect.numberOfBands
            if (bands <= 0) {
                effect.enabled = false
                effect.setBassBoost(enabled = false, strength = 0)
                currentStatus = SystemEqStatus(
                    isAvailable = false,
                    isEnabled = false,
                    presetApplied = clamped.eqPreset,
                    supportedBandsCount = 0,
                    unsupportedBandsCount = EQ_BAND_FREQS_HZ.size,
                    unsupportedReason = "Device Equalizer reports 0 hardware bands",
                )
                return
            }

            effect.enabled = clamped.eqEnabled
            val (minMb, maxMb) = effect.bandLevelRangeMb
            val appliedLevels = mutableListOf<Short>()
            val centerFreqs = mutableListOf<Int>()

            if (clamped.eqEnabled) {
                for (band in 0 until bands) {
                    val centerHz = effect.getCenterFreqHz(band)
                    centerFreqs.add(centerHz)
                    val targetDb = interpolateTenBandGainDb(centerHz, clamped.bandGainsDb)
                    val targetMb = (targetDb * 100f).roundToInt().coerceIn(minMb, maxMb).toShort()
                    effect.setBandLevelMb(band, targetMb)
                    appliedLevels.add(targetMb)
                }
            } else {
                for (band in 0 until bands) {
                    centerFreqs.add(effect.getCenterFreqHz(band))
                    effect.setBandLevelMb(band, 0)
                    appliedLevels.add(0)
                }
            }

            val bassActive = clamped.eqEnabled && clamped.bassBoostDb > 0.1f
            val strength = ((clamped.bassBoostDb / 12f) * 1000f)
                .roundToInt()
                .coerceIn(0, 1000)
                .toShort()
            effect.setBassBoost(enabled = bassActive, strength = strength)

            currentStatus = SystemEqStatus(
                isAvailable = true,
                isEnabled = clamped.eqEnabled,
                presetApplied = clamped.eqPreset,
                supportedBandsCount = bands,
                centerFrequenciesHz = centerFreqs,
                appliedBandLevelsMb = appliedLevels,
                unsupportedBandsCount = (EQ_BAND_FREQS_HZ.size - bands).coerceAtLeast(0),
            )
        }.onFailure { err ->
            runCatching {
                Log.w(TAG, "Failed applying system EQ bands: ${err.message}")
            }
            currentStatus = SystemEqStatus(
                isAvailable = false,
                isEnabled = false,
                presetApplied = clamped.eqPreset,
                unsupportedReason = "Failed to apply EQ bands: ${err.message}",
            )
        }
    }

    /**
     * Explicitly bypasses system EQ without releasing the session handle so when Rust/Oboe
     * owns the active audio path, EQ is never applied twice.
     */
    fun suspendForExternalDsp(preset: EqPreset) {
        val effect = hardwareEffect ?: return
        runCatching {
            effect.enabled = false
            effect.setBassBoost(enabled = false, strength = 0)
        }
        currentStatus = currentStatus.copy(
            isEnabled = false,
            presetApplied = preset,
        )
    }

    fun release() {
        runCatching { hardwareEffect?.release() }
        hardwareEffect = null
        attachedSessionId = 0
        currentStatus = SystemEqStatus()
    }

    companion object {
        private const val TAG = "SystemEqController"

        /**
         * Maps any system Equalizer center frequency (typically 5 bands: 60Hz..14kHz)
         * onto our 10-band EQ curve via nearest-neighbor frequency lookup.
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
