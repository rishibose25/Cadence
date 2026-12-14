"""Router for yt-dlp stream resolution: GET /v1/stream/{video_id} (E2 metadata, E3 media)."""

from fastapi import APIRouter, Depends, Header, HTTPException, Query, Request

from app.config import Settings, get_settings
from app.schemas.ytdlp import ResolvedStream, ErrorEnvelope
from app.services.ytdlp import YtdlpResolveService, YtdlpWorkerPool

router = APIRouter(prefix="/v1", tags=["yt-dlp stream"])


def get_worker_pool(request: Request) -> YtdlpWorkerPool:
    pool: YtdlpWorkerPool | None = getattr(request.app.state, "ytdlp_worker_pool", None)
    if pool is None:
        raise HTTPException(status_code=503, detail="yt-dlp worker pool not initialized")
    return pool


def get_resolve_service(
    worker_pool: YtdlpWorkerPool = Depends(get_worker_pool),
    settings: Settings = Depends(get_settings),
) -> YtdlpResolveService:
    return YtdlpResolveService(settings=settings, worker_pool=worker_pool)


@router.get(
    "/stream/{video_id}",
    response_model=ResolvedStream,
    summary="Resolve stream metadata (metadata_only=true) or stream audio (default)",
    responses={
        200: {
            "description": "metadata_only: ResolvedStream JSON. Media: audio (200 full or 206 partial).",
            "headers": {
                "Accept-Ranges": {"schema": {"type": "string", "enum": ["bytes"]}},
                "Content-Range": {"schema": {"type": "string"}},
                "Content-Length": {"schema": {"type": "integer", "format": "int64"}},
                "X-Resolver-Version": {"schema": {"type": "string"}},
            },
        },
        206: {"description": "Partial audio for valid Range (media form)"},
        400: {"model": ErrorEnvelope, "description": "Invalid video_id/quality/codecs"},
        403: {"model": ErrorEnvelope, "description": "Private/age-restricted/geo-blocked"},
        404: {"model": ErrorEnvelope, "description": "Not found/unavailable"},
        416: {"model": ErrorEnvelope, "description": "Range Not Satisfiable"},
        422: {"model": ErrorEnvelope, "description": "No audio format/live stream"},
        503: {"model": ErrorEnvelope, "description": "Extractor outdated/PO token needed"},
        504: {"model": ErrorEnvelope, "description": "Timeout"},
    },
)
async def get_stream(
    video_id: str,
    metadata_only: bool = Query(False, description="true -> ResolvedStream JSON (prefetch)"),
    kind: str = Query("music", pattern="^(music|podcast)$"),
    quality: str = Query("high", pattern="^(low|normal|high|best)$"),
    accept_codecs: str | None = Query(None, description="Comma list: opus,aac,..."),
    x_request_id: str = Header(default="unknown", alias="X-Request-Id"),
    service: YtdlpResolveService = Depends(get_resolve_service),
) -> ResolvedStream:
    """Resolves a video to playable audio metadata (E2) or streams audio (E3).

    - `metadata_only=true`: Returns ResolvedStream for prefetch (E6).
    - `metadata_only=false`: E3 will stream audio via Range proxy.
    - `kind`: music | podcast (affects default quality: music=high, podcast=low)
    - `quality`: low | normal | high | best
    - `accept_codecs`: Client codec preference override (e.g., "opus,aac")
    """
    if metadata_only:
        return await service.resolve(
            video_id=video_id,
            kind=kind,
            quality=quality,
            accept_codecs=accept_codecs,
            request_id=x_request_id,
        )

    # E3: streaming endpoint will be implemented separately with Range proxy
    raise HTTPException(
        status_code=501,
        detail={
            "code": "InvalidInput",
            "message": "Audio streaming not yet implemented (E3). Use metadata_only=true for prefetch.",
            "recovery_action": "use_metadata_only",
            "retryable": False,
            "request_id": x_request_id,
        },
    )


@router.head(
    "/stream/{video_id}",
    summary="Probe audio length/type for Range playback (media form; no body)",
    responses={
        200: {"description": "Audio length/type available (Content-Length/Type/Ranges)."},
        206: {"description": "Range probe accepted when Range header sent."},
        403: {"model": ErrorEnvelope},
        404: {"model": ErrorEnvelope},
        422: {"model": ErrorEnvelope},
        503: {"model": ErrorEnvelope},
    },
)
async def head_stream(
    video_id: str,
    kind: str = Query("music", pattern="^(music|podcast)$"),
    quality: str = Query("high", pattern="^(low|normal|high|best)$"),
    accept_codecs: str | None = Query(None),
    range_header: str | None = Header(default=None, alias="Range"),
    x_request_id: str = Header(default="unknown", alias="X-Request-Id"),
    service: YtdlpResolveService = Depends(get_resolve_service),
):
    """HEAD probe for Range-accurate playback (E3 implementation).

    For E2, returns 501. E3 will resolve metadata and probe upstream.
    """
    raise HTTPException(
        status_code=501,
        detail={
            "code": "InvalidInput",
            "message": "HEAD probe not yet implemented (E3).",
            "recovery_action": "wait_for_e3",
            "retryable": False,
            "request_id": x_request_id,
        },
    )