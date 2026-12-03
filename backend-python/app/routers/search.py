import hashlib
from fastapi import APIRouter, Depends, HTTPException, Query

from app.db.session import BackendStorage
from app.dependencies import get_catalog_source, get_storage
from app.schemas.track import SearchResponse
from app.services.catalog_source import CatalogError, CatalogSource

router = APIRouter(prefix="/search", tags=["search"])


@router.get("", response_model=SearchResponse, summary="Search music-only catalog")
async def search_catalog(
    q: str = Query(..., min_length=1, description="Search query"),
    category: str = Query("songs", pattern="^(songs|albums|artists|playlists)$"),
    include_music_videos: bool = Query(False),
    accept_codecs: str | None = Query(None),
    source: CatalogSource = Depends(get_catalog_source),
    storage: BackendStorage | None = Depends(get_storage),
) -> SearchResponse:
    cache_digest = hashlib.sha256(
        f"{q}|{category}|{include_music_videos}|{accept_codecs or 'any'}".encode()
    ).hexdigest()[:24]
    cache_key = f"cadence:search:{cache_digest}"

    if storage is not None:
        cached = await storage.cache_get_json(cache_key)
        if cached is not None:
            return SearchResponse.model_validate(cached)

    try:
        result = await source.search(
            query=q,
            category=category,
            include_music_videos=include_music_videos,
        )
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc

    if storage is not None:
        await storage.cache_set_json(cache_key, result.model_dump(mode="json"), ttl_seconds=180)
    return result
