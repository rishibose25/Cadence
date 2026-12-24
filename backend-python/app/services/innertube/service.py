"""InnerTube orchestration service with TTL cache, single-flight coalescing, and health stats."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from datetime import datetime, timezone

from app.config import Settings
from app.schemas.innertube import InnerTubeHealthBlock
from app.schemas.ytdlp import ResolvedStream, SearchResponse
from app.services.innertube.cache import InnerTubeCache
from app.services.innertube.client import InnerTubeClientAdapter, InnerTubeClientProtocol
from app.services.innertube.errors import InnerTubeError, InnerTubeErrorCode
from app.services.innertube.parser import (
    parse_player_stream,
    parse_search_items,
    parse_watch_next_items,
)
from app.services.ytdlp.validation import (
    ValidatedResolveParams,
    ValidatedSearchQuery,
    ValidatedVideoId,
)

# YouTube Music browse ID for home / quick picks feed
_YTM_HOME_BROWSE_ID = "FEmusic_home"
_YTM_SONGS_PARAMS = "EgWKAQIIAWoKEAkQBRAKEAMQBA=="


@dataclass
class _Stats:
    total_calls: int = 0
    cache_hits: int = 0
    singleflight_hits: int = 0
    timeouts: int = 0
    errors: int = 0
    cipher_protected_count: int = 0
    last_search_at: datetime | None = None
    last_resolve_at: datetime | None = None


class InnerTubeService:
    """High-level async service exposing InnerTube search, browse, radio, and stream resolve."""

    def __init__(
        self,
        settings: Settings,
        client: InnerTubeClientProtocol | None = None,
        cache: InnerTubeCache | None = None,
    ) -> None:
        self._settings = settings
        self._client: InnerTubeClientProtocol = client or InnerTubeClientAdapter(settings)
        self._cache = cache or InnerTubeCache(settings)
        self._in_flight: dict[str, asyncio.Future[object]] = {}
        self._stats = _Stats()

    @property
    def resolver_version(self) -> str:
        ver = self._client.library_version or "unknown"
        return f"innertube/{ver}"

    async def _singleflight(self, key: str, coro_factory):
        existing = self._in_flight.get(key)
        if existing is not None:
            self._stats.singleflight_hits += 1
            return await asyncio.shield(existing)

        loop = asyncio.get_running_loop()
        future: asyncio.Future[object] = loop.create_future()
        self._in_flight[key] = future
        try:
            result = await coro_factory()
            if not future.done():
                future.set_result(result)
            return result
        except BaseException as exc:
            if not future.done():
                future.set_exception(exc)
            raise
        finally:
            self._in_flight.pop(key, None)

    def _record_error(self, err: InnerTubeError) -> None:
        self._stats.errors += 1
        if err.code == InnerTubeErrorCode.TIMEOUT:
            self._stats.timeouts += 1
        if err.is_cipher_protected:
            self._stats.cipher_protected_count += 1

    async def search(
        self,
        query: str,
        *,
        kind: str = "all",
        limit: int = 20,
        sort: str = "relevance",
    ) -> SearchResponse:
        try:
            validated = ValidatedSearchQuery.parse(
                raw_query=query,
                kind=kind,
                limit=limit,
                sort=sort,
            )
        except ValueError as exc:
            raise InnerTubeError(
                code=InnerTubeErrorCode.INVALID_INPUT,
                http_status=400,
                message=str(exc),
                recovery_action="fix_input",
                retryable=False,
            ) from exc

        cached = await self._cache.get_search(
            validated.query,
            validated.kind.value,
            validated.sort.value,
            validated.limit,
        )
        if cached is not None:
            self._stats.cache_hits += 1
            return SearchResponse.model_validate(cached).model_copy(update={"cached": True})

        key = f"search:{validated.query.lower()}|{validated.kind.value}|{validated.limit}"

        async def _run() -> SearchResponse:
            self._stats.total_calls += 1
            try:
                search_params = _YTM_SONGS_PARAMS if validated.kind.value == "music" else None
                raw = await self._client.search(validated.query, params=search_params)
            except InnerTubeError as exc:
                self._record_error(exc)
                raise
            items = parse_search_items(raw, kind=validated.kind.value, limit=validated.limit)
            if not items and search_params is not None:
                try:
                    raw = await self._client.search(validated.query, params=None)
                    items = parse_search_items(raw, kind=validated.kind.value, limit=validated.limit)
                except InnerTubeError:
                    pass
            response = SearchResponse(
                query=validated.query,
                kind=validated.kind.value,  # type: ignore[arg-type]
                sort=validated.sort.value,  # type: ignore[arg-type]
                items=items,
                cached=False,
                resolver_version=self.resolver_version,
            )
            self._stats.last_search_at = datetime.now(timezone.utc)
            await self._cache.set_search(
                validated.query,
                validated.kind.value,
                validated.sort.value,
                validated.limit,
                response.model_dump(mode="json"),
            )
            return response

        return await self._singleflight(key, _run)  # type: ignore[return-value]

    async def quick_picks(self, *, limit: int = 16) -> SearchResponse:
        bounded = max(1, min(50, limit))
        cached = await self._cache.get_search("__quick_picks__", "music", "relevance", bounded)
        if cached is not None:
            self._stats.cache_hits += 1
            return SearchResponse.model_validate(cached).model_copy(update={"cached": True})

        async def _run() -> SearchResponse:
            self._stats.total_calls += 1
            try:
                raw = await self._client.browse(_YTM_HOME_BROWSE_ID)
            except InnerTubeError as exc:
                self._record_error(exc)
                raise
            items = parse_search_items(raw, kind="music", limit=bounded)
            response = SearchResponse(
                query="",
                kind="music",
                sort="relevance",
                items=items,
                cached=False,
                resolver_version=self.resolver_version,
            )
            await self._cache.set_search(
                "__quick_picks__",
                "music",
                "relevance",
                bounded,
                response.model_dump(mode="json"),
            )
            return response

        return await self._singleflight(f"quick:{bounded}", _run)  # type: ignore[return-value]

    async def radio(self, video_id: str, *, limit: int = 25) -> SearchResponse:
        try:
            vid = ValidatedVideoId.parse(video_id).video_id
        except ValueError as exc:
            raise InnerTubeError(
                code=InnerTubeErrorCode.INVALID_INPUT,
                http_status=400,
                message=str(exc),
                recovery_action="fix_input",
                retryable=False,
            ) from exc

        bounded = max(1, min(50, limit))
        self._stats.total_calls += 1
        try:
            raw = await self._client.next(vid, playlist_id=f"RDAMVM{vid}")
        except InnerTubeError as exc:
            self._record_error(exc)
            raise
        items = parse_watch_next_items(raw, limit=bounded)
        return SearchResponse(
            query=vid,
            kind="music",
            sort="relevance",
            items=items,
            cached=False,
            resolver_version=self.resolver_version,
        )

    async def resolve_stream(
        self,
        video_id: str,
        *,
        kind: str = "music",
        quality: str = "high",
        accept_codecs: str | None = None,
    ) -> ResolvedStream:
        try:
            params = ValidatedResolveParams.parse(
                video_id=video_id,
                kind=kind,
                quality=quality,
                accept_codecs=accept_codecs,
            )
        except ValueError as exc:
            raise InnerTubeError(
                code=InnerTubeErrorCode.INVALID_INPUT,
                http_status=400,
                message=str(exc),
                recovery_action="fix_input",
                retryable=False,
            ) from exc

        cached = await self._cache.get_resolve(
            params.video_id, params.kind, params.quality, accept_codecs
        )
        if cached is not None:
            self._stats.cache_hits += 1
            return cached

        sf_key = f"resolve:{params.video_id}:{params.kind}:{params.quality}:{accept_codecs or 'any'}"

        async def _run() -> ResolvedStream:
            self._stats.total_calls += 1
            try:
                raw = await self._client.player(params.video_id)
                resolved = parse_player_stream(
                    raw,
                    video_id=params.video_id,
                    kind=params.kind,
                    quality=params.quality,
                    accept_codecs=params.accept_codecs,
                    resolver_version=self.resolver_version,
                    fallback_ttl_s=self._settings.innertube_resolved_ttl_s,
                )
            except InnerTubeError as exc:
                self._record_error(exc)
                raise
            self._stats.last_resolve_at = datetime.now(timezone.utc)
            await self._cache.set_resolve(
                params.video_id, params.kind, params.quality, accept_codecs, resolved
            )
            return resolved

        return await self._singleflight(sf_key, _run)  # type: ignore[return-value]

    def health_block(self) -> InnerTubeHealthBlock:
        return InnerTubeHealthBlock(
            enabled=self._settings.innertube_enabled,
            library_available=self._client.library_available,
            version=self._client.library_version,
            client_name=self._settings.innertube_client_name,
            player_client_name=self._settings.innertube_player_client_name,
            fallback_to_ytdlp=self._settings.innertube_fallback_to_ytdlp,
            total_calls=self._stats.total_calls,
            cache_hits=self._stats.cache_hits,
            singleflight_hits=self._stats.singleflight_hits,
            timeouts=self._stats.timeouts,
            errors=self._stats.errors,
            cipher_protected_count=self._stats.cipher_protected_count,
            last_search_at=self._stats.last_search_at,
            last_resolve_at=self._stats.last_resolve_at,
            cache=self._cache.sizes(),
        )
