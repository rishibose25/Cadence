package com.example.playback

import com.example.core.ffi.DspDirectBackend
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM zero-allocation parity implementation of `cadence_dsp::DspPipeline`
 * (f64 RBJ 10-band EQ + frequency-grid auto-headroom + stereo-linked brickwall peak
 * limiter + 5–20 ms raised-cosine bypass crossfading).
 *
 * Used automatically by `CadenceDspAudioProcessor` when `libcadence_core.so` is not yet
 * bundled (e.g., JVM Robolectric tests and debug previews before `cargo-ndk` build),
 * ensuring identical DSP behavior and zero per-buffer heap allocations on all tracks.
 */
class JvmParityDspBackend(
    initialSampleRateHz: Int = 48_000,
    initialChannels: Int = 2,
) : DspDirectBackend {

    override val backendName: String = "Cadence DSP (JVM fallback)"

    private data class Snapshot(
        val effectsEnabled: Boolean = false,
        val eqEnabled: Boolean = false,
        val preampDb: Float = 0f,
        val bassBoostDb: Float = 0f,
        val autoHeadroomEnabled: Boolean = true,
        val limiterEnabled: Boolean = true,
        val limiterCeilingDb: Float = -0.3f,
        val crossfadeMs: Float = 12f,
        val gains: FloatArray = FloatArray(BAND_COUNT),
    )

    private data class EffectsSnapshot(
        val stereoWidth: Float = 1.0f,
        val balance: Float = 0.0f,
        val spatial8dEnabled: Boolean = false,
        val spatial8dPeriodSec: Float = 14.0f,
        val spatial8dDepth: Float = 0.45f,
        val spatial8dDirectionCcw: Boolean = false,
        val reverbModeOrdinal: Int = 0,
        val reverbMix: Float = 0.22f,
        val reverbRoomSize: Float = 0.55f,
        val reverbDamping: Float = 0.45f,
        val delayEnabled: Boolean = false,
        val delayTimeMs: Float = 240f,
        val delayFeedback: Float = 0.30f,
        val delayMix: Float = 0.20f,
        val delayPingPong: Boolean = true,
        val voiceClarityEnabled: Boolean = false,
        val voiceClarityAmount: Float = 0.60f,
        val crossfeedEnabled: Boolean = false,
        val crossfeedAmount: Float = 0.45f,
        val loudnessEnhancerEnabled: Boolean = false,
        val loudnessEnhancerDb: Float = 4.0f,
    )

    private var sampleRateHz: Int = initialSampleRateHz.coerceIn(8_000, 384_000)
    private var channels: Int = initialChannels.coerceIn(1, 2)

    private val pendingSnapshot = AtomicReference<Snapshot?>(null)
    private val pendingEffects = AtomicReference<EffectsSnapshot?>(null)
    private val pendingFlush = AtomicBoolean(false)
    private var activeSnapshot = Snapshot()
    private val b3Chain = JvmB3EffectsChain(sampleRateHz)

    // Pre-allocated flat arrays for 10 EQ biquads + 1 dedicated 85 Hz bass-boost low-shelf (slot 10).
    private val curB0 = DoubleArray(TOTAL_BIQUADS) { 1.0 }
    private val curB1 = DoubleArray(TOTAL_BIQUADS)
    private val curB2 = DoubleArray(TOTAL_BIQUADS)
    private val curA1 = DoubleArray(TOTAL_BIQUADS)
    private val curA2 = DoubleArray(TOTAL_BIQUADS)

    private val tgtB0 = DoubleArray(TOTAL_BIQUADS) { 1.0 }
    private val tgtB1 = DoubleArray(TOTAL_BIQUADS)
    private val tgtB2 = DoubleArray(TOTAL_BIQUADS)
    private val tgtA1 = DoubleArray(TOTAL_BIQUADS)
    private val tgtA2 = DoubleArray(TOTAL_BIQUADS)

    private val stepB0 = DoubleArray(TOTAL_BIQUADS)
    private val stepB1 = DoubleArray(TOTAL_BIQUADS)
    private val stepB2 = DoubleArray(TOTAL_BIQUADS)
    private val stepA1 = DoubleArray(TOTAL_BIQUADS)
    private val stepA2 = DoubleArray(TOTAL_BIQUADS)
    private val bandRemSteps = IntArray(TOTAL_BIQUADS)

    private val z1L = DoubleArray(TOTAL_BIQUADS)
    private val z2L = DoubleArray(TOTAL_BIQUADS)
    private val z1R = DoubleArray(TOTAL_BIQUADS)
    private val z2R = DoubleArray(TOTAL_BIQUADS)

    // Pre-allocated scratch for design_eq_coeffs (zero allocation on apply).
    private val tmpB0 = DoubleArray(TOTAL_BIQUADS) { 1.0 }
    private val tmpB1 = DoubleArray(TOTAL_BIQUADS)
    private val tmpB2 = DoubleArray(TOTAL_BIQUADS)
    private val tmpA1 = DoubleArray(TOTAL_BIQUADS)
    private val tmpA2 = DoubleArray(TOTAL_BIQUADS)

    // Preamp + auto-headroom gain smoother.
    private var preampCur: Double = 1.0
    private var preampTgt: Double = 1.0
    private var preampStep: Double = 0.0
    private var preampRemSteps: Int = 0
    @Volatile
    private var autoHeadroomDb: Double = 0.0

    // Stereo-linked zero-overshoot peak limiter.
    private var limiterEnabled: Boolean = true
    private var limiterCeilingLinear: Double = dbToLinear(-0.3)
    private var limiterReleaseCoeff: Double = computeReleaseCoeff(initialSampleRateHz, 60.0)
    private var limiterGainEnv: Double = 1.0

    // Raised-cosine 5–20 ms bypass crossfader.
    private var cfPos: Double = 0.0
    private var cfStart: Double = 0.0
    private var cfTarget: Double = 0.0
    private var cfElapsed: Int = 0
    private var cfTotal: Int = 0

    override fun reconfigure(sampleRateHz: Int, channels: Int): Boolean {
        if (sampleRateHz !in 8_000..384_000 || channels !in 1..2) return false
        syncPendingSnapshot()
        this.sampleRateHz = sampleRateHz
        this.channels = channels
        limiterReleaseCoeff = computeReleaseCoeff(sampleRateHz, 60.0)
        b3Chain.setSampleRate(sampleRateHz)
        designAllBands(activeSnapshot, sampleRateHz.toDouble())
        for (i in 0 until TOTAL_BIQUADS) {
            snapBand(i, tmpB0[i], tmpB1[i], tmpB2[i], tmpA1[i], tmpA2[i])
        }
        autoHeadroomDb = computeAutoHeadroomDb(activeSnapshot, sampleRateHz.toDouble())
        val totalPreamp = dbToLinear(activeSnapshot.preampDb.toDouble() + autoHeadroomDb)
        preampCur = totalPreamp
        preampTgt = totalPreamp
        preampStep = 0.0
        preampRemSteps = 0
        flush()
        return true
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
        val gainsCopy = FloatArray(BAND_COUNT) { idx ->
            val raw = bandGainsDb.getOrElse(idx) { 0f }
            if (raw.isFinite()) raw.coerceIn(-15f, 15f) else 0f
        }
        pendingSnapshot.set(
            Snapshot(
                effectsEnabled = effectsEnabled,
                eqEnabled = eqEnabled,
                preampDb = if (preampDb.isFinite()) preampDb.coerceIn(-18f, 12f) else 0f,
                bassBoostDb = if (bassBoostDb.isFinite()) bassBoostDb.coerceIn(0f, 12f) else 0f,
                autoHeadroomEnabled = autoHeadroomEnabled,
                limiterEnabled = limiterEnabled,
                limiterCeilingDb = if (limiterCeilingDb.isFinite()) limiterCeilingDb.coerceIn(-6f, -0.05f) else -0.3f,
                crossfadeMs = if (crossfadeMs.isFinite()) crossfadeMs.coerceIn(5f, 20f) else 12f,
                gains = gainsCopy,
            ),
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
        pendingEffects.set(
            EffectsSnapshot(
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
            ),
        )
    }

    override fun flush() {
        pendingFlush.set(false)
        for (i in 0 until TOTAL_BIQUADS) {
            z1L[i] = 0.0
            z2L[i] = 0.0
            z1R[i] = 0.0
            z2R[i] = 0.0
        }
        b3Chain.reset()
        limiterGainEnv = 1.0
    }

    override fun requestFlush() {
        pendingFlush.set(true)
    }

    override fun isProcessingActive(): Boolean {
        syncPendingSnapshot()
        return !isBitExactBypass()
    }

    override fun currentAutoHeadroomDb(): Double {
        syncPendingSnapshot()
        return autoHeadroomDb
    }

    override fun processF32DirectInPlace(
        buffer: ByteBuffer,
        byteOffset: Int,
        byteLength: Int,
    ): Int {
        if (pendingFlush.getAndSet(false)) flush()
        syncPendingSnapshot()
        val sampleCount = byteLength / 4
        if (sampleCount <= 0) return 0
        if (isBitExactBypass()) return sampleCount * 4

        val savedOrder = buffer.order()
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        if (channels == 1) {
            var idx = 0
            while (idx < sampleCount) {
                if (isBitExactBypass()) break
                val bytePos = byteOffset + idx * 4
                val raw = buffer.getFloat(bytePos)
                val dry = if (raw.isFinite()) raw.toDouble() else 0.0
                val wet = processMonoFrame(dry)
                val mix = nextCrossfadeMix()
                val out = blendF32(raw, dry, wet, mix)
                buffer.putFloat(bytePos, out)
                idx++
            }
        } else {
            val frameCount = sampleCount / 2
            var frame = 0
            while (frame < frameCount) {
                if (isBitExactBypass()) break
                val bytePosL = byteOffset + frame * 8
                val bytePosR = bytePosL + 4
                val rawL = buffer.getFloat(bytePosL)
                val rawR = buffer.getFloat(bytePosR)
                val dryL = if (rawL.isFinite()) rawL.toDouble() else 0.0
                val dryR = if (rawR.isFinite()) rawR.toDouble() else 0.0
                processStereoFrame(dryL, dryR)
                val mix = nextCrossfadeMix()
                buffer.putFloat(bytePosL, blendF32(rawL, dryL, stereoOutL, mix))
                buffer.putFloat(bytePosR, blendF32(rawR, dryR, stereoOutR, mix))
                frame++
            }
        }
        buffer.order(savedOrder)
        return sampleCount * 4
    }

    override fun processI16DirectInPlace(
        buffer: ByteBuffer,
        byteOffset: Int,
        byteLength: Int,
    ): Int {
        if (pendingFlush.getAndSet(false)) flush()
        syncPendingSnapshot()
        val sampleCount = byteLength / 2
        if (sampleCount <= 0) return 0
        if (isBitExactBypass()) return sampleCount * 2

        val savedOrder = buffer.order()
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        if (channels == 1) {
            var idx = 0
            while (idx < sampleCount) {
                if (isBitExactBypass()) break
                val bytePos = byteOffset + idx * 2
                val raw = buffer.getShort(bytePos)
                val dry = raw.toDouble() * I16_TO_F64
                val wet = processMonoFrame(dry)
                val mix = nextCrossfadeMix()
                buffer.putShort(bytePos, blendI16(raw, dry, wet, mix))
                idx++
            }
        } else {
            val frameCount = sampleCount / 2
            var frame = 0
            while (frame < frameCount) {
                if (isBitExactBypass()) break
                val bytePosL = byteOffset + frame * 4
                val bytePosR = bytePosL + 2
                val rawL = buffer.getShort(bytePosL)
                val rawR = buffer.getShort(bytePosR)
                val dryL = rawL.toDouble() * I16_TO_F64
                val dryR = rawR.toDouble() * I16_TO_F64
                processStereoFrame(dryL, dryR)
                val mix = nextCrossfadeMix()
                buffer.putShort(bytePosL, blendI16(rawL, dryL, stereoOutL, mix))
                buffer.putShort(bytePosR, blendI16(rawR, dryR, stereoOutR, mix))
                frame++
            }
        }
        buffer.order(savedOrder)
        return sampleCount * 2
    }

    override fun release() {
        flush()
    }

    // Mutable primitive return slots avoiding Pair allocation on stereo hot path.
    private var stereoOutL: Double = 0.0
    private var stereoOutR: Double = 0.0

    private fun isBitExactBypass(): Boolean = cfTotal == 0 && cfPos <= 0.0 && cfTarget <= 0.0

    private fun syncPendingSnapshot() {
        val fx = pendingEffects.getAndSet(null)
        if (fx != null) {
            b3Chain.configure(
                stereoWidth = fx.stereoWidth,
                balance = fx.balance,
                spatial8dEnabled = fx.spatial8dEnabled,
                spatial8dPeriodSec = fx.spatial8dPeriodSec,
                spatial8dDepth = fx.spatial8dDepth,
                spatial8dDirectionCcw = fx.spatial8dDirectionCcw,
                reverbModeOrdinal = fx.reverbModeOrdinal,
                reverbMix = fx.reverbMix,
                reverbRoomSize = fx.reverbRoomSize,
                reverbDamping = fx.reverbDamping,
                delayEnabled = fx.delayEnabled,
                delayTimeMs = fx.delayTimeMs,
                delayFeedback = fx.delayFeedback,
                delayMix = fx.delayMix,
                delayPingPong = fx.delayPingPong,
                voiceClarityEnabled = fx.voiceClarityEnabled,
                voiceClarityAmount = fx.voiceClarityAmount,
                crossfeedEnabled = fx.crossfeedEnabled,
                crossfeedAmount = fx.crossfeedAmount,
                loudnessEnhancerEnabled = fx.loudnessEnhancerEnabled,
                loudnessEnhancerDb = fx.loudnessEnhancerDb,
            )
        }

        val snap = pendingSnapshot.getAndSet(null) ?: return
        val wasBypassed = isBitExactBypass()
        activeSnapshot = snap

        val desiredWet = if (snap.effectsEnabled) 1.0 else 0.0
        if (abs(desiredWet - cfTarget) > 1e-9) {
            val frames = ((sampleRateHz.toDouble() * snap.crossfadeMs.toDouble()) / 1000.0)
                .roundToInt()
                .coerceAtLeast(1)
            cfStart = cfPos
            cfTarget = desiredWet
            cfElapsed = 0
            cfTotal = frames
        }

        if (!snap.effectsEnabled) return

        val sr = sampleRateHz.toDouble()
        designAllBands(snap, sr)
        autoHeadroomDb = computeAutoHeadroomDb(snap, sr)
        val totalPreampLinear = dbToLinear(snap.preampDb.toDouble() + autoHeadroomDb)

        limiterEnabled = snap.limiterEnabled
        limiterCeilingLinear = dbToLinear(snap.limiterCeilingDb.toDouble()).coerceIn(0.1, 0.999)

        if (wasBypassed) {
            flush()
            for (i in 0 until TOTAL_BIQUADS) {
                snapBand(i, tmpB0[i], tmpB1[i], tmpB2[i], tmpA1[i], tmpA2[i])
            }
            preampCur = totalPreampLinear
            preampTgt = totalPreampLinear
            preampStep = 0.0
            preampRemSteps = 0
        } else {
            val rampFrames = ((sr * snap.crossfadeMs.toDouble()) / 1000.0)
                .roundToInt()
                .coerceAtLeast(1)
            for (i in 0 until TOTAL_BIQUADS) {
                setBandTarget(i, tmpB0[i], tmpB1[i], tmpB2[i], tmpA1[i], tmpA2[i], rampFrames)
            }
            if (rampFrames <= 1 || abs(totalPreampLinear - preampCur) < 1e-12) {
                preampCur = totalPreampLinear
                preampTgt = totalPreampLinear
                preampStep = 0.0
                preampRemSteps = 0
            } else {
                preampTgt = totalPreampLinear
                preampStep = (totalPreampLinear - preampCur) / rampFrames.toDouble()
                preampRemSteps = rampFrames
            }
        }
    }

    private fun nextPreamp(): Double {
        if (preampRemSteps <= 0) return preampCur
        preampRemSteps--
        if (preampRemSteps == 0) {
            preampCur = preampTgt
        } else {
            preampCur += preampStep
        }
        return preampCur
    }

    private fun nextCrossfadeMix(): Double {
        if (cfTotal <= 0) return cfPos
        cfElapsed++
        if (cfElapsed >= cfTotal) {
            cfPos = cfTarget
            cfTotal = 0
            return cfPos
        }
        val t = cfElapsed.toDouble() / cfTotal.toDouble()
        val smooth = 0.5 - 0.5 * cos(PI * t)
        cfPos = (cfStart + (cfTarget - cfStart) * smooth).coerceIn(0.0, 1.0)
        return cfPos
    }

    private fun advanceBand(i: Int) {
        val rem = bandRemSteps[i]
        if (rem <= 0) return
        val nextRem = rem - 1
        bandRemSteps[i] = nextRem
        if (nextRem == 0) {
            curB0[i] = tgtB0[i]
            curB1[i] = tgtB1[i]
            curB2[i] = tgtB2[i]
            curA1[i] = tgtA1[i]
            curA2[i] = tgtA2[i]
            return
        }
        val nb0 = curB0[i] + stepB0[i]
        val nb1 = curB1[i] + stepB1[i]
        val nb2 = curB2[i] + stepB2[i]
        val na1 = curA1[i] + stepA1[i]
        val na2 = curA2[i] + stepA2[i]
        if (isStable(nb0, nb1, nb2, na1, na2)) {
            curB0[i] = nb0
            curB1[i] = nb1
            curB2[i] = nb2
            curA1[i] = na1
            curA2[i] = na2
        } else {
            curB0[i] = tgtB0[i]
            curB1[i] = tgtB1[i]
            curB2[i] = tgtB2[i]
            curA1[i] = tgtA1[i]
            curA2[i] = tgtA2[i]
            bandRemSteps[i] = 0
        }
    }

    private fun processMonoFrame(dry: Double): Double {
        var s = flushDenormal(dry * nextPreamp())
        for (i in 0 until TOTAL_BIQUADS) {
            advanceBand(i)
            val b0 = curB0[i]
            val b1 = curB1[i]
            val b2 = curB2[i]
            val a1 = curA1[i]
            val a2 = curA2[i]
            if (bandRemSteps[i] == 0 && isUnity(b0, b1, b2, a1, a2)) continue
            val y = b0 * s + z1L[i]
            z1L[i] = flushDenormal(b1 * s - a1 * y + z2L[i])
            z2L[i] = flushDenormal(b2 * s - a2 * y)
            s = flushDenormal(y)
        }
        s = b3Chain.processMono(s)
        // PeakLimiter is ALWAYS the final processing stage before bypass crossfader.
        if (!limiterEnabled) return s
        val g = stepLimiter(abs(s))
        return (s * g).coerceIn(-limiterCeilingLinear, limiterCeilingLinear)
    }

    private fun processStereoFrame(dryL: Double, dryR: Double) {
        val gain = nextPreamp()
        var l = flushDenormal(dryL * gain)
        var r = flushDenormal(dryR * gain)
        for (i in 0 until TOTAL_BIQUADS) {
            advanceBand(i)
            val b0 = curB0[i]
            val b1 = curB1[i]
            val b2 = curB2[i]
            val a1 = curA1[i]
            val a2 = curA2[i]
            if (bandRemSteps[i] == 0 && isUnity(b0, b1, b2, a1, a2)) continue

            val yl = b0 * l + z1L[i]
            z1L[i] = flushDenormal(b1 * l - a1 * yl + z2L[i])
            z2L[i] = flushDenormal(b2 * l - a2 * yl)
            l = flushDenormal(yl)

            val yr = b0 * r + z1R[i]
            z1R[i] = flushDenormal(b1 * r - a1 * yr + z2R[i])
            z2R[i] = flushDenormal(b2 * r - a2 * yr)
            r = flushDenormal(yr)
        }
        b3Chain.processStereo(l, r)
        l = b3Chain.outL
        r = b3Chain.outR
        // PeakLimiter is ALWAYS the final processing stage before bypass crossfader.
        if (limiterEnabled) {
            val peak = max(abs(l), abs(r))
            val g = stepLimiter(peak)
            stereoOutL = (l * g).coerceIn(-limiterCeilingLinear, limiterCeilingLinear)
            stereoOutR = (r * g).coerceIn(-limiterCeilingLinear, limiterCeilingLinear)
        } else {
            stereoOutL = l
            stereoOutR = r
        }
    }

    private fun stepLimiter(peak: Double): Double {
        val desired = if (peak > limiterCeilingLinear && peak > 1e-12) {
            (limiterCeilingLinear / peak).coerceIn(1e-6, 1.0)
        } else {
            1.0
        }
        if (desired < limiterGainEnv) {
            limiterGainEnv = desired
        } else {
            val next = limiterReleaseCoeff * limiterGainEnv + (1.0 - limiterReleaseCoeff) * desired
            limiterGainEnv = if (abs(1.0 - next) < 1e-9 && desired >= 1.0) {
                1.0
            } else {
                next.coerceIn(1e-6, 1.0)
            }
        }
        return limiterGainEnv
    }

    private fun snapBand(i: Int, b0: Double, b1: Double, b2: Double, a1: Double, a2: Double) {
        if (isStable(b0, b1, b2, a1, a2)) {
            curB0[i] = b0; curB1[i] = b1; curB2[i] = b2; curA1[i] = a1; curA2[i] = a2
            tgtB0[i] = b0; tgtB1[i] = b1; tgtB2[i] = b2; tgtA1[i] = a1; tgtA2[i] = a2
        } else {
            curB0[i] = 1.0; curB1[i] = 0.0; curB2[i] = 0.0; curA1[i] = 0.0; curA2[i] = 0.0
            tgtB0[i] = 1.0; tgtB1[i] = 0.0; tgtB2[i] = 0.0; tgtA1[i] = 0.0; tgtA2[i] = 0.0
        }
        bandRemSteps[i] = 0
    }

    private fun setBandTarget(
        i: Int,
        b0: Double,
        b1: Double,
        b2: Double,
        a1: Double,
        a2: Double,
        rampFrames: Int,
    ) {
        if (!isStable(b0, b1, b2, a1, a2)) {
            snapBand(i, 1.0, 0.0, 0.0, 0.0, 0.0)
            return
        }
        tgtB0[i] = b0; tgtB1[i] = b1; tgtB2[i] = b2; tgtA1[i] = a1; tgtA2[i] = a2
        if (rampFrames <= 1) {
            curB0[i] = b0; curB1[i] = b1; curB2[i] = b2; curA1[i] = a1; curA2[i] = a2
            bandRemSteps[i] = 0
            return
        }
        val inv = 1.0 / rampFrames.toDouble()
        stepB0[i] = (b0 - curB0[i]) * inv
        stepB1[i] = (b1 - curB1[i]) * inv
        stepB2[i] = (b2 - curB2[i]) * inv
        stepA1[i] = (a1 - curA1[i]) * inv
        stepA2[i] = (a2 - curA2[i]) * inv
        bandRemSteps[i] = rampFrames
    }

    private fun designAllBands(snap: Snapshot, sampleRate: Double) {
        for (i in 0 until BAND_COUNT) {
            if (!snap.eqEnabled) {
                setTmpUnity(i)
            } else {
                designPeaking(i, sampleRate, BAND_FREQS[i], DEFAULT_Q, snap.gains[i].toDouble())
            }
        }
        // Dedicated 85 Hz low-shelf bass-boost stage in slot 10 (preserves band 0 at 31 Hz).
        if (snap.bassBoostDb > 0.05f) {
            designLowShelf(BASS_BOOST_SLOT, sampleRate, 85.0, 0.707, snap.bassBoostDb.toDouble())
        } else {
            setTmpUnity(BASS_BOOST_SLOT)
        }
    }

    private fun setTmpUnity(i: Int) {
        tmpB0[i] = 1.0; tmpB1[i] = 0.0; tmpB2[i] = 0.0; tmpA1[i] = 0.0; tmpA2[i] = 0.0
    }

    private fun designPeaking(i: Int, sr: Double, freq: Double, q: Double, gainDb: Double) {
        if (abs(gainDb) < 1e-4 || freq <= 0.0 || freq >= sr * 0.49) {
            setTmpUnity(i)
            return
        }
        val a = 10.0.pow(gainDb.coerceIn(-24.0, 24.0) / 40.0)
        val w0 = 2.0 * PI * freq / sr
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * q.coerceIn(0.1, 18.0))
        val a0 = 1.0 + alpha / a
        if (abs(a0) < 1e-15) {
            setTmpUnity(i)
            return
        }
        tmpB0[i] = (1.0 + alpha * a) / a0
        tmpB1[i] = (-2.0 * cosW0) / a0
        tmpB2[i] = (1.0 - alpha * a) / a0
        tmpA1[i] = (-2.0 * cosW0) / a0
        tmpA2[i] = (1.0 - alpha / a) / a0
    }

    private fun designLowShelf(i: Int, sr: Double, freq: Double, q: Double, gainDb: Double) {
        if (abs(gainDb) < 1e-4 || freq <= 0.0 || freq >= sr * 0.49) {
            setTmpUnity(i)
            return
        }
        val a = 10.0.pow(gainDb.coerceIn(-24.0, 24.0) / 40.0)
        val w0 = 2.0 * PI * freq / sr
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * q.coerceIn(0.1, 18.0))
        val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
        val a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
        if (abs(a0) < 1e-15) {
            setTmpUnity(i)
            return
        }
        tmpB0[i] = (a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha)) / a0
        tmpB1[i] = (2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)) / a0
        tmpB2[i] = (a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha)) / a0
        tmpA1[i] = (-2.0 * ((a - 1.0) + (a + 1.0) * cosW0)) / a0
        tmpA2[i] = ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha) / a0
    }

    private fun computeAutoHeadroomDb(snap: Snapshot, sampleRate: Double): Double {
        if (!snap.autoHeadroomEnabled || (!snap.eqEnabled && snap.bassBoostDb <= 0.05f) || sampleRate < 8_000.0) {
            return 0.0
        }
        val nyquistGuard = min(sampleRate * 0.45, 20_000.0)
        if (nyquistGuard <= 20.0) return 0.0
        var maxBoostDb = 0.0
        for (i in 0 until BAND_COUNT) {
            val f = BAND_FREQS[i].coerceIn(20.0, nyquistGuard)
            val db = tmpCascadeMagnitudeDb(f, sampleRate)
            if (db > maxBoostDb) maxBoostDb = db
        }
        val logRatio = ln(nyquistGuard / 20.0)
        for (k in 0 until 64) {
            val t = k.toDouble() / 63.0
            val f = 20.0 * exp(t * logRatio)
            val db = tmpCascadeMagnitudeDb(f, sampleRate)
            if (db > maxBoostDb) maxBoostDb = db
        }
        return if (maxBoostDb <= 0.0) 0.0 else (-maxBoostDb).coerceIn(-18.0, 0.0)
    }

    private fun tmpCascadeMagnitudeDb(freqHz: Double, sampleRate: Double): Double {
        val w = 2.0 * PI * freqHz / sampleRate
        val cosW = cos(w)
        val sinW = sin(w)
        val cos2W = cos(2.0 * w)
        val sin2W = sin(2.0 * w)
        var totalMag = 1.0
        for (i in 0 until TOTAL_BIQUADS) {
            if (isUnity(tmpB0[i], tmpB1[i], tmpB2[i], tmpA1[i], tmpA2[i])) continue
            val nr = tmpB0[i] + tmpB1[i] * cosW + tmpB2[i] * cos2W
            val ni = -tmpB1[i] * sinW - tmpB2[i] * sin2W
            val dr = 1.0 + tmpA1[i] * cosW + tmpA2[i] * cos2W
            val di = -tmpA1[i] * sinW - tmpA2[i] * sin2W
            val denSq = dr * dr + di * di
            if (denSq > 1e-30) {
                totalMag *= sqrt((nr * nr + ni * ni) / denSq)
            }
        }
        return 20.0 * log10(max(totalMag, 1e-12))
    }

    companion object {
        private const val BAND_COUNT = 10
        private const val BASS_BOOST_SLOT = 10
        private const val TOTAL_BIQUADS = 11
        private const val DEFAULT_Q = 1.4142135623730951
        private const val DENORMAL_THRESHOLD = 1e-24
        private const val I16_TO_F64 = 1.0 / 32_768.0
        private val BAND_FREQS = doubleArrayOf(
            31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
        )

        private fun flushDenormal(x: Double): Double =
            if (!x.isFinite() || abs(x) < DENORMAL_THRESHOLD) 0.0 else x

        private fun isUnity(b0: Double, b1: Double, b2: Double, a1: Double, a2: Double): Boolean =
            abs(b0 - 1.0) < 1e-12 && abs(b1) < 1e-12 && abs(b2) < 1e-12 && abs(a1) < 1e-12 && abs(a2) < 1e-12

        private fun isStable(b0: Double, b1: Double, b2: Double, a1: Double, a2: Double): Boolean =
            b0.isFinite() && b1.isFinite() && b2.isFinite() && a1.isFinite() && a2.isFinite() &&
                abs(a2) < 0.999999 && abs(a1) < (1.0 + a2 - 1e-9)

        private fun dbToLinear(db: Double): Double =
            if (db.isFinite()) 10.0.pow(db / 20.0) else 1.0

        private fun computeReleaseCoeff(sampleRateHz: Int, releaseMs: Double): Double {
            val frames = max(sampleRateHz.coerceAtLeast(8_000).toDouble() * releaseMs / 1000.0, 1.0)
            return exp(-1.0 / frames)
        }

        private fun blendF32(rawDry: Float, dry: Double, wet: Double, mix: Double): Float {
            if (mix <= 0.0) return if (rawDry.isFinite()) rawDry else 0f
            val out = if (mix >= 1.0) wet else dry + (wet - dry) * mix
            return flushDenormal(out).toFloat()
        }

        private fun blendI16(rawDry: Short, dry: Double, wet: Double, mix: Double): Short {
            if (mix <= 0.0) return rawDry
            val out = if (mix >= 1.0) wet else dry + (wet - dry) * mix
            val finite = flushDenormal(out)
            return (finite * 32_768.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
