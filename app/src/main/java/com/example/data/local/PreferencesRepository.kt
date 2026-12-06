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
    val allowServerTranscoding: Boolean = false,
    val rustEngineForAllFormats: Boolean = false,
    val resolutionStrategy: String = ResolutionStrategy.SERVER_FIRST.name,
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
            djModeEnabled = djModeEnabled,
            djTransitionDurationSeconds = djTransitionDurationSeconds,
            djBpmAwareEnabled = djBpmAwareEnabled,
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
            backendBaseUrl = BuildConfig.BACKEND_BASE_URL,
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
        PlaybackPreferencesStore.setUpdaterRepoSlug(snapshot.updaterRepoSlug)
        PlaybackPreferencesStore.setAllowServerTranscoding(snapshot.allowServerTranscoding)
        PlaybackPreferencesStore.setRustEngineForAllFormats(snapshot.rustEngineForAllFormats)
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
    }
}
