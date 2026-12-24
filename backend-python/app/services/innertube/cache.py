"""Bounded TTL cache for InnerTube search, browse, and resolved stream metadata."""

from __future__ import annotations

import hashlib
import time
from collections import OrderedDict
from datetime import datetime, timezone
from typing import Any

from app.config import Settings
from app.db.session import BackendStorage
from app.schemas.ytdlp import ResolvedStream

_MAX_MEMORY_ENTRIES = 512


class InnerTubeCache:
    """In-memory LRU + optional Redis TTL cache for InnerTube responses."""

    def __init__(self, settings: Settings, storage: BackendStorage | None = None) -> None:
        self._settings = settings
        self._storage = storage
        self._search_mem: OrderedDict[str, tuple[float, dict[str, Any]]] = OrderedDict()
        self._resolve_mem: OrderedDict[str, tuple[float, ResolvedStream]] = OrderedDict()

    @staticmethod
    def _search_key(query: str, kind: str, sort: str, limit: int) -> str:
        norm = " ".join(query.strip().lower().split())
        digest = hashlib.sha256(f"{norm}|{kind}|{sort}|{limit}".encode()).hexdigest()[:24]
        return f"cadence:innertube:search:{digest}"

    @staticmethod
    def _resolve_key(video_id: str, kind: str, quality: str, accept_codecs: str | None) -> str:
        codecs_norm = ",".join(
            sorted(c.strip().lower() for c in (accept_codecs or "").split(",") if c.strip())
        )
        return f"cadence:innertube:resolve:{video_id}:{kind}:{quality}:{codecs_norm or 'any'}"

    def _evict_if_full(self, store: OrderedDict[str, Any]) -> None:
        while len(store) >= _MAX_MEMORY_ENTRIES:
            store.popitem(last=False)

    async def get_search(self, query: str, kind: str, sort: str, limit: int) -> dict[str, Any] | None:
        key = self._search_key(query, kind, sort, limit)
        entry = self._search_mem.get(key)
        if entry is not None:
            expires_at, payload = entry
            if time.monotonic() < expires_at:
                self._search_mem.move_to_end(key)
                return payload
            self._search_mem.pop(key, None)

        if self._storage is not None:
            cached = await self._storage.cache_get_json(key)
            if isinstance(cached, dict):
                self._evict_if_full(self._search_mem)
                self._search_mem[key] = (
                    time.monotonic() + float(self._settings.innertube_search_ttl_s),
                    cached,
                )
                return cached
        return None

    async def set_search(
        self,
        query: str,
        kind: str,
        sort: str,
        limit: int,
        payload: dict[str, Any],
    ) -> None:
        key = self._search_key(query, kind, sort, limit)
        ttl_s = float(self._settings.innertube_search_ttl_s)
        self._evict_if_full(self._search_mem)
        self._search_mem[key] = (time.monotonic() + ttl_s, payload)
        if self._storage is not None:
            await self._storage.cache_set_json(key, payload, ttl_seconds=int(ttl_s))

    async def get_resolve(
        self,
        video_id: str,
        kind: str,
        quality: str,
        accept_codecs: str | None,
    ) -> ResolvedStream | None:
        key = self._resolve_key(video_id, kind, quality, accept_codecs)
        entry = self._resolve_mem.get(key)
        if entry is None:
            return None
        expires_mono, stream = entry
        now_utc = datetime.now(timezone.utc)
        margin_s = float(self._settings.innertube_cache_margin_s)
        if (
            time.monotonic() < expires_mono
            and (stream.expires_at - now_utc).total_seconds() > margin_s
        ):
            self._resolve_mem.move_to_end(key)
            return stream
        self._resolve_mem.pop(key, None)
        return None

    async def set_resolve(
        self,
        video_id: str,
        kind: str,
        quality: str,
        accept_codecs: str | None,
        stream: ResolvedStream,
    ) -> None:
        key = self._resolve_key(video_id, kind, quality, accept_codecs)
        now_utc = datetime.now(timezone.utc)
        remaining_s = (stream.expires_at - now_utc).total_seconds() - float(
            self._settings.innertube_cache_margin_s
        )
        ttl_s = min(float(self._settings.innertube_resolved_ttl_s), remaining_s)
        if ttl_s <= 0:
            return
        self._evict_if_full(self._resolve_mem)
        self._resolve_mem[key] = (time.monotonic() + ttl_s, stream)

    def sizes(self) -> dict[str, int]:
        return {
            "search_entries": len(self._search_mem),
            "resolve_entries": len(self._resolve_mem),
        }
