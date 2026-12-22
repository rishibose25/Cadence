"""Per-client rate limiting and optional API-token gate for /v1 yt-dlp routes (E11).

Self-hosted single-user deployment hardening:
- Token-bucket rate limit per client (X-Forwarded-For first hop, else socket peer),
  configurable via CADENCE_YTDLP_RATE_LIMIT_PER_MINUTE (0 disables). Rejects with a
  typed 429 envelope (RateLimited / retry_later) + Retry-After header.
- Optional bearer token gate: only enforced when CADENCE_YTDLP_API_TOKEN is set.
  Accepts `Authorization: Bearer <token>` or `X-Cadence-Api-Token: <token>`.
  Constant-time comparison; the token is never logged.
"""

from __future__ import annotations

import logging
import secrets
import threading
import time

from fastapi import Depends, HTTPException, Request

from app.config import Settings, get_settings
from app.services.playback_trace import emit_server_trace

logger = logging.getLogger(__name__)

_RETRY_LATER = "retry_later"
_GENERIC_RETRY = "generic_retry"


class TokenBucketLimiter:
    """Thread-safe per-key token bucket (capacity = per-minute budget)."""

    def __init__(self, per_minute: int) -> None:
        self.capacity = float(max(1, per_minute))
        self._refill_per_sec = self.capacity / 60.0
        self._buckets: dict[str, tuple[float, float]] = {}  # key -> (tokens, last_refill_ts)
        self._lock = threading.Lock()

    def try_acquire(self, key: str, now: float | None = None) -> tuple[bool, float]:
        """Returns (allowed, retry_after_seconds)."""
        ts = time.monotonic() if now is None else now
        with self._lock:
            self._prune_locked(ts)
            tokens, last = self._buckets.get(key, (self.capacity, ts))
            tokens = min(self.capacity, tokens + (ts - last) * self._refill_per_sec)
            if tokens >= 1.0:
                self._buckets[key] = (tokens - 1.0, ts)
                return True, 0.0
            self._buckets[key] = (tokens, ts)
            retry_after = (1.0 - tokens) / self._refill_per_sec if self._refill_per_sec > 0 else 60.0
            return False, retry_after

    def _prune_locked(self, now: float) -> None:
        # Bound memory: drop buckets idle for >10 minutes when the map grows.
        if len(self._buckets) <= 4096:
            return
        stale = [k for k, (_, last) in self._buckets.items() if now - last > 600.0]
        for k in stale:
            del self._buckets[k]

    def __len__(self) -> int:
        return len(self._buckets)


def client_key(request: Request) -> str:
    forwarded = request.headers.get("x-forwarded-for", "")
    first = forwarded.split(",")[0].strip() if forwarded else ""
    if first:
        return first
    return request.client.host if request.client else "unknown"


def get_ytdlp_limiter(
    request: Request,
    settings: Settings = Depends(get_settings),
) -> TokenBucketLimiter | None:
    """Shared limiter on app.state (same lazy pattern as yt-dlp caches)."""
    if settings.ytdlp_rate_limit_per_minute <= 0:
        return None
    limiter: TokenBucketLimiter | None = getattr(request.app.state, "ytdlp_rate_limiter", None)
    if limiter is None or limiter.capacity != float(settings.ytdlp_rate_limit_per_minute):
        limiter = TokenBucketLimiter(settings.ytdlp_rate_limit_per_minute)
        request.app.state.ytdlp_rate_limiter = limiter
    return limiter


def _provided_token(request: Request) -> str | None:
    header_token = request.headers.get("x-cadence-api-token", "").strip()
    if header_token:
        return header_token
    auth = request.headers.get("authorization", "").strip()
    parts = auth.split(None, 1)
    if len(parts) == 2 and parts[0].lower() == "bearer" and parts[1].strip():
        return parts[1].strip()
    return None


async def require_ytdlp_access(
    request: Request,
    settings: Settings = Depends(get_settings),
    limiter: TokenBucketLimiter | None = Depends(get_ytdlp_limiter),
) -> None:
    """Router dependency for /v1 yt-dlp routes: optional token gate, then rate limit."""
    request_id = request.headers.get("x-request-id") or "unknown"

    expected_token = settings.ytdlp_api_token
    if expected_token:
        provided = _provided_token(request)
        if not provided or not secrets.compare_digest(provided, expected_token):
            raise HTTPException(
                status_code=401,
                detail={
                    "code": "Unknown",
                    "message": "Authentication required for yt-dlp endpoints.",
                    "recovery_action": _GENERIC_RETRY,
                    "retryable": False,
                    "request_id": request_id,
                },
            )

    if limiter is not None:
        allowed, retry_after = limiter.try_acquire(client_key(request))
        if not allowed:
            emit_server_trace(
                "ytdlp_rate_limited",
                path=request.url.path,
                retry_after_s=round(retry_after, 3),
                level=logging.WARNING,
            )
            raise HTTPException(
                status_code=429,
                detail={
                    "code": "RateLimited",
                    "message": "Too many yt-dlp requests; retry later.",
                    "recovery_action": _RETRY_LATER,
                    "retryable": True,
                    "request_id": request_id,
                },
                headers={"Retry-After": str(max(1, int(retry_after) + 1))},
            )
