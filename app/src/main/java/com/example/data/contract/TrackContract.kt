package com.example.data.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val CONTRACT_VERSION = "1.0.0"

@Serializable
enum class SourceType {
    @SerialName("youtube_music")
    YOUTUBE_MUSIC,

    @SerialName("licensed_catalog")
    LICENSED_CATALOG,

    @SerialName("local")
    LOCAL,
}

@Serializable
enum class ResultType {
    @SerialName("song")
    SONG,

    @SerialName("album")
    ALBUM,

    @SerialName("artist")
    ARTIST,

    @SerialName("playlist")
    PLAYLIST,

    @SerialName("podcast_show")
    PODCAST_SHOW,

    @SerialName("podcast_episode")
    PODCAST_EPISODE,

    @SerialName("video")
    VIDEO,
}

@Serializable
enum class StreamQuality {
    @SerialName("low")
    LOW,

    @SerialName("normal")
    NORMAL,

    @SerialName("high")
    HIGH,

    @SerialName("best")
    BEST,
}

@Serializable
data class ArtistRefDto(
    val id: String? = null,
    val name: String,
)

@Serializable
data class AlbumRefDto(
    val id: String? = null,
    val title: String,
    val year: Int? = null,
    @SerialName("artwork_url")
    val artworkUrl: String? = null,
)

@Serializable
data class TrackDto(
    val id: String,
    val source: SourceType,
    @SerialName("source_id")
    val sourceId: String,
    @SerialName("result_type")
    val resultType: ResultType = ResultType.SONG,
    val title: String,
    val artists: List<ArtistRefDto> = emptyList(),
    val album: AlbumRefDto? = null,
    @SerialName("duration_seconds")
    val durationSeconds: Int? = null,
    @SerialName("artwork_url")
    val artworkUrl: String? = null,
    @SerialName("is_explicit")
    val isExplicit: Boolean = false,
    @SerialName("is_audio_only")
    val isAudioOnly: Boolean = true,
    @SerialName("badge_label")
    val badgeLabel: String? = null,
    @SerialName("playback_uri")
    val playbackUri: String? = null,
    @SerialName("metadata_only")
    val metadataOnly: Boolean = false,
    @SerialName("official_watch_url")
    val officialWatchUrl: String? = null,
    val bpm: Float? = null,
    @SerialName("bpm_reliable")
    val bpmReliable: Boolean = false,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

/**
 * Explicit distinct model representing music tracks per contract specification.
 */
typealias MusicTrackDto = TrackDto

@Serializable
data class SearchResponseDto(
    val query: String,
    @SerialName("filter_category")
    val filterCategory: String = "songs",
    val items: List<TrackDto> = emptyList(),
    @SerialName("continuation_token")
    val continuationToken: String? = null,
    @SerialName("music_filter_applied")
    val musicFilterApplied: Boolean = true,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
data class PlaylistSummaryDto(
    val id: String,
    val source: SourceType,
    @SerialName("source_id")
    val sourceId: String,
    val title: String,
    val description: String? = null,
    @SerialName("track_count")
    val trackCount: Int = 0,
    @SerialName("artwork_url")
    val artworkUrl: String? = null,
    val tracks: List<TrackDto> = emptyList(),
    @SerialName("music_filter_applied")
    val musicFilterApplied: Boolean = true,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
data class AlbumDetailResponseDto(
    val id: String,
    val source: SourceType,
    @SerialName("source_id")
    val sourceId: String,
    val title: String,
    val artists: List<ArtistRefDto> = emptyList(),
    val year: Int? = null,
    @SerialName("artwork_url")
    val artworkUrl: String? = null,
    val description: String? = null,
    val tracks: List<TrackDto> = emptyList(),
    @SerialName("other_versions")
    val otherVersions: List<AlbumRefDto> = emptyList(),
    @SerialName("music_filter_applied")
    val musicFilterApplied: Boolean = true,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
data class ArtistDetailResponseDto(
    val id: String,
    val source: SourceType,
    @SerialName("source_id")
    val sourceId: String,
    val name: String,
    val description: String? = null,
    @SerialName("subscribers_label")
    val subscribersLabel: String? = null,
    @SerialName("artwork_url")
    val artworkUrl: String? = null,
    @SerialName("top_tracks")
    val topTracks: List<TrackDto> = emptyList(),
    val albums: List<AlbumRefDto> = emptyList(),
    @SerialName("related_artists")
    val relatedArtists: List<ArtistRefDto> = emptyList(),
    @SerialName("music_filter_applied")
    val musicFilterApplied: Boolean = true,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
enum class PlaybackResolutionStatusDto {
    @SerialName("ready")
    READY,

    @SerialName("not_authorized")
    NOT_AUTHORIZED,

    @SerialName("unavailable")
    UNAVAILABLE,

    @SerialName("unsupported_source")
    UNSUPPORTED_SOURCE,

    @SerialName("expired")
    EXPIRED,

    @SerialName("network_failure")
    NETWORK_FAILURE,
}

@Serializable
enum class PlaybackModeDto {
    @SerialName("none")
    NONE,

    @SerialName("direct_tls_stream")
    DIRECT_TLS_STREAM,

    @SerialName("local_file")
    LOCAL_FILE,
}

@Serializable
data class PlaybackResolutionRequestDto(
    val source: SourceType = SourceType.LICENSED_CATALOG,
    @SerialName("source_id")
    val sourceId: String,
    @SerialName("track_id")
    val trackId: String,
    val quality: StreamQuality = StreamQuality.HIGH,
    @SerialName("request_id")
    val requestId: String,
    val refresh: Boolean = false,
    @SerialName("accept_codecs")
    val acceptCodecs: List<String> = emptyList(),
    @SerialName("allow_transcode")
    val allowTranscode: Boolean = false,
    @SerialName("preferred_codec")
    val preferredCodec: String? = null,
    @SerialName("metadata_duration_seconds")
    val metadataDurationSeconds: Int? = null,
)

@Serializable
data class PlaybackRefreshRequestDto(
    val source: SourceType = SourceType.LICENSED_CATALOG,
    @SerialName("source_id")
    val sourceId: String,
    @SerialName("track_id")
    val trackId: String,
    @SerialName("request_id")
    val requestId: String,
    val quality: StreamQuality = StreamQuality.HIGH,
    @SerialName("accept_codecs")
    val acceptCodecs: List<String> = emptyList(),
    @SerialName("allow_transcode")
    val allowTranscode: Boolean = false,
    @SerialName("preferred_codec")
    val preferredCodec: String? = null,
)

@Serializable
data class CatalogSearchRequestDto(
    val query: String,
    val category: String = "songs",
    @SerialName("include_music_videos")
    val includeMusicVideos: Boolean = false,
    @SerialName("accept_codecs")
    val acceptCodecs: String? = null,
)

@Serializable
data class PlaybackResolutionDto(
    @SerialName("request_id")
    val requestId: String,
    @SerialName("track_id")
    val trackId: String,
    val source: SourceType,
    @SerialName("source_id")
    val sourceId: String,
    val status: PlaybackResolutionStatusDto,
    @SerialName("playback_mode")
    val playbackMode: PlaybackModeDto = PlaybackModeDto.NONE,
    @SerialName("audio_only")
    val audioOnly: Boolean = true,
    @SerialName("playback_uri")
    val playbackUri: String? = null,
    @SerialName("mime_type")
    val mimeType: String? = null,
    val codec: String? = null,
    @SerialName("sample_rate_hz")
    val sampleRateHz: Int? = null,
    @SerialName("bitrate_kbps")
    val bitrateKbps: Int? = null,
    @SerialName("duration_seconds")
    val durationSeconds: Int? = null,
    @SerialName("content_length_bytes")
    val contentLengthBytes: Long? = null,
    @SerialName("loudness_db")
    val loudnessDb: Float? = null,
    val quality: StreamQuality = StreamQuality.HIGH,
    @SerialName("expires_at_epoch_ms")
    val expiresAtEpochMs: Long? = null,
    @SerialName("offline_permitted")
    val offlinePermitted: Boolean = false,
    @SerialName("refresh_supported")
    val refreshSupported: Boolean = false,
    @SerialName("is_transcoded")
    val isTranscoded: Boolean = false,
    @SerialName("transcode_source_codec")
    val transcodeSourceCodec: String? = null,
    @SerialName("accepted_codecs")
    val acceptedCodecs: List<String> = emptyList(),
    @SerialName("error_code")
    val errorCode: String? = null,
    @SerialName("error_message")
    val errorMessage: String? = null,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
data class StreamResolutionDto(
    @SerialName("track_id")
    val trackId: String,
    val source: SourceType,
    @SerialName("source_id")
    val sourceId: String,
    val status: PlaybackResolutionStatusDto = PlaybackResolutionStatusDto.UNSUPPORTED_SOURCE,
    @SerialName("playback_mode")
    val playbackMode: PlaybackModeDto = PlaybackModeDto.NONE,
    @SerialName("audio_only")
    val audioOnly: Boolean = true,
    @SerialName("stream_url")
    val streamUrl: String? = null,
    @SerialName("expires_at_epoch_ms")
    val expiresAtEpochMs: Long? = null,
    val codec: String? = null,
    @SerialName("mime_type")
    val mimeType: String? = null,
    @SerialName("bitrate_kbps")
    val bitrateKbps: Int? = null,
    @SerialName("sample_rate_hz")
    val sampleRateHz: Int? = null,
    @SerialName("loudness_db")
    val loudnessDb: Float? = null,
    val quality: StreamQuality = StreamQuality.HIGH,
    @SerialName("is_transcoded")
    val isTranscoded: Boolean = false,
    @SerialName("transcode_source_codec")
    val transcodeSourceCodec: String? = null,
    @SerialName("accepted_codecs")
    val acceptedCodecs: List<String> = emptyList(),
    @SerialName("offline_permitted")
    val offlinePermitted: Boolean = false,
    @SerialName("requires_client_resolver")
    val requiresClientResolver: Boolean = false,
    @SerialName("error_code")
    val errorCode: String? = null,
    @SerialName("error_message")
    val errorMessage: String? = null,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
data class DataApiQuotaEstimateDto(
    @SerialName("window_date_pt")
    val windowDatePt: String,
    @SerialName("resets_at_utc")
    val resetsAtUtc: String,
    @SerialName("general_used")
    val generalUsed: Int = 0,
    @SerialName("general_limit")
    val generalLimit: Int = 10000,
    @SerialName("podcast_job_reserved")
    val podcastJobReserved: Int = 1500,
    @SerialName("search_used")
    val searchUsed: Int = 0,
    @SerialName("search_limit")
    val searchLimit: Int = 100,
    @SerialName("search_user_reserved")
    val searchUserReserved: Int = 80,
)

@Serializable
data class DataApiHealthDto(
    val enabled: Boolean,
    val configured: Boolean = false,
    @SerialName("provider_status")
    val providerStatus: String = "unconfigured",
    @SerialName("circuit_state")
    val circuitState: String = "closed",
    @SerialName("search_primary")
    val searchPrimary: String = "innertube",
    @SerialName("quota_estimate")
    val quotaEstimate: DataApiQuotaEstimateDto,
    @SerialName("last_error")
    val lastError: String? = null,
    @SerialName("last_error_code")
    val lastErrorCode: String? = null,
    @SerialName("last_error_at")
    val lastErrorAt: String? = null,
    @SerialName("metadata_oldest_age_seconds")
    val metadataOldestAgeSeconds: Long? = null,
    @SerialName("metadata_newest_age_seconds")
    val metadataNewestAgeSeconds: Long? = null,
    @SerialName("cached_entries_count")
    val cachedEntriesCount: Int = 0,
)

@Serializable
data class YtdlpHealthBlockDto(
    val version: String? = null,
    val enabled: Boolean = true,
    @SerialName("last_successful_resolve_at")
    val lastSuccessfulResolveAt: String? = null,
    @SerialName("last_search_at")
    val lastSearchAt: String? = null,
    @SerialName("last_resolve_at")
    val lastResolveAt: String? = null,
    @SerialName("last_upgrade_status")
    val lastUpgradeStatus: String? = null,
    @SerialName("last_upgrade_at")
    val lastUpgradeAt: String? = null,
    @SerialName("canary_status")
    val canaryStatus: String? = null,
    @SerialName("workers_busy")
    val workersBusy: Int = 0,
    // E11 additive pool stats (all defaulted; older backends omit them)
    @SerialName("workers_total")
    val workersTotal: Int = 0,
    @SerialName("total_calls")
    val totalCalls: Int = 0,
    val timeouts: Int = 0,
    val errors: Int = 0,
    @SerialName("singleflight_hits")
    val singleflightHits: Int = 0,
    @SerialName("pool_recycles")
    val poolRecycles: Int = 0,
    val cache: Map<String, Int> = emptyMap(),
)

@Serializable
data class InnerTubeHealthBlockDto(
    val enabled: Boolean = true,
    @SerialName("library_available")
    val libraryAvailable: Boolean = false,
    val version: String? = null,
    @SerialName("client_name")
    val clientName: String = "WEB_REMIX",
    @SerialName("player_client_name")
    val playerClientName: String = "WEB_REMIX",
    @SerialName("fallback_to_ytdlp")
    val fallbackToYtdlp: Boolean = true,
    @SerialName("total_calls")
    val totalCalls: Int = 0,
    @SerialName("cache_hits")
    val cacheHits: Int = 0,
    @SerialName("singleflight_hits")
    val singleflightHits: Int = 0,
    val timeouts: Int = 0,
    val errors: Int = 0,
    @SerialName("cipher_protected_count")
    val cipherProtectedCount: Int = 0,
    @SerialName("last_search_at")
    val lastSearchAt: String? = null,
    @SerialName("last_resolve_at")
    val lastResolveAt: String? = null,
    val cache: Map<String, Int> = emptyMap(),
)

@Serializable
data class HealthResponseDto(
    val status: String,
    val service: String,
    val version: String,
    @SerialName("contract_version")
    val contractVersion: String,
    @SerialName("music_filter_active")
    val musicFilterActive: Boolean,
    @SerialName("database_configured")
    val databaseConfigured: Boolean,
    @SerialName("redis_configured")
    val redisConfigured: Boolean,
    @SerialName("data_api")
    val dataApi: DataApiHealthDto? = null,
    val ytdlp: YtdlpHealthBlockDto? = null,
    val innertube: InnerTubeHealthBlockDto? = null,
)

@Serializable
data class PodcastEpisodeDto(
    val id: String,
    val source: SourceType = SourceType.YOUTUBE_MUSIC,
    @SerialName("source_id")
    val sourceId: String,
    @SerialName("show_id")
    val showId: String,
    @SerialName("show_title")
    val showTitle: String,
    val title: String,
    val description: String? = null,
    @SerialName("published_label")
    val publishedLabel: String? = null,
    @SerialName("duration_seconds")
    val durationSeconds: Int? = null,
    @SerialName("artwork_url")
    val artworkUrl: String? = null,
    @SerialName("is_audio_only")
    val isAudioOnly: Boolean = true,
    @SerialName("audio_feed_url")
    val audioFeedUrl: String? = null,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
data class PodcastShowSummaryDto(
    val id: String,
    val source: SourceType = SourceType.YOUTUBE_MUSIC,
    @SerialName("source_id")
    val sourceId: String,
    val title: String,
    val host: String? = null,
    val description: String? = null,
    @SerialName("artwork_url")
    val artworkUrl: String? = null,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
data class PodcastSearchResponseDto(
    val query: String,
    val shows: List<PodcastShowSummaryDto> = emptyList(),
    val episodes: List<PodcastEpisodeDto> = emptyList(),
    @SerialName("podcast_isolation_active")
    val podcastIsolationActive: Boolean = true,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
data class PodcastShowDetailDto(
    val id: String,
    val source: SourceType = SourceType.YOUTUBE_MUSIC,
    @SerialName("source_id")
    val sourceId: String,
    val title: String,
    val host: String? = null,
    val description: String? = null,
    @SerialName("artwork_url")
    val artworkUrl: String? = null,
    val episodes: List<PodcastEpisodeDto> = emptyList(),
    @SerialName("podcast_isolation_active")
    val podcastIsolationActive: Boolean = true,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
data class FeaturedSectionDto(
    val id: String,
    val title: String,
    val kind: String = "playlists",
    val items: List<TrackDto> = emptyList(),
)

@Serializable
data class FeaturedResponseDto(
    val sections: List<FeaturedSectionDto> = emptyList(),
    @SerialName("music_filter_applied")
    val musicFilterApplied: Boolean = true,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
data class ClipResolutionDto(
    @SerialName("track_id")
    val trackId: String,
    val source: SourceType = SourceType.YOUTUBE_MUSIC,
    @SerialName("source_id")
    val sourceId: String,
    @SerialName("video_only")
    val videoOnly: Boolean = true,
    @SerialName("clip_url")
    val clipUrl: String? = null,
    @SerialName("max_height")
    val maxHeight: Int = 480,
    val width: Int? = null,
    val height: Int? = null,
    @SerialName("mime_type")
    val mimeType: String? = null,
    @SerialName("loop_start_ms")
    val loopStartMs: Long = 0L,
    @SerialName("loop_end_ms")
    val loopEndMs: Long = 8000L,
    @SerialName("expires_at_epoch_ms")
    val expiresAtEpochMs: Long? = null,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

/**
 * yt-dlp search result_type values (server `ResultType` in app/schemas/ytdlp.py).
 * Distinct from the licensed-catalog [ResultType] enum above.
 */
@Serializable
enum class YtdlpResultTypeDto {
    @SerialName("track")
    TRACK,

    @SerialName("episode")
    EPISODE,

    @SerialName("playlist")
    PLAYLIST,

    @SerialName("show")
    SHOW,
}

/**
 * yt-dlp search result item. Field names mirror the server SearchItem schema
 * exactly (`video_id`/`duration_s`); the earlier `source_id`/`duration_seconds`
 * shape never matched the live backend and yielded empty track ids.
 */
@Serializable
data class YtdlpSearchItemDto(
    @SerialName("video_id")
    val videoId: String? = null,
    @SerialName("playlist_id")
    val playlistId: String? = null,
    @SerialName("result_type")
    val resultType: YtdlpResultTypeDto = YtdlpResultTypeDto.TRACK,
    val title: String,
    @SerialName("channel_or_author")
    val channelOrAuthor: String? = null,
    @SerialName("duration_s")
    val durationS: Float? = null,
    @SerialName("published_at")
    val publishedAt: String? = null,
    @SerialName("thumbnail_url")
    val thumbnailUrl: String? = null,
    val kind: StreamKindDto = StreamKindDto.MUSIC,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
) {
    /** Legacy accessor kept for existing callers: video id, else playlist id. */
    val sourceId: String? get() = videoId ?: playlistId

    /** Legacy accessor: whole-second duration for UI models expecting Int?. */
    val durationSeconds: Int? get() = durationS?.toInt()
}

@Serializable
enum class StreamKindDto {
    @SerialName("music")
    MUSIC,
    @SerialName("podcast")
    PODCAST,
}

@Serializable
enum class SearchKindDto {
    @SerialName("all")
    ALL,
    @SerialName("music")
    MUSIC,
    @SerialName("podcast")
    PODCAST,
}

@Serializable
enum class SearchSortDto {
    @SerialName("relevance")
    RELEVANCE,
    @SerialName("recent")
    RECENT,
}

/**
 * yt-dlp search response.
 */
@Serializable
data class YtdlpSearchResponseDto(
    val query: String,
    val kind: SearchKindDto = SearchKindDto.ALL,
    val sort: SearchSortDto = SearchSortDto.RELEVANCE,
    val items: List<YtdlpSearchItemDto> = emptyList(),
    val cached: Boolean = false,
    @SerialName("resolver_version")
    val resolverVersion: String,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

/**
 * yt-dlp podcast episode item.
 */
@Serializable
data class YtdlpEpisodeItemDto(
    @SerialName("video_id")
    val videoId: String,
    val title: String,
    // Server EpisodeItem uses duration_s (float); `duration_seconds` was a
    // fictional field that silently deserialized to null against the live API.
    @SerialName("duration_s")
    val durationS: Float? = null,
    @SerialName("published_at")
    val publishedAt: String? = null,
    @SerialName("channel_or_author")
    val channelOrAuthor: String? = null,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
) {
    /** Legacy accessor: whole-second duration for existing callers. */
    val durationSeconds: Int? get() = durationS?.toInt()
}

/**
 * yt-dlp podcast episodes response.
 */
@Serializable
data class YtdlpEpisodeListResponseDto(
    @SerialName("playlist_id")
    val playlistId: String,
    val title: String? = null,
    val episodes: List<YtdlpEpisodeItemDto> = emptyList(),
    val cached: Boolean = false,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

/**
 * yt-dlp resolved stream metadata (for metadata_only=true prefetch).
 */
@Serializable
data class YtdlpResolvedStreamDto(
    @SerialName("video_id")
    val videoId: String,
    val kind: StreamKindDto,
    val codec: String,
    val container: String,
    @SerialName("bitrate_kbps")
    val bitrateKbps: Int? = null,
    @SerialName("sample_rate")
    val sampleRate: Int? = null,
    val channels: Int? = null,
    @SerialName("duration_s")
    val durationS: Float,
    @SerialName("content_length")
    val contentLength: Long? = null,
    val loudness: Float? = null,
    val chapters: List<YtdlpChapterDto>? = null,
    @SerialName("expires_at")
    val expiresAt: String,
    @SerialName("resolver_version")
    val resolverVersion: String,
    @SerialName("resolved_at")
    val resolvedAt: String,
    val quality: StreamQuality,
    @SerialName("mime_type")
    val mimeType: String? = null,
    @SerialName("schema_version")
    val schemaVersion: String = CONTRACT_VERSION,
)

@Serializable
data class YtdlpChapterDto(
    val title: String,
    @SerialName("start_s")
    val startS: Float,
    @SerialName("end_s")
    val endS: Float? = null,
)

/**
 * yt-dlp error envelope (matches backend ErrorEnvelope).
 */
@Serializable
data class YtdlpErrorEnvelopeDto(
    val code: String,
    val message: String,
    @SerialName("recovery_action")
    val recoveryAction: String,
    val retryable: Boolean,
    @SerialName("request_id")
    val requestId: String,
)
