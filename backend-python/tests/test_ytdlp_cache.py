"""Tests for yt-dlp cache modules (E3)."""

import pytest
from unittest.mock import AsyncMock, MagicMock, patch

from app.config import Settings
from app.services.ytdlp.cache import YtdlpSearchCache, YtdlpResolveCache
from app.db.session import BackendStorage
from app.schemas.ytdlp import ResolvedStream, SearchResponse, SearchItem, SearchKind, SearchSort, ResultType, StreamKind
from datetime import datetime, timezone


@pytest.fixture
def settings():
    return Settings(
        ytdlp_enabled=True,
        ytdlp_workers=1,
        ytdlp_request_timeout_s=5.0,
        ytdlp_socket_timeout_s=10.0,
        ytdlp_search_ttl_s=180,
        ytdlp_cache_margin_s=300,
        ytdlp_resolved_ttl_s=18000,
    )


@pytest.fixture
def mock_storage():
    storage = MagicMock(spec=BackendStorage)
    storage.redis = None
    storage.redis_configured = False
    return storage


class TestYtdlpSearchCache:
    async def test_cache_miss_returns_none(self, settings, mock_storage):
        cache = YtdlpSearchCache(settings=settings, storage=mock_storage)
        result = await cache.get("test query", "all", "relevance", 20)
        assert result is None

    async def test_cache_set_and_get_memory(self, settings, mock_storage):
        cache = YtdlpSearchCache(settings=settings, storage=mock_storage)

        payload = {"query": "test", "kind": "all", "sort": "relevance", "items": [], "cached": False}
        await cache.set("test query", "all", "relevance", 20, payload)

        result = await cache.get("test query", "all", "relevance", 20)
        assert result == payload

    async def test_different_params_different_keys(self, settings, mock_storage):
        cache = YtdlpSearchCache(settings=settings, storage=mock_storage)

        payload1 = {"query": "test", "kind": "all", "sort": "relevance", "items": [{"id": "1"}]}
        payload2 = {"query": "test", "kind": "music", "sort": "relevance", "items": [{"id": "2"}]}

        await cache.set("test query", "all", "relevance", 20, payload1)
        await cache.set("test query", "music", "relevance", 20, payload2)

        result1 = await cache.get("test query", "all", "relevance", 20)
        result2 = await cache.get("test query", "music", "relevance", 20)

        assert result1 == payload1
        assert result2 == payload2

    async def test_cache_redis_used_when_available(self, settings):
        mock_redis = AsyncMock()
        mock_redis.get.return_value = None
        mock_redis.set.return_value = None

        mock_storage = MagicMock(spec=BackendStorage)
        mock_storage.redis = mock_redis
        mock_storage.redis_configured = True

        cache = YtdlpSearchCache(settings=settings, storage=mock_storage)
        await cache.get("test", "all", "relevance", 20)

        mock_redis.get.assert_called_once()

    async def test_cache_write_redis(self, settings):
        mock_redis = AsyncMock()
        mock_redis.set.return_value = None

        mock_storage = MagicMock(spec=BackendStorage)
        mock_storage.redis = mock_redis
        mock_storage.redis_configured = True

        cache = YtdlpSearchCache(settings=settings, storage=mock_storage)
        await cache.set("test", "all", "relevance", 20, {"items": []})

        mock_redis.set.assert_called_once()


class TestYtdlpResolveCache:
    async def test_cache_miss_returns_none(self, settings, mock_storage):
        cache = YtdlpResolveCache(settings=settings, storage=mock_storage)
        result = await cache.get("YE7VzlLtp-4", "music", "high", None)
        assert result is None

    async def test_cache_set_and_get_memory(self, settings, mock_storage):
        cache = YtdlpResolveCache(settings=settings, storage=mock_storage)

        resolved = ResolvedStream(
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
            expires_at=datetime.now(timezone.utc),
            resolver_version="2026.12.6",
            resolved_at=datetime.now(timezone.utc),
            quality="high",
            mime_type="audio/webm",
        )

        await cache.set("YE7VzlLtp-4", "music", "high", None, resolved)

        result = await cache.get("YE7VzlLtp-4", "music", "high", None)
        assert result is not None
        assert result.video_id == "YE7VzlLtp-4"
        assert result.codec == "opus"

    async def test_upstream_fields_survive_cache_round_trip(self, settings, mock_storage):
        # Regression (E9 E2E live): upstream_url/headers are Field(exclude=True),
        # so a plain model_dump cache payload dropped them and the streaming
        # proxy failed with "ResolvedStream missing upstream_url" on cache hits.
        cache = YtdlpResolveCache(settings=settings, storage=mock_storage)
        resolved = ResolvedStream(
            video_id="YE7VzlLtp-4",
            kind="music",
            codec="opus",
            container="webm",
            bitrate_kbps=160,
            duration_s=233.5,
            expires_at=datetime.now(timezone.utc),
            resolver_version="2026.12.6",
            resolved_at=datetime.now(timezone.utc),
            quality="high",
            upstream_url="https://rr1---sn-example.googlevideo.com/videoplayback?expire=1",
            upstream_headers={"User-Agent": "CadenceTest/1.0"},
        )
        await cache.set("YE7VzlLtp-4", "music", "high", None, resolved)

        result = await cache.get("YE7VzlLtp-4", "music", "high", None)
        assert result is not None
        assert result.upstream_url == resolved.upstream_url
        assert result.upstream_headers == {"User-Agent": "CadenceTest/1.0"}
        # ...while API serialization still never leaks them to clients.
        assert "upstream_url" not in result.model_dump_json()
        assert "googlevideo" not in result.model_dump_json()

    async def test_different_params_different_keys(self, settings, mock_storage):
        cache = YtdlpResolveCache(settings=settings, storage=mock_storage)

        base = {
            "video_id": "YE7VzlLtp-4",
            "kind": "music",
            "codec": "opus",
            "container": "webm",
            "bitrate_kbps": 160,
            "sample_rate": 48000,
            "channels": 2,
            "duration_s": 233.5,
            "content_length": 4260000,
            "loudness": -14.2,
            "chapters": None,
            "expires_at": datetime.now(timezone.utc),
            "resolver_version": "2026.12.6",
            "resolved_at": datetime.now(timezone.utc),
            "mime_type": "audio/webm",
        }

        r1 = ResolvedStream(**base, quality="high")
        r2 = ResolvedStream(**base, quality="low")

        await cache.set("YE7VzlLtp-4", "music", "high", None, r1)
        await cache.set("YE7VzlLtp-4", "music", "low", None, r2)

        result1 = await cache.get("YE7VzlLtp-4", "music", "high", None)
        result2 = await cache.get("YE7VzlLtp-4", "music", "low", None)

        assert result1.quality == "high"
        assert result2.quality == "low"

    async def test_ttl_computed_from_expires_at(self, settings, mock_storage):
        cache = YtdlpResolveCache(settings=settings, storage=mock_storage)

        # expires_at far in future -> long TTL
        far_future = datetime.now(timezone.utc)
        far_future = far_future.replace(year=far_future.year + 1)

        base = {
            "video_id": "YE7VzlLtp-4",
            "kind": "music",
            "codec": "opus",
            "container": "webm",
            "bitrate_kbps": 160,
            "sample_rate": 48000,
            "channels": 2,
            "duration_s": 233.5,
            "content_length": 4260000,
            "loudness": -14.2,
            "chapters": None,
            "resolver_version": "2026.12.6",
            "resolved_at": datetime.now(timezone.utc),
            "quality": "high",
            "mime_type": "audio/webm",
        }

        r1 = ResolvedStream(**base, expires_at=far_future)
        await cache.set("YE7VzlLtp-4", "music", "high", None, r1)

        # Should be cached
        result = await cache.get("YE7VzlLtp-4", "music", "high", None)
        assert result is not None

    async def test_cache_redis_used_when_available(self, settings):
        mock_redis = AsyncMock()
        mock_redis.get.return_value = None
        mock_redis.set.return_value = None

        mock_storage = MagicMock(spec=BackendStorage)
        mock_storage.redis = mock_redis
        mock_storage.redis_configured = True

        cache = YtdlpResolveCache(settings=settings, storage=mock_storage)
        await cache.get("YE7VzlLtp-4", "music", "high", None)

        mock_redis.get.assert_called_once()