package com.example

import com.example.data.contract.SourceType
import com.example.playback.AudioEngineRoute
import com.example.playback.AudioPathRouter
import com.example.playback.CadenceDspAudioProcessor
import com.example.playback.CrossfadeMath
import com.example.playback.DspSettings
import com.example.playback.EQ_BAND_FREQS_HZ
import com.example.playback.EqPreset
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.QualityBadgeFormatter
import com.example.playback.SystemEqualizerController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class Phase4DspAndRoutingTest {

    @Test
    fun dspSettingsClampRangesStrictly() {
        val raw = DspSettings(
            eqEnabled = true,
            eqPreset = EqPreset.CUSTOM,
            bandGainsDb = listOf(-25f, 18f, 3f),
            bassBoostDb = 24f,
            preampDb = -20f,
            crossfadeSeconds = 30,
        )
        val clamped = raw.clamped()
        assertEquals(10, clamped.bandGainsDb.size)
        assertEquals(-12f, clamped.bandGainsDb[0], 0.001f)
        assertEquals(12f, clamped.bandGainsDb[1], 0.001f)
        assertEquals(3f, clamped.bandGainsDb[2], 0.001f)
        assertEquals(0f, clamped.bandGainsDb[9], 0.001f)
        assertEquals(12f, clamped.bassBoostDb, 0.001f)
        assertEquals(-12f, clamped.preampDb, 0.001f)
        assertEquals(12, clamped.crossfadeSeconds)
    }

    @Test
    fun eqPresetsAndCustomBandUpdatesSyncViaStore() {
        PlaybackPreferencesStore.selectEqPreset(EqPreset.BASS_BOOST)
        assertEquals(EqPreset.BASS_BOOST, PlaybackPreferencesStore.state.value.dsp.eqPreset)
        assertTrue(PlaybackPreferencesStore.state.value.dsp.eqEnabled)
        assertEquals(5.5f, PlaybackPreferencesStore.state.value.dsp.bandGainsDb[0], 0.001f)

        PlaybackPreferencesStore.setEqBandGain(5, 4.2f)
        assertEquals(EqPreset.CUSTOM, PlaybackPreferencesStore.state.value.dsp.eqPreset)
        assertEquals(4.2f, PlaybackPreferencesStore.state.value.dsp.bandGainsDb[5], 0.001f)

        PlaybackPreferencesStore.setCrossfadeSeconds(6)
        assertEquals(6, PlaybackPreferencesStore.state.value.dsp.crossfadeSeconds)

        // Reset defaults
        PlaybackPreferencesStore.selectEqPreset(EqPreset.FLAT)
        PlaybackPreferencesStore.setEqEnabled(false)
        PlaybackPreferencesStore.setCrossfadeSeconds(0)
    }

    @Test
    fun audioPathRouterSeparatesLocalLosslessAndRemoteStreams() {
        assertEquals(
            AudioEngineRoute.RUST_SYMPHONIA_OBOE,
            AudioPathRouter.selectRoute(
                trackId = "local:track_99",
                resolvedUriString = "file:///storage/emulated/0/Music/album.flac",
                rustNativeLoaded = true,
            ),
        )
        assertEquals(
            AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK,
            AudioPathRouter.selectRoute(
                trackId = "sample:t5",
                resolvedUriString = "file:///data/user/0/com.example/files/sample_audio/sample_t5.wav",
                rustNativeLoaded = false,
            ),
        )
        assertEquals(
            AudioEngineRoute.EXOPLAYER_STREAM,
            AudioPathRouter.selectRoute(
                trackId = "ytm:abc123",
                resolvedUriString = "https://rr1---sn.googlevideo.com/videoplayback?mime=audio/webm",
                rustNativeLoaded = true,
            ),
        )
    }

    @Test
    fun qualityBadgeFormatterEnforcesAndroid14BitPerfectGateAndHonesty() {
        val api28Badge = QualityBadgeFormatter.formatLocalOrNative(
            codec = "FLAC",
            bitsPerSample = 24,
            sourceSampleRateHz = 96_000,
            outputSampleRateHz = 48_000,
            apiLevel = 28,
            isBitPerfectUsbActive = true, // must be ignored on API < 34
            isLossless = true,
            viaRustOboe = true,
        )
        assertFalse(api28Badge.contains("Bit-Perfect", ignoreCase = true))
        assertTrue(api28Badge.contains("Resampled"))

        val api34BitPerfectBadge = QualityBadgeFormatter.formatLocalOrNative(
            codec = "FLAC",
            bitsPerSample = 24,
            sourceSampleRateHz = 96_000,
            outputSampleRateHz = 96_000,
            apiLevel = 34,
            isBitPerfectUsbActive = true,
            isLossless = true,
            viaRustOboe = true,
        )
        assertEquals("FLAC 24/96 · Bit-Perfect", api34BitPerfectBadge)

        val remoteYtmBadge = QualityBadgeFormatter.formatRemote(
            source = SourceType.YOUTUBE_MUSIC,
            codec = "opus",
            bitrateKbps = 160,
            fallbackLabel = "Audio",
        )
        assertEquals("Opus 160k", remoteYtmBadge)
        assertFalse(remoteYtmBadge.contains("FLAC", ignoreCase = true))
    }

    @Test
    fun equalPowerCrossfadePreservesConstantPowerAndPcmProcessorAppliesGainSafely() {
        for (step in 0..10) {
            val p = step / 10f
            val (outGain, inGain) = CrossfadeMath.equalPowerGains(p)
            val powerSum = outGain * outGain + inGain * inGain
            assertTrue(abs(powerSum - 1f) < 0.001f)
        }

        // PCM 16-bit preamp +6dB (~2x) test with soft clipper preventing wrap-around
        val input = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        input.putShort(8_000)
        input.putShort(30_000) // would overflow without soft-limiting at 2x
        input.flip()

        val output = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        CadenceDspAudioProcessor.processPcm16(input, output, linearGain = 2.0f)
        output.flip()

        val s1 = output.short.toInt()
        val s2 = output.short.toInt()
        assertTrue(s1 > 14_000)
        assertTrue(s2 in 30_000..32_767)
    }

    @Test
    fun systemEqualizerInterpolatesClosestBandFromTenBandCurve() {
        assertEquals(10, EQ_BAND_FREQS_HZ.size)
        val gains = listOf(5f, 4f, 3f, 2f, 1f, 0f, -1f, -2f, -3f, -4f)
        assertEquals(5f, SystemEqualizerController.interpolateTenBandGainDb(60, gains), 1.5f)
        assertEquals(-4f, SystemEqualizerController.interpolateTenBandGainDb(14_000, gains), 1.5f)
    }
}
