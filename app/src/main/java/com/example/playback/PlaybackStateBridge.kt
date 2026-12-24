package com.example.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.example.R
import com.example.ui.model.ArtworkResResolver
import com.example.ui.model.SleepTimerState
import com.example.ui.model.UiTrack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ServicePlaybackMeta(
    val activeTrackId: String? = null,
    val activeQualityLabel: String = "Audio",
    val activeTransportLabel: String = "Local",
    val activeEngineRoute: AudioEngineRoute = AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK,
    val outputCapabilitiesSummary: String = "",
    val codecCapabilitySummary: String = "",
    val activeTransitionLabel: String = "Gapless",
    val isBluetoothOutputActive: Boolean = false,
    val availableOutputDevices: List<AudioOutputDeviceItem> = emptyList(),
    val selectedOutputDeviceId: Int? = null,
    val playbackError: PlaybackError? = null,
    val retryAttempt: Int = 0,
    val isNetworkPaused: Boolean = false,
    val resolvedQualityByTrackId: Map<String, String> = emptyMap(),
    val sleepTimer: SleepTimerState = SleepTimerState(),
    val eqStatusSummary: String = "",
    val isAudioProcessed: Boolean = false,
    val activeDspBackendLabel: String = "",
)

/**
 * Lightweight in-process bridge surfacing service-owned playback metadata
 * (active codec/bitrate badge, audio engine route, network transport, retry count,
 * audio output devices, sleep timer, and typed PlaybackError) to UI observers
 * without breaking Media3 service ownership.
 */
object PlaybackStateBridge {
    private val _meta = MutableStateFlow(ServicePlaybackMeta())
    val meta: StateFlow<ServicePlaybackMeta> = _meta.asStateFlow()

    fun reportEqStatusSummary(summary: String) {
        _meta.update { it.copy(eqStatusSummary = summary) }
    }

    fun reportAudioProcessingState(isProcessed: Boolean, backendLabel: String) {
        _meta.update { current ->
            val updatedBadge = AudioProcessingPolicy.applyProcessedBadgeInvariant(
                rawBadge = current.activeQualityLabel,
                isProcessed = isProcessed,
            )
            current.copy(
                isAudioProcessed = isProcessed,
                activeDspBackendLabel = backendLabel,
                activeQualityLabel = updatedBadge,
            )
        }
    }

    fun reportCapabilitiesSummary(summary: String) {
        _meta.update { it.copy(outputCapabilitiesSummary = summary) }
    }

    fun reportCodecCapabilitySummary(summary: String) {
        _meta.update { it.copy(codecCapabilitySummary = summary) }
    }

    fun reportBluetoothOutputActive(active: Boolean) {
        _meta.update { it.copy(isBluetoothOutputActive = active) }
    }

    fun reportTransitionMode(label: String) {
        _meta.update { it.copy(activeTransitionLabel = label) }
    }

    fun reportAudioOutputDevices(
        devices: List<AudioOutputDeviceItem>,
        selectedDeviceId: Int?,
    ) {
        _meta.update {
            it.copy(
                availableOutputDevices = devices,
                selectedOutputDeviceId = selectedDeviceId,
            )
        }
    }

    fun reportResolvedStream(trackId: String, entry: ResolvedStreamEntry) {
        _meta.update { current ->
            val effectiveBadge = AudioProcessingPolicy.applyProcessedBadgeInvariant(
                rawBadge = entry.qualityLabel,
                isProcessed = current.isAudioProcessed,
            )
            current.copy(
                activeTrackId = trackId,
                activeQualityLabel = effectiveBadge,
                activeTransportLabel = entry.transportLabel,
                activeEngineRoute = entry.engineRoute,
                activeTransitionLabel = entry.transitionKind.label,
                isBluetoothOutputActive = entry.isBluetoothOutput,
                playbackError = null,
                retryAttempt = 0,
                resolvedQualityByTrackId = current.resolvedQualityByTrackId + (trackId to effectiveBadge),
            )
        }
    }

    fun reportNativeEngineStatus(
        trackId: String,
        qualityLabel: String,
        engineRoute: AudioEngineRoute,
        transportLabel: String,
        transitionLabel: String = "Gapless",
        isBluetoothOutput: Boolean = false,
    ) {
        _meta.update { current ->
            val effectiveBadge = AudioProcessingPolicy.applyProcessedBadgeInvariant(
                rawBadge = qualityLabel,
                isProcessed = current.isAudioProcessed,
            )
            current.copy(
                activeTrackId = trackId,
                activeQualityLabel = effectiveBadge,
                activeTransportLabel = transportLabel,
                activeEngineRoute = engineRoute,
                activeTransitionLabel = transitionLabel,
                isBluetoothOutputActive = isBluetoothOutput,
                resolvedQualityByTrackId = current.resolvedQualityByTrackId + (trackId to effectiveBadge),
            )
        }
    }

    fun reportRetryAttempt(trackId: String, attempt: Int) {
        _meta.update {
            it.copy(
                activeTrackId = trackId,
                retryAttempt = attempt,
            )
        }
    }

    fun reportSleepTimer(state: SleepTimerState) {
        _meta.update { it.copy(sleepTimer = state) }
    }

    fun reportError(error: PlaybackError?) {
        _meta.update {
            it.copy(
                playbackError = error,
                retryAttempt = 0,
            )
        }
    }

    fun reportNetworkPaused(paused: Boolean) {
        _meta.update { it.copy(isNetworkPaused = paused) }
    }

    fun prepareForTrack(
        trackId: String,
        initialQualityLabel: String,
        initialTransportLabel: String? = null,
    ) {
        val isLocal = trackId.startsWith("sample:") ||
            trackId.startsWith("sample_pod:") ||
            trackId.startsWith("local:")
        _meta.update { current ->
            val cachedQuality = current.resolvedQualityByTrackId[trackId]
            current.copy(
                activeTrackId = trackId,
                activeQualityLabel = cachedQuality ?: initialQualityLabel.ifBlank { "Audio" },
                activeTransportLabel = initialTransportLabel ?: if (isLocal) "Local" else "Resolving…",
                activeEngineRoute = if (isLocal) {
                    AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK
                } else {
                    AudioEngineRoute.EXOPLAYER_STREAM
                },
                playbackError = null,
                retryAttempt = 0,
                isNetworkPaused = false,
            )
        }
    }

    fun clearError() {
        _meta.update { it.copy(playbackError = null, retryAttempt = 0, isNetworkPaused = false) }
    }
}

object MediaItemMapper {
    const val EXTRA_ARTWORK_RES = "cadence_artwork_res"
    const val EXTRA_ARTWORK_URL = "cadence_artwork_url"
    const val EXTRA_DURATION_SECONDS = "cadence_duration_seconds"
    const val EXTRA_QUALITY_LABEL = "cadence_quality_label"
    const val EXTRA_ARTIST_ID = "cadence_artist_id"
    const val EXTRA_ALBUM_ID = "cadence_album_id"
    const val EXTRA_YEAR = "cadence_year"
    const val EXTRA_EXPLICIT = "cadence_explicit"
    const val EXTRA_IS_PODCAST_EPISODE = "cadence_is_podcast_episode"
    const val EXTRA_PODCAST_SHOW_ID = "cadence_podcast_show_id"
    const val EXTRA_IS_METADATA_ONLY = "cadence_is_metadata_only"

    fun toMediaItem(
        track: UiTrack,
        virtualUri: Uri,
        includeLockScreenCover: Boolean = PlaybackPreferencesStore.state.value.lockScreenCoverEnabled,
    ): MediaItem {
        val extras = Bundle().apply {
            putInt(EXTRA_ARTWORK_RES, track.artworkRes)
            track.artworkUrl?.let { putString(EXTRA_ARTWORK_URL, it) }
            putInt(EXTRA_DURATION_SECONDS, track.durationSeconds)
            putString(EXTRA_QUALITY_LABEL, track.qualityLabel)
            putString(EXTRA_ARTIST_ID, track.artistId)
            putString(EXTRA_ALBUM_ID, track.albumId)
            putInt(EXTRA_YEAR, track.year)
            putBoolean(EXTRA_EXPLICIT, track.isExplicit)
            putBoolean(EXTRA_IS_PODCAST_EPISODE, track.isPodcastEpisode)
            track.podcastShowId?.let { putString(EXTRA_PODCAST_SHOW_ID, it) }
            putBoolean(EXTRA_IS_METADATA_ONLY, track.isMetadataOnly)
        }
        val sessionArtworkUri = if (includeLockScreenCover) {
            track.artworkUrl?.let(Uri::parse)
        } else {
            null
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artistName)
            .setAlbumTitle(track.albumTitle)
            .setArtworkUri(sessionArtworkUri)
            .setIsBrowsable(false)
            .setIsPlayable(!track.isMetadataOnly)
            .setExtras(extras)
            .build()

        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(virtualUri)
            .setMediaMetadata(metadata)
            .build()
    }

    fun withLockScreenCoverApplied(item: MediaItem, showCover: Boolean): MediaItem {
        val meta = item.mediaMetadata
        val preservedUrl = meta.extras?.getString(EXTRA_ARTWORK_URL) ?: meta.artworkUri?.toString()
        val desiredUri = if (showCover) preservedUrl?.let(Uri::parse) else null
        if (meta.artworkUri == desiredUri) {
            return item
        }
        val updatedExtras = Bundle(meta.extras ?: Bundle()).apply {
            preservedUrl?.let { putString(EXTRA_ARTWORK_URL, it) }
        }
        val updatedMeta = meta.buildUpon()
            .setArtworkUri(desiredUri)
            .setExtras(updatedExtras)
            .build()
        return item.buildUpon()
            .setMediaMetadata(updatedMeta)
            .build()
    }

    fun isPodcastMediaItem(item: MediaItem?): Boolean =
        item?.mediaMetadata?.extras?.getBoolean(EXTRA_IS_PODCAST_EPISODE, false) == true ||
            item?.mediaId?.startsWith("sample_pod:") == true

    fun tempoEstimate(item: MediaItem?): TempoEstimate? = null

    fun toUiTrack(item: MediaItem, fallbackLookup: ((String) -> UiTrack?)? = null): UiTrack {
        val fallback = fallbackLookup?.invoke(item.mediaId)
        val meta = item.mediaMetadata
        val extras = meta.extras
        val resolvedArtistId = extras?.getString(EXTRA_ARTIST_ID) ?: fallback?.artistId ?: "artist_unknown"
        val resolvedAlbumId = extras?.getString(EXTRA_ALBUM_ID) ?: fallback?.albumId ?: "album_unknown"
        val rawArtworkRes = extras?.getInt(EXTRA_ARTWORK_RES, 0) ?: 0
        val artworkRes = ArtworkResResolver.resolveTrackArtwork(
            trackId = item.mediaId,
            albumId = resolvedAlbumId,
            artistId = resolvedArtistId,
            persistedRes = rawArtworkRes,
            fallbackRes = fallback?.artworkRes ?: ArtworkResResolver.ART_MIDNIGHT,
        )

        return UiTrack(
            id = item.mediaId,
            title = meta.title?.toString() ?: fallback?.title ?: item.mediaId,
            artistId = resolvedArtistId,
            artistName = meta.artist?.toString() ?: fallback?.artistName ?: "Unknown Artist",
            albumId = resolvedAlbumId,
            albumTitle = meta.albumTitle?.toString() ?: fallback?.albumTitle ?: "Single",
            durationSeconds = extras?.getInt(EXTRA_DURATION_SECONDS, fallback?.durationSeconds ?: 0)
                ?: fallback?.durationSeconds ?: 0,
            artworkRes = artworkRes,
            artworkUrl = extras?.getString(EXTRA_ARTWORK_URL)
                ?: meta.artworkUri?.toString()
                ?: fallback?.artworkUrl,
            trackNumber = fallback?.trackNumber ?: 1,
            year = extras?.getInt(EXTRA_YEAR, fallback?.year ?: 2024) ?: fallback?.year ?: 2024,
            qualityLabel = PlaybackStateBridge.meta.value.resolvedQualityByTrackId[item.mediaId]
                ?: extras?.getString(EXTRA_QUALITY_LABEL)
                ?: fallback?.qualityLabel
                ?: "Audio",
            credits = fallback?.credits ?: "",
            isExplicit = extras?.getBoolean(EXTRA_EXPLICIT, fallback?.isExplicit ?: false)
                ?: fallback?.isExplicit ?: false,
            isPodcastEpisode = extras?.getBoolean(EXTRA_IS_PODCAST_EPISODE, fallback?.isPodcastEpisode ?: false)
                ?: fallback?.isPodcastEpisode ?: false,
            podcastShowId = extras?.getString(EXTRA_PODCAST_SHOW_ID) ?: fallback?.podcastShowId,
        )
    }
}
