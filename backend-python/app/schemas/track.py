from __future__ import annotations

from enum import Enum
from typing import Literal

from pydantic import BaseModel, Field

# Import ytdlp health block to avoid forward reference issues
try:
    from app.schemas.ytdlp import YtdlpHealthBlock
except ImportError:
    YtdlpHealthBlock = None  # type: ignore[misc,assignment]

try:
    from app.schemas.innertube import InnerTubeHealthBlock
except ImportError:
    InnerTubeHealthBlock = None  # type: ignore[misc,assignment]

CONTRACT_VERSION = "1.0.0"


class SourceType(str, Enum):
    YOUTUBE_MUSIC = "youtube_music"
    LICENSED_CATALOG = "licensed_catalog"
    LOCAL = "local"


class ResultType(str, Enum):
    SONG = "song"
    ALBUM = "album"
    ARTIST = "artist"
    PLAYLIST = "playlist"
    PODCAST_SHOW = "podcast_show"
    PODCAST_EPISODE = "podcast_episode"
    VIDEO = "video"


class StreamQuality(str, Enum):
    LOW = "low"
    NORMAL = "normal"
    HIGH = "high"
    BEST = "best"


class ArtistRef(BaseModel):
    id: str | None = None
    name: str = Field(min_length=1)


class AlbumRef(BaseModel):
    id: str | None = None
    title: str = Field(min_length=1)
    year: int | None = None
    artwork_url: str | None = None


class Track(BaseModel):
    id: str = Field(min_length=1, description="Canonical source-qualified identifier")
    source: SourceType
    source_id: str = Field(min_length=1, description="Upstream catalog identifier")
    result_type: ResultType = ResultType.SONG
    title: str = Field(min_length=1)
    artists: list[ArtistRef] = Field(default_factory=list)
    album: AlbumRef | None = None
    duration_seconds: int | None = Field(default=None, ge=0)
    artwork_url: str | None = None
    is_explicit: bool = False
    is_audio_only: bool = True
    metadata_only: bool = False
    badge_label: str | None = None
    playback_uri: str | None = None
    official_watch_url: str | None = None
    bpm: float | None = Field(default=None, ge=0.0, le=300.0)
    bpm_reliable: bool = False
    schema_version: str = CONTRACT_VERSION


class SearchResponse(BaseModel):
    query: str
    filter_category: str = "songs"
    items: list[Track] = Field(default_factory=list)
    continuation_token: str | None = None
    music_filter_applied: bool = True
    schema_version: str = CONTRACT_VERSION


class PlaylistSummary(BaseModel):
    id: str
    source: SourceType
    source_id: str
    title: str
    description: str | None = None
    track_count: int = Field(default=0, ge=0)
    artwork_url: str | None = None
    tracks: list[Track] = Field(default_factory=list)
    music_filter_applied: bool = True
    schema_version: str = CONTRACT_VERSION


class AlbumDetailResponse(BaseModel):
    id: str
    source: SourceType
    source_id: str
    title: str
    artists: list[ArtistRef] = Field(default_factory=list)
    year: int | None = None
    artwork_url: str | None = None
    description: str | None = None
    tracks: list[Track] = Field(default_factory=list)
    other_versions: list[AlbumRef] = Field(default_factory=list)
    music_filter_applied: bool = True
    schema_version: str = CONTRACT_VERSION


class ArtistDetailResponse(BaseModel):
    id: str
    source: SourceType
    source_id: str
    name: str
    description: str | None = None
    subscribers_label: str | None = None
    artwork_url: str | None = None
    top_tracks: list[Track] = Field(default_factory=list)
    albums: list[AlbumRef] = Field(default_factory=list)
    related_artists: list[ArtistRef] = Field(default_factory=list)
    music_filter_applied: bool = True
    schema_version: str = CONTRACT_VERSION


class PlaybackStatus(str, Enum):
    READY = "ready"
    NOT_AUTHORIZED = "not_authorized"
    UNAVAILABLE = "unavailable"
    UNSUPPORTED_SOURCE = "unsupported_source"
    EXPIRED = "expired"
    NETWORK_FAILURE = "network_failure"


class PlaybackMode(str, Enum):
    NONE = "none"
    DIRECT_TLS_STREAM = "direct_tls_stream"
    LOCAL_FILE = "local_file"


class PlaybackResolutionRequest(BaseModel):
    source: SourceType = SourceType.LICENSED_CATALOG
    source_id: str = Field(min_length=1, max_length=160)
    track_id: str = Field(min_length=1, max_length=160)
    quality: StreamQuality = StreamQuality.HIGH
    request_id: str = Field(min_length=8, max_length=64)
    refresh: bool = False
    accept_codecs: list[str] = Field(default_factory=list)
    allow_transcode: bool = False
    preferred_codec: str | None = None
    metadata_duration_seconds: int | None = Field(default=None, ge=0)


class PlaybackRefreshRequest(BaseModel):
    source: SourceType = SourceType.LICENSED_CATALOG
    source_id: str = Field(min_length=1, max_length=160)
    track_id: str = Field(min_length=1, max_length=160)
    request_id: str = Field(min_length=8, max_length=64)
    quality: StreamQuality = StreamQuality.HIGH
    accept_codecs: list[str] = Field(default_factory=list)
    allow_transcode: bool = False
    preferred_codec: str | None = None


class CatalogSearchRequest(BaseModel):
    query: str = Field(min_length=1, max_length=200)
    category: str = Field(default="songs", pattern="^(songs|albums|artists|playlists)$")
    include_music_videos: bool = False
    accept_codecs: str | None = None


class PlaybackResolution(BaseModel):
    request_id: str
    track_id: str
    source: SourceType
    source_id: str
    status: PlaybackStatus
    playback_mode: PlaybackMode = PlaybackMode.NONE
    audio_only: bool = True
    playback_uri: str | None = None
    mime_type: str | None = None
    codec: str | None = None
    sample_rate_hz: int | None = None
    bitrate_kbps: int | None = None
    duration_seconds: int | None = Field(default=None, ge=0)
    content_length_bytes: int | None = Field(default=None, ge=0)
    loudness_db: float | None = None
    quality: StreamQuality = StreamQuality.HIGH
    expires_at_epoch_ms: int | None = None
    offline_permitted: bool = False
    refresh_supported: bool = False
    metadata_only: bool = False
    official_watch_url: str | None = None
    is_transcoded: bool = False
    transcode_source_codec: str | None = None
    accepted_codecs: list[str] = Field(default_factory=list)
    error_code: str | None = None
    error_message: str | None = None
    schema_version: str = CONTRACT_VERSION


class StreamResolution(BaseModel):
    track_id: str
    source: SourceType
    source_id: str
    status: PlaybackStatus = PlaybackStatus.UNSUPPORTED_SOURCE
    playback_mode: PlaybackMode = PlaybackMode.NONE
    audio_only: bool = True
    stream_url: str | None = None
    expires_at_epoch_ms: int | None = None
    codec: str | None = None
    mime_type: str | None = None
    bitrate_kbps: int | None = None
    sample_rate_hz: int | None = None
    loudness_db: float | None = None
    quality: StreamQuality = StreamQuality.HIGH
    is_transcoded: bool = False
    transcode_source_codec: str | None = None
    accepted_codecs: list[str] = Field(default_factory=list)
    offline_permitted: bool = False
    requires_client_resolver: bool = False
    metadata_only: bool = False
    official_watch_url: str | None = None
    error_code: str | None = None
    error_message: str | None = None
    schema_version: str = CONTRACT_VERSION


class DataApiQuotaEstimate(BaseModel):
    window_date_pt: str
    resets_at_utc: str
    general_used: int = Field(default=0, ge=0)
    general_limit: int = Field(default=10000, ge=0)
    podcast_job_reserved: int = Field(default=1500, ge=0)
    search_used: int = Field(default=0, ge=0)
    search_limit: int = Field(default=100, ge=0)
    search_user_reserved: int = Field(default=80, ge=0)


class DataApiHealthStatus(BaseModel):
    enabled: bool
    configured: bool = False
    provider_status: Literal["active", "disabled", "degraded_fallback", "unconfigured"] = "unconfigured"
    circuit_state: Literal["closed", "open_quota_exceeded", "open_key_invalid", "open_forbidden"] = "closed"
    search_primary: Literal["innertube", "data_api"] = "innertube"
    quota_estimate: DataApiQuotaEstimate
    last_error: str | None = None
    last_error_code: str | None = None
    last_error_at: str | None = None
    metadata_oldest_age_seconds: int | None = Field(default=None, ge=0)
    metadata_newest_age_seconds: int | None = Field(default=None, ge=0)
    cached_entries_count: int = Field(default=0, ge=0)


class HealthResponse(BaseModel):
    status: Literal["ok", "degraded"]
    service: str
    version: str
    contract_version: str
    music_filter_active: bool
    database_configured: bool
    redis_configured: bool
    data_api: DataApiHealthStatus | None = None
    ytdlp: YtdlpHealthBlock | None = None
    innertube: InnerTubeHealthBlock | None = None


class PodcastEpisodeItem(BaseModel):
    id: str
    source: SourceType = SourceType.YOUTUBE_MUSIC
    source_id: str
    show_id: str
    show_title: str
    title: str
    description: str | None = None
    published_label: str | None = None
    duration_seconds: int | None = Field(default=None, ge=0)
    artwork_url: str | None = None
    is_audio_only: bool = True
    metadata_only: bool = False
    enclosure_url: str | None = None
    enclosure_mime_type: str | None = None
    feed_url: str | None = None
    official_watch_url: str | None = None
    schema_version: str = CONTRACT_VERSION


class PodcastShowSummary(BaseModel):
    id: str
    source: SourceType = SourceType.YOUTUBE_MUSIC
    source_id: str
    title: str
    host: str | None = None
    description: str | None = None
    artwork_url: str | None = None
    feed_url: str | None = None
    official_watch_url: str | None = None
    schema_version: str = CONTRACT_VERSION


class PodcastSearchResponse(BaseModel):
    query: str
    shows: list[PodcastShowSummary] = Field(default_factory=list)
    episodes: list[PodcastEpisodeItem] = Field(default_factory=list)
    podcast_isolation_active: bool = True
    schema_version: str = CONTRACT_VERSION


class PodcastShowDetailResponse(BaseModel):
    id: str
    source: SourceType = SourceType.YOUTUBE_MUSIC
    source_id: str
    title: str
    host: str | None = None
    description: str | None = None
    artwork_url: str | None = None
    feed_url: str | None = None
    official_watch_url: str | None = None
    episodes: list[PodcastEpisodeItem] = Field(default_factory=list)
    podcast_isolation_active: bool = True
    schema_version: str = CONTRACT_VERSION


class FeaturedSection(BaseModel):
    id: str = Field(min_length=1)
    title: str = Field(min_length=1)
    kind: Literal["playlists", "albums", "tracks"] = "playlists"
    items: list[Track] = Field(default_factory=list)


class FeaturedResponse(BaseModel):
    sections: list[FeaturedSection] = Field(default_factory=list)
    music_filter_applied: bool = True
    schema_version: str = CONTRACT_VERSION


class ClipResolution(BaseModel):
    track_id: str
    source: SourceType
    source_id: str
    video_only: bool = True
    clip_url: str | None = None
    max_height: int = Field(default=480, ge=144, le=480)
    width: int | None = None
    height: int | None = None
    mime_type: str | None = None
    loop_start_ms: int = Field(default=0, ge=0)
    loop_end_ms: int = Field(default=8000, ge=1000)
    expires_at_epoch_ms: int | None = None
    schema_version: str = CONTRACT_VERSION


class ApiError(BaseModel):
    code: str
    message: str
    detail: str | None = None
