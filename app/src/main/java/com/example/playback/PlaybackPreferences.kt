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
    val effectsProfiles: AudioEffectsProfileState = AudioEffectsProfileState(),
    val updaterRepoSlug: String = "cadence-audio/cadence",
    val lastFmScrobblingEnabled: Boolean = false,
    val ytMusicSyncEnabled: Boolean = false,
    val allowServerTranscoding: Boolean = false,
    val rustEngineForAllFormats: Boolean = false,
    val preferInnerTubeResolver: Boolean = true,
    val preferDirectInnerTube: Boolean = true,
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
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    eqEnabled = enabled,
                    effectsEnabled = if (enabled && !current.dsp.useSystemEqualizer) true else current.dsp.effectsEnabled,
                    bitPerfectUsbRequested = if (enabled) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setEffectsEnabled(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    effectsEnabled = enabled,
                    useSystemEqualizer = if (enabled) false else current.dsp.useSystemEqualizer,
                    bitPerfectUsbRequested = if (enabled) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setUseSystemEqualizer(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    useSystemEqualizer = enabled,
                    // Mutually exclusive with Cadence internal effects & Bit-Perfect mode.
                    effectsEnabled = if (enabled) false else current.dsp.effectsEnabled,
                    spatial8dEnabled = if (enabled) false else current.dsp.spatial8dEnabled,
                    bitPerfectUsbRequested = if (enabled) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setAutoHeadroomEnabled(enabled: Boolean) {
        _state.update { it.copy(dsp = it.dsp.copy(autoHeadroomEnabled = enabled).clamped()) }
    }

    fun setLimiterEnabled(enabled: Boolean) {
        _state.update { it.copy(dsp = it.dsp.copy(limiterEnabled = enabled).clamped()) }
    }

    fun setLimiterCeilingDb(db: Float) {
        _state.update { it.copy(dsp = it.dsp.copy(limiterCeilingDb = db).clamped()) }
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
            val enableEq = if (preset != EqPreset.FLAT) true else current.dsp.eqEnabled
            current.copy(
                dsp = current.dsp.copy(
                    eqEnabled = enableEq,
                    effectsEnabled = if (enableEq && !current.dsp.useSystemEqualizer) true else current.dsp.effectsEnabled,
                    bitPerfectUsbRequested = if (enableEq) false else current.dsp.bitPerfectUsbRequested,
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
                    effectsEnabled = if (!current.dsp.useSystemEqualizer) true else current.dsp.effectsEnabled,
                    bitPerfectUsbRequested = false,
                    eqPreset = EqPreset.CUSTOM,
                    bandGainsDb = updatedBands,
                ).clamped(),
            )
        }
    }

    fun setBassBoostDb(db: Float) {
        _state.update { current ->
            val enableEq = if (db > 0.1f) true else current.dsp.eqEnabled
            current.copy(
                dsp = current.dsp.copy(
                    bassBoostDb = db.coerceIn(0f, 12f),
                    eqEnabled = enableEq,
                    effectsEnabled = if (db > 0.1f && !current.dsp.useSystemEqualizer) true else current.dsp.effectsEnabled,
                    bitPerfectUsbRequested = if (db > 0.1f) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setPreampDb(db: Float) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    preampDb = db,
                    bitPerfectUsbRequested = if (kotlin.math.abs(db) > 0.05f) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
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
        _state.update { current ->
            if (enabled) {
                // Bit-Perfect mode is strictly mutually exclusive with audio effects, System EQ, and Spatializer.
                current.copy(
                    dsp = current.dsp.copy(
                        bitPerfectUsbRequested = true,
                        effectsEnabled = false,
                        eqEnabled = false,
                        bassBoostDb = 0f,
                        preampDb = 0f,
                        spatial8dEnabled = false,
                        useSystemEqualizer = false,
                        stereoWidth = 1.0f,
                        balance = 0.0f,
                        reverbMode = ReverbMode.OFF,
                        delayEnabled = false,
                        voiceClarityEnabled = false,
                        crossfeedEnabled = false,
                        loudnessEnhancerEnabled = false,
                        systemSpatializerEnabled = false,
                        playbackSpeed = 1.0f,
                        playbackPitch = 1.0f,
                    ).clamped(),
                )
            } else {
                current.copy(dsp = current.dsp.copy(bitPerfectUsbRequested = false))
            }
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    playbackSpeed = speed,
                    bitPerfectUsbRequested = if (kotlin.math.abs(speed - 1.0f) > 0.01f) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setPlaybackPitch(pitch: Float) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    playbackPitch = pitch,
                    bitPerfectUsbRequested = if (kotlin.math.abs(pitch - 1.0f) > 0.01f) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setSpatial8dEnabled(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    spatial8dEnabled = enabled,
                    effectsEnabled = if (enabled) true else current.dsp.effectsEnabled,
                    useSystemEqualizer = if (enabled) false else current.dsp.useSystemEqualizer,
                    systemSpatializerEnabled = if (enabled) false else current.dsp.systemSpatializerEnabled,
                    bitPerfectUsbRequested = if (enabled) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setSpatial8dIntensity(intensity: Float) {
        _state.update {
            it.copy(dsp = it.dsp.copy(spatial8dIntensity = intensity).clamped())
        }
    }

    fun setSpatial8dSpeedHz(speedHz: Float) {
        val clampedHz = speedHz.coerceIn(Spatial8dConfig.MIN_SPEED_HZ, Spatial8dConfig.MAX_SPEED_HZ)
        val periodSec = (1.0f / clampedHz).coerceIn(6.0f, 30.0f)
        _state.update {
            it.copy(
                dsp = it.dsp.copy(
                    spatial8dSpeedHz = clampedHz,
                    spatial8dPeriodSec = periodSec,
                ).clamped(),
            )
        }
    }

    fun setSpatial8dPeriodSec(periodSec: Float) {
        val clampedPeriod = periodSec.coerceIn(6.0f, 30.0f)
        _state.update {
            it.copy(
                dsp = it.dsp.copy(
                    spatial8dPeriodSec = clampedPeriod,
                    spatial8dSpeedHz = (1.0f / clampedPeriod).coerceIn(
                        Spatial8dConfig.MIN_SPEED_HZ,
                        Spatial8dConfig.MAX_SPEED_HZ,
                    ),
                ).clamped(),
            )
        }
    }

    fun setSpatial8dDirection(direction: Spatial8dDirection) {
        _state.update {
            it.copy(dsp = it.dsp.copy(spatial8dDirection = direction).clamped())
        }
    }

    fun setStereoWidth(width: Float) {
        _state.update { current ->
            val modified = kotlin.math.abs(width - 1.0f) > 0.01f
            current.copy(
                dsp = current.dsp.copy(
                    stereoWidth = width,
                    effectsEnabled = if (modified && !current.dsp.useSystemEqualizer) true else current.dsp.effectsEnabled,
                    bitPerfectUsbRequested = if (modified) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setBalance(balance: Float) {
        _state.update { current ->
            val modified = kotlin.math.abs(balance) > 0.01f
            current.copy(
                dsp = current.dsp.copy(
                    balance = balance,
                    effectsEnabled = if (modified && !current.dsp.useSystemEqualizer) true else current.dsp.effectsEnabled,
                    bitPerfectUsbRequested = if (modified) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setReverbMode(mode: ReverbMode) {
        _state.update { current ->
            val active = mode != ReverbMode.OFF
            current.copy(
                dsp = current.dsp.copy(
                    reverbMode = mode,
                    effectsEnabled = if (active) true else current.dsp.effectsEnabled,
                    useSystemEqualizer = if (active) false else current.dsp.useSystemEqualizer,
                    bitPerfectUsbRequested = if (active) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setReverbParams(mix: Float, roomSize: Float, damping: Float) {
        _state.update {
            it.copy(
                dsp = it.dsp.copy(
                    reverbMix = mix,
                    reverbRoomSize = roomSize,
                    reverbDamping = damping,
                ).clamped(),
            )
        }
    }

    fun setDelayEnabled(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    delayEnabled = enabled,
                    effectsEnabled = if (enabled) true else current.dsp.effectsEnabled,
                    useSystemEqualizer = if (enabled) false else current.dsp.useSystemEqualizer,
                    bitPerfectUsbRequested = if (enabled) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setDelayParams(timeMs: Float, feedback: Float, mix: Float, pingPong: Boolean) {
        _state.update {
            it.copy(
                dsp = it.dsp.copy(
                    delayTimeMs = timeMs,
                    delayFeedback = feedback,
                    delayMix = mix,
                    delayPingPong = pingPong,
                ).clamped(),
            )
        }
    }

    fun setVoiceClarityEnabled(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    voiceClarityEnabled = enabled,
                    effectsEnabled = if (enabled) true else current.dsp.effectsEnabled,
                    useSystemEqualizer = if (enabled) false else current.dsp.useSystemEqualizer,
                    bitPerfectUsbRequested = if (enabled) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setVoiceClarityAmount(amount: Float) {
        _state.update { it.copy(dsp = it.dsp.copy(voiceClarityAmount = amount).clamped()) }
    }

    fun setCrossfeedEnabled(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    crossfeedEnabled = enabled,
                    effectsEnabled = if (enabled) true else current.dsp.effectsEnabled,
                    useSystemEqualizer = if (enabled) false else current.dsp.useSystemEqualizer,
                    bitPerfectUsbRequested = if (enabled) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setCrossfeedAmount(amount: Float) {
        _state.update { it.copy(dsp = it.dsp.copy(crossfeedAmount = amount).clamped()) }
    }

    fun setLoudnessEnhancerEnabled(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    loudnessEnhancerEnabled = enabled,
                    effectsEnabled = if (enabled) true else current.dsp.effectsEnabled,
                    useSystemEqualizer = if (enabled) false else current.dsp.useSystemEqualizer,
                    bitPerfectUsbRequested = if (enabled) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
    }

    fun setLoudnessEnhancerDb(db: Float) {
        _state.update { it.copy(dsp = it.dsp.copy(loudnessEnhancerDb = db).clamped()) }
    }

    fun setSystemSpatializerEnabled(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    systemSpatializerEnabled = enabled,
                    // Mutually exclusive with internal 8D spatialization & Bit-Perfect USB.
                    spatial8dEnabled = if (enabled) false else current.dsp.spatial8dEnabled,
                    bitPerfectUsbRequested = if (enabled) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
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

    fun setLastFmScrobblingEnabled(enabled: Boolean) {
        _state.update { it.copy(lastFmScrobblingEnabled = enabled) }
    }

    fun setYtMusicSyncEnabled(enabled: Boolean) {
        _state.update { it.copy(ytMusicSyncEnabled = enabled) }
    }

    fun setAllowServerTranscoding(enabled: Boolean) {
        _state.update { it.copy(allowServerTranscoding = enabled) }
    }

    fun setRustEngineForAllFormats(enabled: Boolean) {
        _state.update { it.copy(rustEngineForAllFormats = enabled) }
    }

    fun setPreferInnerTubeResolver(enabled: Boolean) {
        _state.update { it.copy(preferInnerTubeResolver = enabled) }
    }

    fun setPreferDirectInnerTube(enabled: Boolean) {
        _state.update { it.copy(preferDirectInnerTube = enabled) }
    }

    fun setBackendBaseUrl(url: String) {
        val sanitized = com.example.data.remote.BackendClientFactory.sanitizeStoredBaseUrl(
            url,
            com.example.BuildConfig.BACKEND_BASE_URL,
        )
        _state.update { it.copy(backendBaseUrl = sanitized) }
    }

    fun setResolutionStrategy(strategy: ResolutionStrategy) {
        _state.update { it.copy(resolutionStrategy = strategy) }
    }

    fun replaceEffectsProfiles(profiles: AudioEffectsProfileState) {
        _state.update { it.copy(effectsProfiles = profiles) }
    }

    fun toggleEffectsMasterBypass(): Boolean {
        var nowEnabled = false
        _state.update { current ->
            val targetEnabled = !current.dsp.effectsEnabled
            nowEnabled = targetEnabled
            current.copy(
                dsp = current.dsp.copy(
                    effectsEnabled = targetEnabled,
                    useSystemEqualizer = if (targetEnabled) false else current.dsp.useSystemEqualizer,
                    bitPerfectUsbRequested = if (targetEnabled) false else current.dsp.bitPerfectUsbRequested,
                ).clamped(),
            )
        }
        return nowEnabled
    }

    fun resetAllAudioEffects() {
        _state.update { current ->
            val kept = current.dsp
            current.copy(
                dsp = DspSettings(
                    loudnessNormalizationEnabled = kept.loudnessNormalizationEnabled,
                    gaplessEnabled = kept.gaplessEnabled,
                    crossfadeSeconds = kept.crossfadeSeconds,
                    djModeEnabled = kept.djModeEnabled,
                    djTransitionDurationSeconds = kept.djTransitionDurationSeconds,
                    djBpmAwareEnabled = kept.djBpmAwareEnabled,
                ).clamped(),
                effectsProfiles = current.effectsProfiles.copy(activeCustomPresetId = null),
            )
        }
    }

    fun addOrUpdateCustomPresets(presets: List<CustomEqPreset>) {
        if (presets.isEmpty()) return
        _state.update { current ->
            val merged = current.effectsProfiles.customPresets.toMutableList()
            for (raw in presets) {
                val clean = raw.clamped()
                val existingIdx = merged.indexOfFirst { it.id == clean.id }
                if (existingIdx >= 0) {
                    merged[existingIdx] = clean
                } else {
                    merged.add(clean)
                }
            }
            current.copy(
                effectsProfiles = current.effectsProfiles.copy(customPresets = merged),
            )
        }
    }

    fun deleteCustomPreset(presetId: String) {
        _state.update { current ->
            val remaining = current.effectsProfiles.customPresets.filterNot { it.id == presetId }
            val nextActive = current.effectsProfiles.activeCustomPresetId.takeIf { it != presetId }
            current.copy(
                effectsProfiles = current.effectsProfiles.copy(
                    customPresets = remaining,
                    activeCustomPresetId = nextActive,
                ),
            )
        }
    }

    fun applyCustomPreset(preset: CustomEqPreset) {
        val clean = preset.clamped()
        _state.update { current ->
            current.copy(
                dsp = current.dsp.copy(
                    effectsEnabled = true,
                    eqEnabled = true,
                    eqPreset = EqPreset.CUSTOM,
                    bandGainsDb = clean.bandGainsDb,
                    preampDb = clean.preampDb,
                    bassBoostDb = clean.bassBoostDb,
                    useSystemEqualizer = false,
                    bitPerfectUsbRequested = false,
                ).clamped(),
                effectsProfiles = current.effectsProfiles.copy(activeCustomPresetId = clean.id),
            )
        }
    }

    fun setAutoSwitchContentProfile(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                effectsProfiles = current.effectsProfiles.copy(autoSwitchContentProfile = enabled),
            )
        }
    }

    fun setAutoSwitchDeviceProfile(enabled: Boolean) {
        _state.update { current ->
            current.copy(
                effectsProfiles = current.effectsProfiles.copy(autoSwitchDeviceProfile = enabled),
            )
        }
    }

    fun saveCurrentAsContentProfile(kind: AudioProfileContentKind) {
        _state.update { current ->
            val snap = DspProfilePreset.fromDspSettings(current.dsp)
            val updated = when (kind) {
                AudioProfileContentKind.MUSIC -> current.effectsProfiles.copy(musicProfile = snap)
                AudioProfileContentKind.PODCAST -> current.effectsProfiles.copy(podcastProfile = snap)
            }
            current.copy(effectsProfiles = updated)
        }
    }

    fun saveCurrentAsDeviceProfile(route: AudioOutputProfileRoute) {
        _state.update { current ->
            val snap = DspProfilePreset.fromDspSettings(current.dsp)
            val map = current.effectsProfiles.deviceProfiles + (route to snap)
            current.copy(effectsProfiles = current.effectsProfiles.copy(deviceProfiles = map))
        }
    }

    fun saveCurrentAsPodcastShowOverride(showId: String, showTitle: String) {
        val cleanId = showId.trim()
        if (cleanId.isEmpty()) return
        _state.update { current ->
            val dsp = current.dsp.clamped()
            val override = PodcastShowAudioOverride(
                showId = cleanId,
                showTitle = showTitle,
                voiceClarityEnabled = dsp.voiceClarityEnabled,
                voiceClarityAmount = dsp.voiceClarityAmount,
                eqPreset = dsp.eqPreset.serializedName,
                playbackSpeed = dsp.playbackSpeed,
            ).clamped()
            val map = current.effectsProfiles.showOverrides + (cleanId to override)
            current.copy(effectsProfiles = current.effectsProfiles.copy(showOverrides = map))
        }
    }

    fun clearPodcastShowOverride(showId: String) {
        _state.update { current ->
            val map = current.effectsProfiles.showOverrides - showId.trim()
            current.copy(effectsProfiles = current.effectsProfiles.copy(showOverrides = map))
        }
    }

    /**
     * Evaluates Music/Podcast, Per-Output-Device, and Per-Show auto-switching when playback
     * context changes (track switch or audio route change). Returns true if active DSP changed.
     */
    fun applyPlaybackContext(
        contentKind: AudioProfileContentKind,
        outputRoute: AudioOutputProfileRoute,
        podcastShowId: String? = null,
    ): Boolean {
        var dspChanged = false
        _state.update { current ->
            val profiles = current.effectsProfiles
            val contextChanged = profiles.activeContentKind != contentKind ||
                profiles.activeOutputRoute != outputRoute ||
                profiles.activeShowId != podcastShowId
            if (!contextChanged) {
                return@update current
            }
            val resolved = AudioProfileResolver.resolveForContext(
                currentDsp = current.dsp,
                profiles = profiles,
                contentKind = contentKind,
                outputRoute = outputRoute,
                podcastShowId = podcastShowId,
            )
            dspChanged = resolved != current.dsp
            current.copy(
                dsp = resolved,
                effectsProfiles = profiles.copy(
                    activeContentKind = contentKind,
                    activeOutputRoute = outputRoute,
                    activeShowId = podcastShowId,
                ),
            )
        }
        return dspChanged
    }

    fun activeQualityFor(transport: NetworkTransport): StreamQuality = when (transport) {
        NetworkTransport.WIFI_UNMETERED -> _state.value.wifiQuality
        NetworkTransport.MOBILE_METERED -> _state.value.mobileQuality
        NetworkTransport.OFFLINE -> _state.value.mobileQuality
    }
}
