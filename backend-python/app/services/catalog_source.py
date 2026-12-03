from typing import Protocol

from app.schemas.track import (
    AlbumDetailResponse,
    ArtistDetailResponse,
    ClipResolution,
    FeaturedResponse,
    PlaylistSummary,
    PodcastSearchResponse,
    PodcastShowDetailResponse,
    SearchResponse,
    StreamQuality,
    StreamResolution,
    Track,
)


class CatalogError(Exception):
    """Base error raised by catalog adapters."""

    def __init__(self, code: str, message: str, status_code: int = 502) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.status_code = status_code


class CatalogSourceUnavailable(CatalogError):
    def __init__(self, message: str = "Upstream catalog source is unavailable.") -> None:
        super().__init__(code="source_unavailable", message=message, status_code=503)


class CatalogNotFound(CatalogError):
    def __init__(self, message: str = "Requested catalog item was not found.") -> None:
        super().__init__(code="not_found", message=message, status_code=404)


class StreamResolutionError(CatalogError):
    def __init__(self, message: str = "Unable to resolve audio stream.") -> None:
        super().__init__(code="stream_resolution_failed", message=message, status_code=422)


class CatalogSource(Protocol):
    """Protocol for catalog adapters (YouTube Music via ytmusicapi or licensed catalogs)."""

    source_name: str

    async def search(
        self,
        query: str,
        category: str = "songs",
        include_music_videos: bool = False,
    ) -> SearchResponse: ...

    async def get_quick_picks(self, limit: int = 12) -> SearchResponse: ...

    async def get_featured(self, limit_per_section: int = 12) -> FeaturedResponse: ...

    async def get_track(self, source_id: str) -> Track | None: ...

    async def get_album(self, album_id: str) -> AlbumDetailResponse | None: ...

    async def get_artist(self, artist_id: str) -> ArtistDetailResponse | None: ...

    async def get_radio(self, source_id: str, limit: int = 25) -> SearchResponse: ...

    async def get_playlist(self, playlist_id: str) -> PlaylistSummary | None: ...

    async def search_podcasts(self, query: str, limit: int = 20) -> PodcastSearchResponse: ...

    async def get_podcast_show(self, show_id: str) -> PodcastShowDetailResponse | None: ...

    async def resolve_stream(
        self,
        source_id: str,
        quality: StreamQuality = StreamQuality.HIGH,
        accept_codecs: list[str] | None = None,
        allow_transcode: bool = False,
        preferred_codec: str | None = None,
    ) -> StreamResolution: ...

    async def resolve_clip(
        self,
        source_id: str,
        max_height: int = 480,
    ) -> ClipResolution: ...
