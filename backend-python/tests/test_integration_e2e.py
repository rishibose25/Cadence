#!/usr/bin/env python3
"""
End-to-end integration tests for Cadence yt-dlp stack (E9).

Tests the full flow: Search -> Resolve -> Stream -> Podcast Episodes.
Run against a live backend (docker-compose up) with:
    pytest tests/test_integration_e2e.py -v --tb=short

Requires: BACKEND_URL environment variable (default: http://localhost:8000)
"""

from __future__ import annotations

import os
import httpx
import pytest
from typing import Any


# Configuration
BACKEND_URL = os.environ.get("BACKEND_URL", "http://localhost:8000")
TIMEOUT = 30.0


def _typed_detail(resp):
    """Typed error envelope nested under FastAPI 'detail' (or top-level)."""
    try:
        body = resp.json()
    except Exception:
        return {}
    if isinstance(body, dict) and isinstance(body.get("detail"), dict):
        return body["detail"]
    return body if isinstance(body, dict) else {}


def _skip_if_env_blocked(resp, context="resolve"):
    """Skip full-flow assertions when the hosting IP is bot-walled / network-blocked.

    Live full extraction (resolve/stream) is environment-dependent: datacenter IPs
    routinely get the YouTube bot wall. In that case the backend must still return
    a well-formed typed envelope (BotCheck/Network/...); assert that, then skip.
    On a residential/self-hosted deployment extraction succeeds and the full
    assertions in the calling test run.

    HEAD responses carry no body, so an unparseable 5xx is treated as environmental
    (upstream/gateway failure typical of the sandbox proxy).
    """
    detail = _typed_detail(resp)
    code = detail.get("code", "")
    if resp.status_code == 200:
        return
    if code in ("BotCheck", "Network", "RateLimited") and "code" in detail and "message" in detail:
        pytest.skip(f"Upstream {code} in this environment ({context}): {detail.get('message')}")
    # HEAD requests carry no body; treat 5xx upstream/gateway as environmental.
    if resp.status_code in (502, 503, 504) and not detail:
        pytest.skip(f"Upstream HTTP {resp.status_code} in this environment ({context})")
    # Fall through: calling test assertion will fail with full body.



class TestHealthEndpoints:
    """Test health and readiness endpoints."""

    def test_health_endpoint(self):
        """Basic health check."""
        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(f"{BACKEND_URL}/health")
            assert resp.status_code == 200, f"Health check failed: {resp.text}"

            data = resp.json()
            assert data["status"] == "ok"
            assert data["service"] == "cadence-backend"
            assert "ytdlp" in data
            assert data["ytdlp"]["enabled"] is True
            assert data["ytdlp"]["version"] == "2026.12.6"
            print(f"Health: {data}")

    def test_ytdlp_health_block(self):
        """Verify ytdlp health block has expected fields."""
        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(f"{BACKEND_URL}/health")
            ytdlp = resp.json()["ytdlp"]

            assert "workers_busy" in ytdlp
            assert "cache" in ytdlp
            assert "search_entries" in ytdlp["cache"]
            assert "resolve_entries" in ytdlp["cache"]
            print(f"YT-DLP Health: workers_busy={ytdlp['workers_busy']}, cache={ytdlp['cache']}")


class TestYtdlpSearch:
    """Test yt-dlp search endpoint."""

    def test_search_music(self):
        """Search for music tracks."""
        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(
                f"{BACKEND_URL}/v1/search",
                params={"q": "radiohead creep", "kind": "music", "limit": 5},
            )
            assert resp.status_code == 200, f"Search failed: {resp.text}"

            data = resp.json()
            assert data["query"] == "radiohead creep"
            assert data["kind"] == "music"
            assert "items" in data
            assert len(data["items"]) > 0

            # Verify first item structure (SearchItem schema in app/schemas/ytdlp.py)
            item = data["items"][0]
            assert item["video_id"] is not None
            assert len(item["video_id"]) == 11  # YouTube video ID
            assert item["result_type"] in ("track", "episode")
            assert item["kind"] == "music"
            assert item["title"]
            print(f"Music search: found {len(data['items'])} items, first={item['title']}")

    def test_search_podcast(self):
        """Search for podcast content."""
        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(
                f"{BACKEND_URL}/v1/search",
                params={"q": "joe rogan", "kind": "podcast", "limit": 5},
            )
            assert resp.status_code == 200, f"Search failed: {resp.text}"

            data = resp.json()
            assert data["kind"] == "podcast"
            assert "items" in data
            if data["items"]:
                item = data["items"][0]
                assert item["kind"] == "podcast"
                print(f"Podcast search: found {len(data['items'])} items, first={item['title']}")

    def test_search_all(self):
        """Search with kind=all (default)."""
        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(
                f"{BACKEND_URL}/v1/search",
                params={"q": "never gonna give you up", "limit": 3},
            )
            assert resp.status_code == 200
            data = resp.json()
            assert data["kind"] == "all"
            assert len(data["items"]) > 0
            print(f"All search: found {len(data['items'])} items")

    def test_search_sort_recent(self):
        """Test sort=recent (may return 501 UNVERIFIED)."""
        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(
                f"{BACKEND_URL}/v1/search",
                params={"q": "radiohead", "sort": "recent", "limit": 3},
            )
            # May be 200 or 501 depending on yt-dlp version support
            if resp.status_code == 501:
                pytest.skip("sort=recent not implemented (UNVERIFIED U11)")
            assert resp.status_code == 200
            data = resp.json()
            assert data["sort"] == "recent"
            print(f"Recent sort: {resp.status_code}")


class TestYtdlpResolve:
    """Test yt-dlp metadata resolution."""

    def test_resolve_metadata(self):
        """Resolve metadata for a known video."""
        video_id = "YE7VzlLtp-4"  # Radiohead - Creep

        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(
                f"{BACKEND_URL}/v1/stream/{video_id}",
                params={"metadata_only": "true", "kind": "music", "quality": "high"},
            )
            _skip_if_env_blocked(resp, "resolve")
            assert resp.status_code == 200, f"Resolve failed: {resp.text}"

            data = resp.json()
            assert data["video_id"] == video_id
            assert data["kind"] == "music"
            assert data["codec"] in ("opus", "aac")  # Preferred codecs
            assert data["container"] in ("webm", "m4a")
            assert data["duration_s"] > 0
            assert data["expires_at"]
            assert data["resolver_version"]
            assert data["quality"] == "high"
            print(f"Resolve: codec={data['codec']}, bitrate={data.get('bitrate_kbps')}kbps, duration={data['duration_s']}s")

    def test_resolve_podcast_kind(self):
        """Resolve with kind=podcast for long-form content."""
        video_id = "dQw4w9WgXcQ"  # Rick Astley - Never Gonna Give You Up

        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(
                f"{BACKEND_URL}/v1/stream/{video_id}",
                params={"metadata_only": "true", "kind": "podcast", "quality": "high"},
            )
            _skip_if_env_blocked(resp, "resolve podcast kind")
            assert resp.status_code == 200
            data = resp.json()
            assert data["kind"] == "podcast"
            print(f"Podcast kind resolve: codec={data['codec']}")

    def test_resolve_quality_tiers(self):
        """Test different quality tiers."""
        video_id = "YE7VzlLtp-4"

        for quality in ("low", "normal", "high", "best"):
            with httpx.Client(timeout=TIMEOUT) as client:
                resp = client.get(
                    f"{BACKEND_URL}/v1/stream/{video_id}",
                    params={"metadata_only": "true", "quality": quality},
                )
                _skip_if_env_blocked(resp, f"resolve quality={quality}")
                assert resp.status_code == 200, f"Quality {quality} failed"
                data = resp.json()
                assert data["quality"] == quality
                print(f"  Quality {quality}: bitrate={data.get('bitrate_kbps')}kbps")


class TestYtdlpStream:
    """Test yt-dlp streaming (Range requests)."""

    def test_stream_head_probe(self):
        """HEAD request to probe stream."""
        video_id = "YE7VzlLtp-4"

        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.head(
                f"{BACKEND_URL}/v1/stream/{video_id}",
                params={"kind": "music", "quality": "high"},
            )
            _skip_if_env_blocked(resp, "stream HEAD")
            # HEAD may return 200 or 206 depending on implementation
            assert resp.status_code in (200, 206), f"HEAD probe failed: {resp.status_code}"
            assert "content-type" in resp.headers
            assert "accept-ranges" in resp.headers
            assert resp.headers["accept-ranges"] == "bytes"
            print(f"HEAD probe: status={resp.status_code}, content-type={resp.headers.get('content-type')}, accept-ranges={resp.headers.get('accept-ranges')}")

    def test_stream_range_request(self):
        """GET with Range header for partial content."""
        video_id = "YE7VzlLtp-4"

        with httpx.Client(timeout=TIMEOUT) as client:
            # First get metadata to know content length
            meta_resp = client.get(
                f"{BACKEND_URL}/v1/stream/{video_id}",
                params={"metadata_only": "true"},
            )
            _skip_if_env_blocked(meta_resp, "stream metadata")
            assert meta_resp.status_code == 200
            content_length = meta_resp.json().get("content_length")
            if not content_length:
                pytest.skip("No content_length in metadata")

            # Request first 10KB
            range_header = f"bytes=0-10239"
            resp = client.get(
                f"{BACKEND_URL}/v1/stream/{video_id}",
                params={"kind": "music", "quality": "high"},
                headers={"Range": range_header},
            )
            assert resp.status_code == 206, f"Range request failed: {resp.status_code} {resp.text}"
            assert "content-range" in resp.headers
            assert resp.headers["content-range"].startswith("bytes 0-10239/")
            assert len(resp.content) == 10240
            print(f"Range request: {resp.headers['content-range']}, bytes={len(resp.content)}")

    def test_stream_resume(self):
        """Test resume capability (multiple range requests)."""
        video_id = "YE7VzlLtp-4"

        with httpx.Client(timeout=TIMEOUT) as client:
            # Get total length
            meta_resp = client.get(
                f"{BACKEND_URL}/v1/stream/{video_id}",
                params={"metadata_only": "true"},
            )
            _skip_if_env_blocked(meta_resp, "stream resume metadata")
            content_length = meta_resp.json().get("content_length")
            if not content_length or content_length < 50000:
                pytest.skip("Content too short for resume test")

            # Request chunk 1
            chunk1 = client.get(
                f"{BACKEND_URL}/v1/stream/{video_id}",
                headers={"Range": "bytes=0-10239"},
                params={"quality": "high"},
            )
            assert chunk1.status_code == 206
            assert len(chunk1.content) == 10240

            # Request chunk 2 (resume)
            chunk2 = client.get(
                f"{BACKEND_URL}/v1/stream/{video_id}",
                headers={"Range": "bytes=10240-20479"},
                params={"quality": "high"},
            )
            assert chunk2.status_code == 206
            assert len(chunk2.content) == 10240
            print(f"Resume test: chunk1={len(chunk1.content)} bytes, chunk2={len(chunk2.content)} bytes")


class TestYtdlpPodcastEpisodes:
    """Test yt-dlp podcast episodes extraction."""

    def test_podcast_episodes(self):
        """Fetch episodes for a known playlist."""
        # Real playlist verified live 2026-12-15 via flat extraction
        # ("Lofi Loft", RDCLAK5uy_kb...). The previous PLrAXtm... ID was fabricated
        # and correctly returned "The playlist does not exist".
        playlist_id = "RDCLAK5uy_kb7EBi6y3GrtJri4_ZH56Ms786DFEimbM"

        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(
                f"{BACKEND_URL}/v1/podcasts/{playlist_id}/episodes",
                params={"limit": 10},
            )
            # May fail if playlist is region-locked or private
            if resp.status_code == 404:
                pytest.skip("Playlist not found or region-locked")
            _skip_if_env_blocked(resp, "podcast episodes")
            assert resp.status_code == 200, f"Episodes failed: {resp.status_code} {resp.text}"

            data = resp.json()
            assert data["playlist_id"] == playlist_id
            assert "episodes" in data
            assert isinstance(data["episodes"], list)
            print(f"Podcast episodes: playlist={data['playlist_id']}, title={data.get('title')}, episodes={len(data['episodes'])}")

            if data["episodes"]:
                ep = data["episodes"][0]
                assert ep["video_id"]
                assert ep["title"]
                assert "duration_s" in ep  # EpisodeItem schema field (may be null for flat entries)
                print(f"  First episode: {ep['title']} ({ep.get('duration_s')}s)")


class TestErrorHandling:
    """Test error responses match ErrorEnvelope schema."""

    def test_invalid_video_id(self):
        """Invalid video ID returns 422/400 with ErrorEnvelope."""
        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(
                f"{BACKEND_URL}/v1/stream/invalid_id",
                params={"metadata_only": "true"},
            )
            assert resp.status_code in (400, 422)
            # Typed errors are FastAPI HTTPExceptions: envelope nested under "detail".
            data = resp.json().get("detail", resp.json())
            assert "code" in data
            assert "message" in data
            assert "recovery_action" in data
            assert "retryable" in data
            assert "request_id" in data
            print(f"Invalid ID error: {data['code']} - {data['message']}")

    def test_not_found_video(self):
        """Non-existent video returns 404 with ErrorEnvelope."""
        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(
                f"{BACKEND_URL}/v1/stream/aaaaaaaaaaa",  # Invalid but valid format
                params={"metadata_only": "true"},
            )
            # Could be 404 or 422 depending on yt-dlp behavior
            assert resp.status_code in (404, 422, 503)
            data = resp.json().get("detail", resp.json())
            assert "code" in data
            print(f"Not found error: {data['code']} - {data['message']}")


class TestCacheBehavior:
    """Test cache headers and behavior."""

    def test_search_cache_headers(self):
        """Search responses should have cache indicators."""
        with httpx.Client(timeout=TIMEOUT) as client:
            # First request
            resp1 = client.get(f"{BACKEND_URL}/v1/search", params={"q": "test cache", "limit": 1})
            assert resp1.status_code == 200
            data1 = resp1.json()

            # Second request (should be cached)
            resp2 = client.get(f"{BACKEND_URL}/v1/search", params={"q": "test cache", "limit": 1})
            assert resp2.status_code == 200
            data2 = resp2.json()

            # At least one should be cached
            assert data1["cached"] or data2["cached"]
            print(f"Cache test: first_cached={data1['cached']}, second_cached={data2['cached']}")

    def test_resolve_cache_headers(self):
        """Resolve responses should have expiry info."""
        video_id = "YE7VzlLtp-4"

        with httpx.Client(timeout=TIMEOUT) as client:
            resp = client.get(
                f"{BACKEND_URL}/v1/stream/{video_id}",
                params={"metadata_only": "true"},
            )
            _skip_if_env_blocked(resp, "resolve cache")
            assert resp.status_code == 200
            data = resp.json()
            assert "expires_at" in data
            assert "resolved_at" in data
            print(f"Resolve cache: resolved_at={data['resolved_at']}, expires_at={data['expires_at']}")


def run_all_tests():
    """Run all integration tests and print summary."""
    import subprocess
    result = subprocess.run(
        ["pytest", __file__, "-v", "--tb=short"],
        capture_output=True,
        text=True,
    )
    print(result.stdout)
    if result.stderr:
        print("STDERR:", result.stderr)
    return result.returncode


if __name__ == "__main__":
    import sys
    sys.exit(run_all_tests())