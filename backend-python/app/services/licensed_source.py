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
from app.services.catalog_source import CatalogSourceUnavailable


class LicensedCatalogAdapter:
    """Adapter boundary for future licensed music catalog providers (non-YTM).

    Raises CatalogSourceUnavailable unless configured with provider credentials.
    """

    source_name = "licensed_catalog"

    def __init__(self, provider_url: str | None = None) -> None:
        self.provider_url = provider_url

    def _require_configured(self) -> None:
        if not self.provider_url:
            raise CatalogSourceUnavailable(
                "Licensed catalog provider is not configured in this environment."
            )

    async def search(
        self,
        query: str,
        category: str = "songs",
        include_music_videos: bool = False,
    ) -> SearchResponse:
        self._require_configured()
        raise CatalogSourceUnavailable("Licensed catalog adapter requires provider implementation.")

    async def get_quick_picks(self, limit: int = 12) -> SearchResponse:
        self._require_configured()
        raise CatalogSourceUnavailable("Licensed catalog adapter requires provider implementation.")

    async def get_featured(self, limit_per_section: int = 12) -> FeaturedResponse:
        self._require_configured()
        raise CatalogSourceUnavailable("Licensed catalog adapter requires provider implementation.")

    async def get_track(self, source_id: str) -> Track | None:
        self._require_configured()
        return None

    async def get_album(self, album_id: str) -> AlbumDetailResponse | None:
        self._require_configured()
        return None

    async def get_artist(self, artist_id: str) -> ArtistDetailResponse | None:
        self._require_configured()
        return None

    async def get_radio(self, source_id: str, limit: int = 25) -> SearchResponse:
        self._require_configured()
        raise CatalogSourceUnavailable("Licensed catalog adapter requires provider implementation.")

    async def get_playlist(self, playlist_id: str) -> PlaylistSummary | None:
        self._require_configured()
        return None

    async def search_podcasts(self, query: str, limit: int = 20) -> PodcastSearchResponse:
        self._require_configured()
        raise CatalogSourceUnavailable("Licensed catalog adapter requires provider implementation.")

    async def get_podcast_show(self, show_id: str) -> PodcastShowDetailResponse | None:
        self._require_configured()
        return None

    async def resolve_stream(
        self,
        source_id: str,
        quality: StreamQuality = StreamQuality.HIGH,
        accept_codecs: list[str] | None = None,
        allow_transcode: bool = False,
        preferred_codec: str | None = None,
    ) -> StreamResolution:
        self._require_configured()
        raise CatalogSourceUnavailable("Licensed catalog adapter requires provider implementation.")

    async def resolve_clip(
        self,
        source_id: str,
        max_height: int = 480,
    ) -> ClipResolution:
        self._require_configured()
        raise CatalogSourceUnavailable("Licensed catalog adapter requires provider implementation.")
