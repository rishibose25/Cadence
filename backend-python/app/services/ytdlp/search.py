"""Search service: query validation, ytsearch execution, result mapping (E2).

Orchestrates validation -> worker pool -> mapping for /v1/search.
"""

from __future__ import annotations

import logging
import time
from typing import Any

from app.config import Settings
from app.services.ytdlp.validation import ValidatedSearchQuery, SearchKind
from app.services.ytdlp.worker import YtdlpWorkerPool
from app.services.ytdlp.mapping import map_search_results
from app.services.ytdlp.errors import map_ytdlp_exception, raise_typed_error, TypedYtdlpError, YtdlpErrorCode
from app.schemas.ytdlp import SearchResponse, SearchItem
from app.services.playback_trace import emit_server_trace

logger = logging.getLogger(__name__)


class YtdlpSearchService:
    """Search service for yt-dlp backed search (E2)."""

    def __init__(self, settings: Settings, worker_pool: YtdlpWorkerPool):
        self._settings = settings
        self._worker = worker_pool

    async def search(
        self,
        query: str,
        kind: str = "all",
        limit: int = 20,
        sort: str = "relevance",
        request_id: str = "unknown",
    ) -> SearchResponse:
        """Executes search and returns structured response."""
        started = time.monotonic()

        # Validate input
        try:
            validated = ValidatedSearchQuery.parse(
                raw_query=query,
                kind=kind,
                limit=limit,
                sort=sort,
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

        # Execute search in worker pool
        try:
            # Decision D6: default to ytsearch+post-filter (verified);
            # music URL extractor (V9) available via flag if canary proves it.
            use_music_url = (validated.kind == SearchKind.MUSIC) and False  # D6 default off
            raw_info = await self._worker.run_search(validated, use_music_url=use_music_url)
        except TimeoutError as exc:
            elapsed = int((time.monotonic() - started) * 1000)
            emit_server_trace(
                "ytdlp_search_timeout",
                query_hash=_hash_query(query),
                elapsed_ms=elapsed,
                level=logging.WARNING,
            )
            raise_typed_error(
                map_ytdlp_exception(exc, operation="search"),
                request_id,
            )
        except Exception as exc:
            elapsed = int((time.monotonic() - started) * 1000)
            emit_server_trace(
                "ytdlp_search_error",
                query_hash=_hash_query(query),
                elapsed_ms=elapsed,
                error=f"{type(exc).__name__}: {exc}",
                level=logging.ERROR,
            )
            raise_typed_error(map_ytdlp_exception(exc, operation="search"), request_id)

        # Map results
        try:
            items = map_search_results(
                raw_info,
                query=validated.query,
                kind=validated.kind.value,
                sort=validated.sort.value,
            )
        except Exception as exc:
            logger.exception("Search result mapping failed")
            raise_typed_error(
                TypedYtdlpError(
                    code="Unknown",
                    http_status=500,
                    message="Failed to process search results.",
                    recovery_action="generic_retry",
                    retryable=False,
                ),
                request_id,
            )

        elapsed = int((time.monotonic() - started) * 1000)
        emit_server_trace(
            "ytdlp_search_complete",
            query_hash=_hash_query(query),
            result_count=len(items),
            elapsed_ms=elapsed,
        )

        return SearchResponse(
            query=validated.query,
            kind=validated.kind.value,
            sort=validated.sort.value,
            items=items,
            cached=False,  # caching layer in E3
            resolver_version=_get_resolver_version(),
        )


def _hash_query(query: str) -> str:
    import hashlib
    return hashlib.sha256(query.strip().lower().encode()).hexdigest()[:16]


def _get_resolver_version() -> str:
    try:
        import yt_dlp.version
        return getattr(yt_dlp.version, "__version__", "unknown")
    except Exception:
        return "unknown"