"""yt-dlp response schemas (E2).

Additive to existing track.py schemas. Used by /v1/search, /v1/stream, /v1/podcasts, /v1/health.
"""

from __future__ import annotations

from datetime import datetime
from typing import Literal
from pydantic import BaseModel, Field


CONTRACT_VERSION = "1.0.0"

# Type aliases for Literal types (Python 3.13 compatible)
Quality = Literal["low", "normal", "high", "best"]
SearchKind = Literal["all", "music", "podcast"]
SearchSort = Literal["relevance", "recent"]
ResultType = Literal["track", "episode", "playlist", "show"]
StreamKind = Literal["music", "podcast"]


class Chapter(BaseModel):
    title: str
    start_s: float
    end_s: float | None = None


class ResolvedStream(BaseModel):
    """Resolved audio stream metadata.

    upstream_url and upstream_headers are server-side only (never serialized to JSON).
    """

    video_id: str = Field(pattern=r"^[A-Za-z0-9_-]{11}$")
    kind: StreamKind
    codec: str
    container: str
    bitrate_kbps: int | None = None
    sample_rate: int | None = None
    channels: int | None = None
    duration_s: float
    content_length: int | None = Field(default=None, ge=0)
    loudness: float | None = None
    chapters: list[Chapter] | None = None
    expires_at: datetime
    resolver_version: str
    resolved_at: datetime
    quality: Quality
    mime_type: str | None = None
    # Server-side only fields (populated by mapping, excluded from JSON)
    upstream_url: str | None = Field(default=None, exclude=True)
    upstream_headers: dict[str, str] | None = Field(default=None, exclude=True)

    model_config = {
        "json_schema_extra": {
            "examples": [
                {
                    "video_id": "YE7VzlLtp-4",
                    "kind": "music",
                    "codec": "opus",
                    "container": "webm",
                    "bitrate_kbps": 160,
                    "sample_rate": 48000,
                    "channels": 2,
                    "duration_s": 213.5,
                    "content_length": 4260000,
                    "loudness": -14.2,
                    "chapters": None,
                    "expires_at": "2026-12-12T15:30:00Z",
                    "resolver_version": "2026.12.6",
                    "resolved_at": "2026-12-12T15:00:00Z",
                    "quality": "high",
                    "mime_type": "audio/webm",
                }
            ]
        }
    }


class SearchItem(BaseModel):
    """Search result item (tracks, episodes, playlists, shows)."""

    video_id: str | None = Field(default=None, pattern=r"^[A-Za-z0-9_-]{11}$")
    playlist_id: str | None = None
    result_type: ResultType
    title: str = Field(min_length=1)
    channel_or_author: str | None = None
    duration_s: float | None = None
    published_at: datetime | None = None
    thumbnail_url: str | None = None
    kind: StreamKind


class SearchResponse(BaseModel):
    """Search response with short-TTL caching."""

    query: str
    kind: SearchKind
    sort: SearchSort
    items: list[SearchItem] = Field(default_factory=list)
    cached: bool = False
    resolver_version: str

    model_config = {
        "json_schema_extra": {
            "examples": [
                {
                    "query": "radiohead creep",
                    "kind": "music",
                    "sort": "relevance",
                    "items": [
                        {
                            "video_id": "YE7VzlLtp-4",
                            "playlist_id": None,
                            "result_type": "track",
                            "title": "Radiohead - Creep",
                            "channel_or_author": "Radiohead",
                            "duration_s": 233.0,
                            "published_at": "2009-10-27T07:00:00Z",
                            "thumbnail_url": "https://i.ytimg.com/vi/YE7VzlLtp-4/hqdefault.jpg",
                            "kind": "music",
                        }
                    ],
                    "cached": False,
                    "resolver_version": "2026.12.6",
                }
            ]
        }
    }


class EpisodeItem(BaseModel):
    """Podcast episode item for /v1/podcasts/{id}/episodes."""

    video_id: str
    title: str = Field(min_length=1)
    duration_s: float | None = None
    published_at: datetime | None = None
    channel_or_author: str | None = None


class EpisodeListResponse(BaseModel):
    """Episode list response."""

    playlist_id: str
    title: str | None = None
    episodes: list[EpisodeItem] = Field(default_factory=list)
    cached: bool = False


class ErrorEnvelope(BaseModel):
    """Typed error envelope for all /v1 yt-dlp errors (R5)."""

    code: Literal[
        "Unavailable",
        "Private",
        "AgeRestricted",
        "GeoBlocked",
        "RateLimited",
        "BotCheck",
        "PoTokenRequired",
        "ExtractorOutdated",
        "NoAudioFormat",
        "LiveStream",
        "Network",
        "Timeout",
        "Unknown",
        "InvalidInput",
    ]
    message: str
    recovery_action: str
    retryable: bool
    request_id: str

    model_config = {
        "json_schema_extra": {
            "examples": [
                {
                    "code": "ExtractorOutdated",
                    "message": "YouTube extractor is outdated; backend update required.",
                    "recovery_action": "open_backend_update_notice",
                    "retryable": False,
                    "request_id": "req_abc123",
                }
            ]
        }
    }


class YtdlpHealthBlock(BaseModel):
    """Additive yt-dlp health fields for /v1/health (E5 merges into existing HealthResponse)."""

    version: str | None = None
    enabled: bool = True
    last_successful_resolve_at: datetime | None = None
    last_search_at: datetime | None = None
    last_resolve_at: datetime | None = None
    last_upgrade_status: str | None = None
    last_upgrade_at: datetime | None = None
    canary_status: str | None = None
    workers_busy: int = 0
    # E11 additive pool stats (defaults keep older clients/contracts valid)
    workers_total: int = 0
    total_calls: int = 0
    timeouts: int = 0
    errors: int = 0
    singleflight_hits: int = 0
    pool_recycles: int = 0
    cache: dict[str, int] = Field(default_factory=dict)


class HealthExtension(BaseModel):
    """Full health extension (E5 adds to existing HealthResponse)."""

    status: Literal["ok", "degraded"]
    ytdlp: YtdlpHealthBlock