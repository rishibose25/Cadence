from fastapi import APIRouter, Depends, HTTPException, Query, status

from app.config import Settings, get_settings
from app.dependencies import get_catalog_source
from app.schemas.track import PodcastSearchResponse, PodcastShowDetailResponse
from app.services.catalog_source import CatalogError, CatalogSource
from app.services.podcast_feed_service import PodcastFeedService
from app.services.url_security import InvalidPlaybackHostError

router = APIRouter(prefix="/podcasts", tags=["podcasts"])


@router.get(
    "/search",
    response_model=PodcastSearchResponse,
    summary="Search isolated podcast shows and episodes",
)
async def search_podcasts(
    q: str = Query(..., min_length=1, max_length=200),
    limit: int = Query(20, ge=1, le=50),
    source: CatalogSource = Depends(get_catalog_source),
) -> PodcastSearchResponse:
    try:
        return await source.search_podcasts(query=q, limit=limit)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc


@router.get(
    "/feed",
    response_model=PodcastShowDetailResponse,
    summary="Load a publisher-provided RSS 2.0 or Atom podcast feed with audio enclosures",
)
async def fetch_podcast_feed(
    feed_url: str = Query(..., min_length=8, max_length=2048),
    limit: int = Query(30, ge=1, le=100),
    settings: Settings = Depends(get_settings),
) -> PodcastShowDetailResponse:
    service = PodcastFeedService(timeout_seconds=settings.playback_request_timeout_seconds)
    try:
        return await service.fetch_feed(feed_url=feed_url, limit=limit)
    except (InvalidPlaybackHostError, ValueError) as exc:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail={"code": "invalid_podcast_feed", "message": str(exc)},
        ) from exc
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc


@router.get(
    "/{show_id}",
    response_model=PodcastShowDetailResponse,
    summary="Get isolated podcast show detail and episodes",
)
async def get_podcast_show(
    show_id: str,
    source: CatalogSource = Depends(get_catalog_source),
) -> PodcastShowDetailResponse:
    try:
        show = await source.get_podcast_show(show_id)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc
    if show is None:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail={"code": "not_found", "message": f"Podcast show '{show_id}' not found."},
        )
    return show
