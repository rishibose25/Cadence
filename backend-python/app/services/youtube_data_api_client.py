"""Typed official YouTube Data API v3 metadata-only client & DataApiProvider.

Boundaries enforced by design:
- Metadata ONLY. Never returns audio streams, playback URLs, or download links.
- Server-side ONLY. API key is passed via `X-Goog-Api-Key` header to official
  Google API HTTPS endpoints, never placed in URL query strings, never logged,
  and rotatable at runtime via `rotate_api_key(...)`.
- Batches `videos.list`, `playlists.list`, and `channels.list` at the verified
  maximum of 50 IDs per request.
- Uses Redis (with in-memory fallback) for TTL caching and stale-but-valid
  (<= 30 days) fallback when the circuit breaker trips.
- Deduplicates identical concurrent in-flight requests (singleflight).
- Retries ONLY on HTTP 5xx and `rateLimitExceeded` with bounded exponential backoff.
"""

from __future__ import annotations

import asyncio
from datetime import datetime, timezone
import json
import logging
import re
from typing import Any, Awaitable, Callable, Sequence
from urllib.parse import urlparse

import httpx

from app.config import Settings
from app.services.metadata_provider import (
    ChannelMetadataRecord,
    MetadataSource,
    PageResult,
    PlaylistItemRecord,
    PlaylistMetadataRecord,
    RegionRestriction,
    SearchMetadataItem,
    ThumbnailAsset,
    VideoCategoryRecord,
    VideoMetadataRecord,
    build_uniform_provenance,
    utc_now_iso,
)
from app.services.quota_manager import (
    CircuitBreakerState,
    DataApiDiagnosticsSnapshot,
    FeatureBudget,
    QuotaManager,
    QuotaManagerConfig,
)
from app.services.url_security import redact_sensitive_text

logger = logging.getLogger(__name__)

# Verified official YouTube Data API v3 limits
MAX_IDS_PER_REQUEST = 50
MAX_PAGE_RESULTS = 50
MAX_COMPLIANCE_CACHE_AGE_SECONDS = 30 * 24 * 60 * 60  # 30-day rule ceiling

_ALLOWED_DATA_API_HOSTS = frozenset({"youtube.googleapis.com", "www.googleapis.com"})
_SAFE_YOUTUBE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
_SAFE_REGION_CODE_RE = re.compile(r"^[A-Za-z]{2}$")
_ISO8601_DURATION_RE = re.compile(
    r"^P(?:(?P<weeks>\d+)W)?(?:(?P<days>\d+)D)?(?:T(?:(?P<hours>\d+)H)?(?:(?P<minutes>\d+)M)?(?:(?P<seconds>\d+(?:\.\d+)?)S)?)?$"
)


# --- Typed Error Hierarchy ---


class DataApiError(Exception):
    """Base typed error for YouTube Data API v3 operations."""

    def __init__(
        self,
        message: str,
        *,
        code: str = "data_api_error",
        status_code: int | None = None,
        retryable: bool = False,
    ) -> None:
        super().__init__(redact_sensitive_text(message))
        self.code = code
        self.status_code = status_code
        self.retryable = retryable


class QuotaExceededError(DataApiError):
    def __init__(self, message: str = "YouTube Data API v3 quota exceeded.", status_code: int | None = 403) -> None:
        super().__init__(message, code="quotaExceeded", status_code=status_code, retryable=False)


class KeyInvalidError(DataApiError):
    def __init__(self, message: str = "YouTube Data API v3 key is invalid or unconfigured.", status_code: int | None = 400) -> None:
        super().__init__(message, code="keyInvalid", status_code=status_code, retryable=False)


class ForbiddenError(DataApiError):
    def __init__(self, message: str = "YouTube Data API v3 request forbidden.", status_code: int | None = 403) -> None:
        super().__init__(message, code="forbidden", status_code=status_code, retryable=False)


class NotFoundError(DataApiError):
    def __init__(self, message: str = "Requested YouTube metadata resource not found.", status_code: int | None = 404) -> None:
        super().__init__(message, code="notFound", status_code=status_code, retryable=False)


class RateLimitedError(DataApiError):
    def __init__(self, message: str = "YouTube Data API v3 rate limited.", status_code: int | None = 429) -> None:
        super().__init__(message, code="rateLimitExceeded", status_code=status_code, retryable=True)


class UpstreamError(DataApiError):
    def __init__(self, message: str = "YouTube Data API v3 upstream failure.", status_code: int | None = 503) -> None:
        super().__init__(message, code="upstreamError", status_code=status_code, retryable=True)


# --- Pure Helpers (Duration, IDs, Region, Thumbnails) ---


def parse_iso8601_duration_seconds(raw: str | None) -> tuple[int | None, bool]:
    """Parses YouTube `contentDetails.duration` ISO 8601 strings.

    Returns `(duration_seconds, is_live_or_zero)`:
    - `"PT1H2M3S"` -> `(3723, False)`
    - `"P1DT2H3M4S"` -> `(93784, False)`
    - `"P0D"` / `"PT0S"` -> `(0, True)` (YouTube uses `P0D` for active live broadcasts)
    - `None` / malformed -> `(None, False)`
    """
    if not raw or not isinstance(raw, str):
        return None, False
    cleaned = raw.strip().upper()
    if not cleaned or cleaned in {"P", "PT"}:
        return None, False
    match = _ISO8601_DURATION_RE.fullmatch(cleaned)
    if match is None:
        return None, False

    weeks = int(match.group("weeks") or 0)
    days = int(match.group("days") or 0)
    hours = int(match.group("hours") or 0)
    minutes = int(match.group("minutes") or 0)
    seconds_raw = match.group("seconds")
    seconds = int(float(seconds_raw)) if seconds_raw is not None else 0

    total = (((weeks * 7 + days) * 24 + hours) * 60 + minutes) * 60 + seconds
    return total, (total == 0)


def validate_youtube_id(raw_id: str, label: str = "id") -> str:
    cleaned = raw_id.strip()
    if not _SAFE_YOUTUBE_ID_RE.fullmatch(cleaned):
        raise ValueError(f"Invalid YouTube {label} format.")
    return cleaned


def validate_region_code(region_code: str) -> str:
    cleaned = region_code.strip().upper()
    if not _SAFE_REGION_CODE_RE.fullmatch(cleaned):
        raise ValueError("region_code must be a 2-letter ISO 3166-1 alpha-2 code.")
    return cleaned


def chunk_youtube_ids(ids: Sequence[str], max_size: int = MAX_IDS_PER_REQUEST) -> list[list[str]]:
    """Deduplicates (preserving order), validates, and chunks IDs at `max_size` (<= 50)."""
    if max_size < 1 or max_size > MAX_IDS_PER_REQUEST:
        raise ValueError(f"max_size must be between 1 and {MAX_IDS_PER_REQUEST}")
    seen: set[str] = set()
    ordered: list[str] = []
    for raw in ids:
        if not raw or not raw.strip():
            continue
        valid = validate_youtube_id(raw)
        if valid not in seen:
            seen.add(valid)
            ordered.append(valid)
    return [ordered[i : i + max_size] for i in range(0, len(ordered), max_size)]


def _parse_thumbnails(raw: dict[str, Any] | None) -> dict[str, ThumbnailAsset]:
    if not isinstance(raw, dict):
        return {}
    result: dict[str, ThumbnailAsset] = {}
    for size_name, obj in raw.items():
        if not isinstance(obj, dict):
            continue
        url = obj.get("url")
        if isinstance(url, str) and url.strip().startswith("https://"):
            width = obj.get("width")
            height = obj.get("height")
            result[str(size_name)] = ThumbnailAsset(
                url=url.strip(),
                width=int(width) if isinstance(width, int) else None,
                height=int(height) if isinstance(height, int) else None,
            )
    return result


def _serialize_thumbnails(thumbs: dict[str, ThumbnailAsset]) -> dict[str, dict[str, Any]]:
    return {
        k: {"url": v.url, "width": v.width, "height": v.height}
        for k, v in thumbs.items()
    }


def _parse_region_restriction(raw: dict[str, Any] | None) -> RegionRestriction | None:
    if not isinstance(raw, dict):
        return None
    allowed_raw = raw.get("allowed")
    blocked_raw = raw.get("blocked")
    allowed = tuple(str(c).strip().upper() for c in allowed_raw if str(c).strip()) if isinstance(allowed_raw, list) else ()
    blocked = tuple(str(c).strip().upper() for c in blocked_raw if str(c).strip()) if isinstance(blocked_raw, list) else ()
    if not allowed and not blocked:
        return None
    return RegionRestriction(allowed=allowed, blocked=blocked)


def _validate_data_api_base_url(base_url: str) -> str:
    cleaned = base_url.strip().rstrip("/")
    parsed = urlparse(cleaned)
    if parsed.scheme != "https" or (parsed.hostname or "").lower() not in _ALLOWED_DATA_API_HOSTS:
        raise ValueError(
            "YouTube Data API base URL must use HTTPS on youtube.googleapis.com or www.googleapis.com."
        )
    return cleaned


def _extract_google_error_reason(payload: Any) -> tuple[str | None, str]:
    if not isinstance(payload, dict):
        return None, "Unexpected upstream error payload"
    err = payload.get("error")
    if not isinstance(err, dict):
        return None, "Unexpected upstream error payload"
    message = str(err.get("message") or "YouTube Data API error")
    errors = err.get("errors")
    if isinstance(errors, list) and errors:
        first = errors[0]
        if isinstance(first, dict) and first.get("reason"):
            return str(first["reason"]), message
    # Google also sometimes places error reason in error.details[].reason
    details = err.get("details")
    if isinstance(details, list):
        for detail in details:
            if isinstance(detail, dict) and detail.get("reason"):
                return str(detail["reason"]), message
    return None, message


def classify_google_api_error(status_code: int, payload: Any) -> DataApiError:
    """Maps Google Data API v3 HTTP status and error reason to typed errors."""
    reason, raw_msg = _extract_google_error_reason(payload)
    msg = redact_sensitive_text(raw_msg)
    reason_lower = (reason or "").strip().lower()

    if reason_lower in {"quotaexceeded", "dailylimitexceeded", "dailylimitexceededunreg"}:
        return QuotaExceededError(msg, status_code=status_code)
    if reason_lower in {"keyinvalid", "keyexpired", "api_key_invalid", "badrequest"} and (
        "key" in reason_lower or "api key" in msg.lower()
    ):
        return KeyInvalidError(msg, status_code=status_code)
    if reason_lower in {"ratelimitexceeded", "userratelimitexceeded"} or status_code == 429:
        return RateLimitedError(msg, status_code=status_code)
    if reason_lower in {
        "forbidden",
        "accessnotconfigured",
        "iprefererblocked",
        "refererblocked",
        "accountdisabled",
    } or status_code == 403:
        return ForbiddenError(msg, status_code=status_code)
    if status_code == 404 or reason_lower.endswith("notfound"):
        return NotFoundError(msg, status_code=status_code)
    if status_code >= 500:
        return UpstreamError(msg, status_code=status_code)
    return UpstreamError(f"HTTP {status_code}: {msg}", status_code=status_code)


# --- Typed Official YouTube Data API v3 Client ---


class YouTubeDataApiClient:
    """Async metadata-only client for the official YouTube Data API v3."""

    def __init__(
        self,
        settings: Settings,
        quota_manager: QuotaManager | None = None,
        redis_client: Any | None = None,
        http_client: httpx.AsyncClient | None = None,
        clock: Callable[[], datetime] | None = None,
        sleep_fn: Callable[[float], Awaitable[None]] | None = None,
    ) -> None:
        self._settings = settings
        self._base_url = _validate_data_api_base_url(settings.youtube_data_api_base_url)
        self._api_key: str | None = (settings.youtube_data_api_key or "").strip() or None
        self._redis = redis_client
        self._clock = clock or (lambda: datetime.now(timezone.utc))
        self._sleep = sleep_fn or asyncio.sleep
        self._external_http_client = http_client is not None
        self._http_client = http_client
        self._cache_ttl_seconds = min(
            settings.data_api_cache_ttl_seconds,
            MAX_COMPLIANCE_CACHE_AGE_SECONDS,
        )
        self._stale_max_age_seconds = min(
            settings.data_api_stale_max_age_seconds,
            MAX_COMPLIANCE_CACHE_AGE_SECONDS,
        )
        self._max_retries = settings.data_api_max_retries
        self._timeout_seconds = settings.data_api_request_timeout_seconds

        self.quota_manager = quota_manager or QuotaManager(
            config=QuotaManagerConfig.from_settings(settings),
            redis_client=redis_client,
            clock=self._clock,
            key_configured=bool(self._api_key),
        )
        self.quota_manager.set_key_configured(bool(self._api_key))

        # In-memory cache mirror + singleflight map
        self._memory_cache: dict[str, dict[str, Any]] = {}
        self._inflight: dict[str, asyncio.Future[Any]] = {}
        self._inflight_lock = asyncio.Lock()

    def _now(self) -> datetime:
        now = self._clock()
        return now if now.tzinfo is not None else now.replace(tzinfo=timezone.utc)

    def _now_iso(self) -> str:
        return self._now().replace(microsecond=0).isoformat().replace("+00:00", "Z")

    def has_api_key(self) -> bool:
        return bool(self._api_key)

    async def rotate_api_key(self, new_api_key: str | None) -> None:
        """Rotates the server-side API key at runtime and re-arms key/forbidden breakers."""
        cleaned = (new_api_key or "").strip() or None
        self._api_key = cleaned
        await self.quota_manager.on_key_rotated(key_configured=bool(cleaned))

    def set_redis_client(self, redis_client: Any | None) -> None:
        self._redis = redis_client
        self.quota_manager.set_redis_client(redis_client)

    async def diagnostics_snapshot(self) -> DataApiDiagnosticsSnapshot:
        return await self.quota_manager.snapshot()

    async def close(self) -> None:
        if self._http_client is not None and not self._external_http_client:
            await self._http_client.aclose()
            self._http_client = None

    def _get_http_client(self) -> httpx.AsyncClient:
        if self._http_client is None:
            self._http_client = httpx.AsyncClient(
                timeout=httpx.Timeout(
                    connect=min(5.0, self._timeout_seconds),
                    read=self._timeout_seconds,
                    write=5.0,
                    pool=5.0,
                ),
                follow_redirects=False,
                headers={"Accept": "application/json"},
            )
        return self._http_client

    # --- Caching (fresh + stale-but-valid <= 30 days) ---

    async def _cache_read(self, cache_key: str) -> tuple[dict[str, Any] | None, bool]:
        """Returns `(envelope, is_fresh)`. Enforces 30-day hard compliance ceiling."""
        envelope: dict[str, Any] | None = None
        if self._redis is not None:
            try:
                raw = await self._redis.get(cache_key)
                if raw:
                    parsed = json.loads(raw)
                    if isinstance(parsed, dict):
                        envelope = parsed
            except Exception as exc:
                logger.debug("Redis metadata cache read skipped: %s", redact_sensitive_text(str(exc)))
        if envelope is None:
            envelope = self._memory_cache.get(cache_key)
        if envelope is None:
            return None, False

        fetched_epoch = float(envelope.get("fetched_epoch") or 0.0)
        age_seconds = max(0.0, self._now().timestamp() - fetched_epoch)
        if age_seconds > MAX_COMPLIANCE_CACHE_AGE_SECONDS or age_seconds > self._stale_max_age_seconds:
            self._memory_cache.pop(cache_key, None)
            self.quota_manager.remove_cache_timestamp(cache_key)
            return None, False

        return envelope, (age_seconds <= self._cache_ttl_seconds)

    async def _cache_write(self, cache_key: str, payload: dict[str, Any]) -> str:
        now = self._now()
        fetched_at = now.replace(microsecond=0).isoformat().replace("+00:00", "Z")
        fetched_epoch = now.timestamp()
        envelope = {
            "fetched_at": fetched_at,
            "fetched_epoch": fetched_epoch,
            "payload": payload,
        }
        self._memory_cache[cache_key] = envelope
        self.quota_manager.record_cache_timestamp(cache_key, fetched_epoch)
        if self._redis is not None:
            try:
                await self._redis.set(
                    cache_key,
                    json.dumps(envelope),
                    ex=self._stale_max_age_seconds,
                )
            except Exception as exc:
                logger.debug("Redis metadata cache write skipped: %s", redact_sensitive_text(str(exc)))
        return fetched_at

    # --- Singleflight Deduplication ---

    async def _singleflight(
        self,
        key: str,
        coro_factory: Callable[[], Awaitable[Any]],
    ) -> Any:
        async with self._inflight_lock:
            existing = self._inflight.get(key)
            if existing is not None:
                fut = existing
                owner = False
            else:
                loop = asyncio.get_running_loop()
                fut = loop.create_future()
                self._inflight[key] = fut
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
            async with self._inflight_lock:
                self._inflight.pop(key, None)

    # --- Low-level HTTP Execution with Quota + Bounded Backoff ---

    async def _request_json(
        self,
        endpoint: str,
        method_name: str,
        params: dict[str, Any],
        feature: FeatureBudget,
    ) -> dict[str, Any]:
        decision = await self.quota_manager.try_consume(
            method=method_name,
            feature=feature,
            pages=1,
        )
        if not decision.allowed:
            reason = decision.reason or "quota_blocked"
            if reason == "api_key_unconfigured" or reason == CircuitBreakerState.OPEN_KEY_INVALID.value:
                raise KeyInvalidError(f"YouTube Data API unavailable ({reason}).")
            if reason == CircuitBreakerState.OPEN_FORBIDDEN.value:
                raise ForbiddenError(f"YouTube Data API unavailable ({reason}).")
            raise QuotaExceededError(
                f"YouTube Data API call '{method_name}' blocked ({reason}; "
                f"{decision.used_after}/{decision.limit} in {decision.bucket.value} bucket)."
            )

        if not self._api_key:
            raise KeyInvalidError("YouTube Data API key is not configured on the server.")

        url = f"{self._base_url}/{endpoint.lstrip('/')}"
        clean_params = {k: str(v) for k, v in params.items() if v is not None}
        # Pass API key via header so it never appears in request URLs or access logs
        headers = {"X-Goog-Api-Key": self._api_key, "Accept": "application/json"}
        client = self._get_http_client()

        last_exc: DataApiError | None = None
        for attempt in range(self._max_retries + 1):
            try:
                response = await client.get(url, params=clean_params, headers=headers)
            except (httpx.TimeoutException, httpx.NetworkError) as exc:
                last_exc = UpstreamError(f"Network error calling {method_name}: {type(exc).__name__}")
                if attempt < self._max_retries:
                    await self._sleep(0.25 * (2**attempt))
                    continue
                await self.quota_manager.record_upstream_error(last_exc.code, str(last_exc))
                raise last_exc from exc

            if 200 <= response.status_code < 300:
                try:
                    data = response.json()
                except ValueError as exc:
                    err = UpstreamError(f"Malformed JSON returned by {method_name}", status_code=response.status_code)
                    await self.quota_manager.record_upstream_error(err.code, str(err))
                    raise err from exc
                if not isinstance(data, dict):
                    err = UpstreamError(f"Unexpected non-object JSON returned by {method_name}", status_code=response.status_code)
                    await self.quota_manager.record_upstream_error(err.code, str(err))
                    raise err
                return data

            try:
                err_payload = response.json()
            except ValueError:
                err_payload = {"error": {"message": f"HTTP {response.status_code}"}}

            typed_err = classify_google_api_error(response.status_code, err_payload)
            last_exc = typed_err

            if isinstance(typed_err, QuotaExceededError):
                await self.quota_manager.record_upstream_error(
                    typed_err.code,
                    str(typed_err),
                    trip_state=CircuitBreakerState.OPEN_QUOTA_EXCEEDED,
                )
                raise typed_err
            if isinstance(typed_err, KeyInvalidError):
                await self.quota_manager.record_upstream_error(
                    typed_err.code,
                    str(typed_err),
                    trip_state=CircuitBreakerState.OPEN_KEY_INVALID,
                )
                raise typed_err
            if isinstance(typed_err, ForbiddenError):
                await self.quota_manager.record_upstream_error(
                    typed_err.code,
                    str(typed_err),
                    trip_state=CircuitBreakerState.OPEN_FORBIDDEN,
                )
                raise typed_err
            if isinstance(typed_err, NotFoundError):
                raise typed_err

            # Retry ONLY on 5xx (UpstreamError) and rateLimitExceeded (RateLimitedError)
            if typed_err.retryable and attempt < self._max_retries:
                backoff_seconds = 0.25 * (2**attempt)
                await self._sleep(backoff_seconds)
                continue

            await self.quota_manager.record_upstream_error(typed_err.code, str(typed_err))
            raise typed_err

        assert last_exc is not None
        raise last_exc

    # --- Typed Record Parsers ---

    def _parse_video_item(self, item: dict[str, Any], fetched_at: str) -> VideoMetadataRecord | None:
        video_id = str(item.get("id") or "").strip()
        if not video_id:
            return None
        snippet = item.get("snippet") if isinstance(item.get("snippet"), dict) else {}
        content_details = item.get("contentDetails") if isinstance(item.get("contentDetails"), dict) else {}
        status = item.get("status") if isinstance(item.get("status"), dict) else {}
        topic_details = item.get("topicDetails") if isinstance(item.get("topicDetails"), dict) else {}

        duration_iso = content_details.get("duration")
        duration_seconds, is_live_zero = parse_iso8601_duration_seconds(
            duration_iso if isinstance(duration_iso, str) else None
        )
        live_broadcast = str(snippet.get("liveBroadcastContent") or "none").strip().lower()
        topics_raw = topic_details.get("topicCategories")
        topics = tuple(str(t) for t in topics_raw if isinstance(t, str)) if isinstance(topics_raw, list) else ()

        prov = build_uniform_provenance(
            (
                "title",
                "channel_id",
                "channel_title",
                "published_at",
                "category_id",
                "live_broadcast_content",
                "duration_seconds",
                "region_restriction",
                "privacy_status",
                "upload_status",
                "topic_categories",
                "thumbnails",
            ),
            MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at,
        )
        return VideoMetadataRecord(
            video_id=video_id,
            title=str(snippet.get("title") or ""),
            channel_id=str(snippet["channelId"]) if snippet.get("channelId") else None,
            channel_title=str(snippet["channelTitle"]) if snippet.get("channelTitle") else None,
            published_at=str(snippet["publishedAt"]) if snippet.get("publishedAt") else None,
            category_id=str(snippet["categoryId"]) if snippet.get("categoryId") else None,
            live_broadcast_content=live_broadcast,
            duration_iso8601=str(duration_iso) if isinstance(duration_iso, str) else None,
            duration_seconds=duration_seconds,
            is_live_or_zero_duration=is_live_zero or live_broadcast in {"live", "upcoming"},
            region_restriction=_parse_region_restriction(content_details.get("regionRestriction")),
            privacy_status=str(status["privacyStatus"]) if status.get("privacyStatus") else None,
            upload_status=str(status["uploadStatus"]) if status.get("uploadStatus") else None,
            embeddable=bool(status["embeddable"]) if isinstance(status.get("embeddable"), bool) else None,
            topic_categories=topics,
            thumbnails=_parse_thumbnails(snippet.get("thumbnails")),
            source=MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at=fetched_at,
            field_provenance=prov,
        )

    def _parse_playlist_item_resource(
        self,
        playlist_id: str,
        item: dict[str, Any],
        fetched_at: str,
    ) -> PlaylistItemRecord | None:
        snippet = item.get("snippet") if isinstance(item.get("snippet"), dict) else {}
        content_details = item.get("contentDetails") if isinstance(item.get("contentDetails"), dict) else {}
        status = item.get("status") if isinstance(item.get("status"), dict) else {}
        resource_id = snippet.get("resourceId") if isinstance(snippet.get("resourceId"), dict) else {}
        video_id = str(content_details.get("videoId") or resource_id.get("videoId") or "").strip()
        if not video_id:
            return None

        prov = build_uniform_provenance(
            ("title", "channel_id", "channel_title", "published_at", "privacy_status", "thumbnails"),
            MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at,
        )
        return PlaylistItemRecord(
            playlist_id=playlist_id,
            video_id=video_id,
            position=int(snippet.get("position") or 0),
            title=str(snippet.get("title") or ""),
            channel_id=str(snippet["videoOwnerChannelId"]) if snippet.get("videoOwnerChannelId") else None,
            channel_title=str(snippet["videoOwnerChannelTitle"]) if snippet.get("videoOwnerChannelTitle") else None,
            published_at=str(content_details.get("videoPublishedAt") or snippet.get("publishedAt") or "") or None,
            privacy_status=str(status["privacyStatus"]) if status.get("privacyStatus") else None,
            thumbnails=_parse_thumbnails(snippet.get("thumbnails")),
            source=MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at=fetched_at,
            field_provenance=prov,
        )

    def _parse_playlist_resource(self, item: dict[str, Any], fetched_at: str) -> PlaylistMetadataRecord | None:
        playlist_id = str(item.get("id") or "").strip()
        if not playlist_id:
            return None
        snippet = item.get("snippet") if isinstance(item.get("snippet"), dict) else {}
        content_details = item.get("contentDetails") if isinstance(item.get("contentDetails"), dict) else {}
        status = item.get("status") if isinstance(item.get("status"), dict) else {}

        prov = build_uniform_provenance(
            ("title", "description", "channel_id", "channel_title", "item_count", "privacy_status", "podcast_status", "thumbnails"),
            MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at,
        )
        return PlaylistMetadataRecord(
            playlist_id=playlist_id,
            title=str(snippet.get("title") or ""),
            description=str(snippet["description"]) if snippet.get("description") is not None else None,
            channel_id=str(snippet["channelId"]) if snippet.get("channelId") else None,
            channel_title=str(snippet["channelTitle"]) if snippet.get("channelTitle") else None,
            item_count=int(content_details["itemCount"]) if isinstance(content_details.get("itemCount"), int) else None,
            privacy_status=str(status["privacyStatus"]) if status.get("privacyStatus") else None,
            podcast_status=str(status["podcastStatus"]) if status.get("podcastStatus") else None,
            thumbnails=_parse_thumbnails(snippet.get("thumbnails")),
            source=MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at=fetched_at,
            field_provenance=prov,
        )

    def _parse_channel_resource(self, item: dict[str, Any], fetched_at: str) -> ChannelMetadataRecord | None:
        channel_id = str(item.get("id") or "").strip()
        if not channel_id:
            return None
        snippet = item.get("snippet") if isinstance(item.get("snippet"), dict) else {}
        content_details = item.get("contentDetails") if isinstance(item.get("contentDetails"), dict) else {}
        related_playlists = (
            content_details.get("relatedPlaylists")
            if isinstance(content_details.get("relatedPlaylists"), dict)
            else {}
        )
        topic_details = item.get("topicDetails") if isinstance(item.get("topicDetails"), dict) else {}
        topics_raw = topic_details.get("topicCategories")
        topics = tuple(str(t) for t in topics_raw if isinstance(t, str)) if isinstance(topics_raw, list) else ()

        prov = build_uniform_provenance(
            ("title", "description", "custom_url", "uploads_playlist_id", "topic_categories", "thumbnails"),
            MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at,
        )
        return ChannelMetadataRecord(
            channel_id=channel_id,
            title=str(snippet.get("title") or ""),
            description=str(snippet["description"]) if snippet.get("description") is not None else None,
            custom_url=str(snippet["customUrl"]) if snippet.get("customUrl") else None,
            uploads_playlist_id=str(related_playlists["uploads"]) if related_playlists.get("uploads") else None,
            topic_categories=topics,
            thumbnails=_parse_thumbnails(snippet.get("thumbnails")),
            source=MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at=fetched_at,
            field_provenance=prov,
        )

    # --- Public Verified Endpoint Methods ---

    async def list_videos(
        self,
        video_ids: Sequence[str],
        feature: FeatureBudget = FeatureBudget.ENRICHMENT,
    ) -> dict[str, VideoMetadataRecord]:
        """Batched `videos.list` (<= 50 IDs/call) with per-ID caching, singleflight, and stale fallback."""
        chunks = chunk_youtube_ids(video_ids, MAX_IDS_PER_REQUEST)
        if not chunks:
            return {}

        all_ids = [vid for chunk in chunks for vid in chunk]
        results: dict[str, VideoMetadataRecord] = {}
        stale_candidates: dict[str, VideoMetadataRecord] = {}
        missing_ids: list[str] = []

        for vid in all_ids:
            env, is_fresh = await self._cache_read(f"cadence:ytapi:video:{vid}")
            if env is not None:
                parsed = self._parse_video_item(env["payload"], env["fetched_at"])
                if parsed is not None:
                    if is_fresh:
                        results[vid] = parsed
                        continue
                    stale_candidates[vid] = parsed
            missing_ids.append(vid)

        if not missing_ids:
            return results

        for batch in chunk_youtube_ids(missing_ids, MAX_IDS_PER_REQUEST):
            sf_key = f"videos.list:{','.join(sorted(batch))}"

            async def _fetch_batch(batch_ids: list[str] = batch) -> dict[str, VideoMetadataRecord]:
                raw = await self._request_json(
                    endpoint="videos",
                    method_name="videos.list",
                    params={
                        "part": "snippet,contentDetails,status,topicDetails",
                        "id": ",".join(batch_ids),
                    },
                    feature=feature,
                )
                fetched_map: dict[str, VideoMetadataRecord] = {}
                for item in raw.get("items", []):
                    if not isinstance(item, dict):
                        continue
                    vid = str(item.get("id") or "").strip()
                    if not vid:
                        continue
                    fetched_at = await self._cache_write(f"cadence:ytapi:video:{vid}", item)
                    record = self._parse_video_item(item, fetched_at)
                    if record is not None:
                        fetched_map[vid] = record
                return fetched_map

            try:
                batch_records = await self._singleflight(sf_key, _fetch_batch)
                results.update(batch_records)
            except (QuotaExceededError, KeyInvalidError, ForbiddenError, RateLimitedError, UpstreamError):
                # Serve stale-but-valid cache (<= 30 days) when breaker trips or upstream degrades
                served_any_stale = False
                for vid in batch:
                    if vid in stale_candidates:
                        results[vid] = stale_candidates[vid]
                        served_any_stale = True
                if not served_any_stale and not results:
                    raise

        return results

    async def list_video_categories(
        self,
        region_code: str,
        feature: FeatureBudget = FeatureBudget.GENERAL_METADATA,
    ) -> list[VideoCategoryRecord]:
        region = validate_region_code(region_code)
        cache_key = f"cadence:ytapi:categories:{region}"
        env, is_fresh = await self._cache_read(cache_key)
        if env is not None and is_fresh:
            return self._decode_categories_payload(env["payload"], region, env["fetched_at"])

        async def _fetch() -> list[VideoCategoryRecord]:
            raw = await self._request_json(
                endpoint="videoCategories",
                method_name="videoCategories.list",
                params={"part": "snippet", "regionCode": region},
                feature=feature,
            )
            fetched_at = await self._cache_write(cache_key, raw)
            return self._decode_categories_payload(raw, region, fetched_at)

        try:
            return await self._singleflight(cache_key, _fetch)
        except DataApiError:
            if env is not None:
                return self._decode_categories_payload(env["payload"], region, env["fetched_at"])
            raise

    def _decode_categories_payload(
        self,
        raw: dict[str, Any],
        region: str,
        fetched_at: str,
    ) -> list[VideoCategoryRecord]:
        items: list[VideoCategoryRecord] = []
        prov = build_uniform_provenance(("title", "assignable"), MetadataSource.YOUTUBE_DATA_API_V3, fetched_at)
        for row in raw.get("items", []):
            if not isinstance(row, dict):
                continue
            cid = str(row.get("id") or "").strip()
            snippet = row.get("snippet") if isinstance(row.get("snippet"), dict) else {}
            if not cid:
                continue
            items.append(
                VideoCategoryRecord(
                    category_id=cid,
                    title=str(snippet.get("title") or ""),
                    assignable=bool(snippet.get("assignable", False)),
                    region_code=region,
                    source=MetadataSource.YOUTUBE_DATA_API_V3,
                    fetched_at=fetched_at,
                    field_provenance=prov,
                )
            )
        return items

    async def list_popular_music_chart(
        self,
        region_code: str,
        video_category_id: str = "10",
        max_results: int = MAX_PAGE_RESULTS,
        page_token: str | None = None,
        feature: FeatureBudget = FeatureBudget.CHARTS,
    ) -> PageResult[VideoMetadataRecord]:
        region = validate_region_code(region_code)
        clamped = max(1, min(MAX_PAGE_RESULTS, max_results))
        cache_key = f"cadence:ytapi:chart:{region}:{video_category_id}:{clamped}:{page_token or ''}"
        env, is_fresh = await self._cache_read(cache_key)
        if env is not None and is_fresh:
            return self._decode_video_page(env["payload"], env["fetched_at"], from_stale_cache=False)

        async def _fetch() -> PageResult[VideoMetadataRecord]:
            params: dict[str, Any] = {
                "part": "snippet,contentDetails,status,topicDetails",
                "chart": "mostPopular",
                "videoCategoryId": video_category_id,
                "regionCode": region,
                "maxResults": clamped,
            }
            if page_token:
                params["pageToken"] = page_token
            raw = await self._request_json(
                endpoint="videos",
                method_name="videos.list",
                params=params,
                feature=feature,
            )
            fetched_at = await self._cache_write(cache_key, raw)
            # Also populate per-video cache entries so subsequent lookups hit cache with 0 quota
            for item in raw.get("items", []):
                if isinstance(item, dict) and item.get("id"):
                    await self._cache_write(f"cadence:ytapi:video:{item['id']}", item)
            return self._decode_video_page(raw, fetched_at, from_stale_cache=False)

        try:
            return await self._singleflight(cache_key, _fetch)
        except DataApiError:
            if env is not None:
                return self._decode_video_page(env["payload"], env["fetched_at"], from_stale_cache=True)
            raise

    def _decode_video_page(
        self,
        raw: dict[str, Any],
        fetched_at: str,
        *,
        from_stale_cache: bool,
    ) -> PageResult[VideoMetadataRecord]:
        records = tuple(
            rec
            for item in raw.get("items", [])
            if isinstance(item, dict)
            for rec in (self._parse_video_item(item, fetched_at),)
            if rec is not None
        )
        page_info = raw.get("pageInfo") if isinstance(raw.get("pageInfo"), dict) else {}
        total = page_info.get("totalResults")
        return PageResult(
            items=records,
            next_page_token=str(raw["nextPageToken"]) if raw.get("nextPageToken") else None,
            prev_page_token=str(raw["prevPageToken"]) if raw.get("prevPageToken") else None,
            total_results=int(total) if isinstance(total, int) else None,
            source=MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at=fetched_at,
            from_stale_cache=from_stale_cache,
        )

    async def list_playlists(
        self,
        playlist_ids: Sequence[str],
        feature: FeatureBudget = FeatureBudget.GENERAL_METADATA,
    ) -> dict[str, PlaylistMetadataRecord]:
        chunks = chunk_youtube_ids(playlist_ids, MAX_IDS_PER_REQUEST)
        if not chunks:
            return {}
        all_ids = [pid for chunk in chunks for pid in chunk]
        results: dict[str, PlaylistMetadataRecord] = {}
        stale_candidates: dict[str, PlaylistMetadataRecord] = {}
        missing_ids: list[str] = []

        for pid in all_ids:
            env, is_fresh = await self._cache_read(f"cadence:ytapi:playlist:{pid}")
            if env is not None:
                parsed = self._parse_playlist_resource(env["payload"], env["fetched_at"])
                if parsed is not None:
                    if is_fresh:
                        results[pid] = parsed
                        continue
                    stale_candidates[pid] = parsed
            missing_ids.append(pid)

        for batch in chunk_youtube_ids(missing_ids, MAX_IDS_PER_REQUEST):
            sf_key = f"playlists.list:{','.join(sorted(batch))}"

            async def _fetch_batch(batch_ids: list[str] = batch) -> dict[str, PlaylistMetadataRecord]:
                raw = await self._request_json(
                    endpoint="playlists",
                    method_name="playlists.list",
                    params={
                        "part": "snippet,contentDetails,status",
                        "id": ",".join(batch_ids),
                    },
                    feature=feature,
                )
                fetched_map: dict[str, PlaylistMetadataRecord] = {}
                for item in raw.get("items", []):
                    if not isinstance(item, dict):
                        continue
                    pid = str(item.get("id") or "").strip()
                    if not pid:
                        continue
                    fetched_at = await self._cache_write(f"cadence:ytapi:playlist:{pid}", item)
                    record = self._parse_playlist_resource(item, fetched_at)
                    if record is not None:
                        fetched_map[pid] = record
                return fetched_map

            try:
                results.update(await self._singleflight(sf_key, _fetch_batch))
            except DataApiError:
                served_stale = False
                for pid in batch:
                    if pid in stale_candidates:
                        results[pid] = stale_candidates[pid]
                        served_stale = True
                if not served_stale and not results:
                    raise
        return results

    async def list_playlist_items(
        self,
        playlist_id: str,
        max_results: int = MAX_PAGE_RESULTS,
        page_token: str | None = None,
        feature: FeatureBudget = FeatureBudget.GENERAL_METADATA,
    ) -> PageResult[PlaylistItemRecord]:
        pid = validate_youtube_id(playlist_id, label="playlist_id")
        clamped = max(1, min(MAX_PAGE_RESULTS, max_results))
        cache_key = f"cadence:ytapi:playlistItems:{pid}:{clamped}:{page_token or ''}"
        env, is_fresh = await self._cache_read(cache_key)
        if env is not None and is_fresh:
            return self._decode_playlist_items_page(pid, env["payload"], env["fetched_at"], from_stale_cache=False)

        async def _fetch() -> PageResult[PlaylistItemRecord]:
            params: dict[str, Any] = {
                "part": "snippet,contentDetails,status",
                "playlistId": pid,
                "maxResults": clamped,
            }
            if page_token:
                params["pageToken"] = page_token
            raw = await self._request_json(
                endpoint="playlistItems",
                method_name="playlistItems.list",
                params=params,
                feature=feature,
            )
            fetched_at = await self._cache_write(cache_key, raw)
            return self._decode_playlist_items_page(pid, raw, fetched_at, from_stale_cache=False)

        try:
            return await self._singleflight(cache_key, _fetch)
        except DataApiError:
            if env is not None:
                return self._decode_playlist_items_page(pid, env["payload"], env["fetched_at"], from_stale_cache=True)
            raise

    def _decode_playlist_items_page(
        self,
        playlist_id: str,
        raw: dict[str, Any],
        fetched_at: str,
        *,
        from_stale_cache: bool,
    ) -> PageResult[PlaylistItemRecord]:
        items = tuple(
            rec
            for row in raw.get("items", [])
            if isinstance(row, dict)
            for rec in (self._parse_playlist_item_resource(playlist_id, row, fetched_at),)
            if rec is not None
        )
        page_info = raw.get("pageInfo") if isinstance(raw.get("pageInfo"), dict) else {}
        total = page_info.get("totalResults")
        return PageResult(
            items=items,
            next_page_token=str(raw["nextPageToken"]) if raw.get("nextPageToken") else None,
            prev_page_token=str(raw["prevPageToken"]) if raw.get("prevPageToken") else None,
            total_results=int(total) if isinstance(total, int) else None,
            source=MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at=fetched_at,
            from_stale_cache=from_stale_cache,
        )

    async def list_channels(
        self,
        channel_ids: Sequence[str],
        feature: FeatureBudget = FeatureBudget.GENERAL_METADATA,
    ) -> dict[str, ChannelMetadataRecord]:
        chunks = chunk_youtube_ids(channel_ids, MAX_IDS_PER_REQUEST)
        if not chunks:
            return {}
        all_ids = [cid for chunk in chunks for cid in chunk]
        results: dict[str, ChannelMetadataRecord] = {}
        stale_candidates: dict[str, ChannelMetadataRecord] = {}
        missing_ids: list[str] = []

        for cid in all_ids:
            env, is_fresh = await self._cache_read(f"cadence:ytapi:channel:{cid}")
            if env is not None:
                parsed = self._parse_channel_resource(env["payload"], env["fetched_at"])
                if parsed is not None:
                    if is_fresh:
                        results[cid] = parsed
                        continue
                    stale_candidates[cid] = parsed
            missing_ids.append(cid)

        for batch in chunk_youtube_ids(missing_ids, MAX_IDS_PER_REQUEST):
            sf_key = f"channels.list:{','.join(sorted(batch))}"

            async def _fetch_batch(batch_ids: list[str] = batch) -> dict[str, ChannelMetadataRecord]:
                raw = await self._request_json(
                    endpoint="channels",
                    method_name="channels.list",
                    params={
                        "part": "snippet,contentDetails,topicDetails",
                        "id": ",".join(batch_ids),
                    },
                    feature=feature,
                )
                fetched_map: dict[str, ChannelMetadataRecord] = {}
                for item in raw.get("items", []):
                    if not isinstance(item, dict):
                        continue
                    cid = str(item.get("id") or "").strip()
                    if not cid:
                        continue
                    fetched_at = await self._cache_write(f"cadence:ytapi:channel:{cid}", item)
                    record = self._parse_channel_resource(item, fetched_at)
                    if record is not None:
                        fetched_map[cid] = record
                return fetched_map

            try:
                results.update(await self._singleflight(sf_key, _fetch_batch))
            except DataApiError:
                served_stale = False
                for cid in batch:
                    if cid in stale_candidates:
                        results[cid] = stale_candidates[cid]
                        served_stale = True
                if not served_stale and not results:
                    raise
        return results

    async def search(
        self,
        query: str,
        *,
        search_type: str = "video",
        video_category_id: str | None = None,
        region_code: str | None = None,
        max_results: int = 25,
        page_token: str | None = None,
        feature: FeatureBudget = FeatureBudget.USER_SEARCH,
    ) -> PageResult[SearchMetadataItem]:
        """Scarce `search.list` endpoint. Never called for typeahead or per-keystroke."""
        cleaned = query.strip()
        if len(cleaned) < 2:
            raise ValueError("search.list requires an explicit query of at least 2 characters (never typeahead).")
        if search_type not in {"video", "playlist", "channel"}:
            raise ValueError("search_type must be 'video', 'playlist', or 'channel'.")
        clamped = max(1, min(MAX_PAGE_RESULTS, max_results))
        region = validate_region_code(region_code) if region_code else None
        cache_key = (
            f"cadence:ytapi:search:{search_type}:{video_category_id or ''}:{region or ''}:"
            f"{clamped}:{page_token or ''}:{cleaned.lower()}"
        )
        env, is_fresh = await self._cache_read(cache_key)
        if env is not None and is_fresh:
            return self._decode_search_page(env["payload"], env["fetched_at"], from_stale_cache=False)

        async def _fetch() -> PageResult[SearchMetadataItem]:
            params: dict[str, Any] = {
                "part": "snippet",
                "q": cleaned,
                "type": search_type,
                "maxResults": clamped,
            }
            if video_category_id and search_type == "video":
                params["videoCategoryId"] = video_category_id
            if region:
                params["regionCode"] = region
            if page_token:
                params["pageToken"] = page_token
            raw = await self._request_json(
                endpoint="search",
                method_name="search.list",
                params=params,
                feature=feature,
            )
            fetched_at = await self._cache_write(cache_key, raw)
            return self._decode_search_page(raw, fetched_at, from_stale_cache=False)

        try:
            return await self._singleflight(cache_key, _fetch)
        except DataApiError:
            if env is not None:
                return self._decode_search_page(env["payload"], env["fetched_at"], from_stale_cache=True)
            raise

    def _decode_search_page(
        self,
        raw: dict[str, Any],
        fetched_at: str,
        *,
        from_stale_cache: bool,
    ) -> PageResult[SearchMetadataItem]:
        parsed: list[SearchMetadataItem] = []
        prov = build_uniform_provenance(
            ("title", "channel_id", "channel_title", "published_at", "live_broadcast_content", "thumbnails"),
            MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at,
        )
        for row in raw.get("items", []):
            if not isinstance(row, dict):
                continue
            id_obj = row.get("id") if isinstance(row.get("id"), dict) else {}
            snippet = row.get("snippet") if isinstance(row.get("snippet"), dict) else {}
            if id_obj.get("videoId"):
                kind, item_id = "video", str(id_obj["videoId"])
            elif id_obj.get("playlistId"):
                kind, item_id = "playlist", str(id_obj["playlistId"])
            elif id_obj.get("channelId"):
                kind, item_id = "channel", str(id_obj["channelId"])
            else:
                continue
            parsed.append(
                SearchMetadataItem(
                    kind=kind,
                    item_id=item_id,
                    title=str(snippet.get("title") or ""),
                    channel_id=str(snippet["channelId"]) if snippet.get("channelId") else None,
                    channel_title=str(snippet["channelTitle"]) if snippet.get("channelTitle") else None,
                    published_at=str(snippet["publishedAt"]) if snippet.get("publishedAt") else None,
                    live_broadcast_content=str(snippet.get("liveBroadcastContent") or "none").strip().lower(),
                    thumbnails=_parse_thumbnails(snippet.get("thumbnails")),
                    source=MetadataSource.YOUTUBE_DATA_API_V3,
                    fetched_at=fetched_at,
                    field_provenance=prov,
                )
            )
        page_info = raw.get("pageInfo") if isinstance(raw.get("pageInfo"), dict) else {}
        total = page_info.get("totalResults")
        return PageResult(
            items=tuple(parsed),
            next_page_token=str(raw["nextPageToken"]) if raw.get("nextPageToken") else None,
            prev_page_token=str(raw["prevPageToken"]) if raw.get("prevPageToken") else None,
            total_results=int(total) if isinstance(total, int) else None,
            source=MetadataSource.YOUTUBE_DATA_API_V3,
            fetched_at=fetched_at,
            from_stale_cache=from_stale_cache,
        )


# --- MetadataProvider Implementations ---


class DataApiProvider:
    """Official YouTube Data API v3 implementation of `MetadataProvider`."""

    source = MetadataSource.YOUTUBE_DATA_API_V3

    def __init__(self, client: YouTubeDataApiClient) -> None:
        self.client = client

    def is_available(self) -> bool:
        return self.client.quota_manager.is_effective_enabled()

    async def get_videos(self, video_ids: Sequence[str]) -> dict[str, VideoMetadataRecord]:
        return await self.client.list_videos(video_ids)

    async def get_music_chart(
        self,
        region_code: str,
        max_results: int = MAX_PAGE_RESULTS,
        page_token: str | None = None,
    ) -> PageResult[VideoMetadataRecord]:
        return await self.client.list_popular_music_chart(
            region_code=region_code,
            video_category_id="10",
            max_results=max_results,
            page_token=page_token,
        )

    async def get_playlists(self, playlist_ids: Sequence[str]) -> dict[str, PlaylistMetadataRecord]:
        return await self.client.list_playlists(playlist_ids)

    async def get_playlist_items(
        self,
        playlist_id: str,
        max_results: int = MAX_PAGE_RESULTS,
        page_token: str | None = None,
    ) -> PageResult[PlaylistItemRecord]:
        return await self.client.list_playlist_items(
            playlist_id=playlist_id,
            max_results=max_results,
            page_token=page_token,
        )

    async def get_channels(self, channel_ids: Sequence[str]) -> dict[str, ChannelMetadataRecord]:
        return await self.client.list_channels(channel_ids)


class InnerTubeMetadataProvider:
    """Fallback metadata-only `MetadataProvider` adapter for when Data API is disabled or tripped.

    Never resolves audio streams; delegates strictly to metadata lookup hooks.
    """

    source = MetadataSource.INNERTUBE

    def __init__(self, fallback_videos: dict[str, VideoMetadataRecord] | None = None) -> None:
        self._fallback_videos = fallback_videos or {}

    def is_available(self) -> bool:
        return True

    async def get_videos(self, video_ids: Sequence[str]) -> dict[str, VideoMetadataRecord]:
        return {vid: self._fallback_videos[vid] for vid in video_ids if vid in self._fallback_videos}

    async def get_music_chart(
        self,
        region_code: str,
        max_results: int = MAX_PAGE_RESULTS,
        page_token: str | None = None,
    ) -> PageResult[VideoMetadataRecord]:
        return PageResult(
            items=(),
            next_page_token=None,
            prev_page_token=None,
            total_results=0,
            source=MetadataSource.INNERTUBE,
            fetched_at=utc_now_iso(),
        )

    async def get_playlists(self, playlist_ids: Sequence[str]) -> dict[str, PlaylistMetadataRecord]:
        return {}

    async def get_playlist_items(
        self,
        playlist_id: str,
        max_results: int = MAX_PAGE_RESULTS,
        page_token: str | None = None,
    ) -> PageResult[PlaylistItemRecord]:
        return PageResult(
            items=(),
            next_page_token=None,
            prev_page_token=None,
            total_results=0,
            source=MetadataSource.INNERTUBE,
            fetched_at=utc_now_iso(),
        )

    async def get_channels(self, channel_ids: Sequence[str]) -> dict[str, ChannelMetadataRecord]:
        return {}
