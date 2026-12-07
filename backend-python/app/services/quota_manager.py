"""Config-driven QuotaManager and circuit breaker for YouTube Data API v3.

Key design guarantees:
- Separate daily buckets for `search` (default 100/day) and `general` (default 10,000 units/day).
- Daily reset strictly at midnight Pacific Time (`America/Los_Angeles`, DST-aware).
- Per-feature reservations:
  - Explicit user-triggered searches retain `search_user_reserve_ratio` (default 80%) of search bucket.
  - Podcast new-episode polling job retains `podcast_job_reserve_ratio` (default 15%) of general bucket.
- Pagination charges full method cost on every page.
- Automatic circuit breaker disable on `QuotaExceeded`, `KeyInvalid`, or `Forbidden`,
  exposing live telemetry for `/v1/health` and the Android Diagnostics screen.
- Uses Redis when configured, falling back to an async-safe in-memory ledger without crashing.
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from enum import Enum
import logging
import math
from typing import Any, Callable
from zoneinfo import ZoneInfo

from app.config import Settings
from app.services.url_security import redact_sensitive_text

logger = logging.getLogger(__name__)

PACIFIC_TZ = ZoneInfo("America/Los_Angeles")


class QuotaBucket(str, Enum):
    GENERAL = "general"
    SEARCH = "search"


class FeatureBudget(str, Enum):
    USER_SEARCH = "user_search"
    BACKGROUND_SEARCH = "background_search"
    PODCAST_POLL = "podcast_poll"
    GENERAL_METADATA = "general_metadata"
    CHARTS = "charts"
    ENRICHMENT = "enrichment"


class CircuitBreakerState(str, Enum):
    CLOSED = "closed"
    OPEN_QUOTA_EXCEEDED = "open_quota_exceeded"
    OPEN_KEY_INVALID = "open_key_invalid"
    OPEN_FORBIDDEN = "open_forbidden"


# Verified official YouTube Data API v3 base method costs (general pool = 1 unit/call;
# search.list uses the dedicated search bucket configured via QuotaManagerConfig).
METHOD_BUCKET_AND_COST: dict[str, tuple[QuotaBucket, int]] = {
    "videos.list": (QuotaBucket.GENERAL, 1),
    "videoCategories.list": (QuotaBucket.GENERAL, 1),
    "playlists.list": (QuotaBucket.GENERAL, 1),
    "playlistItems.list": (QuotaBucket.GENERAL, 1),
    "channels.list": (QuotaBucket.GENERAL, 1),
    "search.list": (QuotaBucket.SEARCH, 1),
}


@dataclass(frozen=True)
class QuotaManagerConfig:
    enabled: bool = True
    search_daily_budget: int = 100
    search_user_reserve_ratio: float = 0.80
    search_unit_cost: int = 1
    general_daily_budget: int = 10000
    podcast_job_reserve_ratio: float = 0.15
    forbidden_cooldown_seconds: int = 900
    search_primary: str = "innertube"

    @property
    def search_user_reserved(self) -> int:
        return min(
            self.search_daily_budget,
            int(math.floor(self.search_daily_budget * self.search_user_reserve_ratio)),
        )

    @property
    def podcast_job_reserved(self) -> int:
        return min(
            self.general_daily_budget,
            int(math.floor(self.general_daily_budget * self.podcast_job_reserve_ratio)),
        )

    @classmethod
    def from_settings(cls, settings: Settings) -> "QuotaManagerConfig":
        return cls(
            enabled=settings.data_api_enabled,
            search_daily_budget=settings.data_api_search_daily_budget,
            search_user_reserve_ratio=settings.data_api_search_user_reserve_ratio,
            search_unit_cost=settings.data_api_search_unit_cost,
            general_daily_budget=settings.data_api_general_daily_budget,
            podcast_job_reserve_ratio=settings.data_api_podcast_job_reserve_ratio,
            forbidden_cooldown_seconds=settings.data_api_forbidden_cooldown_seconds,
            search_primary=settings.normalized_search_primary(),
        )


@dataclass(frozen=True)
class QuotaReservationDecision:
    allowed: bool
    bucket: QuotaBucket
    cost: int
    used_after: int
    limit: int
    reason: str | None = None


@dataclass(frozen=True)
class DataApiDiagnosticsSnapshot:
    enabled: bool
    configured: bool
    provider_status: str  # "active" | "disabled" | "degraded_fallback" | "unconfigured"
    circuit_state: CircuitBreakerState
    search_primary: str
    window_date_pt: str
    resets_at_utc: str
    general_used: int
    general_limit: int
    podcast_job_reserved: int
    search_used: int
    search_limit: int
    search_user_reserved: int
    last_error: str | None
    last_error_code: str | None
    last_error_at: str | None
    metadata_oldest_age_seconds: int | None
    metadata_newest_age_seconds: int | None
    cached_entries_count: int


def pacific_quota_window(now_utc: datetime) -> tuple[str, datetime]:
    """Returns `(YYYY-MM-DD in America/Los_Angeles, next midnight PT converted to UTC)`."""
    aware_utc = now_utc if now_utc.tzinfo is not None else now_utc.replace(tzinfo=timezone.utc)
    now_pt = aware_utc.astimezone(PACIFIC_TZ)
    window_date = now_pt.date()
    next_date = window_date + timedelta(days=1)
    # Construct midnight PT on the next calendar date; ZoneInfo handles DST transitions.
    next_midnight_pt = datetime(
        next_date.year,
        next_date.month,
        next_date.day,
        0,
        0,
        0,
        tzinfo=PACIFIC_TZ,
    )
    return window_date.isoformat(), next_midnight_pt.astimezone(timezone.utc)


class QuotaManager:
    """Tracks Data API v3 daily buckets, per-feature reserves, and circuit-breaker state."""

    def __init__(
        self,
        config: QuotaManagerConfig,
        redis_client: Any | None = None,
        clock: Callable[[], datetime] | None = None,
        key_configured: bool = False,
    ) -> None:
        self._config = config
        self._redis = redis_client
        self._clock = clock or (lambda: datetime.now(timezone.utc))
        self._key_configured = key_configured
        self._lock = asyncio.Lock()

        # In-memory fallback counters keyed by (window_date_pt, bucket)
        self._memory_usage: dict[tuple[str, QuotaBucket], int] = {}

        # Circuit breaker & diagnostics state
        self._circuit_state: CircuitBreakerState = CircuitBreakerState.CLOSED
        self._circuit_open_window_pt: str | None = None
        self._circuit_reopen_after_utc: datetime | None = None
        self._last_error: str | None = None
        self._last_error_code: str | None = None
        self._last_error_at: str | None = None

        # Tracked cached metadata timestamps (epoch seconds) for Diagnostics age reporting
        self._cached_fetched_timestamps: dict[str, float] = {}

    @property
    def config(self) -> QuotaManagerConfig:
        return self._config

    def set_key_configured(self, configured: bool) -> None:
        self._key_configured = configured

    def set_redis_client(self, redis_client: Any | None) -> None:
        self._redis = redis_client

    def _now(self) -> datetime:
        now = self._clock()
        return now if now.tzinfo is not None else now.replace(tzinfo=timezone.utc)

    def _redis_key(self, window_date_pt: str, bucket: QuotaBucket) -> str:
        return f"cadence:ytapi:quota:{window_date_pt}:{bucket.value}"

    def _maybe_auto_recover_circuit_locked(self, now_utc: datetime, window_date_pt: str) -> None:
        if self._circuit_state == CircuitBreakerState.OPEN_QUOTA_EXCEEDED:
            # Automatically closes once the daily Pacific Time window rolls over
            if self._circuit_open_window_pt and self._circuit_open_window_pt != window_date_pt:
                self._circuit_state = CircuitBreakerState.CLOSED
                self._circuit_open_window_pt = None
                self._circuit_reopen_after_utc = None
        elif self._circuit_state == CircuitBreakerState.OPEN_FORBIDDEN:
            if self._circuit_reopen_after_utc and now_utc >= self._circuit_reopen_after_utc:
                self._circuit_state = CircuitBreakerState.CLOSED
                self._circuit_reopen_after_utc = None

    def is_effective_enabled(self) -> bool:
        now_utc = self._now()
        window_date_pt, _ = pacific_quota_window(now_utc)
        self._maybe_auto_recover_circuit_locked(now_utc, window_date_pt)
        return (
            self._config.enabled
            and self._key_configured
            and self._circuit_state == CircuitBreakerState.CLOSED
        )

    def method_cost(self, method: str, pages: int = 1) -> tuple[QuotaBucket, int]:
        if pages < 1:
            raise ValueError("pages must be >= 1")
        bucket, base_cost = METHOD_BUCKET_AND_COST.get(method, (QuotaBucket.GENERAL, 1))
        if bucket == QuotaBucket.SEARCH:
            unit_cost = self._config.search_unit_cost
        else:
            unit_cost = base_cost
        return bucket, unit_cost * pages

    def _allowed_ceiling_for_feature(self, bucket: QuotaBucket, feature: FeatureBudget) -> int:
        if bucket == QuotaBucket.SEARCH:
            if feature == FeatureBudget.USER_SEARCH:
                return self._config.search_daily_budget
            # Background/fallback search cannot eat into the reserved user-search share
            return max(0, self._config.search_daily_budget - self._config.search_user_reserved)

        # GENERAL bucket
        if feature == FeatureBudget.PODCAST_POLL:
            return self._config.general_daily_budget
        # Reserve a slice of general budget exclusively for podcast new-episode polling
        return max(0, self._config.general_daily_budget - self._config.podcast_job_reserved)

    async def _read_usage(self, window_date_pt: str, bucket: QuotaBucket) -> int:
        if self._redis is not None:
            try:
                raw = await self._redis.get(self._redis_key(window_date_pt, bucket))
                return int(raw) if raw is not None else 0
            except Exception as exc:
                logger.debug("Redis quota read fallback (%s): %s", bucket.value, exc)
        return self._memory_usage.get((window_date_pt, bucket), 0)

    async def _increment_usage(
        self,
        window_date_pt: str,
        next_reset_utc: datetime,
        bucket: QuotaBucket,
        cost: int,
    ) -> int:
        if self._redis is not None:
            key = self._redis_key(window_date_pt, bucket)
            try:
                new_val = int(await self._redis.incrby(key, cost))
                expire_epoch = int(next_reset_utc.timestamp()) + 300
                await self._redis.expireat(key, expire_epoch)
                self._memory_usage[(window_date_pt, bucket)] = new_val
                return new_val
            except Exception as exc:
                logger.debug("Redis quota write fallback (%s): %s", bucket.value, exc)

        current = self._memory_usage.get((window_date_pt, bucket), 0)
        updated = current + cost
        self._memory_usage[(window_date_pt, bucket)] = updated
        return updated

    async def try_consume(
        self,
        method: str,
        feature: FeatureBudget = FeatureBudget.GENERAL_METADATA,
        pages: int = 1,
    ) -> QuotaReservationDecision:
        """Checks feature flag, circuit breaker, bucket ceiling, and records quota spend."""
        bucket, cost = self.method_cost(method, pages=pages)
        async with self._lock:
            now_utc = self._now()
            window_date_pt, next_reset_utc = pacific_quota_window(now_utc)
            self._maybe_auto_recover_circuit_locked(now_utc, window_date_pt)

            limit = (
                self._config.search_daily_budget
                if bucket == QuotaBucket.SEARCH
                else self._config.general_daily_budget
            )
            current = await self._read_usage(window_date_pt, bucket)

            if not self._config.enabled:
                return QuotaReservationDecision(
                    allowed=False,
                    bucket=bucket,
                    cost=cost,
                    used_after=current,
                    limit=limit,
                    reason="data_api_disabled",
                )
            if not self._key_configured:
                return QuotaReservationDecision(
                    allowed=False,
                    bucket=bucket,
                    cost=cost,
                    used_after=current,
                    limit=limit,
                    reason="api_key_unconfigured",
                )
            if self._circuit_state != CircuitBreakerState.CLOSED:
                return QuotaReservationDecision(
                    allowed=False,
                    bucket=bucket,
                    cost=cost,
                    used_after=current,
                    limit=limit,
                    reason=self._circuit_state.value,
                )

            feature_ceiling = self._allowed_ceiling_for_feature(bucket, feature)
            if current + cost > feature_ceiling:
                reason = (
                    "feature_budget_reserved"
                    if current + cost <= limit
                    else "daily_quota_budget_exhausted"
                )
                if reason == "daily_quota_budget_exhausted" and bucket == QuotaBucket.GENERAL:
                    self._trip_locked(
                        state=CircuitBreakerState.OPEN_QUOTA_EXCEEDED,
                        code="quotaExceeded",
                        message="Local daily general quota budget reached; waiting for midnight PT reset.",
                        now_utc=now_utc,
                        window_date_pt=window_date_pt,
                    )
                return QuotaReservationDecision(
                    allowed=False,
                    bucket=bucket,
                    cost=cost,
                    used_after=current,
                    limit=limit,
                    reason=reason,
                )

            used_after = await self._increment_usage(window_date_pt, next_reset_utc, bucket, cost)
            return QuotaReservationDecision(
                allowed=True,
                bucket=bucket,
                cost=cost,
                used_after=used_after,
                limit=limit,
                reason=None,
            )

    def _trip_locked(
        self,
        state: CircuitBreakerState,
        code: str,
        message: str,
        now_utc: datetime,
        window_date_pt: str,
    ) -> None:
        self._circuit_state = state
        self._circuit_open_window_pt = window_date_pt
        if state == CircuitBreakerState.OPEN_FORBIDDEN:
            self._circuit_reopen_after_utc = now_utc + timedelta(
                seconds=self._config.forbidden_cooldown_seconds
            )
        else:
            self._circuit_reopen_after_utc = None
        self._last_error_code = code
        self._last_error = redact_sensitive_text(message)[:240]
        self._last_error_at = now_utc.replace(microsecond=0).isoformat().replace("+00:00", "Z")

    async def record_upstream_error(
        self,
        code: str,
        message: str,
        trip_state: CircuitBreakerState | None = None,
    ) -> None:
        async with self._lock:
            now_utc = self._now()
            window_date_pt, _ = pacific_quota_window(now_utc)
            sanitized = redact_sensitive_text(message)[:240]
            self._last_error_code = code
            self._last_error = sanitized
            self._last_error_at = now_utc.replace(microsecond=0).isoformat().replace("+00:00", "Z")
            if trip_state is not None and trip_state != CircuitBreakerState.CLOSED:
                self._trip_locked(
                    state=trip_state,
                    code=code,
                    message=sanitized,
                    now_utc=now_utc,
                    window_date_pt=window_date_pt,
                )

    async def on_key_rotated(self, key_configured: bool) -> None:
        """Re-arms the circuit breaker after a server-side API key rotation."""
        async with self._lock:
            self._key_configured = key_configured
            if self._circuit_state in {
                CircuitBreakerState.OPEN_KEY_INVALID,
                CircuitBreakerState.OPEN_FORBIDDEN,
            }:
                self._circuit_state = CircuitBreakerState.CLOSED
                self._circuit_reopen_after_utc = None

    def record_cache_timestamp(self, cache_key: str, fetched_epoch_seconds: float) -> None:
        self._cached_fetched_timestamps[cache_key] = fetched_epoch_seconds
        # Keep bounded in-memory index for diagnostics age calculations
        if len(self._cached_fetched_timestamps) > 5000:
            oldest_key = min(
                self._cached_fetched_timestamps,
                key=self._cached_fetched_timestamps.__getitem__,
            )
            self._cached_fetched_timestamps.pop(oldest_key, None)

    def remove_cache_timestamp(self, cache_key: str) -> None:
        self._cached_fetched_timestamps.pop(cache_key, None)

    async def snapshot(self) -> DataApiDiagnosticsSnapshot:
        async with self._lock:
            now_utc = self._now()
            window_date_pt, next_reset_utc = pacific_quota_window(now_utc)
            self._maybe_auto_recover_circuit_locked(now_utc, window_date_pt)

            general_used = await self._read_usage(window_date_pt, QuotaBucket.GENERAL)
            search_used = await self._read_usage(window_date_pt, QuotaBucket.SEARCH)

            if not self._config.enabled:
                provider_status = "disabled"
            elif not self._key_configured:
                provider_status = "unconfigured"
            elif self._circuit_state != CircuitBreakerState.CLOSED:
                provider_status = "degraded_fallback"
            else:
                provider_status = "active"

            effective_enabled = provider_status == "active"

            oldest_age: int | None = None
            newest_age: int | None = None
            if self._cached_fetched_timestamps:
                now_ts = now_utc.timestamp()
                ages = [max(0, int(now_ts - ts)) for ts in self._cached_fetched_timestamps.values()]
                oldest_age = max(ages)
                newest_age = min(ages)

            return DataApiDiagnosticsSnapshot(
                enabled=effective_enabled,
                configured=self._key_configured,
                provider_status=provider_status,
                circuit_state=self._circuit_state,
                search_primary=self._config.search_primary,
                window_date_pt=window_date_pt,
                resets_at_utc=next_reset_utc.replace(microsecond=0).isoformat().replace("+00:00", "Z"),
                general_used=general_used,
                general_limit=self._config.general_daily_budget,
                podcast_job_reserved=self._config.podcast_job_reserved,
                search_used=search_used,
                search_limit=self._config.search_daily_budget,
                search_user_reserved=self._config.search_user_reserved,
                last_error=self._last_error,
                last_error_code=self._last_error_code,
                last_error_at=self._last_error_at,
                metadata_oldest_age_seconds=oldest_age,
                metadata_newest_age_seconds=newest_age,
                cached_entries_count=len(self._cached_fetched_timestamps),
            )
