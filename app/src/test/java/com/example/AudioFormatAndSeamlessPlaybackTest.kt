package com.example

import androidx.media3.common.PlaybackException
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.C
import com.example.data.local.PersistedPreferencesSnapshot
import com.example.data.remote.BackendClientFactory
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.playback.AudioEngineRoute
import com.example.playback.AudioOutputCapabilitiesSnapshot
import com.example.playback.AudioPathRouter
import com.example.playback.CadenceDspAudioProcessor
import com.example.playback.CodecCapabilityMatrix
import com.example.playback.CodecDecoderEntry
import com.example.playback.CodecTier
import com.example.playback.PlaybackError
import com.example.playback.PlaybackErrorMapper
import com.example.playback.QualityBadgeFormatter
import com.example.playback.TransitionKind
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioFormatAndSeamlessPlaybackTest {

    @Test
    fun codecCapabilityMatrixClassifiesTiersProfilesDrmAndAcceptCodecs() {
        val snapshot = CodecCapabilityMatrix.buildFromDecoderEntries(
            entries = listOf(
                CodecDecoderEntry(
                    canonicalCodec = "aac",
                    mimeType = "audio/mp4a-latm",
                    decoderName = "c2.qti.aac.decoder",
                    isHardwareAccelerated = true,
                    isInProcessSoftware = false,
                    maxChannelCount = 8,
                    sampleRatesHz = listOf(44_100, 48_000),
                    aacProfiles = listOf("AAC-LC", "HE-AAC", "HE-AACv2"),
                    tier = CodecTier.TIER_1,
                ),
                CodecDecoderEntry(
                    canonicalCodec = "ac-3",
                    mimeType = "audio/ac3",
                    decoderName = "c2.android.ac3.decoder",
                    isHardwareAccelerated = false,
                    isInProcessSoftware = true,
                    maxChannelCount = 6,
                    sampleRatesHz = listOf(48_000),
                    aacProfiles = emptyList(),
                    tier = CodecTier.TIER_2,
                ),
            ),
            drmDetected = true,
        )

        val acceptList = snapshot.acceptCodecsList()
        assertTrue("opus" in acceptList)
        assertTrue("aac" in acceptList)
        assertTrue("flac" in acceptList)
        assertTrue("aiff" in acceptList)
        assertTrue("ac-3" in acceptList)
        assertTrue(snapshot.supportsTier2Codec("ac-3"))
        assertFalse(snapshot.supportsTier2Codec("ape"))
        assertTrue(snapshot.drmSecureDecodersDetected)
        assertTrue(snapshot.experimentalRustLicenseNotes.contains("symphonia-adapter-libopus"))
        assertTrue(snapshot.experimentalRustLicenseNotes.contains("excluded"))
        assertTrue(snapshot.media3FfmpegModuleNote.contains("LGPL"))
    }

    @Test
    fun audioPathRouterSupportsDefaultAndExperimentalRustForAllFormats() {
        // Default: opus stays with ExoPlayer even if local, while AIFF/FLAC use Rust
        assertEquals(
            AudioEngineRoute.EXOPLAYER_STREAM,
            AudioPathRouter.selectRoute(
                trackId = "local:track_opus",
                resolvedUriString = "file:///storage/emulated/0/Music/track.opus",
                rustNativeLoaded = true,
                experimentalRustForAllFormats = false,
            ),
        )
        assertEquals(
            AudioEngineRoute.RUST_SYMPHONIA_OBOE,
            AudioPathRouter.selectRoute(
                trackId = "local:track_aiff",
                resolvedUriString = "file:///storage/emulated/0/Music/master.aiff",
                rustNativeLoaded = true,
                experimentalRustForAllFormats = false,
            ),
        )

        // Experimental enabled: local Opus/MP3/Vorbis route through Rust Symphonia -> Oboe
        assertEquals(
            AudioEngineRoute.RUST_SYMPHONIA_OBOE,
            AudioPathRouter.selectRoute(
                trackId = "local:track_opus",
                resolvedUriString = "file:///storage/emulated/0/Music/track.opus",
                rustNativeLoaded = true,
                experimentalRustForAllFormats = true,
            ),
        )
    }

    @Test
    fun unifiedBadgeAndBluetoothOutputNeverClaimBitPerfect() {
        val btCaps = AudioOutputCapabilitiesSnapshot(
            apiLevel = 34,
            hardwareSampleRateHz = 48_000,
            framesPerBuffer = 192,
            hasLowLatencyFeature = true,
            hasProAudioFeature = true,
            usbDacConnected = false,
            usbBitPerfectSupported = false,
            usbDeviceName = null,
            rustLibraryBundled = true,
            isBluetoothOutputActive = true,
        )
        assertEquals("Bluetooth (re-encoded)", btCaps.outputPathSummary())

        val nativeOverBt = QualityBadgeFormatter.formatLocalOrNative(
            codec = "FLAC",
            bitsPerSample = 24,
            sourceSampleRateHz = 96_000,
            outputSampleRateHz = 96_000,
            apiLevel = 34,
            isBitPerfectUsbActive = true,
            isLossless = true,
            viaRustOboe = true,
            isBluetoothOutput = true,
            transitionLabel = "Gapless",
        )
        assertFalse(nativeOverBt.contains("Bit-Perfect", ignoreCase = true))
        assertTrue(nativeOverBt.contains("Bluetooth (re-encoded)"))

        val transcodedBadge = QualityBadgeFormatter.formatUnifiedBadge(
            codec = "opus",
            bitrateKbps = 192,
            bitsPerSample = null,
            sampleRateHz = 48_000,
            pathLabel = "ExoPlayer",
            transition = TransitionKind.GAPLESS,
            isBluetoothOutput = false,
            isTranscoded = true,
        )
        assertEquals("Opus 192k · ExoPlayer · Transcoded", transcodedBadge)
    }

    @Test
    fun errorMapperProducesProtectedContentDecoderUnsupportedAndDecoderFailed() {
        val drmErr = PlaybackErrorMapper.mapErrorCode(
            errorCode = PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
            errorCodeName = "ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED",
            cause = null,
            backendUrl = "https://10.0.2.2:8443",
        )
        assertTrue(drmErr is PlaybackError.ProtectedContent)
        assertEquals("Protected content — can't play.", drmErr.userMessage)
        assertFalse(drmErr.canRetry)

        val unsupportedErr = PlaybackErrorMapper.mapErrorCode(
            errorCode = PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            errorCodeName = "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED",
            cause = IOException("audio/x-ape"),
            backendUrl = "https://10.0.2.2:8443",
        )
        assertTrue(unsupportedErr is PlaybackError.DecoderUnsupported)
        assertTrue(unsupportedErr is PlaybackError.UnsupportedAudioFormat)
        assertFalse(unsupportedErr.canRetry)

        val failedErr = PlaybackErrorMapper.mapErrorCode(
            errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            errorCodeName = "ERROR_CODE_DECODING_FAILED",
            cause = IOException("Corrupt bitstream"),
            backendUrl = "https://10.0.2.2:8443",
        )
        assertTrue(failedErr is PlaybackError.DecoderFailed)
    }

    @Test
    fun dspProcessorAppliesLoudnessFallbackChainAndSmoothAntiClickRamp() {
        val dsp = CadenceDspAudioProcessor()
        dsp.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        dsp.flush()

        // Priority: ReplayGain > stream loudness_db > r128FallbackDb
        dsp.setTrackLoudnessChain(replayGainDb = -3.0f, streamLoudnessDb = -8.0f, r128FallbackDb = -1.0f)
        val rgGain = dsp.currentCombinedLinearGain()
        dsp.setTrackLoudnessChain(replayGainDb = null, streamLoudnessDb = -8.0f, r128FallbackDb = -1.0f)
        val streamGain = dsp.currentCombinedLinearGain()
        dsp.setTrackLoudnessChain(replayGainDb = null, streamLoudnessDb = null, r128FallbackDb = -2.0f)
        val fallbackGain = dsp.currentCombinedLinearGain()

        assertTrue(rgGain < 1.0f)
        assertTrue(streamGain < 1.0f)
        assertTrue(fallbackGain < 1.0f)

        // Trigger 8ms anti-click ramp and process 10ms of constant full-scale-half PCM frames
        dsp.triggerAntiClickRamp(durationMs = 8)
        val totalFrames = 480
        val input = ByteBuffer.allocate(totalFrames * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(totalFrames) {
            input.putShort(16_000)
            input.putShort(16_000)
        }
        input.flip()
        dsp.queueInput(input)
        val out = dsp.getOutput().order(ByteOrder.LITTLE_ENDIAN)

        val firstSample = kotlin.math.abs(out.short.toInt())
        // Jump to near end of buffer
        out.position((totalFrames - 2) * 4)
        val lastSample = kotlin.math.abs(out.short.toInt())

        // First sample must start near zero (anti-click), while end reaches steady target
        assertTrue("Expected initial ramp near zero, got $firstSample", firstSample < 500)
        assertTrue("Expected final ramp near target >8000, got $lastSample", lastSample > 8_000)
    }

    @Test
    fun urlAndDiagnosticsRedactionSanitizesSignedParamsAndBackupRoundTripsNewFlags() {
        val rawUrl = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&sig=SECRET123&ip=203.0.113.5&pot=PO_ABC"
        val redacted = BackendClientFactory.redactSensitiveUrl(rawUrl)
        assertFalse(redacted.contains("SECRET123"))
        assertFalse(redacted.contains("203.0.113.5"))
        assertFalse(redacted.contains("PO_ABC"))
        assertTrue(redacted.contains("itag=251"))

        val redactedLog = CadenceDiagnosticsLog.redactSensitive("cookie=SESSION_XYZ signature=SIG999")
        assertFalse(redactedLog.contains("SESSION_XYZ"))
        assertFalse(redactedLog.contains("SIG999"))

        val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
        val snap = PersistedPreferencesSnapshot(
            allowServerTranscoding = true,
            rustEngineForAllFormats = true,
        )
        val decoded = json.decodeFromString<PersistedPreferencesSnapshot>(json.encodeToString(snap))
        assertTrue(decoded.allowServerTranscoding)
        assertTrue(decoded.rustEngineForAllFormats)
    }
}
