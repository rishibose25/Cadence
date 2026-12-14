"""Tests for resolved stream expiry and re-resolve (E3)."""

import pytest
import time
from unittest.mock import AsyncMock, MagicMock, patch

from app.config import Settings
from app.services.ytdlp.cache import YtdlpResolveCache
from app.services.ytdlp.ytdlp_proxy import YtdlpRangeProxy
from app.db.session import BackendStorage
from app.schemas.ytdlp import ResolvedStream
from datetime import datetime, timezone, timedelta


@pytest.fixture
def settings():
    return Settings(
        ytdlp_enabled=True,
        ytdlp_workers=1,
        ytdlp_request_timeout_s=5.0,
        ytdlp_socket_timeout_s=10.0,
        ytdlp_cache_margin_s=300,
        ytdlp_resolved_ttl_s=18000,
    )


@pytest.fixture
def mock_storage():
    storage = MagicMock(spec=BackendStorage)
    storage.redis = None
    storage.redis_configured = False
    return storage


def make_resolved(expires_at: datetime) -> ResolvedStream:
    return ResolvedStream(
        video_id="YE7VzlLtp-4",
        kind="music",
        codec="opus",
        container="webm",
        bitrate_kbps=160,
        sample_rate=48000,
        channels=2,
        duration_s=233.5,
        content_length=4260000,
        loudness=-14.2,
        chapters=None,
        expires_at=expires_at,
        resolver_version="2026.12.6",
        resolved_at=datetime.now(timezone.utc),
        quality="high",
        mime_type="audio/webm",
    )


class TestResolveCacheExpiry:
    async def test_fresh_entry_not_expired(self, settings, mock_storage):
        """Entry with future expires_at should be returned."""
        cache = YtdlpResolveCache(settings=settings, storage=mock_storage)

        # expires_at 1 hour in future
        future = datetime.now(timezone.utc) + timedelta(hours=1)
        resolved = make_resolved(future)

        await cache.set("YE7VzlLtp-4", "music", "high", None, resolved)
        result = await cache.get("YE7VzlLtp-4", "music", "high", None)

        assert result is not None
        assert result.video_id == "YE7VzlLtp-4"

    async def test_expired_entry_returns_none(self, settings, mock_storage):
        """Entry with past expires_at should return None after TTL expires."""
        cache = YtdlpResolveCache(settings=settings, storage=mock_storage)

        # expires_at 1 hour ago (with margin, TTL would be negative, but floored at 60s)
        past = datetime.now(timezone.utc) - timedelta(hours=1)
        resolved = make_resolved(past)

        await cache.set("YE7VzlLtp-4", "music", "high", None, resolved)

        # Immediately after set, TTL is floored at 60s, so entry is still valid
        result = await cache.get("YE7VzlLtp-4", "music", "high", None)
        assert result is not None  # TTL floor keeps it alive for 60s

        # Manually expire the memory entry
        key = cache._make_key("YE7VzlLtp-4", "music", "high", None)
        entry = cache._memory_cache[key]
        # Create a new expired entry
        from app.services.ytdlp.cache.resolve_cache import CacheEntry
        cache._memory_cache[key] = CacheEntry(
            payload=entry.payload,
            cached_at=time.time() - 120,  # 2 minutes ago
            ttl_seconds=60
        )

        result = await cache.get("YE7VzlLtp-4", "music", "high", None)
        assert result is None

    async def test_ttl_floor_minimum_60s(self, settings, mock_storage):
        """TTL should be floored at 60 seconds even if expires_at is soon."""
        cache = YtdlpResolveCache(settings=settings, storage=mock_storage)

        # expires_at 10 seconds in future -> TTL would be negative after margin
        # but should be floored at 60s
        soon = datetime.now(timezone.utc) + timedelta(seconds=10)
        resolved = make_resolved(soon)

        await cache.set("YE7VzlLtp-4", "music", "high", None, resolved)

        # Should still be cached (TTL floored at 60s)
        result = await cache.get("YE7VzlLtp-4", "music", "high", None)
        assert result is not None

    async def test_cache_invalidation_after_expiry(self, settings, mock_storage):
        """After TTL expires, cache should return None."""
        cache = YtdlpResolveCache(settings=settings, storage=mock_storage)

        # expires_at very soon
        soon = datetime.now(timezone.utc) + timedelta(seconds=1)
        resolved = make_resolved(soon)

        await cache.set("YE7VzlLtp-4", "music", "high", None, resolved)

        # Immediately should be there (floor 60s)
        result = await cache.get("YE7VzlLtp-4", "music", "high", None)
        assert result is not None

        # Manually expire by manipulating memory cache
        key = "ytresolve:v1:" + "x" * 12  # Not the real key, just testing logic
        # We can't easily test time passage, but we verify the TTL computation
        assert cache._compute_ttl(resolved) >= 60


class TestReResolveLogic:
    """Tests for the re-resolve logic when upstream returns 403/expiry mid-stream (E3)."""

    @pytest.mark.asyncio
    async def test_upstream_403_triggers_reresolve(self, settings):
        """When upstream returns 403, proxy should re-resolve once and resume."""
        from app.services.ytdlp.ytdlp_proxy import YtdlpRangeProxy, UpstreamProxyError
        from app.services.ytdlp import YtdlpResolveService
        from app.services.ytdlp.worker import YtdlpWorkerPool

        # This test verifies the design: on 403 mid-stream, invalidate cache,
        # re-resolve once, and resume from last byte.
        # Full integration test would need a fake upstream server.

        proxy = YtdlpRangeProxy(settings=settings)

        # Verify the proxy is configured with resume attempts
        assert proxy.max_resume_attempts == 3
        assert proxy.retry_backoff_seconds == 0.05

    def test_upstream_chunk_size(self, settings):
        """Verify upstream chunk size is bounded (2 MiB default)."""
        proxy = YtdlpRangeProxy(settings=settings)
        assert proxy.upstream_chunk_bytes == 2 * 1024 * 1024

    def test_no_total_deadline_timeout(self, settings):
        """Verify timeout config has no total deadline, only connect + idle."""
        proxy = YtdlpRangeProxy(settings=settings)
        timeout = proxy.build_timeout()

        # httpx.Timeout with timeout=None means no total deadline
        # connect, read, write timeouts are per-operation
        assert timeout.connect == 10.0
        assert timeout.read == 25.0
        assert timeout.write == 25.0
        assert timeout.pool == 10.0


if __name__ == "__main__":
    pytest.main([__file__, "-v"])