package com.example.playback

import com.example.BuildConfig
import com.example.data.contract.StreamQuality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ResolutionStrategy(
    val serializedName: String,
    val label: String,
    val description: String,
) {
    SERVER_FIRST(
        serializedName = "server_first",
        label = "Server first (Authorized API)",
        description = "Resolve authorized streams through FastAPI backend first; use local files directly.",
    ),
    LOCAL_OR_AUTHORIZED(
        serializedName = "local_or_authorized",
        label = "Local or authorized only",
        description = "Play local/downloaded files and authorized catalog streams; skip metadata-only remote lookups.",
    ),
    ON_DEVICE_POLICY(
        serializedName = "on_device_policy",
        label = "On-device policy first",
        description = "Prefer on-device host/policy verification and local cache before querying remote descriptors.",
    ),
}

data class PlaybackPreferencesState(
    val wifiQuality: StreamQuality = StreamQuality.HIGH,
    val mobileQuality: StreamQuality = StreamQuality.NORMAL,
    val backendBaseUrl: String = BuildConfig.BACKEND_BASE_URL,
    val includeMusicVideos: Boolean = false,
    val offlineModeEnabled: Boolean = false,
    val autoplayEnabled: Boolean = false,
    val animatedClipMode: com.example.ui.model.AnimatedClipMode = com.example.ui.model.AnimatedClipMode.WIFI_ONLY,
    val animatedClipAudioSync: Boolean = false,
    val lockScreenCoverEnabled: Boolean = true,
    val resumeOnDeviceConnect: Boolean = true,
    val startPlayingOnLaunch: Boolean = false,
    val keepPlayingOnTaskRemoved: Boolean = true,
    val preferredAudioOutputDeviceId: Int? = null,
    val songCacheMaxMb: Int = 512,
    val imageCacheMaxMb: Int = 128,
    val dsp: DspSettings = DspSettings(),
    val updaterRepoSlug: String = "cadence-audio/cadence",
    val allowServerTranscoding: Boolean = false,
    val rustEngineForAllFormats: Boolean = false,
    val resolutionStrategy: ResolutionStrategy = ResolutionStrategy.SERVER_FIRST,
)

/**
 * Process-wide reactive preferences shared between UI/ViewModel and CadencePlaybackService.
 * Hydrated and persisted via DataStore PreferencesRepository.
 */
object PlaybackPreferencesStore {
    private val _state = MutableStateFlow(PlaybackPreferencesState())
    val state: StateFlow<PlaybackPreferencesState> = _state.asStateFlow()

    fun setWifiQuality(quality: StreamQuality) {
        _state.update { it.copy(wifiQuality = quality) }
    }

    fun setMobileQuality(quality: StreamQuality) {
        _state.update { it.copy(mobileQuality = quality) }
    }

    fun setIncludeMusicVideos(enabled: Boolean) {
        _state.update { it.copy(includeMusicVideos = enabled) }
    }

    fun setOfflineModeEnabled(enabled: Boolean) {
        _state.update { it.copy(offlineModeEnabled = enabled) }
    }

    fun setAutoplayEnabled(enabled: Boolean) {
        _state.update { it.copy(autoplayEnabled = enabled) }
    }

    fun setAnimatedClipMode(mode: com.example.ui.model.AnimatedClipMode) {
        _state.update { it.copy(animatedClipMode = mode) }
    }

    fun setAnimatedClipAudioSync(enabled: Boolean) {
        _state.update { it.copy(animatedClipAudioSync = enabled) }
    }

    fun setLockScreenCoverEnabled(enabled: Boolean) {
        _state.update { it.copy(lockScreenCoverEnabled = enabled) }
    }

    fun setResumeOnDeviceConnect(enabled: Boolean) {
        _state.update { it.copy(resumeOnDeviceConnect = enabled) }
    }

    fun setStartPlayingOnLaunch(enabled: Boolean) {
        _state.update { it.copy(startPlayingOnLaunch = enabled) }
    }

    fun setKeepPlayingOnTaskRemoved(enabled: Boolean) {
        _state.update { it.copy(keepPlayingOnTaskRemoved = enabled) }
    }

    fun setPreferredAudioOutputDeviceId(deviceId: Int?) {
        _state.update { it.copy(preferredAudioOutputDeviceId = deviceId) }
    }

    fun setCacheLimits(songMaxMb: Int, imageMaxMb: Int) {
        _state.update {
            it.copy(
                songCacheMaxMb = songMaxMb.coerceIn(128, 4096),
                imageCacheMaxMb = imageMaxMb.coerceIn(32, 512),
            )
        }
    }

    fun replaceDspSettings(dsp: DspSettings) {
        _state.update { it.copy(dsp = dsp.clamped()) }
    }

    fun setEqEnabled(enabled: Boolean) {
        _state.update { it.copy(dsp = it.dsp.copy(eqEnabled = enabled).clamped()) }
    }

    fun selectEqPreset(preset: EqPreset) {
        _state.update { current ->
            val gains = if (preset == EqPreset.CUSTOM) {
                current.dsp.bandGainsDb
            } else {
                preset.defaultGainsDb()
            }
            val preamp = if (preset == EqPreset.CUSTOM) {
                current.dsp.preampDb
            } else {
                preset.defaultPreampDb()
            }
            current.copy(
                dsp = current.dsp.copy(
                    eqEnabled = if (preset != EqPreset.FLAT) true else current.dsp.eqEnabled,
                    eqPreset = preset,
                    bandGainsDb = gains,
                    preampDb = preamp,
                ).clamped(),
            )
        }
    }

    fun setEqBandGain(bandIndex: Int, gainDb: Float) {
        if (bandIndex !in 0..9) return
        _state.update { current ->
            val updatedBands = current.dsp.bandGainsDb.toMutableList()
            while (updatedBands.size < 10) updatedBands.add(0f)
            updatedBands[bandIndex] = gainDb.coerceIn(-12f, 12f)
            current.copy(
                dsp = current.dsp.copy(
                    eqEnabled = true,
                    eqPreset = EqPreset.CUSTOM,
                    bandGainsDb = updatedBands,
                ).clamped(),
            )
        }
    }

    fun setBassBoostDb(db: Float) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    bassBoostDb = db.coerceIn(0f, 12f),
                    eqEnabled = if (db > 0.1f) true else current.dsp.eqEnabled,
                ).clamped(),
            )
        }
    }

    fun setPreampDb(db: Float) {
        _state.update { it.copy(dsp = it.dsp.copy(preampDb = db).clamped()) }
    }

    fun setLoudnessNormalization(enabled: Boolean) {
        _state.update { it.copy(dsp = it.dsp.copy(loudnessNormalizationEnabled = enabled)) }
    }

    fun setGaplessEnabled(enabled: Boolean) {
        _state.update { it.copy(dsp = it.dsp.copy(gaplessEnabled = enabled)) }
    }

    fun setCrossfadeSeconds(seconds: Int) {
        _state.update {
            it.copy(dsp = it.dsp.copy(crossfadeSeconds = seconds.coerceIn(0, 12)))
        }
    }

    fun setBitPerfectUsbRequested(enabled: Boolean) {
        _state.update {
            it.copy(dsp = it.dsp.copy(bitPerfectUsbRequested = enabled))
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        _state.update {
            it.copy(dsp = it.dsp.copy(playbackSpeed = speed).clamped())
        }
    }

    fun setPlaybackPitch(pitch: Float) {
        _state.update {
            it.copy(dsp = it.dsp.copy(playbackPitch = pitch).clamped())
        }
    }

    fun setSpatial8dEnabled(enabled: Boolean) {
        _state.update {
            it.copy(dsp = it.dsp.copy(spatial8dEnabled = enabled).clamped())
        }
    }

    fun setSpatial8dIntensity(intensity: Float) {
        _state.update {
            it.copy(dsp = it.dsp.copy(spatial8dIntensity = intensity).clamped())
        }
    }

    fun setSpatial8dSpeedHz(speedHz: Float) {
        _state.update {
            it.copy(dsp = it.dsp.copy(spatial8dSpeedHz = speedHz).clamped())
        }
    }

    fun resetSpatial8d() {
        _state.update {
            it.copy(dsp = it.dsp.resetSpatial8d().clamped())
        }
    }

    fun setDjModeEnabled(enabled: Boolean) {
        _state.update {
            it.copy(dsp = it.dsp.copy(djModeEnabled = enabled).clamped())
        }
    }

    fun setDjTransitionDurationSeconds(seconds: Int) {
        _state.update {
            it.copy(dsp = it.dsp.copy(djTransitionDurationSeconds = seconds).clamped())
        }
    }

    fun setDjBpmAwareEnabled(enabled: Boolean) {
        _state.update {
            it.copy(dsp = it.dsp.copy(djBpmAwareEnabled = enabled).clamped())
        }
    }

    fun resetDjMode() {
        _state.update {
            it.copy(dsp = it.dsp.resetDjMode().clamped())
        }
    }

    fun setUpdaterRepoSlug(slug: String) {
        val cleaned = slug.trim().ifBlank { "cadence-audio/cadence" }
        _state.update { it.copy(updaterRepoSlug = cleaned) }
    }

    fun setAllowServerTranscoding(enabled: Boolean) {
        _state.update { it.copy(allowServerTranscoding = enabled) }
    }

    fun setRustEngineForAllFormats(enabled: Boolean) {
        _state.update { it.copy(rustEngineForAllFormats = enabled) }
    }

    fun setResolutionStrategy(strategy: ResolutionStrategy) {
        _state.update { it.copy(resolutionStrategy = strategy) }
    }

    fun activeQualityFor(transport: NetworkTransport): StreamQuality = when (transport) {
        NetworkTransport.WIFI_UNMETERED -> _state.value.wifiQuality
        NetworkTransport.MOBILE_METERED -> _state.value.mobileQuality
        NetworkTransport.OFFLINE -> _state.value.mobileQuality
    }
}
