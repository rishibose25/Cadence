package com.example

import com.example.core.ffi.CadenceEngineBackend
import com.example.core.ffi.RustCoreBridge
import com.example.data.contract.MusicTrackDto
import com.example.data.contract.PodcastEpisodeDto
import com.example.data.contract.ResultType
import com.example.data.contract.SourceType
import com.example.data.contract.TrackDto
import com.example.data.local.OfflineDownloadManager
import com.example.data.local.PersistedPreferencesSnapshot
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.playback.AudioEngineRoute
import com.example.playback.AudioPathRouter
import com.example.playback.DspSettings
import com.example.playback.EQ_BAND_FREQS_HZ
import com.example.playback.EqPreset
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.SystemEqHardwareEffect
import com.example.playback.SystemEqHardwareFactory
import com.example.playback.SystemEqualizerController
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EqPresetsAndDspRoutingTest {

    private val requiredPresets = listOf(
        EqPreset.FLAT,
        EqPreset.ACOUSTIC,
        EqPreset.BASS_BOOST,
        EqPreset.CLASSICAL,
        EqPreset.DANCE_ELECTRONIC,
        EqPreset.HIP_HOP,
        EqPreset.JAZZ,
        EqPreset.PODCAST_VOICE,
        EqPreset.POP,
        EqPreset.ROCK,
    )

    @Test
    fun presetIdsAreUniqueAcrossAllPresets() {
        val allPresets = EqPreset.entries
        val ids = allPresets.map { it.presetId }
        val uniqueIds = ids.toSet()

        assertEquals("Every preset must have a unique ID", ids.size, uniqueIds.size)

        // Verify all 10 required presets are present with their expected documented IDs
        assertEquals("flat", EqPreset.FLAT.presetId)
        assertEquals("acoustic", EqPreset.ACOUSTIC.presetId)
        assertEquals("bass_boost", EqPreset.BASS_BOOST.presetId)
        assertEquals("classical", EqPreset.CLASSICAL.presetId)
        assertEquals("dance_electronic", EqPreset.DANCE_ELECTRONIC.presetId)
        assertEquals("hip_hop", EqPreset.HIP_HOP.presetId)
        assertEquals("jazz", EqPreset.JAZZ.presetId)
        assertEquals("podcast_voice", EqPreset.PODCAST_VOICE.presetId)
        assertEquals("pop", EqPreset.POP.presetId)
        assertEquals("rock", EqPreset.ROCK.presetId)
    }

    @Test
    fun everyPresetHasExactlyTenValidBandValues() {
        assertEquals("Reference frequency bands must count exactly 10", 10, EQ_BAND_FREQS_HZ.size)

        for (preset in requiredPresets) {
            val gains = preset.defaultGainsDb()
            assertEquals("Preset ${preset.label} must have exactly 10 band gains", 10, gains.size)

            for (i in gains.indices) {
                val gain = gains[i]
                assertTrue(
                    "Band $i (${EQ_BAND_FREQS_HZ[i]} Hz) gain $gain dB in ${preset.label} must be inside supported range [-12 dB, +12 dB]",
                    gain >= -12f && gain <= 12f,
                )
            }
        }
    }

    @Test
    fun flatPresetIsNeutral() {
        val flatGains = EqPreset.FLAT.defaultGainsDb()
        assertEquals(10, flatGains.size)
        for (g in flatGains) {
            assertEquals("Flat preset bands must all be exactly 0 dB", 0f, g, 0.0001f)
        }
        assertEquals("Flat preamp must be 0 dB", 0f, EqPreset.FLAT.defaultPreampDb(), 0.0001f)
    }

    @Test
    fun preampValuesAreInRangeAndProvideHeadroom() {
        for (preset in requiredPresets) {
            val preamp = preset.defaultPreampDb()
            assertTrue(
                "Preamp $preamp dB for ${preset.label} must be within supported range [-12 dB, 0 dB] to avoid clipping",
                preamp in -12f..0f,
            )

            // When gains contain positive boosts, verify negative preamp headroom is provided
            val maxBoost = preset.defaultGainsDb().maxOrNull() ?: 0f
            if (maxBoost > 2f) {
                assertTrue(
                    "Preset ${preset.label} with boost +${maxBoost}dB must supply negative preamp headroom",
                    preamp < 0f,
                )
            }
        }
    }

    @Test
    fun sharedContractJsonMatchesKotlinPresetDefinitionsExactly() {
        val contractFile = listOf(
            File("../contracts/eq_presets.json"),
            File("contracts/eq_presets.json"),
        ).firstOrNull { it.exists() }

        assertNotNull("Shared contracts/eq_presets.json must exist", contractFile)
        val root = Json.parseToJsonElement(contractFile!!.readText()).jsonObject
        val contractFreqs = root.getValue("band_frequencies_hz").jsonArray.map { it.jsonPrimitive.content.toInt() }
        assertEquals(EQ_BAND_FREQS_HZ, contractFreqs)

        val presetsArray = root.getValue("presets").jsonArray
        assertEquals("Shared contract must define all 10 built-in presets", 10, presetsArray.size)

        val seenIds = mutableSetOf<String>()
        for (item in presetsArray) {
            val obj = item.jsonObject
            val id = obj.getValue("id").jsonPrimitive.content
            assertTrue("Duplicate preset id in contract: $id", seenIds.add(id))

            val preset = EqPreset.fromSerialized(id)
            assertEquals("Contract preset ID $id must resolve to matching Kotlin EqPreset", id, preset.presetId)

            val contractGains = obj.getValue("band_gains_db").jsonArray.map { it.jsonPrimitive.float }
            val contractPreamp = obj.getValue("preamp_db").jsonPrimitive.float
            assertEquals("10 bands required for $id", 10, contractGains.size)
            assertEquals("Gains mismatch for $id", contractGains, preset.defaultGainsDb())
            assertEquals("Preamp mismatch for $id", contractPreamp, preset.defaultPreampDb(), 0.0001f)
        }
    }

    @Test
    fun selectingPresetUpdatesActivePlaybackPathSettings() {
        // Test Acoustic preset selection
        PlaybackPreferencesStore.selectEqPreset(EqPreset.ACOUSTIC)
        val acousticState = PlaybackPreferencesStore.state.value.dsp
        assertEquals(EqPreset.ACOUSTIC, acousticState.eqPreset)
        assertTrue(acousticState.eqEnabled)
        assertEquals(EqPreset.ACOUSTIC.defaultGainsDb(), acousticState.bandGainsDb)
        assertEquals(EqPreset.ACOUSTIC.defaultPreampDb(), acousticState.preampDb, 0.001f)

        // Test Dance / Electronic selection
        PlaybackPreferencesStore.selectEqPreset(EqPreset.DANCE_ELECTRONIC)
        val electronicState = PlaybackPreferencesStore.state.value.dsp
        assertEquals(EqPreset.DANCE_ELECTRONIC, electronicState.eqPreset)
        assertEquals(EqPreset.DANCE_ELECTRONIC.defaultGainsDb(), electronicState.bandGainsDb)
        assertEquals(EqPreset.DANCE_ELECTRONIC.defaultPreampDb(), electronicState.preampDb, 0.001f)

        // Test Hip-Hop selection
        PlaybackPreferencesStore.selectEqPreset(EqPreset.HIP_HOP)
        val hipHopState = PlaybackPreferencesStore.state.value.dsp
        assertEquals(EqPreset.HIP_HOP, hipHopState.eqPreset)
        assertEquals(6.0f, hipHopState.bandGainsDb[0], 0.001f)

        // Test Podcast / Voice selection
        PlaybackPreferencesStore.selectEqPreset(EqPreset.PODCAST_VOICE)
        val voiceState = PlaybackPreferencesStore.state.value.dsp
        assertEquals(EqPreset.PODCAST_VOICE, voiceState.eqPreset)
        assertEquals(-4.0f, voiceState.bandGainsDb[0], 0.001f)

        // Reset to Flat
        PlaybackPreferencesStore.selectEqPreset(EqPreset.FLAT)
        PlaybackPreferencesStore.setEqEnabled(false)
        assertEquals(EqPreset.FLAT, PlaybackPreferencesStore.state.value.dsp.eqPreset)
    }

    @Test
    fun selectingPresetUpdatesRustBiquadPlaybackPath() {
        val capturedCommands = mutableListOf<String>()
        val fakeBackend = object : CadenceEngineBackend {
            override fun helloJson(caller: String): String = "{}"
            override fun probeAudioJson(path: String): String = "{}"
            override fun engineCommandJson(cmdJson: String): String {
                capturedCommands.add(cmdJson)
                return """{"is_playing":true,"is_active":true,"track_id":"local:flac1","position_ms":1000,"duration_ms":200000,"output_sample_rate_hz":48000,"is_exclusive_mode":false,"is_bit_perfect_usb":false,"is_resampled":false,"quality_badge":"FLAC 24/96","transition_kind":"Gapless"}"""
            }
        }

        RustCoreBridge.setTestEngineBackendOverride(fakeBackend)
        try {
            val presetsToVerify = listOf(
                EqPreset.HIP_HOP,
                EqPreset.PODCAST_VOICE,
                EqPreset.ROCK,
                EqPreset.FLAT,
            )
            for (preset in presetsToVerify) {
                PlaybackPreferencesStore.selectEqPreset(preset)
                val dsp = PlaybackPreferencesStore.state.value.dsp
                val result = RustCoreBridge.updateDsp(dsp)
                assertTrue("Rust updateDsp must succeed for ${preset.label}", result.isSuccess)

                val payload = Json.parseToJsonElement(capturedCommands.last()).jsonObject
                assertEquals("update_dsp", payload.getValue("op").jsonPrimitive.content)
                val cfg = payload.getValue("config").jsonObject
                assertEquals(preset.presetId, cfg.getValue("preset").jsonPrimitive.content)
                assertEquals(
                    preset.defaultPreampDb(),
                    cfg.getValue("preamp_db").jsonPrimitive.float,
                    0.001f,
                )
                val sentGains = cfg.getValue("band_gains_db").jsonArray.map { it.jsonPrimitive.float }
                assertEquals(preset.defaultGainsDb(), sentGains)
            }
        } finally {
            RustCoreBridge.setTestEngineBackendOverride(null)
            PlaybackPreferencesStore.selectEqPreset(EqPreset.FLAT)
            PlaybackPreferencesStore.setEqEnabled(false)
        }
    }

    @Test
    fun exoPlayerSystemEqualizerMapsHardwareBandsAccuratelyAndPreventsDoubleEq() {
        // 1. Typical 5-band Android hardware Equalizer: must report 5/10 hardware bands honestly
        val fake5BandEffect = FakeSystemEqHardwareEffect(
            centerFreqsHz = listOf(60, 230, 910, 3600, 14000),
            rangeMb = -1500 to 1500,
        )
        val controller5Band = SystemEqualizerController(
            hardwareFactory = object : SystemEqHardwareFactory {
                override fun createForSession(audioSessionId: Int): SystemEqHardwareEffect = fake5BandEffect
            },
        )

        val bassBoostDsp = DspSettings(
            eqEnabled = true,
            eqPreset = EqPreset.BASS_BOOST,
            bandGainsDb = EqPreset.BASS_BOOST.defaultGainsDb(),
            preampDb = EqPreset.BASS_BOOST.defaultPreampDb(),
            bassBoostDb = 3.0f,
        )
        controller5Band.attachToSession(42, bassBoostDsp)
        assertTrue(fake5BandEffect.enabled)
        assertTrue(controller5Band.currentStatus.isAvailable)
        assertTrue(controller5Band.currentStatus.isEnabled)
        assertEquals(EqPreset.BASS_BOOST, controller5Band.currentStatus.presetApplied)
        assertEquals(5, controller5Band.currentStatus.supportedBandsCount)
        assertEquals(5, controller5Band.currentStatus.unsupportedBandsCount)
        assertTrue(controller5Band.currentStatus.summaryLabel().contains("5/10 hardware bands"))
        // 60 Hz maps to nearest 62 Hz band (+4.5 dB => 450 mB)
        assertEquals(450.toShort(), fake5BandEffect.bandLevelsMb[0])
        assertTrue(fake5BandEffect.bassBoostEnabled)

        // Switching preset to Podcast / Voice updates active ExoPlayer bands immediately
        val voiceDsp = DspSettings(
            eqEnabled = true,
            eqPreset = EqPreset.PODCAST_VOICE,
            bandGainsDb = EqPreset.PODCAST_VOICE.defaultGainsDb(),
            preampDb = EqPreset.PODCAST_VOICE.defaultPreampDb(),
            bassBoostDb = 0f,
        )
        controller5Band.applySettings(voiceDsp)
        assertEquals(EqPreset.PODCAST_VOICE, controller5Band.currentStatus.presetApplied)
        // 60 Hz maps to 62 Hz (-2.5 dB => -250 mB), 910 Hz maps to 1000 Hz (+4.0 dB => 400 mB)
        assertEquals((-250).toShort(), fake5BandEffect.bandLevelsMb[0])
        assertEquals(400.toShort(), fake5BandEffect.bandLevelsMb[2])
        assertFalse(fake5BandEffect.bassBoostEnabled)

        // Anti-double-EQ: when Rust/Oboe takes over playback, system EQ must be bypassed
        controller5Band.suspendForExternalDsp(EqPreset.ROCK)
        assertFalse("System EQ must be disabled when Rust biquad EQ owns playback", fake5BandEffect.enabled)
        assertFalse(fake5BandEffect.bassBoostEnabled)
        assertFalse(controller5Band.currentStatus.isEnabled)

        // 2. Device where hardware AudioEffect throws (unsupported): must NOT claim EQ is active
        val unavailableController = SystemEqualizerController(
            hardwareFactory = object : SystemEqHardwareFactory {
                override fun createForSession(audioSessionId: Int): SystemEqHardwareEffect {
                    throw UnsupportedOperationException("No hardware EQ effect")
                }
            },
        )
        unavailableController.attachToSession(99, bassBoostDsp)
        assertFalse(unavailableController.currentStatus.isAvailable)
        assertFalse(unavailableController.currentStatus.isEnabled)
        assertNotNull(unavailableController.currentStatus.unsupportedReason)
        assertFalse(unavailableController.currentStatus.summaryLabel().contains("Active"))

        // 3. Invalid session ID reports unavailable
        val invalidController = SystemEqualizerController()
        invalidController.attachToSession(-1, bassBoostDsp)
        assertFalse(invalidController.currentStatus.isAvailable)
        assertNotNull(invalidController.currentStatus.unsupportedReason)

        // 4. AudioPathRouter isolates local lossless -> Rust biquad EQ and remote streams -> ExoPlayer system EQ
        val rustRoute = AudioPathRouter.selectRoute(
            trackId = "local:lossless_sample",
            resolvedUriString = "file:///storage/emulated/0/Music/track.flac",
            rustNativeLoaded = true,
        )
        assertEquals(AudioEngineRoute.RUST_SYMPHONIA_OBOE, rustRoute)

        val exoRoute = AudioPathRouter.selectRoute(
            trackId = "licensed:stream_123",
            resolvedUriString = "https://audio.licensed-catalog.example/stream.mp4",
            rustNativeLoaded = true,
        )
        assertEquals(AudioEngineRoute.EXOPLAYER_STREAM, exoRoute)
    }

    @Test
    fun preferencesSnapshotRestoresDocumentedPresetsAndAliases() {
        val snapshotAcoustic = PersistedPreferencesSnapshot(
            eqPreset = "acoustic",
            eqEnabled = true,
        ).toDspSettings()
        assertEquals(EqPreset.ACOUSTIC, snapshotAcoustic.eqPreset)

        val snapshotElectronicAlias = PersistedPreferencesSnapshot(
            eqPreset = "electronic",
            eqEnabled = true,
        ).toDspSettings()
        assertEquals(EqPreset.DANCE_ELECTRONIC, snapshotElectronicAlias.eqPreset)

        val snapshotVoiceAlias = PersistedPreferencesSnapshot(
            eqPreset = "vocal",
            eqEnabled = true,
        ).toDspSettings()
        assertEquals(EqPreset.PODCAST_VOICE, snapshotVoiceAlias.eqPreset)
    }

    @Test
    fun musicTrackAndPodcastEpisodeModelsAreDistinct() {
        val musicTrack: MusicTrackDto = TrackDto(
            id = "ytm:video123",
            source = SourceType.YOUTUBE_MUSIC,
            sourceId = "video123",
            resultType = ResultType.SONG,
            title = "Midnight Echo",
            durationSeconds = 210,
        )
        assertEquals("ytm:video123", musicTrack.id)
        assertEquals(ResultType.SONG, musicTrack.resultType)

        val podcastEpisode = PodcastEpisodeDto(
            id = "podcast:ep101",
            source = SourceType.YOUTUBE_MUSIC,
            sourceId = "ep101",
            showId = "podcast:show1",
            showTitle = "Audio Engineering Deep Dive",
            title = "Episode 101: Biquad Filters",
            durationSeconds = 3600,
            audioFeedUrl = "https://audio.licensed-catalog.example/podcasts/ep101.m4a",
        )
        assertEquals("podcast:ep101", podcastEpisode.id)
        assertNotNull(podcastEpisode.audioFeedUrl)
        assertTrue(podcastEpisode.audioFeedUrl!!.startsWith("https://"))
    }

    @Test
    fun youtubeDownloadsAreDisallowedAndApiKeyIsNotInBuildConfigOrLogs() {
        // E10: yt:/ytm: downloads are permitted through the self-hosted yt-dlp backend
        // proxy (StreamResolver marks those entries offlinePermitted); the legacy
        // disallowed-check now delegates to isDownloadBlocked.
        assertFalse(OfflineDownloadManager.isDownloadBlocked("ytm:dQw4w9WgXcQ"))
        assertFalse(OfflineDownloadManager.isDownloadBlocked("yt:abc12345678"))
        assertTrue(OfflineDownloadManager.isYtdlpDownloadable("ytm:dQw4w9WgXcQ"))
        assertTrue(OfflineDownloadManager.isYtdlpDownloadable("yt:abc12345678"))
        assertFalse(OfflineDownloadManager.isYtdlpDownloadable("local:song_01"))
        assertFalse(OfflineDownloadManager.isDownloadBlocked("local:song_01"))
        assertFalse(OfflineDownloadManager.isDownloadBlocked("licensed:track_01"))
        assertFalse(OfflineDownloadManager.isDownloadBlocked("rss_ep:abcd1234"))
        assertTrue(OfflineDownloadManager.isDownloadBlocked(""))

        // Android BuildConfig must never embed YOUTUBE_DATA_API_KEY or YOUTUBE_API_KEY
        val buildConfigFieldNames = BuildConfig::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("YOUTUBE_DATA_API_KEY must never be compiled into Android BuildConfig", "YOUTUBE_DATA_API_KEY" in buildConfigFieldNames)
        assertFalse("CADENCE_YOUTUBE_DATA_API_KEY must never be compiled into Android BuildConfig", "CADENCE_YOUTUBE_DATA_API_KEY" in buildConfigFieldNames)
        assertFalse("YOUTUBE_API_KEY must never be compiled into Android BuildConfig", "YOUTUBE_API_KEY" in buildConfigFieldNames)
        assertFalse("CADENCE_YOUTUBE_API_KEY must never be compiled into Android BuildConfig", "CADENCE_YOUTUBE_API_KEY" in buildConfigFieldNames)

        // Diagnostics log must redact any accidental Google API keys or X-Goog-Api-Key headers
        val sampleFakeKey = "AIzaSyFakeTestKeyForRedactionCheck123456"
        val redacted = CadenceDiagnosticsLog.redactSensitive(
            "Request failed with X-Goog-Api-Key: $sampleFakeKey and raw $sampleFakeKey",
        )
        assertFalse("Raw API key must never appear in diagnostic logs", redacted.contains(sampleFakeKey))
        assertTrue(redacted.contains("[REDACTED"))
    }

    @Test
    fun backendUrlRejectsDirectGoogleYouTubeApiAndRepairsStoredUrl() {
        val factory = com.example.data.remote.BackendClientFactory
        assertTrue(factory.isDisallowedDirectYouTubeApiUrl("https://youtube.googleapis.com/youtube/v3"))
        assertTrue(factory.isDisallowedDirectYouTubeApiUrl("https://www.googleapis.com/youtube/v3"))
        assertTrue(factory.isDisallowedDirectYouTubeApiUrl("https://www.youtube.com"))
        assertFalse(factory.isDisallowedDirectYouTubeApiUrl("http://10.0.2.2:8000"))
        assertFalse(factory.isDisallowedDirectYouTubeApiUrl("https://cadence-backend.example.run.app"))

        val rejected = runCatching {
            factory.normalizeBaseUrl("https://youtube.googleapis.com/youtube/v3")
        }
        assertTrue("Direct Google YouTube API URL must be rejected as FastAPI endpoint", rejected.isFailure)

        assertEquals(
            "http://10.0.2.2:8000/",
            factory.normalizeBaseUrl("http://10.0.2.2:8000"),
        )
        assertEquals(
            "http://10.0.2.2:8000",
            factory.sanitizeStoredBaseUrl(
                "https://youtube.googleapis.com/youtube/v3",
                fallback = "http://10.0.2.2:8000",
            ),
        )
    }

    private class FakeSystemEqHardwareEffect(
        private val centerFreqsHz: List<Int>,
        private val rangeMb: Pair<Int, Int>,
    ) : SystemEqHardwareEffect {
        override val numberOfBands: Int = centerFreqsHz.size
        override val bandLevelRangeMb: Pair<Int, Int> = rangeMb
        override var enabled: Boolean = false
        val bandLevelsMb: MutableList<Short> = MutableList(centerFreqsHz.size) { 0 }
        var bassBoostEnabled: Boolean = false
        var bassBoostStrength: Short = 0
        var released: Boolean = false

        override fun getCenterFreqHz(bandIndex: Int): Int = centerFreqsHz[bandIndex]

        override fun setBandLevelMb(bandIndex: Int, levelMb: Short) {
            bandLevelsMb[bandIndex] = levelMb
        }

        override fun setBassBoost(enabled: Boolean, strength: Short) {
            bassBoostEnabled = enabled
            bassBoostStrength = strength
        }

        override fun release() {
            released = true
            enabled = false
        }
    }
}
