import asyncio
import logging
import time
import uuid

from fastapi import APIRouter, Depends, Header, HTTPException, Query, Response
from fastapi.responses import StreamingResponse
import httpx

from app.dependencies import get_catalog_source, get_playback_pipeline
from app.schemas.track import (
    PlaybackMode,
    PlaybackResolutionRequest,
    PlaybackStatus,
    SourceType,
    StreamQuality,
    StreamResolution,
)
from app.services.catalog_source import CatalogError, CatalogSource
from app.services.ffmpeg_transcoder import parse_accept_codecs
from app.services.playback_resolver import (
    PlaybackResolutionPipeline,
    ProviderAuthContext,
)
from app.services.playback_trace import emit_server_trace
from app.services.range_proxy import (
    AuthorizedRangeProxy,
    InvalidRangeError,
    UpstreamProxyError,
)

router = APIRouter(prefix="/stream", tags=["stream"])


def get_range_proxy() -> AuthorizedRangeProxy:
    return AuthorizedRangeProxy()


def _parse_track_source(track_id: str) -> tuple[SourceType, str]:
    if track_id.startswith("ytm:") or track_id.startswith("yt:"):
        return SourceType.YOUTUBE_MUSIC, track_id.split(":", 1)[1]
    if track_id.startswith("licensed:"):
        return SourceType.LICENSED_CATALOG, track_id.split(":", 1)[1]
    if track_id.startswith("local:"):
        return SourceType.LOCAL, track_id.split(":", 1)[1]
    if ":" in track_id:
        return SourceType.LICENSED_CATALOG, track_id.split(":", 1)[1]
    return SourceType.LICENSED_CATALOG, track_id


async def _resolve_proxy_target(
    *,
    track_id: str,
    quality: StreamQuality,
    authorization: str | None,
    pipeline: PlaybackResolutionPipeline,
) -> str:
    source, source_id = _parse_track_source(track_id)
    req = PlaybackResolutionRequest(
        source=source,
        source_id=source_id,
        track_id=track_id,
        quality=quality,
        request_id=uuid.uuid4().hex,
    )
    resolved = await pipeline.resolve(
        req,
        auth_context=ProviderAuthContext.from_authorization_header(authorization),
    )
    if resolved.status == PlaybackStatus.NOT_AUTHORIZED:
        raise HTTPException(
            status_code=403,
            detail={"code": resolved.error_code or "not_authorized", "message": resolved.error_message},
        )
    if resolved.status == PlaybackStatus.UNSUPPORTED_SOURCE:
        raise HTTPException(
            status_code=422,
            detail={"code": resolved.error_code or "unsupported_source", "message": resolved.error_message},
        )
    if (
        resolved.status != PlaybackStatus.READY
        or resolved.playback_mode != PlaybackMode.DIRECT_TLS_STREAM
        or not resolved.playback_uri
    ):
        raise HTTPException(
            status_code=404 if resolved.error_code == "not_found" else 502,
            detail={"code": resolved.error_code or "unavailable", "message": resolved.error_message},
        )
    return resolved.playback_uri


@router.head(
    "/proxy/{track_id}",
    summary="HEAD metadata probe for authorized audio stream proxy with exact Range support",
)
async def head_proxied_stream(
    track_id: str,
    quality: StreamQuality = Query(StreamQuality.HIGH),
    range_header: str | None = Header(default=None, alias="Range"),
    authorization: str | None = Header(default=None),
    pipeline: PlaybackResolutionPipeline = Depends(get_playback_pipeline),
    proxy: AuthorizedRangeProxy = Depends(get_range_proxy),
) -> Response:
    upstream_url = await _resolve_proxy_target(
        track_id=track_id,
        quality=quality,
        authorization=authorization,
        pipeline=pipeline,
    )
    try:
        probe = await proxy.probe(upstream_url, track_id=track_id)
        plan = proxy.build_plan(probe, range_header)
    except InvalidRangeError as exc:
        headers = {"Accept-Ranges": "bytes"}
        if exc.total_length is not None:
            headers["Content-Range"] = f"bytes */{exc.total_length}"
        raise HTTPException(status_code=416, detail=str(exc), headers=headers) from exc
    except UpstreamProxyError as exc:
        raise HTTPException(status_code=exc.status_code, detail=str(exc)) from exc
    return Response(status_code=plan.status_code, headers=plan.headers)


@router.get(
    "/proxy/{track_id}",
    summary="Range-accurate streaming proxy for authorized audio providers (never YouTube)",
)
async def get_proxied_stream(
    track_id: str,
    quality: StreamQuality = Query(StreamQuality.HIGH),
    range_header: str | None = Header(default=None, alias="Range"),
    authorization: str | None = Header(default=None),
    pipeline: PlaybackResolutionPipeline = Depends(get_playback_pipeline),
    proxy: AuthorizedRangeProxy = Depends(get_range_proxy),
) -> StreamingResponse:
    upstream_url = await _resolve_proxy_target(
        track_id=track_id,
        quality=quality,
        authorization=authorization,
        pipeline=pipeline,
    )
    try:
        probe = await proxy.probe(upstream_url, track_id=track_id)
        plan = proxy.build_plan(probe, range_header)
    except InvalidRangeError as exc:
        headers = {"Accept-Ranges": "bytes"}
        if exc.total_length is not None:
            headers["Content-Range"] = f"bytes */{exc.total_length}"
        raise HTTPException(status_code=416, detail=str(exc), headers=headers) from exc
    except UpstreamProxyError as exc:
        raise HTTPException(status_code=exc.status_code, detail=str(exc)) from exc

    return StreamingResponse(
        proxy.stream_bytes(upstream_url, plan, track_id=track_id),
        status_code=plan.status_code,
        headers=plan.headers,
        media_type=plan.content_type,
    )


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
    started = time.monotonic()
    parsed_codecs = parse_accept_codecs(accept_codecs or x_cadence_accept_codecs)
    try:
        result = await source.resolve_stream(
            track_id,
            quality=quality,
            accept_codecs=parsed_codecs or None,
            allow_transcode=allow_transcode,
            preferred_codec=preferred_codec,
        )
        elapsed_ms = int((time.monotonic() - started) * 1000)
        emit_server_trace(
            "stream_resolve_complete",
            track_id=track_id,
            upstream_status=200,
            elapsed_ms=elapsed_ms,
            codec=result.codec,
            bitrate_kbps=result.bitrate_kbps,
            expires_at_epoch_ms=result.expires_at_epoch_ms,
            stream_url=result.stream_url,
        )
        return result
    except asyncio.CancelledError:
        elapsed_ms = int((time.monotonic() - started) * 1000)
        emit_server_trace(
            "stream_resolve_client_disconnect",
            track_id=track_id,
            elapsed_ms=elapsed_ms,
            client_disconnected=True,
            level=logging.WARNING,
        )
        raise
    except httpx.TimeoutException as exc:
        elapsed_ms = int((time.monotonic() - started) * 1000)
        emit_server_trace(
            "stream_resolve_timeout",
            track_id=track_id,
            elapsed_ms=elapsed_ms,
            timeout=True,
            error=f"{type(exc).__name__}: {exc}",
            level=logging.WARNING,
        )
        raise
    except CatalogError as exc:
        elapsed_ms = int((time.monotonic() - started) * 1000)
        emit_server_trace(
            "stream_resolve_catalog_error",
            track_id=track_id,
            upstream_status=exc.status_code,
            elapsed_ms=elapsed_ms,
            error_code=exc.code,
            error=exc.message,
            level=logging.WARNING,
        )
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc
    except Exception as exc:
        elapsed_ms = int((time.monotonic() - started) * 1000)
        emit_server_trace(
            "stream_resolve_error",
            track_id=track_id,
            elapsed_ms=elapsed_ms,
            error=f"{type(exc).__name__}: {exc}",
            level=logging.ERROR,
        )
        raise
