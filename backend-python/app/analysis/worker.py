"""Non-blocking asynchronous analysis worker with bounded concurrency and deduplication.

Ensures offline track analysis never blocks playback or the FastAPI/client event loop:
- Runs CPU-bound DSP analysis in background worker threads (`asyncio.to_thread`).
- Bounds concurrent analysis jobs via `asyncio.Semaphore` to protect audio/playback CPU.
- Coalesces concurrent requests for the same `(content_id, fingerprint)` into one job.
- Caches deterministic `TransitionHints` in a bounded LRU map.
"""

from __future__ import annotations

import asyncio
from collections import OrderedDict
from collections.abc import Callable
from typing import Any

from app.analysis.contracts import TransitionHints


class AsyncTransitionAnalyzer:
    """Async prefetch coordinator for offline TransitionHints generation."""

    def __init__(
        self,
        analyze_fn: Callable[..., TransitionHints],
        *,
        max_concurrency: int = 2,
        max_cache_entries: int = 512,
    ) -> None:
        if max_concurrency < 1:
            raise ValueError("max_concurrency must be >= 1")
        if max_cache_entries < 1:
            raise ValueError("max_cache_entries must be >= 1")
        self._analyze_fn = analyze_fn
        self._semaphore = asyncio.Semaphore(max_concurrency)
        self._max_cache_entries = max_cache_entries
        self._cache: OrderedDict[str, TransitionHints] = OrderedDict()
        self._inflight: dict[str, asyncio.Task[TransitionHints]] = {}

    def get_cached(self, cache_key: str) -> TransitionHints | None:
        """Non-blocking cache lookup (returns immediately; never waits on analysis)."""
        cached = self._cache.get(cache_key)
        if cached is not None:
            self._cache.move_to_end(cache_key)
        return cached

    def _put_cache(self, cache_key: str, hints: TransitionHints) -> None:
        self._cache[cache_key] = hints
        self._cache.move_to_end(cache_key)
        while len(self._cache) > self._max_cache_entries:
            self._cache.popitem(last=False)

    async def analyze_async(
        self,
        cache_key: str,
        *args: Any,
        **kwargs: Any,
    ) -> TransitionHints:
        """Analyze a track off the event loop, coalescing duplicate in-flight requests."""
        cached = self.get_cached(cache_key)
        if cached is not None:
            return cached

        existing_task = self._inflight.get(cache_key)
        if existing_task is not None:
            return await asyncio.shield(existing_task)

        async def _run() -> TransitionHints:
            async with self._semaphore:
                hints = await asyncio.to_thread(self._analyze_fn, *args, **kwargs)
                self._put_cache(cache_key, hints)
                return hints

        task = asyncio.create_task(_run())
        self._inflight[cache_key] = task
        try:
            return await asyncio.shield(task)
        finally:
            if self._inflight.get(cache_key) is task and task.done():
                self._inflight.pop(cache_key, None)

    def prefetch(self, cache_key: str, *args: Any, **kwargs: Any) -> asyncio.Task[TransitionHints]:
        """Fire-and-forget background prefetch for upcoming queued tracks."""
        return asyncio.create_task(self.analyze_async(cache_key, *args, **kwargs))

    @property
    def inflight_count(self) -> int:
        return len(self._inflight)

    @property
    def cache_size(self) -> int:
        return len(self._cache)
