package com.example.playback

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Pure-JVM zero-allocation parity implementation of `cadence_dsp`'s B3 effect stages:
 * - Dedicated 85 Hz low-shelf Bass Boost
 * - Podcast Voice Clarity (85 Hz HPF + 260 Hz de-mud + 3 kHz presence + speech leveling)
 * - Loudness Enhancer (program-dependent boost + soft-knee saturation)
 * - Stereo Widener (M/S with 120 Hz bass-mono guard) + L/R Balance
 * - Headphone Crossfeed (700 Hz LPF + 0.26 ms contralateral bleed)
 * - 8D Spatial Movement (two virtual sources at ±30°, 6–30 s LFO, CW/CCW, ILD/ITD + head-shadow)
 * - Stereo / Ping-Pong Damped Delay (40–600 ms)
 * - Room / Hall Schroeder-Freeverb Algorithmic Reverb (4 combs + 2 all-passes per channel)
 *
 * Buffers are allocated ONLY in `setSampleRate()` / construction — zero allocations in `process*` / `reset()`.
 */
internal class JvmB3EffectsChain(
    initialSampleRateHz: Int = 48_000,
) {
    private var sampleRateHz: Int = initialSampleRateHz.coerceIn(8_000, 384_000)

    // --- 1) Voice Clarity (85 Hz HPF, 260 Hz de-mud, 3 kHz presence + upward speech leveling) ---
    private var voiceEnabled: Boolean = false
    private var voiceAmount: Double = 0.60
    private val vcB0 = DoubleArray(3) { 1.0 }
    private val vcB1 = DoubleArray(3)
    private val vcB2 = DoubleArray(3)
    private val vcA1 = DoubleArray(3)
    private val vcA2 = DoubleArray(3)
    private val vcZ1L = DoubleArray(3)
    private val vcZ2L = DoubleArray(3)
    private val vcZ1R = DoubleArray(3)
    private val vcZ2R = DoubleArray(3)
    private var vcEnv: Double = 0.0
    private var vcAttack: Double = timeCoeff(initialSampleRateHz, 8.0)
    private var vcRelease: Double = timeCoeff(initialSampleRateHz, 95.0)

    // --- 2) Loudness Enhancer ---
    private var loudEnabled: Boolean = false
    private var loudDb: Double = 4.0
    private var loudMaxLin: Double = 10.0.pow(4.0 / 20.0)
    private var loudEnv: Double = 0.0
    private var loudAttack: Double = timeCoeff(initialSampleRateHz, 5.0)
    private var loudRelease: Double = timeCoeff(initialSampleRateHz, 120.0)

    // --- 3) Stereo Width + Balance ---
    private var stereoWidth: Double = 1.0
    private var balance: Double = 0.0
    private var bassMonoAlpha: Double = onePoleAlpha(initialSampleRateHz, 120.0)
    private var sideLpState: Double = 0.0

    // --- 4) Headphone Crossfeed ---
    private var crossfeedEnabled: Boolean = false
    private var crossfeedAmount: Double = 0.45
    private var cfDelaySamples: Int = crossfeedDelaySamples(initialSampleRateHz)
    private var cfLpAlpha: Double = onePoleAlpha(initialSampleRateHz, 700.0)
    private var cfLpL: Double = 0.0
    private var cfLpR: Double = 0.0
    private var cfBufL: DoubleArray = DoubleArray(max(cfDelaySamples + 4, 8))
    private var cfBufR: DoubleArray = DoubleArray(max(cfDelaySamples + 4, 8))
    private var cfWriteIdx: Int = 0

    // --- 5) 8D Spatial Movement (two virtual sources at ±30°, 6–30s LFO, ILD/ITD + head-shadow) ---
    private var spatial8dEnabled: Boolean = false
    private var spatial8dPeriodSec: Double = 14.0
    private var spatial8dDepth: Double = 0.45
    private var spatial8dDirSign: Double = 1.0
    private var spatial8dPhaseRad: Double = 0.0
    private var s8dMaxDelay: Int = maxItdDelaySamples(initialSampleRateHz)
    private var s8dSrcLBuf: DoubleArray = DoubleArray(s8dMaxDelay + 2)
    private var s8dSrcRBuf: DoubleArray = DoubleArray(s8dMaxDelay + 2)
    private var s8dWriteIdx: Int = 0
    private var shadowLL: Double = 0.0
    private var shadowLR: Double = 0.0
    private var shadowRL: Double = 0.0
    private var shadowRR: Double = 0.0

    // --- 6) Stereo / Ping-Pong Delay ---
    private var delayEnabled: Boolean = false
    private var delaySamples: Int = msToSamples(initialSampleRateHz, 240.0)
    private var delayFeedback: Double = 0.30
    private var delayMix: Double = 0.20
    private var delayPingPong: Boolean = true
    private var delayDampAlpha: Double = onePoleAlpha(initialSampleRateHz, 4_500.0)
    private var delayDampL: Double = 0.0
    private var delayDampR: Double = 0.0
    private var delayBufL: DoubleArray = DoubleArray(maxDelayBufferLen(initialSampleRateHz))
    private var delayBufR: DoubleArray = DoubleArray(maxDelayBufferLen(initialSampleRateHz))
    private var delayWriteIdx: Int = 0

    // --- 7) Room / Hall Stereo Reverb (4 combs + 2 all-passes per channel) ---
    private var reverbMode: ReverbMode = ReverbMode.OFF
    private var reverbMix: Double = 0.0
    private var reverbFeedback: Double = 0.72
    private var reverbDamp1: Double = 0.45
    private var reverbDamp2: Double = 0.55
    private val combBufL = Array(4) { DoubleArray(8) }
    private val combBufR = Array(4) { DoubleArray(8) }
    private val combIdxL = IntArray(4)
    private val combIdxR = IntArray(4)
    private val combStoreL = DoubleArray(4)
    private val combStoreR = DoubleArray(4)
    private val apBufL = Array(2) { DoubleArray(8) }
    private val apBufR = Array(2) { DoubleArray(8) }
    private val apIdxL = IntArray(2)
    private val apIdxR = IntArray(2)

    // Primitive output slots (zero Pair allocation on stereo audio thread)
    var outL: Double = 0.0
    var outR: Double = 0.0

    init {
        allocateReverbBuffers(sampleRateHz)
        designVoiceClarityFilters()
    }

    fun setSampleRate(sr: Int) {
        sampleRateHz = sr.coerceIn(8_000, 384_000)
        vcAttack = timeCoeff(sampleRateHz, 8.0)
        vcRelease = timeCoeff(sampleRateHz, 95.0)
        loudAttack = timeCoeff(sampleRateHz, 5.0)
        loudRelease = timeCoeff(sampleRateHz, 120.0)
        bassMonoAlpha = onePoleAlpha(sampleRateHz, 120.0)

        cfDelaySamples = crossfeedDelaySamples(sampleRateHz)
        cfLpAlpha = onePoleAlpha(sampleRateHz, 700.0)
        val cfCap = max(cfDelaySamples + 4, 8)
        cfBufL = DoubleArray(cfCap)
        cfBufR = DoubleArray(cfCap)

        s8dMaxDelay = maxItdDelaySamples(sampleRateHz)
        s8dSrcLBuf = DoubleArray(s8dMaxDelay + 2)
        s8dSrcRBuf = DoubleArray(s8dMaxDelay + 2)

        val dCap = maxDelayBufferLen(sampleRateHz)
        delayBufL = DoubleArray(dCap)
        delayBufR = DoubleArray(dCap)
        delayDampAlpha = onePoleAlpha(sampleRateHz, 4_500.0)
        delaySamples = delaySamples.coerceIn(1, dCap - 1)

        allocateReverbBuffers(sampleRateHz)
        designVoiceClarityFilters()
        reset()
    }

    fun configure(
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
        this.stereoWidth = if (stereoWidth.isFinite()) stereoWidth.coerceIn(0f, 2f).toDouble() else 1.0
        this.balance = if (balance.isFinite()) balance.coerceIn(-1f, 1f).toDouble() else 0.0

        this.spatial8dEnabled = spatial8dEnabled
        this.spatial8dPeriodSec = if (spatial8dPeriodSec.isFinite()) {
            spatial8dPeriodSec.coerceIn(6f, 30f).toDouble()
        } else {
            14.0
        }
        this.spatial8dDepth = if (spatial8dDepth.isFinite()) spatial8dDepth.coerceIn(0f, 1f).toDouble() else 0.45
        this.spatial8dDirSign = if (spatial8dDirectionCcw) -1.0 else 1.0

        val mode = when (reverbModeOrdinal) {
            1 -> ReverbMode.ROOM
            2 -> ReverbMode.HALL
            else -> ReverbMode.OFF
        }
        this.reverbMode = mode
        val cleanMix = if (reverbMix.isFinite()) reverbMix.coerceIn(0f, 0.65f).toDouble() else 0.0
        val cleanRoom = if (reverbRoomSize.isFinite()) reverbRoomSize.coerceIn(0.15f, 0.92f).toDouble() else 0.55
        val cleanDamp = if (reverbDamping.isFinite()) reverbDamping.coerceIn(0.05f, 0.90f).toDouble() else 0.45
        this.reverbMix = if (mode == ReverbMode.OFF) 0.0 else cleanMix
        when (mode) {
            ReverbMode.OFF -> {
                reverbFeedback = 0.5
                reverbDamp1 = 0.5
                reverbDamp2 = 0.5
            }
            ReverbMode.ROOM -> {
                reverbFeedback = (0.62 + cleanRoom * 0.24).coerceIn(0.45, 0.93)
                reverbDamp1 = (cleanDamp * 0.85).coerceIn(0.08, 0.85)
                reverbDamp2 = 1.0 - reverbDamp1
            }
            ReverbMode.HALL -> {
                reverbFeedback = (0.74 + cleanRoom * 0.19).coerceIn(0.45, 0.93)
                reverbDamp1 = (cleanDamp * 0.58).coerceIn(0.05, 0.72)
                reverbDamp2 = 1.0 - reverbDamp1
            }
        }

        this.delayEnabled = delayEnabled
        val ms = if (delayTimeMs.isFinite()) delayTimeMs.coerceIn(40f, 600f).toDouble() else 240.0
        this.delaySamples = msToSamples(sampleRateHz, ms).coerceIn(1, max(delayBufL.size - 1, 1))
        this.delayFeedback = if (delayFeedback.isFinite()) delayFeedback.coerceIn(0f, 0.65f).toDouble() else 0.30
        this.delayMix = if (delayMix.isFinite()) delayMix.coerceIn(0f, 0.50f).toDouble() else 0.20
        this.delayPingPong = delayPingPong

        this.voiceEnabled = voiceClarityEnabled
        this.voiceAmount = if (voiceClarityAmount.isFinite()) voiceClarityAmount.coerceIn(0f, 1f).toDouble() else 0.60
        designVoiceClarityFilters()

        this.crossfeedEnabled = crossfeedEnabled
        this.crossfeedAmount = if (crossfeedAmount.isFinite()) crossfeedAmount.coerceIn(0f, 1f).toDouble() else 0.45

        this.loudEnabled = loudnessEnhancerEnabled
        this.loudDb = if (loudnessEnhancerDb.isFinite()) loudnessEnhancerDb.coerceIn(0f, 12f).toDouble() else 0.0
        this.loudMaxLin = 10.0.pow(this.loudDb / 20.0)
    }

    fun reset() {
        vcZ1L.fill(0.0); vcZ2L.fill(0.0); vcZ1R.fill(0.0); vcZ2R.fill(0.0)
        vcEnv = 0.0
        loudEnv = 0.0
        sideLpState = 0.0
        cfBufL.fill(0.0); cfBufR.fill(0.0); cfWriteIdx = 0; cfLpL = 0.0; cfLpR = 0.0
        spatial8dPhaseRad = 0.0
        s8dSrcLBuf.fill(0.0); s8dSrcRBuf.fill(0.0); s8dWriteIdx = 0
        shadowLL = 0.0; shadowLR = 0.0; shadowRL = 0.0; shadowRR = 0.0
        delayBufL.fill(0.0); delayBufR.fill(0.0); delayWriteIdx = 0; delayDampL = 0.0; delayDampR = 0.0
        for (i in 0 until 4) {
            combBufL[i].fill(0.0); combBufR[i].fill(0.0)
            combIdxL[i] = 0; combIdxR[i] = 0; combStoreL[i] = 0.0; combStoreR[i] = 0.0
        }
        for (i in 0 until 2) {
            apBufL[i].fill(0.0); apBufR[i].fill(0.0)
            apIdxL[i] = 0; apIdxR[i] = 0
        }
    }

    fun processMono(input: Double): Double {
        var s = input
        if (voiceEnabled && voiceAmount > 1e-4) {
            s = processVoiceMono(s)
        }
        if (loudEnabled && loudDb > 0.05) {
            s = processLoudnessMono(s)
        }
        if (delayEnabled && delayMix > 1e-4) {
            s = processDelayMono(s)
        }
        if (reverbMode != ReverbMode.OFF && reverbMix > 1e-4) {
            processReverbStereo(s, s)
            s = 0.5 * (outL + outR)
        }
        return flushDenormal(s)
    }

    fun processStereo(inL: Double, inR: Double) {
        var l = inL
        var r = inR

        if (voiceEnabled && voiceAmount > 1e-4) {
            processVoiceStereo(l, r)
            l = outL; r = outR
        }
        if (loudEnabled && loudDb > 0.05) {
            processLoudnessStereo(l, r)
            l = outL; r = outR
        }
        if (abs(stereoWidth - 1.0) > 1e-4 || abs(balance) > 1e-4) {
            processWidthBalanceStereo(l, r)
            l = outL; r = outR
        }
        if (spatial8dEnabled && spatial8dDepth > 1e-4) {
            processSpatial8dStereo(l, r)
            l = outL; r = outR
        } else if (crossfeedEnabled && crossfeedAmount > 1e-4) {
            processCrossfeedStereo(l, r)
            l = outL; r = outR
        }
        if (delayEnabled && delayMix > 1e-4) {
            processDelayStereo(l, r)
            l = outL; r = outR
        }
        if (reverbMode != ReverbMode.OFF && reverbMix > 1e-4) {
            processReverbStereo(l, r)
            l = outL; r = outR
        }

        outL = flushDenormal(l)
        outR = flushDenormal(r)
    }

    private fun processVoiceMono(input: Double): Double {
        var s = input
        for (i in 0 until 3) {
            val y = vcB0[i] * s + vcZ1L[i]
            vcZ1L[i] = flushDenormal(vcB1[i] * s - vcA1[i] * y + vcZ2L[i])
            vcZ2L[i] = flushDenormal(vcB2[i] * s - vcA2[i] * y)
            s = flushDenormal(y)
        }
        val g = voiceLevelingGain(abs(s))
        return flushDenormal(s * g)
    }

    private fun processVoiceStereo(inL: Double, inR: Double) {
        var l = inL
        var r = inR
        for (i in 0 until 3) {
            val yl = vcB0[i] * l + vcZ1L[i]
            vcZ1L[i] = flushDenormal(vcB1[i] * l - vcA1[i] * yl + vcZ2L[i])
            vcZ2L[i] = flushDenormal(vcB2[i] * l - vcA2[i] * yl)
            l = flushDenormal(yl)

            val yr = vcB0[i] * r + vcZ1R[i]
            vcZ1R[i] = flushDenormal(vcB1[i] * r - vcA1[i] * yr + vcZ2R[i])
            vcZ2R[i] = flushDenormal(vcB2[i] * r - vcA2[i] * yr)
            r = flushDenormal(yr)
        }
        val g = voiceLevelingGain(max(abs(l), abs(r)))
        outL = flushDenormal(l * g)
        outR = flushDenormal(r * g)
    }

    private fun voiceLevelingGain(level: Double): Double {
        val c = if (level > vcEnv) vcAttack else vcRelease
        vcEnv = flushDenormal(c * vcEnv + (1.0 - c) * level)
        if (vcEnv < 0.004) return 1.0
        val ratio = (0.22 / max(vcEnv, 0.015)).coerceIn(0.75, 2.0)
        return (1.0 + (ratio - 1.0) * (0.45 * voiceAmount)).coerceIn(0.75, 1.85)
    }

    private fun processLoudnessMono(input: Double): Double {
        val g = loudnessGain(abs(input))
        return flushDenormal(softShape(input * g))
    }

    private fun processLoudnessStereo(inL: Double, inR: Double) {
        val g = loudnessGain(max(abs(inL), abs(inR)))
        outL = flushDenormal(softShape(inL * g))
        outR = flushDenormal(softShape(inR * g))
    }

    private fun loudnessGain(peak: Double): Double {
        val c = if (peak > loudEnv) loudAttack else loudRelease
        loudEnv = flushDenormal(c * loudEnv + (1.0 - c) * peak)
        val headroomRatio = (1.0 - loudEnv * 0.65).coerceIn(0.35, 1.0)
        return 1.0 + (loudMaxLin - 1.0) * headroomRatio
    }

    private fun processWidthBalanceStereo(inL: Double, inR: Double) {
        var l = inL
        var r = inR
        if (abs(stereoWidth - 1.0) > 1e-4) {
            val mid = 0.5 * (l + r)
            val side = 0.5 * (l - r)
            sideLpState = flushDenormal(sideLpState + bassMonoAlpha * (side - sideLpState))
            val sideLow = sideLpState
            val sideHigh = side - sideLow
            val scaledSide = sideLow * min(stereoWidth, 1.0) + sideHigh * stereoWidth
            l = mid + scaledSide
            r = mid - scaledSide
        }
        if (abs(balance) > 1e-4) {
            val gainL = if (balance > 0.0) (1.0 - balance).coerceIn(0.0, 1.0) else 1.0
            val gainR = if (balance < 0.0) (1.0 + balance).coerceIn(0.0, 1.0) else 1.0
            l *= gainL
            r *= gainR
        }
        outL = l
        outR = r
    }

    private fun processCrossfeedStereo(inL: Double, inR: Double) {
        val len = cfBufL.size
        if (len == 0) {
            outL = inL; outR = inR; return
        }
        cfBufL[cfWriteIdx] = flushDenormal(inL)
        cfBufR[cfWriteIdx] = flushDenormal(inR)
        val readIdx = (cfWriteIdx + len - (cfDelaySamples % len)) % len
        val delL = cfBufL[readIdx]
        val delR = cfBufR[readIdx]
        cfWriteIdx = if (cfWriteIdx + 1 >= len) 0 else cfWriteIdx + 1

        cfLpL = flushDenormal(cfLpL + cfLpAlpha * (delL - cfLpL))
        cfLpR = flushDenormal(cfLpR + cfLpAlpha * (delR - cfLpR))
        val feed = 0.30 * crossfeedAmount
        val norm = 1.0 / (1.0 + feed)
        outL = (inL + cfLpR * feed) * norm
        outR = (inR + cfLpL * feed) * norm
    }

    private fun processSpatial8dStereo(inL: Double, inR: Double) {
        val sr = sampleRateHz.toDouble()
        val phaseInc = (TWO_PI / (spatial8dPeriodSec * sr)) * spatial8dDirSign
        spatial8dPhaseRad = (spatial8dPhaseRad + phaseInc) % TWO_PI
        if (spatial8dPhaseRad < 0.0) spatial8dPhaseRad += TWO_PI

        val len = s8dSrcLBuf.size
        s8dSrcLBuf[s8dWriteIdx] = flushDenormal(inL)
        s8dSrcRBuf[s8dWriteIdx] = flushDenormal(inR)
        val newestIdx = s8dWriteIdx
        s8dWriteIdx = if (s8dWriteIdx + 1 >= len) 0 else s8dWriteIdx + 1

        val azL = spatial8dPhaseRad - VIRTUAL_OFFSET_RAD
        val azR = spatial8dPhaseRad + VIRTUAL_OFFSET_RAD

        val ll: Double
        val lr: Double
        renderVirtualSource(azL, s8dSrcLBuf, newestIdx, isLeftSource = true)
        ll = tmpSrcL; lr = tmpSrcR

        renderVirtualSource(azR, s8dSrcRBuf, newestIdx, isLeftSource = false)
        val rl = tmpSrcL
        val rr = tmpSrcR

        val spatialL = (ll + rl) * 0.72
        val spatialR = (lr + rr) * 0.72
        val wetMix = spatial8dDepth * 0.85
        val dryMix = 1.0 - wetMix
        outL = inL * dryMix + spatialL * wetMix
        outR = inR * dryMix + spatialR * wetMix
    }

    private var tmpSrcL: Double = 0.0
    private var tmpSrcR: Double = 0.0

    private fun renderVirtualSource(
        azimuthRad: Double,
        srcBuf: DoubleArray,
        newestIdx: Int,
        isLeftSource: Boolean,
    ) {
        val lateral = sin(azimuthRad)
        val backFactor = max(-cos(azimuthRad), 0.0)
        val rearAtten = 1.0 - 0.14 * spatial8dDepth * backFactor
        val panAngle = ((lateral * 0.85 * spatial8dDepth) + 1.0) * (PI * 0.25)
        val gainL = cos(panAngle) * rearAtten
        val gainR = sin(panAngle) * rearAtten

        val maxItdSamples = MAX_ITD_SECONDS * sampleRateHz.toDouble() * spatial8dDepth
        val itd = abs(lateral) * maxItdSamples
        val delayL = if (lateral >= 0.0) itd else 0.0
        val delayR = if (lateral < 0.0) itd else 0.0

        val rawL = readFractional(srcBuf, newestIdx, delayL)
        val rawR = readFractional(srcBuf, newestIdx, delayR)

        val alphaL = shadowAlpha((max(lateral, 0.0) * 0.75 + backFactor * 0.25) * spatial8dDepth)
        val alphaR = shadowAlpha((max(-lateral, 0.0) * 0.75 + backFactor * 0.25) * spatial8dDepth)

        if (isLeftSource) {
            shadowLL = flushDenormal(shadowLL + alphaL * (rawL - shadowLL))
            shadowLR = flushDenormal(shadowLR + alphaR * (rawR - shadowLR))
            tmpSrcL = shadowLL * gainL
            tmpSrcR = shadowLR * gainR
        } else {
            shadowRL = flushDenormal(shadowRL + alphaL * (rawL - shadowRL))
            shadowRR = flushDenormal(shadowRR + alphaR * (rawR - shadowRR))
            tmpSrcL = shadowRL * gainL
            tmpSrcR = shadowRR * gainR
        }
    }

    private fun readFractional(buf: DoubleArray, newestIdx: Int, delaySamples: Double): Double {
        val len = buf.size
        if (len < 2) return 0.0
        val clamped = delaySamples.coerceIn(0.0, min(s8dMaxDelay.toDouble(), (len - 2).toDouble()))
        val idxInt = floor(clamped).toInt()
        val frac = clamped - idxInt.toDouble()
        val pos0 = (newestIdx + len - (idxInt % len)) % len
        val pos1 = if (pos0 == 0) len - 1 else pos0 - 1
        return flushDenormal(buf[pos0] + (buf[pos1] - buf[pos0]) * frac)
    }

    private fun shadowAlpha(shadowAmount: Double): Double {
        val s = shadowAmount.coerceIn(0.0, 1.0)
        val cutoffHz = 18_000.0 * (2_200.0 / 18_000.0).pow(s)
        val w = min(TWO_PI * cutoffHz / sampleRateHz.toDouble(), PI * 0.95)
        return (1.0 - exp(-w)).coerceIn(0.05, 1.0)
    }

    private fun processDelayMono(input: Double): Double {
        val len = delayBufL.size
        if (len == 0) return input
        val readIdx = (delayWriteIdx + len - (delaySamples % len)) % len
        val tap = delayBufL[readIdx]
        delayDampL = flushDenormal(delayDampL + delayDampAlpha * (tap - delayDampL))
        delayBufL[delayWriteIdx] = flushDenormal(input + delayDampL * delayFeedback)
        delayWriteIdx = if (delayWriteIdx + 1 >= len) 0 else delayWriteIdx + 1
        return input + tap * delayMix
    }

    private fun processDelayStereo(inL: Double, inR: Double) {
        val len = delayBufL.size
        if (len == 0) {
            outL = inL; outR = inR; return
        }
        val readIdx = (delayWriteIdx + len - (delaySamples % len)) % len
        val tapL = delayBufL[readIdx]
        val tapR = delayBufR[readIdx]
        delayDampL = flushDenormal(delayDampL + delayDampAlpha * (tapL - delayDampL))
        delayDampR = flushDenormal(delayDampR + delayDampAlpha * (tapR - delayDampR))

        if (delayPingPong) {
            val monoFeed = 0.5 * (inL + inR)
            delayBufL[delayWriteIdx] = flushDenormal(monoFeed + delayDampR * delayFeedback)
            delayBufR[delayWriteIdx] = flushDenormal(delayDampL * delayFeedback)
        } else {
            delayBufL[delayWriteIdx] = flushDenormal(inL + delayDampL * delayFeedback)
            delayBufR[delayWriteIdx] = flushDenormal(inR + delayDampR * delayFeedback)
        }
        delayWriteIdx = if (delayWriteIdx + 1 >= len) 0 else delayWriteIdx + 1
        outL = inL + tapL * delayMix
        outR = inR + tapR * delayMix
    }

    private fun processReverbStereo(inL: Double, inR: Double) {
        val feed = (inL + inR) * 0.14
        var accL = 0.0
        var accR = 0.0
        for (i in 0 until 4) {
            val bl = combBufL[i]
            val il = combIdxL[i]
            val ol = bl[il]
            combStoreL[i] = flushDenormal(ol * reverbDamp2 + combStoreL[i] * reverbDamp1)
            bl[il] = flushDenormal(feed + combStoreL[i] * reverbFeedback)
            combIdxL[i] = if (il + 1 >= bl.size) 0 else il + 1
            accL += ol

            val br = combBufR[i]
            val ir = combIdxR[i]
            val or = br[ir]
            combStoreR[i] = flushDenormal(or * reverbDamp2 + combStoreR[i] * reverbDamp1)
            br[ir] = flushDenormal(feed + combStoreR[i] * reverbFeedback)
            combIdxR[i] = if (ir + 1 >= br.size) 0 else ir + 1
            accR += or
        }
        for (i in 0 until 2) {
            val apl = apBufL[i]
            val il = apIdxL[i]
            val bOutL = apl[il]
            val nextL = flushDenormal(-accL + bOutL)
            apl[il] = flushDenormal(accL + bOutL * 0.5)
            apIdxL[i] = if (il + 1 >= apl.size) 0 else il + 1
            accL = nextL

            val apr = apBufR[i]
            val ir = apIdxR[i]
            val bOutR = apr[ir]
            val nextR = flushDenormal(-accR + bOutR)
            apr[ir] = flushDenormal(accR + bOutR * 0.5)
            apIdxR[i] = if (ir + 1 >= apr.size) 0 else ir + 1
            accR = nextR
        }
        val dryGain = 1.0 - reverbMix * 0.45
        outL = inL * dryGain + accL * reverbMix
        outR = inR * dryGain + accR * reverbMix
    }

    private fun allocateReverbBuffers(sr: Int) {
        val scale = sr.toDouble() / 44_100.0
        val spread = max((23.0 * scale).roundToInt(), 1)
        for (i in 0 until 4) {
            val lenL = max((COMB_TUNINGS_44K[i] * scale).roundToInt(), 8)
            combBufL[i] = DoubleArray(lenL)
            combBufR[i] = DoubleArray(lenL + spread)
            combIdxL[i] = 0; combIdxR[i] = 0; combStoreL[i] = 0.0; combStoreR[i] = 0.0
        }
        for (i in 0 until 2) {
            val lenL = max((ALLPASS_TUNINGS_44K[i] * scale).roundToInt(), 8)
            apBufL[i] = DoubleArray(lenL)
            apBufR[i] = DoubleArray(lenL + spread)
            apIdxL[i] = 0; apIdxR[i] = 0
        }
    }

    private fun designVoiceClarityFilters() {
        if (!voiceEnabled || voiceAmount <= 1e-4) {
            for (i in 0 until 3) {
                vcB0[i] = 1.0; vcB1[i] = 0.0; vcB2[i] = 0.0; vcA1[i] = 0.0; vcA2[i] = 0.0
            }
            return
        }
        val sr = sampleRateHz.toDouble()
        // 0: 85 Hz 2nd-order HPF
        val w0 = TWO_PI * 85.0 / sr
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * 0.7071067811865476)
        val a0 = 1.0 + alpha
        vcB0[0] = ((1.0 + cosW0) * 0.5) / a0
        vcB1[0] = -(1.0 + cosW0) / a0
        vcB2[0] = ((1.0 + cosW0) * 0.5) / a0
        vcA1[0] = (-2.0 * cosW0) / a0
        vcA2[0] = (1.0 - alpha) / a0

        // 1: 260 Hz de-mud peaking cut (-2.5 dB * amount)
        designVcPeaking(1, sr, 260.0, 1.1, -2.5 * voiceAmount)
        // 2: 3.0 kHz vocal presence boost (+4.0 dB * amount)
        designVcPeaking(2, sr, 3_000.0, 1.0, 4.0 * voiceAmount)
    }

    private fun designVcPeaking(idx: Int, sr: Double, freq: Double, q: Double, gainDb: Double) {
        if (abs(gainDb) < 1e-4 || freq >= sr * 0.49) {
            vcB0[idx] = 1.0; vcB1[idx] = 0.0; vcB2[idx] = 0.0; vcA1[idx] = 0.0; vcA2[idx] = 0.0
            return
        }
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = TWO_PI * freq / sr
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        val a0 = 1.0 + alpha / a
        vcB0[idx] = (1.0 + alpha * a) / a0
        vcB1[idx] = (-2.0 * cosW0) / a0
        vcB2[idx] = (1.0 - alpha * a) / a0
        vcA1[idx] = (-2.0 * cosW0) / a0
        vcA2[idx] = (1.0 - alpha / a) / a0
    }

    companion object {
        private const val TWO_PI = 2.0 * PI
        private const val MAX_ITD_SECONDS = 0.00045
        private const val VIRTUAL_OFFSET_RAD = PI / 6.0
        private const val DENORMAL_THRESHOLD = 1e-24
        private val COMB_TUNINGS_44K = intArrayOf(1116, 1277, 1422, 1617)
        private val ALLPASS_TUNINGS_44K = intArrayOf(556, 341)

        private fun flushDenormal(x: Double): Double =
            if (!x.isFinite() || abs(x) < DENORMAL_THRESHOLD) 0.0 else x

        private fun softShape(x: Double): Double {
            val ax = abs(x)
            return if (ax <= 0.85) {
                x
            } else {
                val sign = if (x >= 0.0) 1.0 else -1.0
                sign * (0.85 + 0.15 * tanh((ax - 0.85) / 0.15))
            }
        }

        private fun onePoleAlpha(sr: Int, cutoffHz: Double): Double {
            val w = min(TWO_PI * cutoffHz / max(sr, 8_000).toDouble(), PI * 0.9)
            return (1.0 - exp(-w)).coerceIn(0.001, 1.0)
        }

        private fun timeCoeff(sr: Int, ms: Double): Double {
            val frames = max(max(sr, 8_000).toDouble() * ms / 1000.0, 1.0)
            return exp(-1.0 / frames)
        }

        private fun crossfeedDelaySamples(sr: Int): Int =
            max((max(sr, 8_000).toDouble() * 0.00026).roundToInt(), 1)

        private fun maxItdDelaySamples(sr: Int): Int =
            max(kotlin.math.ceil(max(sr, 8_000).toDouble() * MAX_ITD_SECONDS).toInt(), 4) + 4

        private fun maxDelayBufferLen(sr: Int): Int =
            max(kotlin.math.ceil(max(sr, 8_000).toDouble() * 0.600).toInt() + 8, 64)

        private fun msToSamples(sr: Int, ms: Double): Int =
            max((max(sr, 8_000).toDouble() * ms / 1000.0).roundToInt(), 1)
    }
}
