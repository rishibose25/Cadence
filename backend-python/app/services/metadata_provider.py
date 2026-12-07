"""MetadataProvider trait/protocol and provenance-tagged metadata models.

Strict boundary:
- YouTube Data API v3 supplies metadata ONLY. It never supplies audio streams.
- Every metadata field carries `source` and `fetched_at` provenance so merged
  responses from DataApiProvider and InnerTubeProvider retain full auditability
  for the 30-day rule and the track/podcast detail "Data sources" disclosure.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timezone
from enum import Enum
from typing import Generic, Protocol, Sequence, TypeVar

T = TypeVar("T")


class MetadataSource(str, Enum):
    YOUTUBE_DATA_API_V3 = "youtube_data_api_v3"
    INNERTUBE = "innertube"
    LOCAL = "local"
    LICENSED_CATALOG = "licensed_catalog"
    RSS_FEED = "rss_feed"


DATA_API_AUTHORITATIVE_FIELDS: frozenset[str] = frozenset(
    {
        "duration_seconds",
        "region_restriction",
        "live_broadcast_content",
        "privacy_status",
        "upload_status",
        "category_id",
        "topic_categories",
        "thumbnails",
        "title",
        "channel_title",
        "podcast_status",
    }
)

INNERTUBE_AUTHORITATIVE_FIELDS: frozenset[str] = frozenset(
    {
        "artists",
        "album",
        "podcast_show_page",
        "radio_seed",
        "related_items",
        "lyrics_hook",
        "search_ranking",
    }
)


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


@dataclass(frozen=True)
class FieldProvenance:
    """Origin and timestamp attached to every individual metadata field."""

    source: MetadataSource
    fetched_at: str


@dataclass(frozen=True)
class ProvenanceValue(Generic[T]):
    """Strongly typed value paired with its provenance (`source`, `fetched_at`)."""

    value: T
    source: MetadataSource
    fetched_at: str


@dataclass(frozen=True)
class RegionRestriction:
    """Official YouTube Data API v3 `contentDetails.regionRestriction`."""

    allowed: tuple[str, ...] = ()
    blocked: tuple[str, ...] = ()

    def is_allowed_in(self, region_code: str) -> bool:
        """Evaluates ISO 3166-1 alpha-2 country code against YouTube semantics.

        Per official Data API v3 documentation:
        - If `allowed` is non-empty, ONLY listed regions are allowed (all others blocked).
        - If `blocked` is non-empty, any listed region is blocked.
        """
        normalized = region_code.strip().upper()
        if not normalized:
            return True
        if self.allowed:
            allowed_upper = {code.strip().upper() for code in self.allowed if code.strip()}
            if normalized not in allowed_upper:
                return False
        if self.blocked:
            blocked_upper = {code.strip().upper() for code in self.blocked if code.strip()}
            if normalized in blocked_upper:
                return False
        return True


@dataclass(frozen=True)
class ThumbnailAsset:
    url: str
    width: int | None = None
    height: int | None = None


@dataclass(frozen=True)
class VideoMetadataRecord:
    """Authoritative video metadata from `videos.list` (never contains audio stream URLs)."""

    video_id: str
    title: str
    channel_id: str | None
    channel_title: str | None
    published_at: str | None
    category_id: str | None
    live_broadcast_content: str
    duration_iso8601: str | None
    duration_seconds: int | None
    is_live_or_zero_duration: bool
    region_restriction: RegionRestriction | None
    privacy_status: str | None
    upload_status: str | None
    embeddable: bool | None
    topic_categories: tuple[str, ...]
    thumbnails: dict[str, ThumbnailAsset]
    source: MetadataSource
    fetched_at: str
    field_provenance: dict[str, FieldProvenance] = field(default_factory=dict)

    def best_thumbnail_url(self) -> str | None:
        for key in ("maxres", "standard", "high", "medium", "default"):
            asset = self.thumbnails.get(key)
            if asset and asset.url:
                return asset.url
        for asset in self.thumbnails.values():
            if asset.url:
                return asset.url
        return None


@dataclass(frozen=True)
class VideoCategoryRecord:
    category_id: str
    title: str
    assignable: bool
    region_code: str
    source: MetadataSource
    fetched_at: str
    field_provenance: dict[str, FieldProvenance] = field(default_factory=dict)


@dataclass(frozen=True)
class PlaylistMetadataRecord:
    playlist_id: str
    title: str
    description: str | None
    channel_id: str | None
    channel_title: str | None
    item_count: int | None
    privacy_status: str | None
    podcast_status: str | None  # "enabled" | "disabled" | None
    thumbnails: dict[str, ThumbnailAsset]
    source: MetadataSource
    fetched_at: str
    field_provenance: dict[str, FieldProvenance] = field(default_factory=dict)

    @property
    def is_podcast_playlist(self) -> bool:
        return (self.podcast_status or "").strip().lower() == "enabled"


@dataclass(frozen=True)
class PlaylistItemRecord:
    playlist_id: str
    video_id: str
    position: int
    title: str
    channel_id: str | None
    channel_title: str | None
    published_at: str | None
    privacy_status: str | None
    thumbnails: dict[str, ThumbnailAsset]
    source: MetadataSource
    fetched_at: str
    field_provenance: dict[str, FieldProvenance] = field(default_factory=dict)


@dataclass(frozen=True)
class ChannelMetadataRecord:
    channel_id: str
    title: str
    description: str | None
    custom_url: str | None
    uploads_playlist_id: str | None
    topic_categories: tuple[str, ...]
    thumbnails: dict[str, ThumbnailAsset]
    source: MetadataSource
    fetched_at: str
    field_provenance: dict[str, FieldProvenance] = field(default_factory=dict)


@dataclass(frozen=True)
class SearchMetadataItem:
    kind: str  # "video" | "playlist" | "channel"
    item_id: str
    title: str
    channel_id: str | None
    channel_title: str | None
    published_at: str | None
    live_broadcast_content: str
    thumbnails: dict[str, ThumbnailAsset]
    source: MetadataSource
    fetched_at: str
    field_provenance: dict[str, FieldProvenance] = field(default_factory=dict)


@dataclass(frozen=True)
class PageResult(Generic[T]):
    items: tuple[T, ...]
    next_page_token: str | None
    prev_page_token: str | None
    total_results: int | None
    source: MetadataSource
    fetched_at: str
    from_stale_cache: bool = False


def build_uniform_provenance(
    field_names: Sequence[str],
    source: MetadataSource,
    fetched_at: str,
) -> dict[str, FieldProvenance]:
    prov = FieldProvenance(source=source, fetched_at=fetched_at)
    return {name: prov for name in field_names}


class MetadataProvider(Protocol):
    """Unified trait implemented by DataApiProvider (official) and InnerTubeProvider."""

    source: MetadataSource

    def is_available(self) -> bool: ...

    async def get_videos(
        self,
        video_ids: Sequence[str],
    ) -> dict[str, VideoMetadataRecord]: ...

    async def get_music_chart(
        self,
        region_code: str,
        max_results: int = 50,
        page_token: str | None = None,
    ) -> PageResult[VideoMetadataRecord]: ...

    async def get_playlists(
        self,
        playlist_ids: Sequence[str],
    ) -> dict[str, PlaylistMetadataRecord]: ...

    async def get_playlist_items(
        self,
        playlist_id: str,
        max_results: int = 50,
        page_token: str | None = None,
    ) -> PageResult[PlaylistItemRecord]: ...

    async def get_channels(
        self,
        channel_ids: Sequence[str],
    ) -> dict[str, ChannelMetadataRecord]: ...
