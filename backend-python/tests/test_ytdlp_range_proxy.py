"""Tests for yt-dlp range proxy (E3).

Uses a fake upstream HTTP server (no live YouTube calls).
"""

import pytest
from unittest.mock import AsyncMock, MagicMock, patch, Mock

import httpx
from app.config import Settings
from app.services.ytdlp.ytdlp_proxy import (
    YtdlpRangeProxy,
    UpstreamProxyError,
    InvalidRangeError,
    parse_http_range_header,
    parse_total_length_from_headers,
    _is_youtube_upstream,
)
from app.schemas.ytdlp import ResolvedStream
from datetime import datetime, timezone


@pytest.fixture
def settings():
    return Settings(
        ytdlp_enabled=True,
        ytdlp_workers=1,
        ytdlp_request_timeout_s=5.0,
        ytdlp_socket_timeout_s=10.0,
    )


@pytest.fixture
def mock_resolved():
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
        expires_at=datetime.now(timezone.utc).replace(year=2027),
        resolver_version="2026.12.6",
        resolved_at=datetime.now(timezone.utc),
        quality="high",
        mime_type="audio/webm",
        upstream_url="https://rr3---sn-5goezn7k.googlevideo.com/videoplayback?expire=12345&key=value",
        upstream_headers={"User-Agent": "yt-dlp", "Accept": "*/*"},
    )


class TestParseRangeHeader:
    def test_parse_simple_range(self):
        spec = parse_http_range_header("bytes=0-1023", 2048)
        assert spec.start == 0
        assert spec.end == 1023

    def test_parse_open_ended_range(self):
        spec = parse_http_range_header("bytes=1024-", 2048)
        assert spec.start == 1024
        assert spec.end == 2047

    def test_parse_suffix_range(self):
        spec = parse_http_range_header("bytes=-500", 2048)
        assert spec.start == 1548
        assert spec.end == 2047

    def test_parse_no_range(self):
        spec = parse_http_range_header(None, 2048)
        assert spec is None

    def test_parse_multirange_rejected(self):
        with pytest.raises(InvalidRangeError):
            parse_http_range_header("bytes=0-500,600-1000", 2048)

    def test_parse_start_exceeds_length(self):
        with pytest.raises(InvalidRangeError) as exc:
            parse_http_range_header("bytes=3000-4000", 2048)
        assert exc.value.total_length == 2048


class TestParseTotalLength:
    def test_from_content_range(self):
        headers = httpx.Headers({"content-range": "bytes 0-1023/2048"})
        total = parse_total_length_from_headers(headers)
        assert total == 2048

    def test_from_content_length(self):
        headers = httpx.Headers({"content-length": "2048"})
        total = parse_total_length_from_headers(headers)
        assert total == 2048

    def test_missing(self):
        headers = httpx.Headers({})
        total = parse_total_length_from_headers(headers)
        assert total is None


class TestYoutubeUpstreamHost:
    def test_googlevideo(self):
        assert _is_youtube_upstream("googlevideo.com")
        assert _is_youtube_upstream("rr3---sn-5goezn7k.googlevideo.com")

    def test_youtube_domains(self):
        assert _is_youtube_upstream("youtube.com")
        assert _is_youtube_upstream("music.youtube.com")

    def test_unknown_rejected(self):
        assert not _is_youtube_upstream("evil.com")
        assert not _is_youtube_upstream("localhost")


class TestYtdlpRangeProxy:
    @pytest.fixture
    def proxy(self, settings):
        return YtdlpRangeProxy(settings=settings)

    def test_build_timeout_no_total_deadline(self, proxy):
        timeout = proxy.build_timeout()
        assert timeout.connect == 10.0
        assert timeout.read == 25.0
        assert timeout.write == 25.0
        assert timeout.pool == 10.0

    @pytest.mark.asyncio
    async def test_probe_head_success(self, proxy, mock_resolved):
        mock_client = Mock()
        mock_resp = AsyncMock()
        mock_resp.status_code = 200
        mock_resp.headers = {"content-length": "4260000", "content-type": "audio/webm", "accept-ranges": "bytes"}
        mock_client.head = AsyncMock(return_value=mock_resp)

        probe = await proxy.probe(mock_resolved, track_id="test", _client=mock_client)

        assert probe.total_length == 4260000
        assert probe.content_type == "audio/webm"
        assert probe.accept_ranges is True

    @pytest.mark.asyncio
    async def test_probe_head_fallback_to_range(self, proxy, mock_resolved):
        mock_client = Mock()

        # HEAD returns 405 (not allowed)
        head_resp = AsyncMock()
        head_resp.status_code = 405
        mock_client.head = AsyncMock(return_value=head_resp)

        # Range GET succeeds - stream() returns an async context manager
        get_resp = AsyncMock()
        get_resp.status_code = 206
        get_resp.headers = {"content-range": "bytes 0-0/4260000", "content-type": "audio/webm", "accept-ranges": "bytes"}

        stream_cm = AsyncMock()
        stream_cm.__aenter__.return_value = get_resp
        stream_cm.__aexit__.return_value = None

        # mock_client.stream returns the async context manager directly
        mock_client.stream = Mock(return_value=stream_cm)

        probe = await proxy.probe(mock_resolved, track_id="test", _client=mock_client)

        assert probe.total_length == 4260000
        assert probe.accept_ranges is True

    @pytest.mark.asyncio
    async def test_probe_unexpected_host_rejected(self, proxy):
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
            expires_at=datetime.now(timezone.utc).replace(year=2027),
            resolver_version="2026.12.6",
            resolved_at=datetime.now(timezone.utc),
            quality="high",
            mime_type="audio/webm",
            upstream_url="https://evil.com/video",
            upstream_headers={},
        )

        with pytest.raises(UpstreamProxyError) as exc:
            await proxy.probe(resolved, track_id="test")
        assert exc.value.status_code == 502

    def test_build_plan_full_content(self, proxy):
        probe = MagicMock(total_length=4260000, content_type="audio/webm", accept_ranges=True)
        plan = proxy.build_plan(probe, None)

        assert plan.status_code == 200
        assert plan.start_byte == 0
        assert plan.end_byte == 4259999
        assert plan.headers["Content-Length"] == "4260000"
        assert plan.headers["Accept-Ranges"] == "bytes"

    def test_build_plan_range_request(self, proxy):
        probe = MagicMock(total_length=4260000, content_type="audio/webm", accept_ranges=True)
        plan = proxy.build_plan(probe, "bytes=1000-1999")

        assert plan.status_code == 206
        assert plan.start_byte == 1000
        assert plan.end_byte == 1999
        assert plan.headers["Content-Range"] == "bytes 1000-1999/4260000"
        assert plan.headers["Content-Length"] == "1000"

    def test_build_plan_invalid_range(self, proxy):
        probe = MagicMock(total_length=1000, content_type="audio/webm", accept_ranges=True)
        with pytest.raises(InvalidRangeError):
            proxy.build_plan(probe, "bytes=2000-3000")