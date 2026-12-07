"""Sub-phase D1 tests: Endpoint map invariants, QuotaManager, typed Data API client, and /v1/health.

All tests run strictly offline against recorded sanitized JSON fixtures via httpx.MockTransport
(zero live YouTube API calls in CI).
"""

from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
from typing import Any

from fastapi.testclient import TestClient
import httpx
import pytest

from app.config import Settings
from app.main import create_app
from app.services.metadata_provider import MetadataSource, RegionRestriction
from app.services.quota_manager import (
    CircuitBreakerState,
    FeatureBudget,
    QuotaManager,
    QuotaManagerConfig,
    pacific_quota_window,
)
from app.services.youtube_data_api_client import (
    DataApiProvider,
    ForbiddenError,
    KeyInvalidError,
    MAX_IDS_PER_REQUEST,
    NotFoundError,
    QuotaExceededError,
    RateLimitedError,
    UpstreamError,
    YouTubeDataApiClient,
    chunk_youtube_ids,
    parse_iso8601_duration_seconds,
)

FIXTURES_DIR = Path(__file__).resolve().parent / "fixtures" / "youtube_data_api_v3"


def _load_fixture(name: str) -> dict[str, Any]:
    return json.loads((FIXTURES_DIR / name).read_text(encoding="utf-8"))


class _FakeClock:
    def __init__(self, initial: datetime) -> None:
        self.now = initial

    def __call__(self) -> datetime:
        return self.now

    def advance(self, **kwargs: Any) -> None:
        self.now = self.now + timedelta(**kwargs)


def test_iso8601_duration_parsing_covers_standard_zero_live_and_invalid() -> None:
    assert parse_iso8601_duration_seconds("PT1H2M3S") == (3723, False)
    assert parse_iso8601_duration_seconds("PT4M13S") == (253, False)
    assert parse_iso8601_duration_seconds("P1DT2H0M5S") == (93605, False)
    assert parse_iso8601_duration_seconds("PT0S") == (0, True)
    assert parse_iso8601_duration_seconds("P0D") == (0, True)
    assert parse_iso8601_duration_seconds(None) == (None, False)
    assert parse_iso8601_duration_seconds("") == (None, False)
    assert parse_iso8601_duration_seconds("INVALID") == (None, False)


def test_region_restriction_semantics() -> None:
    allow_only = RegionRestriction(allowed=("US", "CA"))
    assert allow_only.is_allowed_in("US") is True
    assert allow_only.is_allowed_in("us") is True
    assert allow_only.is_allowed_in("GB") is False

    block_only = RegionRestriction(blocked=("KP", "DE"))
    assert block_only.is_allowed_in("US") is True
    assert block_only.is_allowed_in("de") is False

    combined = RegionRestriction(allowed=("US", "DE"), blocked=("DE",))
    assert combined.is_allowed_in("US") is True
    assert combined.is_allowed_in("DE") is False


def test_chunk_youtube_ids_respects_verified_max_50_and_deduplicates() -> None:
    ids = [f"vid_{i:03d}" for i in range(105)] + ["vid_000", "vid_050"]
    chunks = chunk_youtube_ids(ids, MAX_IDS_PER_REQUEST)
    assert [len(c) for c in chunks] == [50, 50, 5]
    assert chunks[0][0] == "vid_000"
    assert chunks[2][-1] == "vid_104"


@pytest.mark.asyncio
async def test_quota_manager_bucket_separation_reserves_pagination_and_midnight_pt_reset() -> None:
    # 2026-12-06 23:30 PST == 2026-12-07 07:30 UTC (30 minutes before midnight PT)
    clock = _FakeClock(datetime(2026, 12, 7, 7, 30, 0, tzinfo=timezone.utc))
    cfg = QuotaManagerConfig(
        enabled=True,
        search_daily_budget=10,
        search_user_reserve_ratio=0.80,  # 8 reserved for USER_SEARCH; 2 for BACKGROUND_SEARCH
        search_unit_cost=1,
        general_daily_budget=100,
        podcast_job_reserve_ratio=0.20,  # 20 reserved for PODCAST_POLL; 80 for general
    )
    qm = QuotaManager(config=cfg, clock=clock, key_configured=True)

    # Background search can use at most 2 calls; 3rd is blocked by user reserve
    assert (await qm.try_consume("search.list", FeatureBudget.BACKGROUND_SEARCH)).allowed is True
    assert (await qm.try_consume("search.list", FeatureBudget.BACKGROUND_SEARCH)).allowed is True
    blocked_bg = await qm.try_consume("search.list", FeatureBudget.BACKGROUND_SEARCH)
    assert blocked_bg.allowed is False
    assert blocked_bg.reason == "feature_budget_reserved"

    # Explicit user search CAN still use the reserved 8 calls
    assert (await qm.try_consume("search.list", FeatureBudget.USER_SEARCH)).allowed is True

    # Pagination cost: 3 pages of playlistItems.list charges 3 general units (separate from search bucket)
    page_dec = await qm.try_consume("playlistItems.list", FeatureBudget.GENERAL_METADATA, pages=3)
    assert page_dec.allowed is True
    assert page_dec.cost == 3
    assert page_dec.used_after == 3

    # General enrichment stops at 80 to preserve the 20-unit podcast job reserve
    assert (await qm.try_consume("videos.list", FeatureBudget.ENRICHMENT, pages=77)).allowed is True
    general_cap = await qm.try_consume("videos.list", FeatureBudget.ENRICHMENT, pages=1)
    assert general_cap.allowed is False
    assert general_cap.reason == "feature_budget_reserved"

    # Podcast polling job can still use its reserved 20 units
    assert (await qm.try_consume("playlistItems.list", FeatureBudget.PODCAST_POLL, pages=5)).allowed is True

    snap_before = await qm.snapshot()
    assert snap_before.window_date_pt == "2026-12-06"
    assert snap_before.general_used == 85
    assert snap_before.search_used == 3

    # Advance past midnight Pacific Time (2026-12-07 08:01 UTC == 2026-12-07 00:01 PST)
    clock.advance(minutes=31)
    window_date, _ = pacific_quota_window(clock.now)
    assert window_date == "2026-12-07"

    snap_after = await qm.snapshot()
    assert snap_after.window_date_pt == "2026-12-07"
    assert snap_after.general_used == 0
    assert snap_after.search_used == 0


@pytest.mark.asyncio
async def test_client_batches_at_50_caches_deduplicates_and_parses_fixtures() -> None:
    videos_fixture = _load_fixture("videos_list.json")
    playlists_fixture = _load_fixture("playlists_list_podcast.json")
    channels_fixture = _load_fixture("channels_list.json")
    requests_seen: list[tuple[str, dict[str, str], str | None]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        params = dict(request.url.params)
        # Verify API key is NEVER leaked into the query string
        assert "key" not in params
        requests_seen.append((request.url.path, params, request.headers.get("X-Goog-Api-Key")))
        if request.url.path.endswith("/videos"):
            ids = params.get("id", "").split(",")
            assert len(ids) <= 50
            if "dQw4w9WgXcQ" in ids:
                return httpx.Response(200, json=videos_fixture)
            items = [
                {
                    "id": vid,
                    "snippet": {"title": f"Track {vid}", "channelTitle": "Artist", "categoryId": "10"},
                    "contentDetails": {"duration": "PT3M30S"},
                    "status": {"privacyStatus": "public", "uploadStatus": "processed"},
                }
                for vid in ids
            ]
            return httpx.Response(200, json={"items": items})
        if request.url.path.endswith("/playlists"):
            return httpx.Response(200, json=playlists_fixture)
        if request.url.path.endswith("/channels"):
            return httpx.Response(200, json=channels_fixture)
        return httpx.Response(404, json={"error": {"message": "not found"}})

    clock = _FakeClock(datetime(2026, 12, 6, 18, 0, 0, tzinfo=timezone.utc))
    settings = Settings(
        data_api_enabled=True,
        youtube_data_api_key="TEST_SERVER_KEY_NEVER_LOGGED",
    )
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as http_client:
        client = YouTubeDataApiClient(settings=settings, http_client=http_client, clock=clock)
        provider = DataApiProvider(client)

        # 1. Fixture parsing with provenance + podcastStatus + uploads playlist
        vids = await provider.get_videos(["dQw4w9WgXcQ", "LIVE_STREAM_01"])
        assert vids["dQw4w9WgXcQ"].duration_seconds == 253
        assert vids["dQw4w9WgXcQ"].source == MetadataSource.YOUTUBE_DATA_API_V3
        assert vids["dQw4w9WgXcQ"].field_provenance["duration_seconds"].source == MetadataSource.YOUTUBE_DATA_API_V3
        assert vids["dQw4w9WgXcQ"].region_restriction is not None
        assert vids["dQw4w9WgXcQ"].region_restriction.is_allowed_in("KP") is False
        assert vids["LIVE_STREAM_01"].is_live_or_zero_duration is True

        # Second call hits fresh cache with 0 extra HTTP calls or quota spend
        calls_before_cache_hit = len(requests_seen)
        vids_cached = await provider.get_videos(["dQw4w9WgXcQ"])
        assert "dQw4w9WgXcQ" in vids_cached
        assert len(requests_seen) == calls_before_cache_hit

        # 2. Batch chunking at 50 for 105 uncached IDs -> exactly 3 HTTP requests
        requests_before_batch = len(requests_seen)
        many_ids = [f"song_{i:03d}" for i in range(105)]
        batch_result = await provider.get_videos(many_ids)
        assert len(batch_result) == 105
        assert len(requests_seen) - requests_before_batch == 3

        # 3. Podcast playlist `status.podcastStatus` & channel `relatedPlaylists.uploads`
        pls = await provider.get_playlists(["PL_PODCAST_001"])
        assert pls["PL_PODCAST_001"].is_podcast_playlist is True
        assert pls["PL_PODCAST_001"].item_count == 48

        chs = await provider.get_channels(["UC_ARTIST_001"])
        assert chs["UC_ARTIST_001"].uploads_playlist_id == "UU_ARTIST_001"


@pytest.mark.asyncio
async def test_circuit_breaker_trips_on_key_revoked_and_quota_exceeded_with_stale_fallback() -> None:
    videos_fixture = _load_fixture("videos_list.json")
    key_invalid_fixture = _load_fixture("error_key_invalid.json")
    quota_fixture = _load_fixture("error_quota_exceeded.json")
    mode = {"response": "ok"}
    http_calls = {"count": 0}

    def handler(request: httpx.Request) -> httpx.Response:
        http_calls["count"] += 1
        if mode["response"] == "ok":
            return httpx.Response(200, json=videos_fixture)
        if mode["response"] == "key_invalid":
            return httpx.Response(400, json=key_invalid_fixture)
        return httpx.Response(403, json=quota_fixture)

    clock = _FakeClock(datetime(2026, 12, 6, 18, 0, 0, tzinfo=timezone.utc))
    settings = Settings(
        data_api_enabled=True,
        youtube_data_api_key="AIzaSyFakeKeyThatMustNotAppearInLogs0000",
        data_api_cache_ttl_seconds=300,
    )
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as http_client:
        client = YouTubeDataApiClient(settings=settings, http_client=http_client, clock=clock)
        # Seed cache while healthy
        seeded = await client.list_videos(["dQw4w9WgXcQ"])
        assert seeded["dQw4w9WgXcQ"].duration_seconds == 253

        # Advance past fresh TTL (300s) but well within 30 days -> stale-but-valid
        clock.advance(minutes=10)
        mode["response"] = "key_invalid"

        # Should trip OPEN_KEY_INVALID and serve stale-but-valid cache cleanly without retrying
        stale = await client.list_videos(["dQw4w9WgXcQ"])
        assert stale["dQw4w9WgXcQ"].duration_seconds == 253
        snap = await client.diagnostics_snapshot()
        assert snap.circuit_state == CircuitBreakerState.OPEN_KEY_INVALID
        assert snap.enabled is False
        assert snap.provider_status == "degraded_fallback"
        assert "AIzaSyFakeKey" not in (snap.last_error or "")

        # Uncached video now raises KeyInvalidError immediately without hitting network
        calls_before_short_circuit = http_calls["count"]
        with pytest.raises(KeyInvalidError):
            await client.list_videos(["uncached_id_99"])
        assert http_calls["count"] == calls_before_short_circuit

        # Key rotation re-arms the breaker
        await client.rotate_api_key("ROTATED_SERVER_KEY_2")
        snap_rotated = await client.diagnostics_snapshot()
        assert snap_rotated.circuit_state == CircuitBreakerState.CLOSED
        assert snap_rotated.enabled is True

        # QuotaExceeded trips OPEN_QUOTA_EXCEEDED and recovers after midnight PT
        mode["response"] = "quota"
        with pytest.raises(QuotaExceededError):
            await client.list_videos(["uncached_id_100"])
        snap_quota = await client.diagnostics_snapshot()
        assert snap_quota.circuit_state == CircuitBreakerState.OPEN_QUOTA_EXCEEDED
        assert snap_quota.enabled is False

        clock.advance(days=1)
        snap_next_day = await client.diagnostics_snapshot()
        assert snap_next_day.circuit_state == CircuitBreakerState.CLOSED
        assert snap_next_day.enabled is True


@pytest.mark.asyncio
async def test_exponential_backoff_retries_only_5xx_and_rate_limit() -> None:
    attempts = {"count": 0}
    sleeps: list[float] = []

    async def fake_sleep(delay: float) -> None:
        sleeps.append(delay)

    def handler(request: httpx.Request) -> httpx.Response:
        attempts["count"] += 1
        if attempts["count"] == 1:
            return httpx.Response(503, json={"error": {"message": "backend error"}})
        if attempts["count"] == 2:
            return httpx.Response(
                429,
                json={"error": {"message": "rate limit", "errors": [{"reason": "rateLimitExceeded"}]}},
            )
        return httpx.Response(200, json=_load_fixture("videos_list.json"))

    settings = Settings(
        data_api_enabled=True,
        youtube_data_api_key="SERVER_KEY_OK",
        data_api_max_retries=2,
    )
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as http_client:
        client = YouTubeDataApiClient(settings=settings, http_client=http_client, sleep_fn=fake_sleep)
        res = await client.list_videos(["dQw4w9WgXcQ"])
        assert "dQw4w9WgXcQ" in res
        assert attempts["count"] == 3
        assert sleeps == [0.25, 0.5]


@pytest.mark.asyncio
async def test_singleflight_coalesces_concurrent_identical_requests() -> None:
    http_calls = {"count": 0}
    gate = asyncio.Event()

    async def handler(request: httpx.Request) -> httpx.Response:
        http_calls["count"] += 1
        await gate.wait()
        return httpx.Response(200, json=_load_fixture("videos_list.json"))

    settings = Settings(data_api_enabled=True, youtube_data_api_key="SERVER_KEY_SF")
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as http_client:
        client = YouTubeDataApiClient(settings=settings, http_client=http_client)
        t1 = asyncio.create_task(client.list_videos(["dQw4w9WgXcQ"]))
        t2 = asyncio.create_task(client.list_videos(["dQw4w9WgXcQ"]))
        await asyncio.sleep(0)
        gate.set()
        r1, r2 = await asyncio.gather(t1, t2)
        assert r1["dQw4w9WgXcQ"].duration_seconds == 253
        assert r2["dQw4w9WgXcQ"].duration_seconds == 253
        assert http_calls["count"] == 1


def test_v1_health_exposes_data_api_telemetry_without_leaking_key() -> None:
    app = create_app()
    with TestClient(app) as client:
        response = client.get("/v1/health")
    assert response.status_code == 200
    payload = response.json()
    assert payload["status"] == "ok"
    data_api = payload["data_api"]
    assert data_api is not None
    assert "enabled" in data_api
    assert "quota_estimate" in data_api
    assert "last_error" in data_api
    assert data_api["quota_estimate"]["general_limit"] >= 0
    assert data_api["quota_estimate"]["search_limit"] >= 0
    assert "api_key" not in json.dumps(payload).lower()
