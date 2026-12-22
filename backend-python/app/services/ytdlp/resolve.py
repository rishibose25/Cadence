"""Resolve service: video resolution -> ResolvedStream (E2).

Orchestrates validation -> worker pool -> format selection -> mapping.
"""

from __future__ import annotations

import logging
import time
from typing import Any

from app.config import Settings
from app.services.ytdlp.validation import ValidatedResolveParams
from app.services.ytdlp.worker import YtdlpWorkerPool
from app.services.ytdlp.client import resolve_video
from app.services.ytdlp.mapping import map_resolved_stream, ResolveContext
from app.services.ytdlp.errors import map_ytdlp_exception, raise_typed_error, TypedYtdlpError, YtdlpErrorCode
from app.schemas.ytdlp import ResolvedStream
from app.services.playback_trace import emit_server_trace

logger = logging.getLogger(__name__)


class YtdlpResolveService:
    """Resolution service for yt-dlp backed stream metadata (E2)."""

    def __init__(self, settings: Settings, worker_pool: YtdlpWorkerPool):
        self._settings = settings
        self._worker = worker_pool

    async def resolve(
        self,
        video_id: str,
        kind: str = "music",
        quality: str = "high",
        accept_codecs: str | None = None,
        request_id: str = "unknown",
    ) -> ResolvedStream:
        """Resolves a video to ResolvedStream (metadata only; streaming in E3)."""
        started = time.monotonic()

        # Validate input
        try:
            params = ValidatedResolveParams.parse(
                video_id=video_id,
                kind=kind,
                quality=quality,
                accept_codecs=accept_codecs,
            )
        except ValueError as exc:
            raise_typed_error(
                TypedYtdlpError(
                    code=YtdlpErrorCode.INVALID_INPUT,
                    http_status=400,
                    message=str(exc),
                    recovery_action="fix_input",
                    retryable=False,
                ),
                request_id,
            )

        # Execute resolution in worker pool
        try:
            raw_info = await self._worker.run_resolve(params)
        except TimeoutError as exc:
            elapsed = int((time.monotonic() - started) * 1000)
            emit_server_trace(
                "ytdlp_resolve_timeout",
                video_id=video_id,
                elapsed_ms=elapsed,
                level=logging.WARNING,
            )
            raise_typed_error(map_ytdlp_exception(exc, video_id=video_id, operation="resolve"), request_id)
        except Exception as exc:
            elapsed = int((time.monotonic() - started) * 1000)
            emit_server_trace(
                "ytdlp_resolve_error",
                video_id=video_id,
                elapsed_ms=elapsed,
                error=f"{type(exc).__name__}: {exc}",
                level=logging.ERROR,
            )
            raise_typed_error(map_ytdlp_exception(exc, video_id=video_id, operation="resolve"), request_id)

        # Map to ResolvedStream (includes format selection, integrity checks)
        ctx = ResolveContext(params=params, fallback_ttl_s=self._settings.ytdlp_resolved_ttl_s)
        try:
            resolved = map_resolved_stream(raw_info, ctx)
        except ValueError as exc:
            # Mapping/integrity failures -> typed errors
            msg = str(exc).lower()
            if "audio format" in msg and ("no audio" in msg or "no suitable" in msg):
                raise_typed_error(
                    TypedYtdlpError(
                        code=YtdlpErrorCode.NO_AUDIO_FORMAT,
                        http_status=422,
                        message="No audio-only stream available for this video.",
                        recovery_action="show_no_audio",
                        retryable=False,
                    ),
                    request_id,
                )
            if "live" in msg or "upcoming" in msg:
                raise_typed_error(
                    TypedYtdlpError(
                        code=YtdlpErrorCode.LIVE_STREAM,
                        http_status=422,
                        message="Live/upcoming streams are not supported.",
                        recovery_action="show_live_unsupported",
                        retryable=False,
                    ),
                    request_id,
                )
            if "private" in msg:
                raise_typed_error(
                    TypedYtdlpError(
                        code=YtdlpErrorCode.PRIVATE,
                        http_status=403,
                        message="Video is private.",
                        recovery_action="show_private",
                        retryable=False,
                    ),
                    request_id,
                )
            if "preview" in msg or "clip" in msg or "50%" in msg:
                raise_typed_error(
                    TypedYtdlpError(
                        code=YtdlpErrorCode.UNAVAILABLE,
                        http_status=404,
                        message="Video appears to be a preview/clip, not full content.",
                        recovery_action="remove_from_queue",
                        retryable=False,
                    ),
                    request_id,
                )
            raise_typed_error(
                TypedYtdlpError(
                    code=YtdlpErrorCode.UNAVAILABLE,
                    http_status=404,
                    message="Video is not available.",
                    recovery_action="remove_from_queue",
                    retryable=False,
                ),
                request_id,
            )
        except Exception as exc:
            logger.exception("ResolvedStream mapping failed")
            raise_typed_error(map_ytdlp_exception(exc, video_id=video_id, operation="map"), request_id)

        elapsed = int((time.monotonic() - started) * 1000)
        emit_server_trace(
            "ytdlp_resolve_complete",
            video_id=video_id,
            codec=resolved.codec,
            bitrate_kbps=resolved.bitrate_kbps,
            expires_at_epoch_ms=int(resolved.expires_at.timestamp() * 1000),
            elapsed_ms=elapsed,
        )

        return resolved