"""Resolved stream cache with expiry-aware TTL (E3).

Key: video_id|kind|quality|codecs
TTL: expires_at - margin (from resolved stream), floored at 60s.
Backend: Redis if configured, else in-memory dict.
"""

from __future__ import annotations

import hashlib
import json
import logging
import time
from dataclasses import dataclass
from typing import Any

from app.config import Settings
from app.db.session import BackendStorage
from app.schemas.ytdlp import ResolvedStream

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class CacheEntry:
    """Cached ResolvedStream with metadata."""

    payload: dict[str, Any]
    cached_at: float
    ttl_seconds: int

    @property
    def is_expired(self) -> bool:
        return time.time() - self.cached_at >= self.ttl_seconds


class YtdlpResolveCache:
    """Expiry-aware cache for resolved streams.

    Uses Redis when available, falls back to in-memory dict.
    Key format: "ytresolve:v1:{video_id}:{kind}:{quality}:{codecs_hash}"
    TTL derived from ResolvedStream.expires_at - margin, minimum 60s.
    """

    def __init__(self, settings: Settings, storage: BackendStorage | None = None):
        self._settings = settings
        self._storage = storage
        self._memory_cache: dict[str, CacheEntry] = {}
        self._margin = settings.ytdlp_cache_margin_s
        self._min_ttl = 60

    def _make_key(
        self,
        video_id: str,
        kind: str,
        quality: str,
        accept_codecs: str | None,
    ) -> str:
        """Creates deterministic cache key."""
        codecs_part = accept_codecs or "default"
        normalized = f"{video_id}|{kind}|{quality}|{codecs_part}"
        # Include a short hash to keep key length bounded
        digest = hashlib.sha256(normalized.encode()).hexdigest()[:12]
        return f"ytresolve:v1:{digest}"

    def _compute_ttl(self, resolved: ResolvedStream) -> int:
        """Computes cache TTL from expires_at - margin, floored at minimum."""
        import datetime
        now = time.time()
        expires_ts = resolved.expires_at.timestamp()
        ttl = int(expires_ts - now - self._margin)
        return max(ttl, self._min_ttl)

    async def get(
        self,
        video_id: str,
        kind: str,
        quality: str,
        accept_codecs: str | None,
    ) -> ResolvedStream | None:
        """Returns cached ResolvedStream or None if miss/expired."""
        key = self._make_key(video_id, kind, quality, accept_codecs)

        # Try Redis first
        if self._storage and self._storage.redis_configured:
            try:
                raw = await self._storage.redis.get(key)
                if raw:
                    data = json.loads(raw)
                    logger.debug("Resolve cache hit (Redis)", extra={"key": key})
                    return ResolvedStream(**data)
            except Exception as exc:
                logger.debug("Resolve cache Redis read skipped", extra={"key": key, "error": str(exc)})

        # Fallback to memory
        entry = self._memory_cache.get(key)
        if entry and not entry.is_expired:
            logger.debug("Resolve cache hit (memory)", extra={"key": key})
            return ResolvedStream(**entry.payload)
        elif entry:
            # Expired, clean up
            self._memory_cache.pop(key, None)

        return None

    async def set(
        self,
        video_id: str,
        kind: str,
        quality: str,
        accept_codecs: str | None,
        resolved: ResolvedStream,
    ) -> None:
        """Caches the ResolvedStream with TTL derived from expires_at."""
        key = self._make_key(video_id, kind, quality, accept_codecs)
        ttl = self._compute_ttl(resolved)
        payload = resolved.model_dump(mode="json")
        # upstream_url/headers are Field(exclude=True) so they never serialize to
        # clients — but the cache is server-internal and the streaming proxy
        # needs them. Store them explicitly (E9 E2E: cached resolves streamed
        # with "ResolvedStream missing upstream_url"). API responses built from
        # the cached model still exclude them via the schema.
        payload["upstream_url"] = resolved.upstream_url
        payload["upstream_headers"] = resolved.upstream_headers
        entry = CacheEntry(payload=payload, cached_at=time.time(), ttl_seconds=ttl)

        # Write to Redis
        if self._storage and self._storage.redis_configured:
            try:
                await self._storage.redis.set(key, json.dumps(payload), ex=ttl)
                logger.debug("Resolve cache write (Redis)", extra={"key": key, "ttl": ttl})
            except Exception as exc:
                logger.debug("Resolve cache Redis write skipped", extra={"key": key, "error": str(exc)})

        # Write to memory
        self._memory_cache[key] = entry
        logger.debug("Resolve cache write (memory)", extra={"key": key, "ttl": ttl})

    def clear(self) -> None:
        """Clears in-memory cache (for testing)."""
        self._memory_cache.clear()

    async def close(self) -> None:
        """Cleanup (no-op for memory; Redis managed by BackendStorage)."""
        pass