"""Search result cache with short TTL (E3).

Key: hash(normalized_query, kind, sort, limit)
TTL: settings.ytdlp_search_ttl_s (default 180s)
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

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class CacheEntry:
    """Cached search response with metadata."""

    payload: dict[str, Any]
    cached_at: float
    ttl_seconds: int

    @property
    def is_expired(self) -> bool:
        return time.time() - self.cached_at >= self.ttl_seconds


class YtdlpSearchCache:
    """Short-TTL cache for search results.

    Uses Redis when available, falls back to in-memory dict.
    Key format: "ytsearch:v1:{hash}" where hash = sha256(normalized_query|kind|sort|limit)[:16]
    """

    def __init__(self, settings: Settings, storage: BackendStorage | None = None):
        self._settings = settings
        self._storage = storage
        self._memory_cache: dict[str, CacheEntry] = {}
        self._default_ttl = settings.ytdlp_search_ttl_s

    def _make_key(self, query: str, kind: str, sort: str, limit: int) -> str:
        """Creates deterministic cache key from normalized parameters."""
        normalized = f"{query.strip().lower()}|{kind}|{sort}|{limit}"
        digest = hashlib.sha256(normalized.encode()).hexdigest()[:16]
        return f"ytsearch:v1:{digest}"

    async def get(
        self,
        query: str,
        kind: str,
        sort: str,
        limit: int,
    ) -> dict[str, Any] | None:
        """Returns cached payload or None if miss/expired."""
        key = self._make_key(query, kind, sort, limit)

        # Try Redis first
        if self._storage and self._storage.redis_configured:
            try:
                raw = await self._storage.redis.get(key)
                if raw:
                    entry = json.loads(raw)
                    logger.debug("Search cache hit (Redis)", extra={"key": key})
                    return entry
            except Exception as exc:
                logger.debug("Search cache Redis read skipped", extra={"key": key, "error": str(exc)})

        # Fallback to memory
        entry = self._memory_cache.get(key)
        if entry and not entry.is_expired:
            logger.debug("Search cache hit (memory)", extra={"key": key})
            return entry.payload
        elif entry:
            # Expired, clean up
            self._memory_cache.pop(key, None)

        return None

    async def set(
        self,
        query: str,
        kind: str,
        sort: str,
        limit: int,
        payload: dict[str, Any],
        ttl_seconds: int | None = None,
    ) -> None:
        """Caches the search response payload."""
        key = self._make_key(query, kind, sort, limit)
        ttl = ttl_seconds or self._default_ttl
        entry = CacheEntry(payload=payload, cached_at=time.time(), ttl_seconds=ttl)

        # Write to Redis
        if self._storage and self._storage.redis_configured:
            try:
                await self._storage.redis.set(key, json.dumps(payload), ex=ttl)
                logger.debug("Search cache write (Redis)", extra={"key": key, "ttl": ttl})
            except Exception as exc:
                logger.debug("Search cache Redis write skipped", extra={"key": key, "error": str(exc)})

        # Write to memory
        self._memory_cache[key] = entry
        logger.debug("Search cache write (memory)", extra={"key": key, "ttl": ttl})

    def clear(self) -> None:
        """Clears in-memory cache (for testing)."""
        self._memory_cache.clear()

    async def close(self) -> None:
        """Cleanup (no-op for memory; Redis managed by BackendStorage)."""
        pass