import httpx
from fastapi import APIRouter, Depends, HTTPException, Query, status

from app.dependencies import get_catalog_source
from app.schemas.track import (
    PodcastEpisodeItem,
    PodcastSearchResponse,
    PodcastShowDetailResponse,
    SourceType,
)
from app.services.catalog_source import CatalogError, CatalogSource
from app.services.rss_podcast_source import parse_podcast_feed_xml
from app.services.url_security import InvalidPlaybackHostError, validate_https_enclosure_uri

router = APIRouter(prefix="/podcasts", tags=["podcasts"])


@router.get(
    "/rss",
    response_model=PodcastShowDetailResponse,
    summary="Load publisher RSS/Atom podcast feed with verified audio enclosures",
)
async def get_rss_podcast_feed(
    feed_url: str = Query(..., min_length=8, max_length=1024),
) -> PodcastShowDetailResponse:
    try:
        safe_feed_url = validate_https_enclosure_uri(feed_url)
    except InvalidPlaybackHostError as exc:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail={"code": "invalid_podcast_feed_url", "message": str(exc)},
        ) from exc

    try:
        async with httpx.AsyncClient(timeout=8.0, follow_redirects=False) as client:
            resp = await client.get(safe_feed_url, headers={"Accept": "application/rss+xml, application/atom+xml, application/xml"})
            resp.raise_for_status()
            parsed = parse_podcast_feed_xml(resp.text, safe_feed_url)
    except Exception as exc:
        raise HTTPException(
            status_code=status.HTTP_502_BAD_GATEWAY,
            detail={"code": "rss_feed_unavailable", "message": f"Unable to parse podcast feed: {exc}"},
        ) from exc

    return PodcastShowDetailResponse(
        id=parsed.show_id,
        source=SourceType.LICENSED_CATALOG,
        source_id=parsed.source_id,
        title=parsed.title,
        host=parsed.host,
        description=parsed.description,
        artwork_url=parsed.artwork_url,
        feed_url=parsed.feed_url,
        episodes=[
            PodcastEpisodeItem(
                id=ep.id,
                source=SourceType.LICENSED_CATALOG,
                source_id=ep.source_id,
                show_id=ep.show_id,
                show_title=ep.show_title,
                title=ep.title,
                description=ep.description,
                published_label=ep.published_label,
                duration_seconds=ep.duration_seconds,
                artwork_url=ep.artwork_url,
                is_audio_only=True,
                metadata_only=False,
                enclosure_url=ep.enclosure_url,
                enclosure_mime_type=ep.enclosure_mime_type,
                feed_url=ep.feed_url,
            )
            for ep in parsed.episodes
        ],
        podcast_isolation_active=True,
    )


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
