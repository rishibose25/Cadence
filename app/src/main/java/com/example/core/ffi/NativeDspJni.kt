package com.example.core.ffi

import java.nio.ByteBuffer

/**
 * Common direct-ByteBuffer DSP backend contract used by `CadenceDspAudioProcessor`.
 *
 * Implementations MUST perform ZERO per-buffer heap allocations inside
 * `processF32DirectInPlace`, `processI16DirectInPlace`, and `flush`.
 */
interface DspDirectBackend {
    val backendName: String

    fun reconfigure(sampleRateHz: Int, channels: Int): Boolean

    fun updateParams(
        effectsEnabled: Boolean,
        eqEnabled: Boolean,
        preampDb: Float,
        bassBoostDb: Float,
        autoHeadroomEnabled: Boolean,
        limiterEnabled: Boolean,
        limiterCeilingDb: Float,
        crossfadeMs: Float,
        bandGainsDb: FloatArray,
    )

    fun updateEffects(
        stereoWidth: Float,
        balance: Float,
        spatial8dEnabled: Boolean,
        spatial8dPeriodSec: Float,
        spatial8dDepth: Float,
        spatial8dDirectionCcw: Boolean,
        reverbModeOrdinal: Int,
        reverbMix: Float,
        reverbRoomSize: Float,
        reverbDamping: Float,
        delayEnabled: Boolean,
        delayTimeMs: Float,
        delayFeedback: Float,
        delayMix: Float,
        delayPingPong: Boolean,
        voiceClarityEnabled: Boolean,
        voiceClarityAmount: Float,
        crossfeedEnabled: Boolean,
        crossfeedAmount: Float,
        loudnessEnhancerEnabled: Boolean,
        loudnessEnhancerDb: Float,
    ) {}

    fun flush()

    fun requestFlush()

    fun isProcessingActive(): Boolean

    fun currentAutoHeadroomDb(): Double

    /** Processes interleaved 32-bit float PCM in-place inside a direct ByteBuffer. */
    fun processF32DirectInPlace(buffer: ByteBuffer, byteOffset: Int, byteLength: Int): Int

    /** Processes interleaved signed 16-bit PCM in-place inside a direct ByteBuffer. */
    fun processI16DirectInPlace(buffer: ByteBuffer, byteOffset: Int, byteLength: Int): Int

    fun release()
}

/**
 * Thin JNI direct-ByteBuffer bindings into `libcadence_core.so` (`cadence_dsp::DspPipeline`).
 *
 * Audio hot-path calls pass ExoPlayer's reusable direct `ByteBuffer` pointer directly into
 * Rust without copying or allocating per audio buffer.
 */
object NativeDspJni {
    @Volatile
    private var loadAttempted: Boolean = false

    @Volatile
    private var nativeLoaded: Boolean = false

    fun isNativeLoaded(): Boolean {
        if (loadAttempted) return nativeLoaded
        synchronized(this) {
            if (!loadAttempted) {
                loadAttempted = true
                nativeLoaded = try {
                    System.loadLibrary("cadence_core")
                    true
                } catch (_: UnsatisfiedLinkError) {
                    false
                } catch (_: SecurityException) {
                    false
                }
            }
            return nativeLoaded
        }
    }

    @JvmStatic
    external fun nativeCreate(sampleRateHz: Int, channels: Int): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    external fun nativeReconfigure(handle: Long, sampleRateHz: Int, channels: Int): Boolean

    @JvmStatic
    external fun nativeFlush(handle: Long)

    @JvmStatic
    external fun nativeRequestFlush(handle: Long)

    @JvmStatic
    external fun nativeUpdateParams(
        handle: Long,
        effectsEnabled: Boolean,
        eqEnabled: Boolean,
        preampDb: Float,
        bassBoostDb: Float,
        autoHeadroomEnabled: Boolean,
        limiterEnabled: Boolean,
        limiterCeilingDb: Float,
        crossfadeMs: Float,
        g0: Float,
        g1: Float,
        g2: Float,
        g3: Float,
        g4: Float,
        g5: Float,
        g6: Float,
        g7: Float,
        g8: Float,
        g9: Float,
    )

    @JvmStatic
    external fun nativeUpdateEffects(
        handle: Long,
        stereoWidth: Float,
        balance: Float,
        spatial8dEnabled: Boolean,
        spatial8dPeriodSec: Float,
        spatial8dDepth: Float,
        spatial8dDirectionCcw: Boolean,
        reverbModeOrdinal: Int,
        reverbMix: Float,
        reverbRoomSize: Float,
        reverbDamping: Float,
        delayEnabled: Boolean,
        delayTimeMs: Float,
        delayFeedback: Float,
        delayMix: Float,
        delayPingPong: Boolean,
        voiceClarityEnabled: Boolean,
        voiceClarityAmount: Float,
        crossfeedEnabled: Boolean,
        crossfeedAmount: Float,
        loudnessEnhancerEnabled: Boolean,
        loudnessEnhancerDb: Float,
    )

    @JvmStatic
    external fun nativeIsProcessingActive(handle: Long): Boolean

    @JvmStatic
    external fun nativeAutoHeadroomDb(handle: Long): Double

    @JvmStatic
    external fun nativeProcessF32Direct(
        handle: Long,
        directBuffer: ByteBuffer,
        byteOffset: Int,
        byteLength: Int,
    ): Int

    @JvmStatic
    external fun nativeProcessI16Direct(
        handle: Long,
        directBuffer: ByteBuffer,
        byteOffset: Int,
        byteLength: Int,
    ): Int
}

/**
 * Rust JNI `cadence_dsp` backend for ExoPlayer's `CadenceDspAudioProcessor`.
 */
class JniRustDspBackend private constructor(
    initialHandle: Long,
) : DspDirectBackend {
    @Volatile
    private var handle: Long = initialHandle

    override val backendName: String = "Rust DSP (JNI)"

    override fun reconfigure(sampleRateHz: Int, channels: Int): Boolean {
        val h = handle
        if (h == 0L) return false
        return NativeDspJni.nativeReconfigure(h, sampleRateHz, channels)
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
        val h = handle
        if (h == 0L) return
        NativeDspJni.nativeUpdateParams(
            handle = h,
            effectsEnabled = effectsEnabled,
            eqEnabled = eqEnabled,
            preampDb = preampDb,
            bassBoostDb = bassBoostDb,
            autoHeadroomEnabled = autoHeadroomEnabled,
            limiterEnabled = limiterEnabled,
            limiterCeilingDb = limiterCeilingDb,
            crossfadeMs = crossfadeMs,
            g0 = bandGainsDb.getOrElse(0) { 0f },
            g1 = bandGainsDb.getOrElse(1) { 0f },
            g2 = bandGainsDb.getOrElse(2) { 0f },
            g3 = bandGainsDb.getOrElse(3) { 0f },
            g4 = bandGainsDb.getOrElse(4) { 0f },
            g5 = bandGainsDb.getOrElse(5) { 0f },
            g6 = bandGainsDb.getOrElse(6) { 0f },
            g7 = bandGainsDb.getOrElse(7) { 0f },
            g8 = bandGainsDb.getOrElse(8) { 0f },
            g9 = bandGainsDb.getOrElse(9) { 0f },
        )
    }

    override fun updateEffects(
        stereoWidth: Float,
        balance: Float,
        spatial8dEnabled: Boolean,
        spatial8dPeriodSec: Float,
        spatial8dDepth: Float,
        spatial8dDirectionCcw: Boolean,
        reverbModeOrdinal: Int,
        reverbMix: Float,
        reverbRoomSize: Float,
        reverbDamping: Float,
        delayEnabled: Boolean,
        delayTimeMs: Float,
        delayFeedback: Float,
        delayMix: Float,
        delayPingPong: Boolean,
        voiceClarityEnabled: Boolean,
        voiceClarityAmount: Float,
        crossfeedEnabled: Boolean,
        crossfeedAmount: Float,
        loudnessEnhancerEnabled: Boolean,
        loudnessEnhancerDb: Float,
    ) {
        val h = handle
        if (h == 0L) return
        NativeDspJni.nativeUpdateEffects(
            handle = h,
            stereoWidth = stereoWidth,
            balance = balance,
            spatial8dEnabled = spatial8dEnabled,
            spatial8dPeriodSec = spatial8dPeriodSec,
            spatial8dDepth = spatial8dDepth,
            spatial8dDirectionCcw = spatial8dDirectionCcw,
            reverbModeOrdinal = reverbModeOrdinal,
            reverbMix = reverbMix,
            reverbRoomSize = reverbRoomSize,
            reverbDamping = reverbDamping,
            delayEnabled = delayEnabled,
            delayTimeMs = delayTimeMs,
            delayFeedback = delayFeedback,
            delayMix = delayMix,
            delayPingPong = delayPingPong,
            voiceClarityEnabled = voiceClarityEnabled,
            voiceClarityAmount = voiceClarityAmount,
            crossfeedEnabled = crossfeedEnabled,
            crossfeedAmount = crossfeedAmount,
            loudnessEnhancerEnabled = loudnessEnhancerEnabled,
            loudnessEnhancerDb = loudnessEnhancerDb,
        )
    }

    override fun flush() {
        val h = handle
        if (h != 0L) NativeDspJni.nativeFlush(h)
    }

    override fun requestFlush() {
        val h = handle
        if (h != 0L) NativeDspJni.nativeRequestFlush(h)
    }

    override fun isProcessingActive(): Boolean {
        val h = handle
        return h != 0L && NativeDspJni.nativeIsProcessingActive(h)
    }

    override fun currentAutoHeadroomDb(): Double {
        val h = handle
        return if (h == 0L) 0.0 else NativeDspJni.nativeAutoHeadroomDb(h)
    }

    override fun processF32DirectInPlace(
        buffer: ByteBuffer,
        byteOffset: Int,
        byteLength: Int,
    ): Int {
        val h = handle
        if (h == 0L || !buffer.isDirect) return 0
        return NativeDspJni.nativeProcessF32Direct(h, buffer, byteOffset, byteLength)
    }

    override fun processI16DirectInPlace(
        buffer: ByteBuffer,
        byteOffset: Int,
        byteLength: Int,
    ): Int {
        val h = handle
        if (h == 0L || !buffer.isDirect) return 0
        return NativeDspJni.nativeProcessI16Direct(h, buffer, byteOffset, byteLength)
    }

    override fun release() {
        synchronized(this) {
            val h = handle
            if (h != 0L) {
                handle = 0L
                NativeDspJni.nativeDestroy(h)
            }
        }
    }

    companion object {
        fun tryCreate(sampleRateHz: Int = 48_000, channels: Int = 2): JniRustDspBackend? {
            if (!NativeDspJni.isNativeLoaded()) return null
            return runCatching {
                val h = NativeDspJni.nativeCreate(sampleRateHz, channels)
                if (h != 0L) JniRustDspBackend(h) else null
            }.getOrNull()
        }
    }
}
