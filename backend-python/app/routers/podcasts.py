from fastapi import APIRouter, Depends, HTTPException, Query, status

from app.dependencies import get_catalog_source
from app.schemas.track import PodcastSearchResponse, PodcastShowDetailResponse
from app.services.catalog_source import CatalogError, CatalogSource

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
