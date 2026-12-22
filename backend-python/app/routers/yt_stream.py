"""Router for yt-dlp stream resolution: GET /v1/stream/{video_id} (E2 metadata, E3 media)."""

from __future__ import annotations

from fastapi import APIRouter, Depends, Header, HTTPException, Query, Request, Response
from fastapi.responses import StreamingResponse

from app.config import Settings, get_settings
from app.db.session import BackendStorage
from app.schemas.ytdlp import ResolvedStream, ErrorEnvelope
from app.services.ytdlp import YtdlpResolveService, YtdlpWorkerPool
from app.services.ytdlp.cache import YtdlpSearchCache, YtdlpResolveCache
from app.services.ytdlp.rate_limit import require_ytdlp_access
from app.services.ytdlp.ytdlp_proxy import YtdlpRangeProxy, UpstreamProxyError, InvalidRangeError

router = APIRouter(prefix="/v1", tags=["yt-dlp stream"], dependencies=[Depends(require_ytdlp_access)])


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


def get_resolve_cache(
    request: Request,
    settings: Settings = Depends(get_settings),
) -> YtdlpResolveCache:
    storage: BackendStorage | None = getattr(request.app.state, "backend_storage", None)
    cache: YtdlpResolveCache | None = getattr(request.app.state, "ytdlp_resolve_cache", None)
    if cache is None:
        cache = YtdlpResolveCache(settings=settings, storage=storage)
        request.app.state.ytdlp_resolve_cache = cache
    return cache


def get_search_cache(
    request: Request,
    settings: Settings = Depends(get_settings),
) -> YtdlpSearchCache:
    storage: BackendStorage | None = getattr(request.app.state, "backend_storage", None)
    cache: YtdlpSearchCache | None = getattr(request.app.state, "ytdlp_search_cache", None)
    if cache is None:
        cache = YtdlpSearchCache(settings=settings, storage=storage)
        request.app.state.ytdlp_search_cache = cache
    return cache


def get_proxy(
    settings: Settings = Depends(get_settings),
) -> YtdlpRangeProxy:
    return YtdlpRangeProxy(settings=settings)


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
    range_header: str | None = Header(default=None, alias="Range"),
    x_request_id: str = Header(default="unknown", alias="X-Request-Id"),
    service: YtdlpResolveService = Depends(get_resolve_service),
    resolve_cache: YtdlpResolveCache = Depends(get_resolve_cache),
    proxy: YtdlpRangeProxy = Depends(get_proxy),
):
    """Resolves a video to playable audio metadata (E2) or streams audio (E3).

    - `metadata_only=true`: Returns ResolvedStream for prefetch (E6).
    - `metadata_only=false`: Streams audio via Range proxy.
    - `kind`: music | podcast (affects default quality: music=high, podcast=low)
    - `quality`: low | normal | high | best
    - `accept_codecs`: Client codec preference override (e.g., "opus,aac")
    """
    # Try cache first for metadata
    cached = await resolve_cache.get(video_id, kind, quality, accept_codecs)

    if metadata_only:
        if cached:
            return cached
        resolved_meta = await service.resolve(
            video_id=video_id,
            kind=kind,
            quality=quality,
            accept_codecs=accept_codecs,
            request_id=x_request_id,
        )
        await resolve_cache.set(video_id, kind, quality, accept_codecs, resolved_meta)
        return resolved_meta

    # Streaming path
    if cached:
        resolved = cached
    else:
        resolved = await service.resolve(
            video_id=video_id,
            kind=kind,
            quality=quality,
            accept_codecs=accept_codecs,
            request_id=x_request_id,
        )
        # Cache the resolved stream for future requests
        await resolve_cache.set(video_id, kind, quality, accept_codecs, resolved)

    # Probe upstream
    try:
        probe = await proxy.probe(resolved, track_id=x_request_id)
    except UpstreamProxyError as exc:
        raise HTTPException(status_code=exc.status_code, detail={
            "code": "Unavailable",
            "message": str(exc),
            "recovery_action": "generic_retry",
            "retryable": exc.status_code in (502, 503, 504),
            "request_id": x_request_id,
        })

    # Build streaming plan
    try:
        plan = proxy.build_plan(probe, range_header)
    except InvalidRangeError as exc:
        raise HTTPException(status_code=416, detail={
            "code": "InvalidInput",
            "message": str(exc),
            "recovery_action": "fix_range",
            "retryable": False,
            "request_id": x_request_id,
        })

    # Prepare response headers
    headers = dict(plan.headers)
    headers["X-Resolver-Version"] = resolved.resolver_version

    # HEAD request - return headers only
    if range_header is not None and range_header.startswith("HEAD"):
        return Response(status_code=plan.status_code, headers=headers)

    # Stream the bytes
    async def stream_generator():
        try:
            async for chunk in proxy.stream_bytes(resolved, plan, track_id=x_request_id):
                yield chunk
        except UpstreamProxyError as exc:
            # Log but don't raise - stream ends
            import logging
            logging.getLogger(__name__).warning(
                "Upstream proxy error during stream",
                extra={"request_id": x_request_id, "error": str(exc)},
            )

    return StreamingResponse(
        stream_generator(),
        status_code=plan.status_code,
        headers=headers,
        media_type=plan.content_type,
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
    resolve_cache: YtdlpResolveCache = Depends(get_resolve_cache),
    proxy: YtdlpRangeProxy = Depends(get_proxy),
):
    """HEAD probe for Range-accurate playback (E3 implementation).

    Resolves metadata and probes upstream, returns headers without body.
    """
    # Try cache first
    cached = await resolve_cache.get(video_id, kind, quality, accept_codecs)

    if cached:
        resolved = cached
    else:
        resolved = await service.resolve(
            video_id=video_id,
            kind=kind,
            quality=quality,
            accept_codecs=accept_codecs,
            request_id=x_request_id,
        )
        await resolve_cache.set(video_id, kind, quality, accept_codecs, resolved)

    # Probe upstream
    try:
        probe = await proxy.probe(resolved, track_id=x_request_id)
    except UpstreamProxyError as exc:
        raise HTTPException(status_code=exc.status_code, detail={
            "code": "Unavailable",
            "message": str(exc),
            "recovery_action": "generic_retry",
            "retryable": exc.status_code in (502, 503, 504),
            "request_id": x_request_id,
        })

    # Build streaming plan
    try:
        plan = proxy.build_plan(probe, range_header)
    except InvalidRangeError as exc:
        raise HTTPException(status_code=416, detail={
            "code": "InvalidInput",
            "message": str(exc),
            "recovery_action": "fix_range",
            "retryable": False,
            "request_id": x_request_id,
        })

    headers = dict(plan.headers)
    headers["X-Resolver-Version"] = resolved.resolver_version

    return Response(status_code=plan.status_code, headers=headers)