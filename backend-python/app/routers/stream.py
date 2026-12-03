from fastapi import APIRouter, Depends, Header, HTTPException, Query

from app.dependencies import get_catalog_source
from app.schemas.track import StreamQuality, StreamResolution
from app.services.catalog_source import CatalogError, CatalogSource
from app.services.ffmpeg_transcoder import parse_accept_codecs

router = APIRouter(prefix="/stream", tags=["stream"])


@router.get(
    "/{track_id}",
    response_model=StreamResolution,
    summary="Resolve authorized audio-only stream handoff",
)
async def resolve_stream(
    track_id: str,
    quality: StreamQuality = Query(StreamQuality.HIGH),
    accept_codecs: str | None = Query(None),
    allow_transcode: bool = Query(False),
    preferred_codec: str | None = Query(None),
    x_cadence_accept_codecs: str | None = Header(default=None),
    source: CatalogSource = Depends(get_catalog_source),
) -> StreamResolution:
    parsed_codecs = parse_accept_codecs(accept_codecs or x_cadence_accept_codecs)
    try:
        return await source.resolve_stream(
            track_id,
            quality=quality,
            accept_codecs=parsed_codecs or None,
            allow_transcode=allow_transcode,
            preferred_codec=preferred_codec,
        )
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc
