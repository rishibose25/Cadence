from functools import lru_cache

from fastapi import Depends, Request

from app.config import Settings, get_settings
from app.db.session import BackendStorage
from app.services.catalog_source import CatalogSource
from app.services.playback_resolver import PlaybackResolutionPipeline
from app.services.youtube_data_source import YouTubeDataApiCatalogSource
from app.services.ytmusic_source import YouTubeMusicCatalogSource


def get_catalog_source(settings: Settings = Depends(get_settings)) -> CatalogSource:
    return YouTubeDataApiCatalogSource(settings=settings)


@lru_cache
def _cached_pipeline(
    base_url: str | None,
    allowed_hosts: str,
    timeout: float,
    max_concurrency: int,
    rate_limit: float,
) -> PlaybackResolutionPipeline:
    settings = get_settings()
    return PlaybackResolutionPipeline(settings=settings)


def get_playback_pipeline(
    settings: Settings = Depends(get_settings),
) -> PlaybackResolutionPipeline:
    return _cached_pipeline(
        settings.licensed_api_base_url,
        settings.licensed_allowed_hosts,
        settings.playback_request_timeout_seconds,
        settings.playback_max_concurrency,
        settings.playback_rate_limit_per_sec,
    )


def get_storage(request: Request) -> BackendStorage | None:
    return getattr(request.app.state, "storage", None)
