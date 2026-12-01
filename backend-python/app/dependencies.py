from fastapi import Depends, Request

from app.config import Settings, get_settings
from app.db.session import BackendStorage
from app.services.catalog_source import CatalogSource
from app.services.ytmusic_source import YouTubeMusicCatalogSource


def get_catalog_source(settings: Settings = Depends(get_settings)) -> CatalogSource:
    return YouTubeMusicCatalogSource(settings=settings)


def get_storage(request: Request) -> BackendStorage | None:
    return getattr(request.app.state, "storage", None)
