"""Router for InnerTube-backed search, browse, radio, and stream proxy (/v1/innertube/*)."""

from __future__ import annotations

import logging

from fastapi import APIRouter, Depends, Header, HTTPException, Query, Request, Response
from fastapi.responses import StreamingResponse

from app.config import Settings, get_settings
from app.db.session import BackendStorage
from app.schemas.ytdlp import ErrorEnvelope, ResolvedStream, SearchResponse
from app.services.innertube import InnerTubeCache, InnerTubeError, InnerTubeService
from app.services.innertube.errors import raise_innertube_http_error
from app.services.ytdlp import YtdlpResolveService, YtdlpWorkerPool
from app.services.ytdlp.rate_limit import require_ytdlp_access
from app.services.ytdlp.validation import SearchKind, SearchSort
from app.services.ytdlp.ytdlp_proxy import InvalidRangeError, UpstreamProxyError, YtdlpRangeProxy

logger = logging.getLogger(__name__)

router = APIRouter(
    prefix="/v1/innertube",
    tags=["innertube"],
    dependencies=[Depends(require_ytdlp_access)],
)


def get_innertube_service(
    request: Request,
    settings: Settings = Depends(get_settings),
) -> InnerTubeService:
    existing: InnerTubeService | None = getattr(request.app.state, "innertube_service", None)
    if existing is not None:
        return existing
    if not settings.innertube_enabled:
        raise HTTPException(
            status_code=503,
            detail={
                "code": "Unavailable",
                "message": "InnerTube integration is disabled on this backend.",
                "recovery_action": "generic_retry",
                "retryable": False,
                "request_id": request.headers.get("x-request-id") or "unknown",
            },
        )
    storage: BackendStorage | None = getattr(request.app.state, "storage", None)
    cache = InnerTubeCache(settings=settings, storage=storage)
    service = InnerTubeService(settings=settings, cache=cache)
    request.app.state.innertube_service = service
    return service


def get_proxy(settings: Settings = Depends(get_settings)) -> YtdlpRangeProxy:
    return YtdlpRangeProxy(settings=settings)


async def _resolve_with_optional_fallback(
    *,
    request: Request,
    settings: Settings,
    service: InnerTubeService,
    video_id: str,
    kind: str,
    quality: str,
    accept_codecs: str | None,
    request_id: str,
) -> ResolvedStream:
    try:
        return await service.resolve_stream(
            video_id=video_id,
            kind=kind,
            quality=quality,
            accept_codecs=accept_codecs,
        )
    except InnerTubeError as err:
        pool: YtdlpWorkerPool | None = getattr(request.app.state, "ytdlp_worker_pool", None)
        if err.is_fallback_eligible and settings.innertube_fallback_to_ytdlp and pool is not None:
            logger.info(
                "InnerTube resolve fallback to yt-dlp for %s (%s)",
                video_id,
                err.code.value,
            )
            ytdlp_service = YtdlpResolveService(settings=settings, worker_pool=pool)
            return await ytdlp_service.resolve(
                video_id=video_id,
                kind=kind,
                quality=quality,
                accept_codecs=accept_codecs,
                request_id=request_id,
            )
        raise_innertube_http_error(err, request_id)
        raise AssertionError("unreachable")  # pragma: no cover


@router.get(
    "/search",
    response_model=SearchResponse,
    summary="Search music/podcasts via InnerTube (tombulled/innertube)",
    responses={
        400: {"model": ErrorEnvelope},
        429: {"model": ErrorEnvelope},
        502: {"model": ErrorEnvelope},
        503: {"model": ErrorEnvelope},
        504: {"model": ErrorEnvelope},
    },
)
async def innertube_search(
    q: str = Query(..., min_length=1, max_length=200),
    kind: SearchKind = Query(SearchKind.ALL),
    limit: int = Query(20, ge=1, le=50),
    sort: SearchSort = Query(SearchSort.RELEVANCE),
    x_request_id: str = Header(default="unknown", alias="X-Request-Id"),
    service: InnerTubeService = Depends(get_innertube_service),
) -> SearchResponse:
    try:
        return await service.search(
            query=q,
            kind=kind.value,
            limit=limit,
            sort=sort.value,
        )
    except InnerTubeError as err:
        raise_innertube_http_error(err, x_request_id)
        raise AssertionError("unreachable")  # pragma: no cover


@router.get(
    "/quick-picks",
    response_model=SearchResponse,
    summary="Fetch YouTube Music quick picks via InnerTube browse",
)
async def innertube_quick_picks(
    limit: int = Query(16, ge=1, le=50),
    x_request_id: str = Header(default="unknown", alias="X-Request-Id"),
    service: InnerTubeService = Depends(get_innertube_service),
) -> SearchResponse:
    try:
        return await service.quick_picks(limit=limit)
    except InnerTubeError as err:
        raise_innertube_http_error(err, x_request_id)
        raise AssertionError("unreachable")  # pragma: no cover


@router.get(
    "/radio/{video_id}",
    response_model=SearchResponse,
    summary="Fetch Up Next / radio queue via InnerTube next",
)
async def innertube_radio(
    video_id: str,
    limit: int = Query(25, ge=1, le=50),
    x_request_id: str = Header(default="unknown", alias="X-Request-Id"),
    service: InnerTubeService = Depends(get_innertube_service),
) -> SearchResponse:
    try:
        return await service.radio(video_id=video_id, limit=limit)
    except InnerTubeError as err:
        raise_innertube_http_error(err, x_request_id)
        raise AssertionError("unreachable")  # pragma: no cover


@router.get(
    "/stream/{video_id}",
    response_model=ResolvedStream,
    summary="Resolve stream metadata (metadata_only=true) or stream audio via InnerTube Range proxy",
)
async def innertube_get_stream(
    request: Request,
    video_id: str,
    metadata_only: bool = Query(False),
    kind: str = Query("music", pattern="^(music|podcast)$"),
    quality: str = Query("high", pattern="^(low|normal|high|best)$"),
    accept_codecs: str | None = Query(None),
    range_header: str | None = Header(default=None, alias="Range"),
    x_request_id: str = Header(default="unknown", alias="X-Request-Id"),
    settings: Settings = Depends(get_settings),
    service: InnerTubeService = Depends(get_innertube_service),
    proxy: YtdlpRangeProxy = Depends(get_proxy),
):
    resolved = await _resolve_with_optional_fallback(
        request=request,
        settings=settings,
        service=service,
        video_id=video_id,
        kind=kind,
        quality=quality,
        accept_codecs=accept_codecs,
        request_id=x_request_id,
    )
    if metadata_only:
        return resolved

    try:
        probe = await proxy.probe(resolved, track_id=x_request_id)
    except UpstreamProxyError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={
                "code": "Unavailable",
                "message": str(exc),
                "recovery_action": "generic_retry",
                "retryable": exc.status_code in (502, 503, 504),
                "request_id": x_request_id,
            },
        )

    try:
        plan = proxy.build_plan(probe, range_header)
    except InvalidRangeError as exc:
        raise HTTPException(
            status_code=416,
            detail={
                "code": "InvalidInput",
                "message": str(exc),
                "recovery_action": "fix_range",
                "retryable": False,
                "request_id": x_request_id,
            },
        )

    headers = dict(plan.headers)
    headers["X-Resolver-Version"] = resolved.resolver_version

    async def stream_generator():
        try:
            async for chunk in proxy.stream_bytes(resolved, plan, track_id=x_request_id):
                yield chunk
        except UpstreamProxyError as exc:
            logger.warning(
                "InnerTube proxy error during stream: %s (request_id=%s)",
                exc,
                x_request_id,
            )

    return StreamingResponse(
        stream_generator(),
        status_code=plan.status_code,
        headers=headers,
        media_type=plan.content_type,
    )


@router.head(
    "/stream/{video_id}",
    summary="Probe InnerTube audio length/type for Range playback",
)
async def innertube_head_stream(
    request: Request,
    video_id: str,
    kind: str = Query("music", pattern="^(music|podcast)$"),
    quality: str = Query("high", pattern="^(low|normal|high|best)$"),
    accept_codecs: str | None = Query(None),
    range_header: str | None = Header(default=None, alias="Range"),
    x_request_id: str = Header(default="unknown", alias="X-Request-Id"),
    settings: Settings = Depends(get_settings),
    service: InnerTubeService = Depends(get_innertube_service),
    proxy: YtdlpRangeProxy = Depends(get_proxy),
) -> Response:
    resolved = await _resolve_with_optional_fallback(
        request=request,
        settings=settings,
        service=service,
        video_id=video_id,
        kind=kind,
        quality=quality,
        accept_codecs=accept_codecs,
        request_id=x_request_id,
    )
    try:
        probe = await proxy.probe(resolved, track_id=x_request_id)
        plan = proxy.build_plan(probe, range_header)
    except InvalidRangeError as exc:
        raise HTTPException(
            status_code=416,
            detail={
                "code": "InvalidInput",
                "message": str(exc),
                "recovery_action": "fix_range",
                "retryable": False,
                "request_id": x_request_id,
            },
        )
    except UpstreamProxyError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={
                "code": "Unavailable",
                "message": str(exc),
                "recovery_action": "generic_retry",
                "retryable": exc.status_code in (502, 503, 504),
                "request_id": x_request_id,
            },
        )

    headers = dict(plan.headers)
    headers["X-Resolver-Version"] = resolved.resolver_version
    return Response(status_code=plan.status_code, headers=headers)
