"""Worker pool and single-flight execution for blocking yt-dlp calls (E2).

Uses ProcessPoolExecutor for isolation (crashes/memory leaks contained).
Per-request timeouts via asyncio.wait_for. Single-flight deduplication
for identical in-flight requests.
"""

from __future__ import annotations

import asyncio
import hashlib
import logging
import time
from concurrent.futures import ProcessPoolExecutor
from dataclasses import dataclass, field
from functools import partial
from typing import Any, Callable, TypeVar

from app.config import Settings

logger = logging.getLogger(__name__)

T = TypeVar("T")


@dataclass
class WorkerStats:
    """Runtime stats for /v1/health."""
    total_calls: int = 0
    timeouts: int = 0
    errors: int = 0
    active_workers: int = 0  # pool size (configured workers)
    in_flight: int = 0  # currently executing extractions (reported as workers_busy)
    pool_recycles: int = 0
    singleflight_hits: int = 0


class YtdlpWorkerPool:
    """Manages ProcessPoolExecutor with timeout, single-flight, and recycle policy."""

    def __init__(self, settings: Settings):
        self._settings = settings
        self._executor: ProcessPoolExecutor | None = None
        self._max_workers = settings.ytdlp_workers
        self._request_timeout = settings.ytdlp_request_timeout_s
        self._stats = WorkerStats()
        self._singleflight_futures: dict[str, asyncio.Future[Any]] = {}
        self._sf_lock = asyncio.Lock()
        # Pool health tracking
        self._consecutive_timeouts = 0
        self._max_consecutive_timeouts = 3  # recycle after N timeouts

    async def start(self) -> None:
        if self._executor is None:
            # Use a custom initializer to ensure clean worker state
            self._executor = ProcessPoolExecutor(
                max_workers=self._max_workers,
                initializer=_worker_initializer,
            )
            self._stats.active_workers = self._max_workers
            logger.info("yt-dlp worker pool started", extra={"workers": self._max_workers})

    async def stop(self) -> None:
        if self._executor is not None:
            self._executor.shutdown(wait=True, cancel_futures=True)
            self._executor = None
            self._stats.active_workers = 0
            logger.info("yt-dlp worker pool stopped")

    def _recycle_pool(self) -> None:
        """Recycles the pool after repeated timeouts (U6: kill semantics UNVERIFIED)."""
        logger.warning("Recycling yt-dlp worker pool after consecutive timeouts")
        if self._executor is not None:
            self._executor.shutdown(wait=False, cancel_futures=True)
        self._executor = ProcessPoolExecutor(
            max_workers=self._max_workers,
            initializer=_worker_initializer,
        )
        self._consecutive_timeouts = 0
        self._stats.pool_recycles += 1

    def _make_singleflight_key(self, prefix: str, *parts: str) -> str:
        """Creates a deterministic single-flight key."""
        joined = "|".join(parts)
        digest = hashlib.sha256(joined.encode()).hexdigest()[:16]
        return f"{prefix}:{digest}"

    async def _singleflight(
        self,
        key: str,
        coro_factory: Callable[[], asyncio.Future[T]],
    ) -> T:
        """Deduplicates identical in-flight requests."""
        async with self._sf_lock:
            existing = self._singleflight_futures.get(key)
            if existing is not None:
                self._stats.singleflight_hits += 1
                fut = existing
                owner = False
            else:
                loop = asyncio.get_running_loop()
                fut = loop.create_future()
                self._singleflight_futures[key] = fut
                owner = True

        if not owner:
            return await asyncio.shield(fut)

        try:
            result = await coro_factory()
            if not fut.done():
                fut.set_result(result)
            return result
        except BaseException as exc:
            if not fut.done():
                fut.set_exception(exc)
            raise
        finally:
            async with self._sf_lock:
                self._singleflight_futures.pop(key, None)

    async def run_resolve(
        self,
        params: "ValidatedResolveParams",  # type: ignore[name-defined]
    ) -> dict[str, Any]:
        """Runs video resolution in worker pool with timeout and single-flight."""
        from app.services.ytdlp.validation import ValidatedResolveParams
        from app.services.ytdlp.client import resolve_video

        key = self._make_singleflight_key(
            "resolve",
            params.video_id,
            params.kind,
            params.quality,
            ",".join(params.accept_codecs or []),
        )

        async def _do() -> dict[str, Any]:
            self._stats.total_calls += 1
            self._stats.in_flight += 1
            loop = asyncio.get_running_loop()
            func = partial(resolve_video, params, self._settings)
            try:
                return await loop.run_in_executor(self._executor, func)
            finally:
                self._stats.in_flight -= 1

        try:
            result = await asyncio.wait_for(
                self._singleflight(key, _do),
                timeout=self._request_timeout,
            )
            self._consecutive_timeouts = 0
            return result
        except asyncio.TimeoutError:
            self._stats.timeouts += 1
            self._consecutive_timeouts += 1
            if self._consecutive_timeouts >= self._max_consecutive_timeouts:
                self._recycle_pool()
            raise TimeoutError(f"yt-dlp resolve timeout after {self._request_timeout}s")
        except Exception:
            self._stats.errors += 1
            raise

    async def run_search(
        self,
        query: "ValidatedSearchQuery",  # type: ignore[name-defined]
        use_music_url: bool = False,
    ) -> dict[str, Any]:
        """Runs search in worker pool with timeout and single-flight."""
        from app.services.ytdlp.validation import ValidatedSearchQuery
        from app.services.ytdlp.client import search_ytsearch, search_music_url

        key = self._make_singleflight_key(
            "search",
            query.query,
            query.kind.value,
            str(query.limit),
            query.sort.value,
            "music" if use_music_url else "ytsearch",
        )

        async def _do() -> dict[str, Any]:
            self._stats.total_calls += 1
            self._stats.in_flight += 1
            loop = asyncio.get_running_loop()
            func = partial(
                search_music_url if use_music_url else search_ytsearch,
                query,
                self._settings,
            )
            try:
                return await loop.run_in_executor(self._executor, func)
            finally:
                self._stats.in_flight -= 1

        try:
            result = await asyncio.wait_for(
                self._singleflight(key, _do),
                timeout=self._request_timeout,
            )
            self._consecutive_timeouts = 0
            return result
        except asyncio.TimeoutError:
            self._stats.timeouts += 1
            self._consecutive_timeouts += 1
            if self._consecutive_timeouts >= self._max_consecutive_timeouts:
                self._recycle_pool()
            raise TimeoutError(f"yt-dlp search timeout after {self._request_timeout}s")
        except Exception:
            self._stats.errors += 1
            raise

    async def run_episodes(
        self,
        playlist_id: str,
    ) -> dict[str, Any]:
        """Runs playlist episode extraction in worker pool."""
        from app.services.ytdlp.validation import ValidatedPlaylistId
        from app.services.ytdlp.client import list_playlist_episodes

        pid = ValidatedPlaylistId.parse(playlist_id)
        key = self._make_singleflight_key("episodes", pid.playlist_id)

        async def _do() -> dict[str, Any]:
            self._stats.total_calls += 1
            self._stats.in_flight += 1
            loop = asyncio.get_running_loop()
            func = partial(list_playlist_episodes, pid, self._settings)
            try:
                return await loop.run_in_executor(self._executor, func)
            finally:
                self._stats.in_flight -= 1

        try:
            result = await asyncio.wait_for(
                self._singleflight(key, _do),
                timeout=self._request_timeout,
            )
            self._consecutive_timeouts = 0
            return result
        except asyncio.TimeoutError:
            self._stats.timeouts += 1
            self._consecutive_timeouts += 1
            if self._consecutive_timeouts >= self._max_consecutive_timeouts:
                self._recycle_pool()
            raise TimeoutError(f"yt-dlp episodes timeout after {self._request_timeout}s")
        except Exception:
            self._stats.errors += 1
            raise

    def get_stats(self) -> WorkerStats:
        return self._stats


def _worker_initializer() -> None:
    """Initializer for each worker process.

    Runs once per worker process. Can set up logging, limit resources, etc.
    """
    # Limit memory growth (optional, platform-dependent)
    try:
        import resource
        # Soft limit: 512MB per worker
        resource.setrlimit(resource.RLIMIT_AS, (512 * 1024 * 1024, 1024 * 1024 * 1024))
    except Exception:
        pass

    # Ensure clean logging in workers
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(process)d] %(levelname)s %(name)s: %(message)s",
    )