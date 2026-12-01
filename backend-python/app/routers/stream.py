from fastapi import APIRouter, Depends, HTTPException, Query

from app.dependencies import get_catalog_source
from app.schemas.track import StreamQuality, StreamResolution
from app.services.catalog_source import CatalogError, CatalogSource

router = APIRouter(prefix="/stream", tags=["stream"])


@router.get(
    "/{track_id}",
    response_model=StreamResolution,
    summary="Resolve authorized audio-only stream handoff",
)
async def resolve_stream(
    track_id: str,
    quality: StreamQuality = Query(StreamQuality.HIGH),
    source: CatalogSource = Depends(get_catalog_source),
) -> StreamResolution:
    try:
        return await source.resolve_stream(track_id, quality=quality)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc
