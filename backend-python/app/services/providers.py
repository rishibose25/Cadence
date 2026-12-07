from dataclasses import dataclass, field
from enum import Enum
from typing import Protocol

from app.config import Settings
from app.schemas.track import (
    AlbumDetailResponse,
    ArtistDetailResponse,
    ClipResolution,
    FeaturedResponse,
    PlaybackMode,
    PlaybackResolution,
    PlaybackResolutionRequest,
    PlaybackStatus,
    PlaylistSummary,
    PodcastSearchResponse,
    PodcastShowDetailResponse,
    SearchResponse,
    StreamQuality,
    StreamResolution,
    Track,
)
from app.services.catalog_source import CatalogSourceUnavailable
from app.services.licensed_source import LicensedCatalogAdapter
from app.services.podcast_feed_service import PodcastFeedService


class ProviderPolicyStatus(str, Enum):
    SUPPORTED = "supported"
    METADATA_ONLY = "metadata-only"
    OMIT = "omit"
    NEEDS_APPROVAL = "needs_approval"


@dataclass(frozen=True)
class ProviderDescriptor:
    """Declarative capability summary for an integration in the provider registry."""

    provider_id: str
    display_name: str
    status: ProviderPolicyStatus
    supports_catalog: bool = False
    supports_playback: bool = False
    supports_podcasts: bool = False
    supports_lyrics: bool = False
    supports_recognition: bool = False
    allows_audio_effects: bool = False
    notes: str = ""


class CatalogProvider(Protocol):
    """Searches and returns normalized metadata only when the provider permits it."""

    provider_id: str

    async def search(
        self,
        query: str,
        category: str = "songs",
        include_music_videos: bool = False,
    ) -> SearchResponse: ...

    async def get_quick_picks(self, limit: int = 12) -> SearchResponse: ...

    async def get_featured(self, limit_per_section: int = 12) -> FeaturedResponse: ...

    async def get_track(self, source_id: str) -> Track | None: ...


class PlaybackProvider(Protocol):
    """Resolves an ephemeral playback descriptor only through a documented, authorized method."""

    provider_id: str

    async def resolve_playback(
        self,
        req: PlaybackResolutionRequest,
    ) -> PlaybackResolution: ...


class LyricsProvider(Protocol):
    """Provides synced or plain lyrics only from authorized sources."""

    provider_id: str

    async def lookup_lyrics(
        self,
        title: str,
        artist: str,
        duration_seconds: int | None = None,
    ) -> dict[str, str | bool | None] | None: ...


class RecognitionProvider(Protocol):
    """Audio recognition interface (deferred until an approved provider/license is selected)."""

    provider_id: str

    async def recognize_fingerprint(self, sample_rate_hz: int, pcm_bytes: bytes) -> dict[str, str] | None: ...


class LocalMediaProvider:
    """Represents Android device-local MediaStore and app-private audio playback.

    Local media resolution and Rust/UniFFI DSP execute directly on Android so local
    playback continues working when this FastAPI backend is unreachable.
    """

    provider_id = "local_media"
    descriptor = ProviderDescriptor(
        provider_id="local_media",
        display_name="Local Device Media (MediaStore & App-Private)",
        status=ProviderPolicyStatus.SUPPORTED,
        supports_catalog=True,
        supports_playback=True,
        allows_audio_effects=True,
        notes="Scanned on Android via MediaStore and played via Rust/UniFFI or local Media3.",
    )


class PodcastFeedProvider:
    """Reads publisher-provided RSS 2.0 / Atom feeds and validates HTTPS audio enclosures."""

    provider_id = "podcast_rss"
    descriptor = ProviderDescriptor(
        provider_id="podcast_rss",
        display_name="Publisher Podcast RSS/Atom Feeds",
        status=ProviderPolicyStatus.SUPPORTED,
        supports_podcasts=True,
        supports_playback=True,
        allows_audio_effects=True,
        notes="Plays publisher-provided HTTPS audio enclosures via Media3.",
    )

    def __init__(self, timeout_seconds: float = 8.0) -> None:
        self._service = PodcastFeedService(timeout_seconds=timeout_seconds)

    async def fetch_feed(self, feed_url: str, limit: int = 30) -> PodcastShowDetailResponse:
        return await self._service.fetch_feed(feed_url=feed_url, limit=limit)


class DeferredRecognitionProvider:
    """Placeholder RecognitionProvider keeping recognition behind a typed interface."""

    provider_id = "recognition_deferred"
    descriptor = ProviderDescriptor(
        provider_id="recognition_deferred",
        display_name="Audio Recognition (Deferred)",
        status=ProviderPolicyStatus.NEEDS_APPROVAL,
        supports_recognition=False,
        notes="Deferred until an authorized recognition SDK/API and license are approved.",
    )

    async def recognize_fingerprint(self, sample_rate_hz: int, pcm_bytes: bytes) -> dict[str, str] | None:
        return None


@dataclass
class ProviderRegistry:
    """Coordinates active, verified providers with strict metadata-only Data API v3 boundaries."""

    local_media: LocalMediaProvider = field(default_factory=LocalMediaProvider)
    podcast_feeds: PodcastFeedProvider = field(default_factory=PodcastFeedProvider)
    recognition: DeferredRecognitionProvider = field(default_factory=DeferredRecognitionProvider)
    remote_catalog: LicensedCatalogAdapter | None = None
    data_api_enabled: bool = False
    data_api_configured: bool = False

    def active_descriptors(self) -> list[ProviderDescriptor]:
        descriptors = [
            self.local_media.descriptor,
            self.podcast_feeds.descriptor,
            self.recognition.descriptor,
        ]
        if self.data_api_enabled and self.data_api_configured:
            descriptors.append(
                ProviderDescriptor(
                    provider_id="youtube_data_api_v3",
                    display_name="YouTube Data API v3 (Official Metadata Backbone)",
                    status=ProviderPolicyStatus.METADATA_ONLY,
                    supports_catalog=True,
                    supports_playback=False,
                    supports_podcasts=True,
                    allows_audio_effects=False,
                    notes=(
                        "Server-side metadata only (duration, regionRestriction, charts, playlists, "
                        "podcast episode durations). Never supplies audio streams."
                    ),
                )
            )
        if self.remote_catalog is not None and self.remote_catalog.provider_url:
            descriptors.append(
                ProviderDescriptor(
                    provider_id=self.remote_catalog.source_name,
                    display_name="Configured Authorized Remote Catalog",
                    status=ProviderPolicyStatus.SUPPORTED,
                    supports_catalog=True,
                    supports_playback=True,
                    allows_audio_effects=False,
                    notes="Enabled only when an authorized provider base URL and backend credentials are configured.",
                )
            )
        return descriptors


class ProviderCatalogAdapter:
    """Bridges existing FastAPI catalog routers onto the provider-based registry.

    YouTube Data API v3 operates strictly as a server-side metadata-only backbone
    when `data_api_enabled` and `youtube_data_api_key` are configured, never supplying
    audio streams. Local device audio and publisher RSS podcast feeds remain active
    even when no remote provider or Data API key is configured.
    """

    source_name = "provider_registry"

    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self.licensed_adapter = LicensedCatalogAdapter(provider_url=settings.licensed_api_base_url)
        self.registry = ProviderRegistry(
            podcast_feeds=PodcastFeedProvider(
                timeout_seconds=settings.playback_request_timeout_seconds
            ),
            remote_catalog=self.licensed_adapter if settings.licensed_api_base_url else None,
            data_api_enabled=settings.data_api_enabled,
            data_api_configured=bool((settings.youtube_data_api_key or "").strip()),
        )

    def _require_remote_music_provider(self) -> LicensedCatalogAdapter:
        if not self.settings.licensed_api_base_url:
            raise CatalogSourceUnavailable(
                "No remote music catalog provider is currently configured. "
                "Local device media and publisher RSS podcast feeds are active; "
                "configure an approved remote music provider on the backend to enable remote catalog search."
            )
        return self.licensed_adapter

    async def search(
        self,
        query: str,
        category: str = "songs",
        include_music_videos: bool = False,
    ) -> SearchResponse:
        provider = self._require_remote_music_provider()
        return await provider.search(
            query=query,
            category=category,
            include_music_videos=include_music_videos,
        )

    async def get_quick_picks(self, limit: int = 12) -> SearchResponse:
        provider = self._require_remote_music_provider()
        return await provider.get_quick_picks(limit=limit)

    async def get_featured(self, limit_per_section: int = 12) -> FeaturedResponse:
        provider = self._require_remote_music_provider()
        return await provider.get_featured(limit_per_section=limit_per_section)

    async def get_track(self, source_id: str) -> Track | None:
        provider = self._require_remote_music_provider()
        return await provider.get_track(source_id)

    async def get_album(self, album_id: str) -> AlbumDetailResponse | None:
        provider = self._require_remote_music_provider()
        return await provider.get_album(album_id)

    async def get_artist(self, artist_id: str) -> ArtistDetailResponse | None:
        provider = self._require_remote_music_provider()
        return await provider.get_artist(artist_id)

    async def get_radio(self, source_id: str, limit: int = 25) -> SearchResponse:
        provider = self._require_remote_music_provider()
        return await provider.get_radio(source_id, limit=limit)

    async def get_playlist(self, playlist_id: str) -> PlaylistSummary | None:
        provider = self._require_remote_music_provider()
        return await provider.get_playlist(playlist_id)

    async def search_podcasts(self, query: str, limit: int = 20) -> PodcastSearchResponse:
        return PodcastSearchResponse(
            query=query,
            shows=[],
            episodes=[],
        )

    async def get_podcast_show(self, show_id: str) -> PodcastShowDetailResponse | None:
        return None

    async def resolve_stream(
        self,
        source_id: str,
        quality: StreamQuality = StreamQuality.HIGH,
        accept_codecs: list[str] | None = None,
        allow_transcode: bool = False,
        preferred_codec: str | None = None,
    ) -> StreamResolution:
        provider = self._require_remote_music_provider()
        return await provider.resolve_stream(
            source_id=source_id,
            quality=quality,
            accept_codecs=accept_codecs,
            allow_transcode=allow_transcode,
            preferred_codec=preferred_codec,
        )

    async def resolve_clip(
        self,
        source_id: str,
        max_height: int = 480,
    ) -> ClipResolution:
        return ClipResolution(
            track_id=source_id,
            video_only=True,
            max_height=max_height,
            clip_url=None,
            status=PlaybackStatus.UNSUPPORTED_SOURCE,
            playback_mode=PlaybackMode.NONE,
        )
