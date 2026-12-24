package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.BuildConfig
import com.example.data.contract.StreamQuality
import com.example.playback.DspSettings
import com.example.playback.EqPreset
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.ResolutionStrategy
import com.example.ui.model.AnimatedClipMode
import com.example.ui.model.LibraryFilter
import com.example.ui.model.LibrarySort
import com.example.ui.model.LibraryViewMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.cadenceDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "cadence_preferences",
)

@Serializable
data class PersistedPreferencesSnapshot(
    val podcastsTabEnabled: Boolean = false,
    val dynamicColorEnabled: Boolean = true,
    val includeMusicVideosInSearch: Boolean = false,
    val offlineModeEnabled: Boolean = false,
    val autoplayEnabled: Boolean = false,
    val animatedClipMode: String = AnimatedClipMode.WIFI_ONLY.name,
    val animatedClipAudioSync: Boolean = false,
    val lockScreenCoverEnabled: Boolean = true,
    val resumeOnDeviceConnect: Boolean = true,
    val startPlayingOnLaunch: Boolean = false,
    val keepPlayingOnTaskRemoved: Boolean = true,
    val preferredAudioOutputDeviceId: Int? = null,
    val libraryFilter: String = LibraryFilter.ALL.name,
    val librarySort: String = LibrarySort.RECENT.name,
    val libraryViewMode: String = LibraryViewMode.LIST.name,
    val isSearchHistoryPaused: Boolean = false,
    val wifiStreamQuality: String = StreamQuality.HIGH.name,
    val mobileStreamQuality: String = StreamQuality.NORMAL.name,
    val backendBaseUrl: String = BuildConfig.BACKEND_BASE_URL,
    val preferDirectInnerTube: Boolean = true,
    val songCacheMaxMb: Int = 512,
    val imageCacheMaxMb: Int = 128,
    val eqEnabled: Boolean = false,
    val eqPreset: String = EqPreset.FLAT.serializedName,
    val bandGainsDb: List<Float> = EqPreset.FLAT.defaultGainsDb(),
    val bassBoostDb: Float = 0f,
    val preampDb: Float = 0f,
    val loudnessNormalizationEnabled: Boolean = true,
    val gaplessEnabled: Boolean = true,
    val crossfadeSeconds: Int = 0,
    val bitPerfectUsbRequested: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val playbackPitch: Float = 1.0f,
    val spatial8dEnabled: Boolean = false,
    val spatial8dIntensity: Float = 0.55f,
    val spatial8dSpeedHz: Float = 0.18f,
    val djModeEnabled: Boolean = false,
    val djTransitionDurationSeconds: Int = 6,
    val djBpmAwareEnabled: Boolean = true,
    val updaterRepoSlug: String = "cadence-audio/cadence",
    val lastFmScrobblingEnabled: Boolean = false,
    val ytMusicSyncEnabled: Boolean = false,
    val allowServerTranscoding: Boolean = false,
    val rustEngineForAllFormats: Boolean = false,
    val resolutionStrategy: String = ResolutionStrategy.SERVER_FIRST.name,
    val effectsEnabled: Boolean = false,
    val autoHeadroomEnabled: Boolean = true,
    val limiterEnabled: Boolean = true,
    val limiterCeilingDb: Float = -0.3f,
    val useSystemEqualizer: Boolean = false,
    val spatial8dPeriodSec: Float = 14.0f,
    val spatial8dDirection: String = com.example.playback.Spatial8dDirection.CLOCKWISE.serializedName,
    val stereoWidth: Float = 1.0f,
    val balance: Float = 0.0f,
    val reverbMode: String = com.example.playback.ReverbMode.OFF.serializedName,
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
    val systemSpatializerEnabled: Boolean = false,
    val effectsProfilesJson: String = "",
) {
    fun toDspSettings(): DspSettings {
        val preset = EqPreset.fromSerialized(eqPreset)
        return DspSettings(
            eqEnabled = eqEnabled,
            eqPreset = preset,
            bandGainsDb = bandGainsDb,
            bassBoostDb = bassBoostDb,
            preampDb = preampDb,
            loudnessNormalizationEnabled = loudnessNormalizationEnabled,
            gaplessEnabled = gaplessEnabled,
            crossfadeSeconds = crossfadeSeconds,
            bitPerfectUsbRequested = bitPerfectUsbRequested,
            playbackSpeed = playbackSpeed,
            playbackPitch = playbackPitch,
            spatial8dEnabled = spatial8dEnabled,
            spatial8dIntensity = spatial8dIntensity,
            spatial8dSpeedHz = spatial8dSpeedHz,
            spatial8dPeriodSec = spatial8dPeriodSec,
            spatial8dDirection = com.example.playback.Spatial8dDirection.fromSerialized(spatial8dDirection),
            djModeEnabled = djModeEnabled,
            djTransitionDurationSeconds = djTransitionDurationSeconds,
            djBpmAwareEnabled = djBpmAwareEnabled,
            effectsEnabled = effectsEnabled,
            autoHeadroomEnabled = autoHeadroomEnabled,
            limiterEnabled = limiterEnabled,
            limiterCeilingDb = limiterCeilingDb,
            useSystemEqualizer = useSystemEqualizer,
            stereoWidth = stereoWidth,
            balance = balance,
            reverbMode = com.example.playback.ReverbMode.fromSerialized(reverbMode),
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
            systemSpatializerEnabled = systemSpatializerEnabled,
        ).clamped()
    }
}

class PreferencesRepository(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }

    val preferencesFlow: Flow<PersistedPreferencesSnapshot> = context.cadenceDataStore.data.map { prefs ->
        val rawBands = prefs[Keys.EQ_BANDS_JSON]
        val bands = rawBands?.let {
            runCatching { json.decodeFromString<List<Float>>(it) }.getOrNull()
        } ?: EqPreset.FLAT.defaultGainsDb()

        val rawOutputId = prefs[Keys.PREFERRED_OUTPUT_DEVICE_ID] ?: -1
        PersistedPreferencesSnapshot(
            podcastsTabEnabled = prefs[Keys.PODCASTS_TAB] ?: false,
            dynamicColorEnabled = prefs[Keys.DYNAMIC_COLOR] ?: true,
            includeMusicVideosInSearch = prefs[Keys.INCLUDE_MUSIC_VIDEOS] ?: false,
            offlineModeEnabled = prefs[Keys.OFFLINE_MODE] ?: false,
            autoplayEnabled = prefs[Keys.AUTOPLAY_ENABLED] ?: false,
            animatedClipMode = prefs[Keys.ANIMATED_CLIP_MODE] ?: AnimatedClipMode.WIFI_ONLY.name,
            animatedClipAudioSync = prefs[Keys.ANIMATED_CLIP_AUDIO_SYNC] ?: false,
            lockScreenCoverEnabled = prefs[Keys.LOCK_SCREEN_COVER] ?: true,
            resumeOnDeviceConnect = prefs[Keys.RESUME_ON_DEVICE_CONNECT] ?: true,
            startPlayingOnLaunch = prefs[Keys.START_PLAYING_ON_LAUNCH] ?: false,
            keepPlayingOnTaskRemoved = prefs[Keys.KEEP_PLAYING_ON_TASK_REMOVED] ?: true,
            preferredAudioOutputDeviceId = rawOutputId.takeIf { it >= 0 },
            libraryFilter = prefs[Keys.LIBRARY_FILTER] ?: LibraryFilter.ALL.name,
            librarySort = prefs[Keys.LIBRARY_SORT] ?: LibrarySort.RECENT.name,
            libraryViewMode = prefs[Keys.LIBRARY_VIEW_MODE] ?: LibraryViewMode.LIST.name,
            isSearchHistoryPaused = prefs[Keys.SEARCH_HISTORY_PAUSED] ?: false,
            wifiStreamQuality = prefs[Keys.WIFI_QUALITY] ?: StreamQuality.HIGH.name,
            mobileStreamQuality = prefs[Keys.MOBILE_QUALITY] ?: StreamQuality.NORMAL.name,
            backendBaseUrl = com.example.data.remote.BackendClientFactory.sanitizeStoredBaseUrl(
                prefs[Keys.BACKEND_BASE_URL].orEmpty(),
                BuildConfig.BACKEND_BASE_URL,
            ),
            preferDirectInnerTube = prefs[Keys.PREFER_DIRECT_INNERTUBE] ?: true,
            songCacheMaxMb = (prefs[Keys.SONG_CACHE_MAX_MB] ?: 512).coerceIn(128, 4096),
            imageCacheMaxMb = (prefs[Keys.IMAGE_CACHE_MAX_MB] ?: 128).coerceIn(32, 512),
            eqEnabled = prefs[Keys.EQ_ENABLED] ?: false,
            eqPreset = prefs[Keys.EQ_PRESET] ?: EqPreset.FLAT.serializedName,
            bandGainsDb = bands,
            bassBoostDb = prefs[Keys.BASS_BOOST_DB] ?: 0f,
            preampDb = prefs[Keys.PREAMP_DB] ?: 0f,
            loudnessNormalizationEnabled = prefs[Keys.LOUDNESS_NORM] ?: true,
            gaplessEnabled = prefs[Keys.GAPLESS_ENABLED] ?: true,
            crossfadeSeconds = prefs[Keys.CROSSFADE_SECONDS] ?: 0,
            bitPerfectUsbRequested = prefs[Keys.BIT_PERFECT_USB] ?: false,
            playbackSpeed = (prefs[Keys.PLAYBACK_SPEED] ?: 1.0f).coerceIn(0.5f, 2.0f),
            playbackPitch = (prefs[Keys.PLAYBACK_PITCH] ?: 1.0f).coerceIn(0.5f, 1.5f),
            spatial8dEnabled = prefs[Keys.SPATIAL_8D_ENABLED] ?: false,
            spatial8dIntensity = (prefs[Keys.SPATIAL_8D_INTENSITY] ?: 0.55f).coerceIn(0f, 1f),
            spatial8dSpeedHz = (prefs[Keys.SPATIAL_8D_SPEED_HZ] ?: 0.18f).coerceIn(0.05f, 1.0f),
            djModeEnabled = prefs[Keys.DJ_MODE_ENABLED] ?: false,
            djTransitionDurationSeconds = (prefs[Keys.DJ_TRANSITION_SECONDS] ?: 6).coerceIn(2, 12),
            djBpmAwareEnabled = prefs[Keys.DJ_BPM_AWARE] ?: true,
            updaterRepoSlug = prefs[Keys.UPDATER_REPO_SLUG] ?: "cadence-audio/cadence",
            allowServerTranscoding = prefs[Keys.ALLOW_SERVER_TRANSCODING] ?: false,
            rustEngineForAllFormats = prefs[Keys.RUST_ENGINE_ALL_FORMATS] ?: false,
            resolutionStrategy = prefs[Keys.RESOLUTION_STRATEGY] ?: ResolutionStrategy.SERVER_FIRST.name,
            effectsEnabled = prefs[Keys.EFFECTS_ENABLED] ?: false,
            autoHeadroomEnabled = prefs[Keys.AUTO_HEADROOM_ENABLED] ?: true,
            limiterEnabled = prefs[Keys.LIMITER_ENABLED] ?: true,
            limiterCeilingDb = (prefs[Keys.LIMITER_CEILING_DB] ?: -0.3f).coerceIn(-6.0f, -0.05f),
            useSystemEqualizer = prefs[Keys.USE_SYSTEM_EQUALIZER] ?: false,
            spatial8dPeriodSec = (prefs[Keys.SPATIAL_8D_PERIOD_SEC] ?: 14.0f).coerceIn(6.0f, 30.0f),
            spatial8dDirection = prefs[Keys.SPATIAL_8D_DIRECTION]
                ?: com.example.playback.Spatial8dDirection.CLOCKWISE.serializedName,
            stereoWidth = (prefs[Keys.STEREO_WIDTH] ?: 1.0f).coerceIn(0f, 2f),
            balance = (prefs[Keys.BALANCE] ?: 0.0f).coerceIn(-1f, 1f),
            reverbMode = prefs[Keys.REVERB_MODE] ?: com.example.playback.ReverbMode.OFF.serializedName,
            reverbMix = (prefs[Keys.REVERB_MIX] ?: 0.22f).coerceIn(0f, 0.65f),
            reverbRoomSize = (prefs[Keys.REVERB_ROOM_SIZE] ?: 0.55f).coerceIn(0.15f, 0.92f),
            reverbDamping = (prefs[Keys.REVERB_DAMPING] ?: 0.45f).coerceIn(0.05f, 0.90f),
            delayEnabled = prefs[Keys.DELAY_ENABLED] ?: false,
            delayTimeMs = (prefs[Keys.DELAY_TIME_MS] ?: 240f).coerceIn(40f, 600f),
            delayFeedback = (prefs[Keys.DELAY_FEEDBACK] ?: 0.30f).coerceIn(0f, 0.65f),
            delayMix = (prefs[Keys.DELAY_MIX] ?: 0.20f).coerceIn(0f, 0.50f),
            delayPingPong = prefs[Keys.DELAY_PING_PONG] ?: true,
            voiceClarityEnabled = prefs[Keys.VOICE_CLARITY_ENABLED] ?: false,
            voiceClarityAmount = (prefs[Keys.VOICE_CLARITY_AMOUNT] ?: 0.60f).coerceIn(0f, 1f),
            crossfeedEnabled = prefs[Keys.CROSSFEED_ENABLED] ?: false,
            crossfeedAmount = (prefs[Keys.CROSSFEED_AMOUNT] ?: 0.45f).coerceIn(0f, 1f),
            loudnessEnhancerEnabled = prefs[Keys.LOUDNESS_ENHANCER_ENABLED] ?: false,
            loudnessEnhancerDb = (prefs[Keys.LOUDNESS_ENHANCER_DB] ?: 4.0f).coerceIn(0f, 12f),
            systemSpatializerEnabled = prefs[Keys.SYSTEM_SPATIALIZER_ENABLED] ?: false,
            effectsProfilesJson = prefs[Keys.EFFECTS_PROFILES_JSON] ?: "",
        )
    }

    fun applySnapshotToRuntimeStore(snapshot: PersistedPreferencesSnapshot) {
        val wifi = StreamQuality.entries.firstOrNull { it.name == snapshot.wifiStreamQuality }
            ?: StreamQuality.HIGH
        val mobile = StreamQuality.entries.firstOrNull { it.name == snapshot.mobileStreamQuality }
            ?: StreamQuality.NORMAL
        val clipMode = AnimatedClipMode.entries.firstOrNull { it.name == snapshot.animatedClipMode }
            ?: AnimatedClipMode.WIFI_ONLY

        PlaybackPreferencesStore.setWifiQuality(wifi)
        PlaybackPreferencesStore.setMobileQuality(mobile)
        PlaybackPreferencesStore.setIncludeMusicVideos(snapshot.includeMusicVideosInSearch)
        PlaybackPreferencesStore.setOfflineModeEnabled(snapshot.offlineModeEnabled)
        PlaybackPreferencesStore.setAutoplayEnabled(snapshot.autoplayEnabled)
        PlaybackPreferencesStore.setAnimatedClipMode(clipMode)
        PlaybackPreferencesStore.setAnimatedClipAudioSync(snapshot.animatedClipAudioSync)
        PlaybackPreferencesStore.setLockScreenCoverEnabled(snapshot.lockScreenCoverEnabled)
        PlaybackPreferencesStore.setResumeOnDeviceConnect(snapshot.resumeOnDeviceConnect)
        PlaybackPreferencesStore.setStartPlayingOnLaunch(snapshot.startPlayingOnLaunch)
        PlaybackPreferencesStore.setKeepPlayingOnTaskRemoved(snapshot.keepPlayingOnTaskRemoved)
        PlaybackPreferencesStore.setPreferredAudioOutputDeviceId(snapshot.preferredAudioOutputDeviceId)
        PlaybackPreferencesStore.replaceDspSettings(snapshot.toDspSettings())
        if (snapshot.effectsProfilesJson.isNotBlank()) {
            runCatching {
                json.decodeFromString<com.example.playback.AudioEffectsProfileState>(snapshot.effectsProfilesJson)
            }.getOrNull()?.let { decodedProfiles ->
                PlaybackPreferencesStore.replaceEffectsProfiles(decodedProfiles)
            }
        }
        PlaybackPreferencesStore.setUpdaterRepoSlug(snapshot.updaterRepoSlug)
        PlaybackPreferencesStore.setLastFmScrobblingEnabled(snapshot.lastFmScrobblingEnabled)
        PlaybackPreferencesStore.setYtMusicSyncEnabled(snapshot.ytMusicSyncEnabled)
        PlaybackPreferencesStore.setAllowServerTranscoding(snapshot.allowServerTranscoding)
        PlaybackPreferencesStore.setRustEngineForAllFormats(snapshot.rustEngineForAllFormats)
        PlaybackPreferencesStore.setBackendBaseUrl(snapshot.backendBaseUrl)
        PlaybackPreferencesStore.setPreferDirectInnerTube(snapshot.preferDirectInnerTube)
        val strategy = ResolutionStrategy.entries.firstOrNull {
            it.name == snapshot.resolutionStrategy || it.serializedName == snapshot.resolutionStrategy
        } ?: ResolutionStrategy.SERVER_FIRST
        PlaybackPreferencesStore.setResolutionStrategy(strategy)
    }

    suspend fun setPodcastsTabEnabled(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.PODCASTS_TAB] = enabled }
    }

    suspend fun setDynamicColorEnabled(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.DYNAMIC_COLOR] = enabled }
    }

    suspend fun setIncludeMusicVideos(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.INCLUDE_MUSIC_VIDEOS] = enabled }
    }

    suspend fun setOfflineModeEnabled(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.OFFLINE_MODE] = enabled }
    }

    suspend fun setAutoplayEnabled(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.AUTOPLAY_ENABLED] = enabled }
    }

    suspend fun setAnimatedClipMode(mode: AnimatedClipMode) {
        context.cadenceDataStore.edit { it[Keys.ANIMATED_CLIP_MODE] = mode.name }
    }

    suspend fun setAnimatedClipAudioSync(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.ANIMATED_CLIP_AUDIO_SYNC] = enabled }
    }

    suspend fun setLockScreenCoverEnabled(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.LOCK_SCREEN_COVER] = enabled }
    }

    suspend fun setResumeOnDeviceConnect(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.RESUME_ON_DEVICE_CONNECT] = enabled }
    }

    suspend fun setStartPlayingOnLaunch(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.START_PLAYING_ON_LAUNCH] = enabled }
    }

    suspend fun setKeepPlayingOnTaskRemoved(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.KEEP_PLAYING_ON_TASK_REMOVED] = enabled }
    }

    suspend fun setPreferredAudioOutputDeviceId(deviceId: Int?) {
        context.cadenceDataStore.edit {
            if (deviceId == null) {
                it.remove(Keys.PREFERRED_OUTPUT_DEVICE_ID)
            } else {
                it[Keys.PREFERRED_OUTPUT_DEVICE_ID] = deviceId
            }
        }
    }

    suspend fun setLibraryFilter(filter: LibraryFilter) {
        context.cadenceDataStore.edit { it[Keys.LIBRARY_FILTER] = filter.name }
    }

    suspend fun setLibrarySort(sort: LibrarySort) {
        context.cadenceDataStore.edit { it[Keys.LIBRARY_SORT] = sort.name }
    }

    suspend fun setLibraryViewMode(mode: LibraryViewMode) {
        context.cadenceDataStore.edit { it[Keys.LIBRARY_VIEW_MODE] = mode.name }
    }

    suspend fun setSearchHistoryPaused(paused: Boolean) {
        context.cadenceDataStore.edit { it[Keys.SEARCH_HISTORY_PAUSED] = paused }
    }

    suspend fun setWifiQuality(quality: StreamQuality) {
        context.cadenceDataStore.edit { it[Keys.WIFI_QUALITY] = quality.name }
    }

    suspend fun setMobileQuality(quality: StreamQuality) {
        context.cadenceDataStore.edit { it[Keys.MOBILE_QUALITY] = quality.name }
    }

    suspend fun setSongCacheMaxMb(maxMb: Int) {
        context.cadenceDataStore.edit { it[Keys.SONG_CACHE_MAX_MB] = maxMb.coerceIn(128, 4096) }
    }

    suspend fun setImageCacheMaxMb(maxMb: Int) {
        context.cadenceDataStore.edit { it[Keys.IMAGE_CACHE_MAX_MB] = maxMb.coerceIn(32, 512) }
    }

    suspend fun saveDspSettings(dsp: DspSettings) {
        val clamped = dsp.clamped()
        context.cadenceDataStore.edit { prefs ->
            prefs[Keys.EQ_ENABLED] = clamped.eqEnabled
            prefs[Keys.EQ_PRESET] = clamped.eqPreset.serializedName
            prefs[Keys.EQ_BANDS_JSON] = json.encodeToString(clamped.bandGainsDb)
            prefs[Keys.BASS_BOOST_DB] = clamped.bassBoostDb
            prefs[Keys.PREAMP_DB] = clamped.preampDb
            prefs[Keys.LOUDNESS_NORM] = clamped.loudnessNormalizationEnabled
            prefs[Keys.GAPLESS_ENABLED] = clamped.gaplessEnabled
            prefs[Keys.CROSSFADE_SECONDS] = clamped.crossfadeSeconds
            prefs[Keys.BIT_PERFECT_USB] = clamped.bitPerfectUsbRequested
            prefs[Keys.PLAYBACK_SPEED] = clamped.playbackSpeed
            prefs[Keys.PLAYBACK_PITCH] = clamped.playbackPitch
            prefs[Keys.SPATIAL_8D_ENABLED] = clamped.spatial8dEnabled
            prefs[Keys.SPATIAL_8D_INTENSITY] = clamped.spatial8dIntensity
            prefs[Keys.SPATIAL_8D_SPEED_HZ] = clamped.spatial8dSpeedHz
            prefs[Keys.DJ_MODE_ENABLED] = clamped.djModeEnabled
            prefs[Keys.DJ_TRANSITION_SECONDS] = clamped.djTransitionDurationSeconds
            prefs[Keys.DJ_BPM_AWARE] = clamped.djBpmAwareEnabled
            prefs[Keys.EFFECTS_ENABLED] = clamped.effectsEnabled
            prefs[Keys.AUTO_HEADROOM_ENABLED] = clamped.autoHeadroomEnabled
            prefs[Keys.LIMITER_ENABLED] = clamped.limiterEnabled
            prefs[Keys.LIMITER_CEILING_DB] = clamped.limiterCeilingDb
            prefs[Keys.USE_SYSTEM_EQUALIZER] = clamped.useSystemEqualizer
            prefs[Keys.SPATIAL_8D_PERIOD_SEC] = clamped.spatial8dPeriodSec
            prefs[Keys.SPATIAL_8D_DIRECTION] = clamped.spatial8dDirection.serializedName
            prefs[Keys.STEREO_WIDTH] = clamped.stereoWidth
            prefs[Keys.BALANCE] = clamped.balance
            prefs[Keys.REVERB_MODE] = clamped.reverbMode.serializedName
            prefs[Keys.REVERB_MIX] = clamped.reverbMix
            prefs[Keys.REVERB_ROOM_SIZE] = clamped.reverbRoomSize
            prefs[Keys.REVERB_DAMPING] = clamped.reverbDamping
            prefs[Keys.DELAY_ENABLED] = clamped.delayEnabled
            prefs[Keys.DELAY_TIME_MS] = clamped.delayTimeMs
            prefs[Keys.DELAY_FEEDBACK] = clamped.delayFeedback
            prefs[Keys.DELAY_MIX] = clamped.delayMix
            prefs[Keys.DELAY_PING_PONG] = clamped.delayPingPong
            prefs[Keys.VOICE_CLARITY_ENABLED] = clamped.voiceClarityEnabled
            prefs[Keys.VOICE_CLARITY_AMOUNT] = clamped.voiceClarityAmount
            prefs[Keys.CROSSFEED_ENABLED] = clamped.crossfeedEnabled
            prefs[Keys.CROSSFEED_AMOUNT] = clamped.crossfeedAmount
            prefs[Keys.LOUDNESS_ENHANCER_ENABLED] = clamped.loudnessEnhancerEnabled
            prefs[Keys.LOUDNESS_ENHANCER_DB] = clamped.loudnessEnhancerDb
            prefs[Keys.SYSTEM_SPATIALIZER_ENABLED] = clamped.systemSpatializerEnabled
        }
    }

    suspend fun saveEffectsProfiles(profiles: com.example.playback.AudioEffectsProfileState) {
        val encoded = json.encodeToString(profiles)
        context.cadenceDataStore.edit { prefs ->
            prefs[Keys.EFFECTS_PROFILES_JSON] = encoded
        }
    }

    suspend fun restoreFromSnapshot(snapshot: PersistedPreferencesSnapshot) {
        context.cadenceDataStore.edit { prefs ->
            prefs[Keys.PODCASTS_TAB] = snapshot.podcastsTabEnabled
            prefs[Keys.DYNAMIC_COLOR] = snapshot.dynamicColorEnabled
            prefs[Keys.INCLUDE_MUSIC_VIDEOS] = snapshot.includeMusicVideosInSearch
            prefs[Keys.OFFLINE_MODE] = snapshot.offlineModeEnabled
            prefs[Keys.AUTOPLAY_ENABLED] = snapshot.autoplayEnabled
            prefs[Keys.ANIMATED_CLIP_MODE] = snapshot.animatedClipMode
            prefs[Keys.ANIMATED_CLIP_AUDIO_SYNC] = snapshot.animatedClipAudioSync
            prefs[Keys.LOCK_SCREEN_COVER] = snapshot.lockScreenCoverEnabled
            prefs[Keys.RESUME_ON_DEVICE_CONNECT] = snapshot.resumeOnDeviceConnect
            prefs[Keys.START_PLAYING_ON_LAUNCH] = snapshot.startPlayingOnLaunch
            prefs[Keys.KEEP_PLAYING_ON_TASK_REMOVED] = snapshot.keepPlayingOnTaskRemoved
            val outId = snapshot.preferredAudioOutputDeviceId
            if (outId == null) {
                prefs.remove(Keys.PREFERRED_OUTPUT_DEVICE_ID)
            } else {
                prefs[Keys.PREFERRED_OUTPUT_DEVICE_ID] = outId
            }
            prefs[Keys.LIBRARY_FILTER] = snapshot.libraryFilter
            prefs[Keys.LIBRARY_SORT] = snapshot.librarySort
            prefs[Keys.LIBRARY_VIEW_MODE] = snapshot.libraryViewMode
            prefs[Keys.SEARCH_HISTORY_PAUSED] = snapshot.isSearchHistoryPaused
            prefs[Keys.WIFI_QUALITY] = snapshot.wifiStreamQuality
            prefs[Keys.MOBILE_QUALITY] = snapshot.mobileStreamQuality
            prefs[Keys.SONG_CACHE_MAX_MB] = snapshot.songCacheMaxMb.coerceIn(128, 4096)
            prefs[Keys.IMAGE_CACHE_MAX_MB] = snapshot.imageCacheMaxMb.coerceIn(32, 512)
            prefs[Keys.EQ_ENABLED] = snapshot.eqEnabled
            prefs[Keys.EQ_PRESET] = snapshot.eqPreset
            prefs[Keys.EQ_BANDS_JSON] = json.encodeToString(snapshot.bandGainsDb)
            prefs[Keys.BASS_BOOST_DB] = snapshot.bassBoostDb
            prefs[Keys.PREAMP_DB] = snapshot.preampDb
            prefs[Keys.LOUDNESS_NORM] = snapshot.loudnessNormalizationEnabled
            prefs[Keys.GAPLESS_ENABLED] = snapshot.gaplessEnabled
            prefs[Keys.CROSSFADE_SECONDS] = snapshot.crossfadeSeconds
            prefs[Keys.BIT_PERFECT_USB] = snapshot.bitPerfectUsbRequested
            prefs[Keys.PLAYBACK_SPEED] = snapshot.playbackSpeed.coerceIn(0.5f, 2.0f)
            prefs[Keys.PLAYBACK_PITCH] = snapshot.playbackPitch.coerceIn(0.5f, 1.5f)
            prefs[Keys.SPATIAL_8D_ENABLED] = snapshot.spatial8dEnabled
            prefs[Keys.SPATIAL_8D_INTENSITY] = snapshot.spatial8dIntensity.coerceIn(0f, 1f)
            prefs[Keys.SPATIAL_8D_SPEED_HZ] = snapshot.spatial8dSpeedHz.coerceIn(0.05f, 1.0f)
            prefs[Keys.DJ_MODE_ENABLED] = snapshot.djModeEnabled
            prefs[Keys.DJ_TRANSITION_SECONDS] = snapshot.djTransitionDurationSeconds.coerceIn(2, 12)
            prefs[Keys.DJ_BPM_AWARE] = snapshot.djBpmAwareEnabled
            prefs[Keys.UPDATER_REPO_SLUG] = snapshot.updaterRepoSlug
            prefs[Keys.ALLOW_SERVER_TRANSCODING] = snapshot.allowServerTranscoding
            prefs[Keys.RUST_ENGINE_ALL_FORMATS] = snapshot.rustEngineForAllFormats
            prefs[Keys.RESOLUTION_STRATEGY] = snapshot.resolutionStrategy
            prefs[Keys.EFFECTS_ENABLED] = snapshot.effectsEnabled
            prefs[Keys.AUTO_HEADROOM_ENABLED] = snapshot.autoHeadroomEnabled
            prefs[Keys.LIMITER_ENABLED] = snapshot.limiterEnabled
            prefs[Keys.LIMITER_CEILING_DB] = snapshot.limiterCeilingDb.coerceIn(-6.0f, -0.05f)
            prefs[Keys.USE_SYSTEM_EQUALIZER] = snapshot.useSystemEqualizer
            prefs[Keys.SPATIAL_8D_PERIOD_SEC] = snapshot.spatial8dPeriodSec.coerceIn(6.0f, 30.0f)
            prefs[Keys.SPATIAL_8D_DIRECTION] = snapshot.spatial8dDirection
            prefs[Keys.STEREO_WIDTH] = snapshot.stereoWidth.coerceIn(0f, 2f)
            prefs[Keys.BALANCE] = snapshot.balance.coerceIn(-1f, 1f)
            prefs[Keys.REVERB_MODE] = snapshot.reverbMode
            prefs[Keys.REVERB_MIX] = snapshot.reverbMix.coerceIn(0f, 0.65f)
            prefs[Keys.REVERB_ROOM_SIZE] = snapshot.reverbRoomSize.coerceIn(0.15f, 0.92f)
            prefs[Keys.REVERB_DAMPING] = snapshot.reverbDamping.coerceIn(0.05f, 0.90f)
            prefs[Keys.DELAY_ENABLED] = snapshot.delayEnabled
            prefs[Keys.DELAY_TIME_MS] = snapshot.delayTimeMs.coerceIn(40f, 600f)
            prefs[Keys.DELAY_FEEDBACK] = snapshot.delayFeedback.coerceIn(0f, 0.65f)
            prefs[Keys.DELAY_MIX] = snapshot.delayMix.coerceIn(0f, 0.50f)
            prefs[Keys.DELAY_PING_PONG] = snapshot.delayPingPong
            prefs[Keys.VOICE_CLARITY_ENABLED] = snapshot.voiceClarityEnabled
            prefs[Keys.VOICE_CLARITY_AMOUNT] = snapshot.voiceClarityAmount.coerceIn(0f, 1f)
            prefs[Keys.CROSSFEED_ENABLED] = snapshot.crossfeedEnabled
            prefs[Keys.CROSSFEED_AMOUNT] = snapshot.crossfeedAmount.coerceIn(0f, 1f)
            prefs[Keys.LOUDNESS_ENHANCER_ENABLED] = snapshot.loudnessEnhancerEnabled
            prefs[Keys.LOUDNESS_ENHANCER_DB] = snapshot.loudnessEnhancerDb.coerceIn(0f, 12f)
            prefs[Keys.SYSTEM_SPATIALIZER_ENABLED] = snapshot.systemSpatializerEnabled
            prefs[Keys.EFFECTS_PROFILES_JSON] = snapshot.effectsProfilesJson
        }
        applySnapshotToRuntimeStore(snapshot)
    }

    suspend fun setUpdaterRepoSlug(slug: String) {
        context.cadenceDataStore.edit {
            it[Keys.UPDATER_REPO_SLUG] = slug.trim().ifBlank { "cadence-audio/cadence" }
        }
    }

    suspend fun setAllowServerTranscoding(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.ALLOW_SERVER_TRANSCODING] = enabled }
    }

    suspend fun setRustEngineForAllFormats(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.RUST_ENGINE_ALL_FORMATS] = enabled }
    }

    suspend fun setResolutionStrategy(strategy: ResolutionStrategy) {
        context.cadenceDataStore.edit { it[Keys.RESOLUTION_STRATEGY] = strategy.name }
    }

    suspend fun setBackendBaseUrl(url: String) {
        val sanitized = com.example.data.remote.BackendClientFactory.sanitizeStoredBaseUrl(
            url,
            BuildConfig.BACKEND_BASE_URL,
        )
        context.cadenceDataStore.edit { it[Keys.BACKEND_BASE_URL] = sanitized }
    }

    suspend fun setPreferDirectInnerTube(enabled: Boolean) {
        context.cadenceDataStore.edit { it[Keys.PREFER_DIRECT_INNERTUBE] = enabled }
    }

    private object Keys {
        val PODCASTS_TAB = booleanPreferencesKey("podcasts_tab_enabled")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color_enabled")
        val INCLUDE_MUSIC_VIDEOS = booleanPreferencesKey("include_music_videos_in_search")
        val OFFLINE_MODE = booleanPreferencesKey("offline_mode_enabled")
        val AUTOPLAY_ENABLED = booleanPreferencesKey("autoplay_enabled")
        val ANIMATED_CLIP_MODE = stringPreferencesKey("animated_clip_mode")
        val ANIMATED_CLIP_AUDIO_SYNC = booleanPreferencesKey("animated_clip_audio_sync")
        val LOCK_SCREEN_COVER = booleanPreferencesKey("lock_screen_cover_enabled")
        val RESUME_ON_DEVICE_CONNECT = booleanPreferencesKey("resume_on_device_connect")
        val START_PLAYING_ON_LAUNCH = booleanPreferencesKey("start_playing_on_launch")
        val KEEP_PLAYING_ON_TASK_REMOVED = booleanPreferencesKey("keep_playing_on_task_removed")
        val PREFERRED_OUTPUT_DEVICE_ID = intPreferencesKey("preferred_audio_output_device_id")
        val LIBRARY_FILTER = stringPreferencesKey("library_filter")
        val LIBRARY_SORT = stringPreferencesKey("library_sort")
        val LIBRARY_VIEW_MODE = stringPreferencesKey("library_view_mode")
        val SEARCH_HISTORY_PAUSED = booleanPreferencesKey("search_history_paused")
        val WIFI_QUALITY = stringPreferencesKey("wifi_stream_quality")
        val MOBILE_QUALITY = stringPreferencesKey("mobile_stream_quality")
        val SONG_CACHE_MAX_MB = intPreferencesKey("song_cache_max_mb")
        val IMAGE_CACHE_MAX_MB = intPreferencesKey("image_cache_max_mb")
        val EQ_ENABLED = booleanPreferencesKey("dsp_eq_enabled")
        val EQ_PRESET = stringPreferencesKey("dsp_eq_preset")
        val EQ_BANDS_JSON = stringPreferencesKey("dsp_eq_bands_json")
        val BASS_BOOST_DB = floatPreferencesKey("dsp_bass_boost_db")
        val PREAMP_DB = floatPreferencesKey("dsp_preamp_db")
        val LOUDNESS_NORM = booleanPreferencesKey("dsp_loudness_norm_enabled")
        val GAPLESS_ENABLED = booleanPreferencesKey("dsp_gapless_enabled")
        val CROSSFADE_SECONDS = intPreferencesKey("dsp_crossfade_seconds")
        val BIT_PERFECT_USB = booleanPreferencesKey("dsp_bit_perfect_usb")
        val PLAYBACK_SPEED = floatPreferencesKey("dsp_playback_speed")
        val PLAYBACK_PITCH = floatPreferencesKey("dsp_playback_pitch")
        val SPATIAL_8D_ENABLED = booleanPreferencesKey("dsp_spatial_8d_enabled")
        val SPATIAL_8D_INTENSITY = floatPreferencesKey("dsp_spatial_8d_intensity")
        val SPATIAL_8D_SPEED_HZ = floatPreferencesKey("dsp_spatial_8d_speed_hz")
        val DJ_MODE_ENABLED = booleanPreferencesKey("dsp_dj_mode_enabled")
        val DJ_TRANSITION_SECONDS = intPreferencesKey("dsp_dj_transition_seconds")
        val DJ_BPM_AWARE = booleanPreferencesKey("dsp_dj_bpm_aware")
        val UPDATER_REPO_SLUG = stringPreferencesKey("updater_repo_slug")
        val ALLOW_SERVER_TRANSCODING = booleanPreferencesKey("allow_server_transcoding")
        val RUST_ENGINE_ALL_FORMATS = booleanPreferencesKey("rust_engine_for_all_formats")
        val RESOLUTION_STRATEGY = stringPreferencesKey("resolution_strategy")
        val BACKEND_BASE_URL = stringPreferencesKey("backend_base_url")
        val PREFER_DIRECT_INNERTUBE = booleanPreferencesKey("prefer_direct_innertube")
        val EFFECTS_ENABLED = booleanPreferencesKey("dsp_effects_enabled")
        val AUTO_HEADROOM_ENABLED = booleanPreferencesKey("dsp_auto_headroom_enabled")
        val LIMITER_ENABLED = booleanPreferencesKey("dsp_limiter_enabled")
        val LIMITER_CEILING_DB = floatPreferencesKey("dsp_limiter_ceiling_db")
        val USE_SYSTEM_EQUALIZER = booleanPreferencesKey("dsp_use_system_equalizer")
        val SPATIAL_8D_PERIOD_SEC = floatPreferencesKey("dsp_spatial_8d_period_sec")
        val SPATIAL_8D_DIRECTION = stringPreferencesKey("dsp_spatial_8d_direction")
        val STEREO_WIDTH = floatPreferencesKey("dsp_stereo_width")
        val BALANCE = floatPreferencesKey("dsp_balance")
        val REVERB_MODE = stringPreferencesKey("dsp_reverb_mode")
        val REVERB_MIX = floatPreferencesKey("dsp_reverb_mix")
        val REVERB_ROOM_SIZE = floatPreferencesKey("dsp_reverb_room_size")
        val REVERB_DAMPING = floatPreferencesKey("dsp_reverb_damping")
        val DELAY_ENABLED = booleanPreferencesKey("dsp_delay_enabled")
        val DELAY_TIME_MS = floatPreferencesKey("dsp_delay_time_ms")
        val DELAY_FEEDBACK = floatPreferencesKey("dsp_delay_feedback")
        val DELAY_MIX = floatPreferencesKey("dsp_delay_mix")
        val DELAY_PING_PONG = booleanPreferencesKey("dsp_delay_ping_pong")
        val VOICE_CLARITY_ENABLED = booleanPreferencesKey("dsp_voice_clarity_enabled")
        val VOICE_CLARITY_AMOUNT = floatPreferencesKey("dsp_voice_clarity_amount")
        val CROSSFEED_ENABLED = booleanPreferencesKey("dsp_crossfeed_enabled")
        val CROSSFEED_AMOUNT = floatPreferencesKey("dsp_crossfeed_amount")
        val LOUDNESS_ENHANCER_ENABLED = booleanPreferencesKey("dsp_loudness_enhancer_enabled")
        val LOUDNESS_ENHANCER_DB = floatPreferencesKey("dsp_loudness_enhancer_db")
        val SYSTEM_SPATIALIZER_ENABLED = booleanPreferencesKey("dsp_system_spatializer_enabled")
        val EFFECTS_PROFILES_JSON = stringPreferencesKey("dsp_effects_profiles_json")
    }
}
