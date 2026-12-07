import asyncio
import logging
import time

from fastapi import APIRouter, Depends, Header
import httpx

from app.dependencies import get_playback_pipeline
from app.schemas.track import (
    PlaybackRefreshRequest,
    PlaybackResolution,
    PlaybackResolutionRequest,
)
from app.services.playback_resolver import (
    PlaybackResolutionPipeline,
    ProviderAuthContext,
)
from app.services.playback_trace import emit_server_trace

router = APIRouter(prefix="/playback", tags=["playback"])


async def _run_traced_resolve(
    event_prefix: str,
    resolve_req: PlaybackResolutionRequest,
    authorization: str | None,
    pipeline: PlaybackResolutionPipeline,
) -> PlaybackResolution:
    started = time.monotonic()
    auth_context = ProviderAuthContext.from_authorization_header(authorization)
    try:
        result = await pipeline.resolve(resolve_req, auth_context=auth_context)
        elapsed_ms = int((time.monotonic() - started) * 1000)
        emit_server_trace(
            f"{event_prefix}_complete",
            track_id=resolve_req.track_id,
            upstream_status=200 if result.status.value == "ready" else None,
            elapsed_ms=elapsed_ms,
            resolution_status=result.status.value,
            playback_mode=result.playback_mode.value,
            codec=result.codec,
            bitrate_kbps=result.bitrate_kbps,
            expires_at_epoch_ms=result.expires_at_epoch_ms,
            error_code=result.error_code,
            playback_uri=result.playback_uri,
        )
        return result
    except asyncio.CancelledError:
        elapsed_ms = int((time.monotonic() - started) * 1000)
        emit_server_trace(
            f"{event_prefix}_client_disconnect",
            track_id=resolve_req.track_id,
            elapsed_ms=elapsed_ms,
            client_disconnected=True,
            level=logging.WARNING,
        )
        raise
    except httpx.TimeoutException as exc:
        elapsed_ms = int((time.monotonic() - started) * 1000)
        emit_server_trace(
            f"{event_prefix}_timeout",
            track_id=resolve_req.track_id,
            elapsed_ms=elapsed_ms,
            timeout=True,
            error=f"{type(exc).__name__}: {exc}",
            level=logging.WARNING,
        )
        raise
    except Exception as exc:
        elapsed_ms = int((time.monotonic() - started) * 1000)
        emit_server_trace(
            f"{event_prefix}_error",
            track_id=resolve_req.track_id,
            elapsed_ms=elapsed_ms,
            error=f"{type(exc).__name__}: {exc}",
            level=logging.ERROR,
        )
        raise


@router.post(
    "/resolve",
    response_model=PlaybackResolution,
    summary="Resolve authorized audio playback descriptor through documented provider adapters",
)
async def resolve_playback(
    request: PlaybackResolutionRequest,
    authorization: str | None = Header(default=None),
    pipeline: PlaybackResolutionPipeline = Depends(get_playback_pipeline),
) -> PlaybackResolution:
    return await _run_traced_resolve("playback_resolve", request, authorization, pipeline)


@router.post(
    "/refresh",
    response_model=PlaybackResolution,
    summary="Refresh an expiring authorized audio playback descriptor through documented provider refresh flow",
)
async def refresh_playback(
    request: PlaybackRefreshRequest,
    authorization: str | None = Header(default=None),
    pipeline: PlaybackResolutionPipeline = Depends(get_playback_pipeline),
) -> PlaybackResolution:
    resolve_req = PlaybackResolutionRequest(
        source=request.source,
        source_id=request.source_id,
        track_id=request.track_id,
        quality=request.quality,
        request_id=request.request_id,
        refresh=True,
        accept_codecs=request.accept_codecs,
        allow_transcode=request.allow_transcode,
        preferred_codec=request.preferred_codec,
    )
    return await _run_traced_resolve("playback_refresh", resolve_req, authorization, pipeline)
