"""Unit tests for E11 /v1 yt-dlp rate limiting and optional API-token gate."""

from __future__ import annotations

from typing import Any
from unittest.mock import AsyncMock

import pytest
from fastapi import HTTPException
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from app.schemas.ytdlp import SearchItem, SearchResponse
from app.services.ytdlp.rate_limit import (
    TokenBucketLimiter,
    require_ytdlp_access,
)
from app.services.ytdlp.validation import SearchKind, SearchSort


# ---------------------------------------------------------------------------
# TokenBucketLimiter unit tests
# ---------------------------------------------------------------------------

def test_token_bucket_allows_up_to_capacity_then_rejects():
    limiter = TokenBucketLimiter(per_minute=2)
    assert limiter.try_acquire("client-a")[0] is True
    assert limiter.try_acquire("client-a")[0] is True
    allowed, retry_after = limiter.try_acquire("client-a")
    assert allowed is False
    assert retry_after > 0


def test_token_bucket_different_clients_independent():
    limiter = TokenBucketLimiter(per_minute=1)
    assert limiter.try_acquire("client-a")[0] is True
    assert limiter.try_acquire("client-b")[0] is True
    assert limiter.try_acquire("client-a")[0] is False


def test_token_bucket_zero_disables():
    # per_minute <= 0 -> capacity floored to 1, still allows (caller disables via None)
    limiter = TokenBucketLimiter(per_minute=0)
    assert limiter.try_acquire("client-a")[0] is True


# ---------------------------------------------------------------------------
# require_ytdlp_access dependency tests
# ---------------------------------------------------------------------------

class _FakeRequest:
    """Minimal request stand-in for direct dependency invocation."""

    def __init__(self, headers: dict[str, str] | None = None, client_host: str = "127.0.0.1"):
        self.headers = headers or {}
        self.client = type("C", (), {"host": client_host})()
        self.url = type("U", (), {"path": "/v1/search"})()


async def test_require_access_no_token_allowed():
    settings = Settings(ytdlp_api_token=None, ytdlp_rate_limit_per_minute=0)
    req = _FakeRequest()
    await require_ytdlp_access(req, settings, limiter=None)  # should not raise


async def test_require_access_token_missing_401():
    settings = Settings(ytdlp_api_token="secret123", ytdlp_rate_limit_per_minute=0)
    req = _FakeRequest(headers={})
    with pytest.raises(HTTPException) as exc:
        await require_ytdlp_access(req, settings, limiter=None)
    assert exc.value.status_code == 401


async def test_require_access_token_match_allowed():
    settings = Settings(ytdlp_api_token="secret123", ytdlp_rate_limit_per_minute=0)
    req = _FakeRequest(headers={"authorization": "Bearer secret123"})
    await require_ytdlp_access(req, settings, limiter=None)  # should not raise


async def test_require_access_token_mismatch_401():
    settings = Settings(ytdlp_api_token="secret123", ytdlp_rate_limit_per_minute=0)
    req = _FakeRequest(headers={"authorization": "Bearer wrong"})
    with pytest.raises(HTTPException) as exc:
        await require_ytdlp_access(req, settings, limiter=None)
    assert exc.value.status_code == 401


# ---------------------------------------------------------------------------
# Integration: rate limit enforced on /v1 routes
# ---------------------------------------------------------------------------

class _RejectingLimiter:
    def try_acquire(self, key: str) -> tuple[bool, float]:
        return False, 5.0


def _search_response() -> SearchResponse:
    return SearchResponse(
        query="test",
        kind=SearchKind.ALL,
        sort=SearchSort.RELEVANCE,
        items=[
            SearchItem(
                video_id="abcdefghijk",
                result_type="track",
                title="Test Track",
                kind="music",
            )
        ],
        cached=False,
        resolver_version="2026.12.6",
    )


def test_rate_limit_rejects_with_typed_429_envelope():
    app = create_app()
    app.dependency_overrides[
        __import__("app.services.ytdlp.rate_limit", fromlist=["get_ytdlp_limiter"]).get_ytdlp_limiter
    ] = lambda: _RejectingLimiter()
    # Mock the search service so the path op isn't reached on the (rejected) request.
    app.dependency_overrides[
        __import__("app.routers.yt_search", fromlist=["get_search_service"]).get_search_service
    ] = lambda: AsyncMock(search=AsyncMock(return_value=_search_response()))

    with TestClient(app) as client:
        resp = client.get("/v1/search", params={"q": "test"})
        assert resp.status_code == 429, resp.text
        body = resp.json()
        assert body["detail"]["code"] == "RateLimited"
        assert body["detail"]["retryable"] is True
        assert "Retry-After" in resp.headers


def test_rate_limit_not_triggered_when_disabled():
    settings = Settings(ytdlp_api_token=None, ytdlp_rate_limit_per_minute=0)
    app = create_app()
    app.dependency_overrides[
        __import__("app.config", fromlist=["get_settings"]).get_settings
    ] = lambda: settings
    app.dependency_overrides[
        __import__("app.services.ytdlp.rate_limit", fromlist=["get_ytdlp_limiter"]).get_ytdlp_limiter
    ] = lambda: None
    app.dependency_overrides[
        __import__("app.routers.yt_search", fromlist=["get_search_service"]).get_search_service
    ] = lambda: AsyncMock(search=AsyncMock(return_value=_search_response()))

    with TestClient(app) as client:
        resp = client.get("/v1/search", params={"q": "test"})
        assert resp.status_code != 429, resp.text


# ---------------------------------------------------------------------------
# Health stats additive fields
# ---------------------------------------------------------------------------

def test_health_includes_ytdlp_pool_stats():
    app = create_app()
    with TestClient(app) as client:
        resp = client.get("/v1/health")
        assert resp.status_code == 200, resp.text
        ytdlp = resp.json()["ytdlp"]
        for field in (
            "workers_busy",
            "workers_total",
            "total_calls",
            "timeouts",
            "errors",
            "singleflight_hits",
            "pool_recycles",
            "cache",
        ):
            assert field in ytdlp, f"missing health field {field}"
