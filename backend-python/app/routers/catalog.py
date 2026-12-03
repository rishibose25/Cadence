import hashlib
from fastapi import APIRouter, Depends, HTTPException, Query, status

from app.db.session import BackendStorage
from app.dependencies import get_catalog_source, get_storage
from app.schemas.track import (
    AlbumDetailResponse,
    ArtistDetailResponse,
    CatalogSearchRequest,
    ClipResolution,
    FeaturedResponse,
    PodcastShowDetailResponse,
    SearchResponse,
    Track,
)
from app.services.catalog_source import CatalogError, CatalogSource

router = APIRouter(prefix="/catalog", tags=["catalog"])


@router.get("/quick-picks", response_model=SearchResponse, summary="Get filtered quick picks")
async def get_quick_picks(
    limit: int = Query(12, ge=1, le=30),
    accept_codecs: str | None = Query(None),
    source: CatalogSource = Depends(get_catalog_source),
    storage: BackendStorage | None = Depends(get_storage),
) -> SearchResponse:
    cache_key = f"cadence:quick_picks:{limit}:{accept_codecs or 'any'}"
    if storage is not None:
        cached = await storage.cache_get_json(cache_key)
        if cached is not None:
            return SearchResponse.model_validate(cached)

    try:
        result = await source.get_quick_picks(limit=limit)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc

    if storage is not None:
        await storage.cache_set_json(cache_key, result.model_dump(mode="json"), ttl_seconds=300)
    return result


@router.get("/featured", response_model=FeaturedResponse, summary="Get filtered featured sections")
async def get_featured_catalog(
    limit_per_section: int = Query(12, ge=1, le=25),
    accept_codecs: str | None = Query(None),
    source: CatalogSource = Depends(get_catalog_source),
    storage: BackendStorage | None = Depends(get_storage),
) -> FeaturedResponse:
    cache_key = f"cadence:featured:{limit_per_section}:{accept_codecs or 'any'}"
    if storage is not None:
        cached = await storage.cache_get_json(cache_key)
        if cached is not None:
            return FeaturedResponse.model_validate(cached)

    try:
        result = await source.get_featured(limit_per_section=limit_per_section)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc

    if storage is not None:
        await storage.cache_set_json(cache_key, result.model_dump(mode="json"), ttl_seconds=300)
    return result


@router.get("/clip/{track_id}", response_model=ClipResolution, summary="Resolve decorative muted video-only clip")
async def resolve_decorative_clip(
    track_id: str,
    max_height: int = Query(480, ge=240, le=480),
    source: CatalogSource = Depends(get_catalog_source),
) -> ClipResolution:
    try:
        return await source.resolve_clip(track_id, max_height=max_height)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc


@router.get("/tracks/{track_id}", response_model=Track, summary="Get track metadata")
async def get_track_metadata(
    track_id: str,
    source: CatalogSource = Depends(get_catalog_source),
) -> Track:
    try:
        track = await source.get_track(track_id)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc
    if track is None:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail={"code": "not_found", "message": f"Track '{track_id}' was not found or excluded by MusicFilter."},
        )
    return track


@router.get("/albums/{album_id}", response_model=AlbumDetailResponse, summary="Get album detail")
async def get_album_detail(
    album_id: str,
    source: CatalogSource = Depends(get_catalog_source),
) -> AlbumDetailResponse:
    try:
        album = await source.get_album(album_id)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc
    if album is None:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail={"code": "not_found", "message": f"Album '{album_id}' not found."},
        )
    return album


@router.get("/artists/{artist_id}", response_model=ArtistDetailResponse, summary="Get artist detail")
async def get_artist_detail(
    artist_id: str,
    source: CatalogSource = Depends(get_catalog_source),
) -> ArtistDetailResponse:
    try:
        artist = await source.get_artist(artist_id)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc
    if artist is None:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail={"code": "not_found", "message": f"Artist '{artist_id}' not found."},
        )
    return artist


@router.get("/radio/{track_id}", response_model=SearchResponse, summary="Get filtered radio/autoplay queue")
async def get_radio_queue(
    track_id: str,
    limit: int = Query(25, ge=1, le=50),
    source: CatalogSource = Depends(get_catalog_source),
) -> SearchResponse:
    try:
        return await source.get_radio(track_id, limit=limit)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc


@router.get("/podcasts/search", response_model=SearchResponse, summary="Search optional podcast shows")
async def search_podcasts(
    q: str = Query(..., min_length=1),
    limit: int = Query(20, ge=1, le=30),
    source: CatalogSource = Depends(get_catalog_source),
) -> SearchResponse:
    try:
        return await source.search_podcasts(q, limit=limit)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc


@router.get(
    "/podcasts/{show_id}",
    response_model=PodcastShowDetailResponse,
    summary="Get podcast show detail and episodes",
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


@router.post(
    "/search",
    response_model=SearchResponse,
    summary="Search music catalog via typed request body",
)
async def search_catalog_post(
    request: CatalogSearchRequest,
    source: CatalogSource = Depends(get_catalog_source),
    storage: BackendStorage | None = Depends(get_storage),
) -> SearchResponse:
    cache_digest = hashlib.sha256(
        f"{request.query}|{request.category}|{request.include_music_videos}|{request.accept_codecs or 'any'}".encode()
    ).hexdigest()[:24]
    cache_key = f"cadence:search_post:{cache_digest}"

    if storage is not None:
        cached = await storage.cache_get_json(cache_key)
        if cached is not None:
            return SearchResponse.model_validate(cached)

    try:
        result = await source.search(
            query=request.query,
            category=request.category,
            include_music_videos=request.include_music_videos,
        )
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc

    if storage is not None:
        await storage.cache_set_json(cache_key, result.model_dump(mode="json"), ttl_seconds=180)
    return result

