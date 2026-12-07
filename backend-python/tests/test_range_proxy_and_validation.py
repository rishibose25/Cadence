"""Regression tests for AuthorizedRangeProxy and resolve-time duration validation.

Runs without any live YouTube or external network calls by using a deterministic
in-memory fake async upstream transport with controllable chunk limits, mid-stream
drops, slow reads, and virtual 3-hour byte ranges.
"""

from __future__ import annotations

import asyncio
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

try:
    import httpx
    from app.config import Settings
    from app.schemas.track import (
        PlaybackResolutionRequest,
        PlaybackStatus,
        SourceType,
        StreamQuality,
    )
    from app.services.playback_resolver import (
        LicensedCatalogPlaybackAdapter,
        ProviderAuthContext,
    )
    from app.services.range_proxy import (
        AuthorizedRangeProxy,
        InvalidRangeError,
        parse_http_range_header,
    )

    HAS_DEPS = True
except ModuleNotFoundError:
    HAS_DEPS = False


if HAS_DEPS:

    class _DroppingByteStream(httpx.AsyncByteStream):
        def __init__(
            self,
            data: bytes,
            *,
            fail_after_bytes: int | None = None,
            delay_per_chunk_s: float = 0.0,
        ) -> None:
            self._data = data
            self._fail_after = fail_after_bytes
            self._delay = delay_per_chunk_s

        async def __aiter__(self):
            delivered = 0
            step = 4096
            while delivered < len(self._data):
                if self._delay > 0:
                    await asyncio.sleep(self._delay)
                chunk = self._data[delivered : delivered + step]
                if self._fail_after is not None and delivered + len(chunk) > self._fail_after:
                    allowed = self._fail_after - delivered
                    if allowed > 0:
                        yield chunk[:allowed]
                    raise httpx.RemoteProtocolError("Simulated upstream mid-stream drop")
                delivered += len(chunk)
                yield chunk

    class FakeUpstreamRangeTransport(httpx.AsyncBaseTransport):
        """Controllable fake upstream supporting HEAD, Range 206, chunk caps, drops, and slow reads."""

        def __init__(
            self,
            *,
            total_length: int,
            byte_generator,
            max_bytes_per_request: int | None = None,
            drop_on_request_indices: dict[int, int] | None = None,
            delay_per_chunk_s: float = 0.0,
        ) -> None:
            self.total_length = total_length
            self._byte_generator = byte_generator
            self.max_bytes_per_request = max_bytes_per_request
            self.drop_on_request_indices = dict(drop_on_request_indices or {})
            self.delay_per_chunk_s = delay_per_chunk_s
            self.get_requests: list[str] = []
            self._get_counter = 0

        async def handle_async_request(self, request: httpx.Request) -> httpx.Response:
            if request.method == "HEAD":
                return httpx.Response(
                    200,
                    headers={
                        "Accept-Ranges": "bytes",
                        "Content-Type": "audio/wav",
                        "Content-Length": str(self.total_length),
                    },
                )

            range_hdr = request.headers.get("range", "")
            self.get_requests.append(range_hdr)
            req_index = self._get_counter
            self._get_counter += 1

            spec = parse_http_range_header(range_hdr, self.total_length)
            if spec is None:
                start, end = 0, self.total_length - 1
                status = 200
            else:
                start = spec.start
                end = spec.end if spec.end is not None else self.total_length - 1
                status = 206

            if self.max_bytes_per_request is not None:
                end = min(end, start + self.max_bytes_per_request - 1)

            payload = self._byte_generator(start, end)
            fail_after = self.drop_on_request_indices.get(req_index)
            headers = {
                "Accept-Ranges": "bytes",
                "Content-Type": "audio/wav",
                "Content-Length": str(len(payload)),
            }
            if status == 206:
                headers["Content-Range"] = f"bytes {start}-{end}/{self.total_length}"
            return httpx.Response(
                status,
                headers=headers,
                stream=_DroppingByteStream(
                    payload,
                    fail_after_bytes=fail_after,
                    delay_per_chunk_s=self.delay_per_chunk_s,
                ),
            )


def _deterministic_slice(start: int, end: int) -> bytes:
    return bytes(((idx * 13 + 7) & 0xFF) for idx in range(start, end + 1))


@unittest.skipUnless(HAS_DEPS, "Backend runtime dependencies (httpx/fastapi/pydantic) not installed")
class RangeProxyAndValidationTests(unittest.IsolatedAsyncioTestCase):
    async def test_proxy_headers_head_206_and_416(self) -> None:
        total = 65_536
        transport = FakeUpstreamRangeTransport(
            total_length=total,
            byte_generator=_deterministic_slice,
        )
        async with httpx.AsyncClient(transport=transport) as client:
            proxy = AuthorizedRangeProxy(http_client=client, upstream_chunk_bytes=16_384)
            probe = await proxy.probe("https://cdn.licensed-catalog.example/song.wav", track_id="licensed:s1")
            self.assertEqual(probe.total_length, total)
            self.assertTrue(probe.accept_ranges)

            plan_206 = proxy.build_plan(probe, "bytes=1024-4095")
            self.assertEqual(plan_206.status_code, 206)
            self.assertEqual(plan_206.headers["Content-Range"], f"bytes 1024-4095/{total}")
            self.assertEqual(plan_206.headers["Content-Length"], "3072")
            self.assertEqual(plan_206.headers["Accept-Ranges"], "bytes")
            self.assertEqual(plan_206.headers["X-Accel-Buffering"], "no")

            chunks = []
            async for piece in proxy.stream_bytes(
                "https://cdn.licensed-catalog.example/song.wav",
                plan_206,
                track_id="licensed:s1",
            ):
                chunks.append(piece)
            self.assertEqual(b"".join(chunks), _deterministic_slice(1024, 4095))

            with self.assertRaises(InvalidRangeError):
                proxy.build_plan(probe, f"bytes={total + 10}-")

    async def test_proxy_resumes_transparently_across_upstream_chunk_caps_and_drops(self) -> None:
        total = 65_536
        # Upstream caps every response at 12 KiB AND drops mid-stream after 5 KiB on request #1
        transport = FakeUpstreamRangeTransport(
            total_length=total,
            byte_generator=_deterministic_slice,
            max_bytes_per_request=12_288,
            drop_on_request_indices={1: 5_000},
        )
        async with httpx.AsyncClient(transport=transport) as client:
            proxy = AuthorizedRangeProxy(
                http_client=client,
                upstream_chunk_bytes=16_384,
                retry_backoff_seconds=0.0,
            )
            probe = await proxy.probe("https://cdn.licensed-catalog.example/long.wav", track_id="licensed:long")
            plan = proxy.build_plan(probe, None)
            self.assertEqual(plan.status_code, 200)
            self.assertEqual(plan.headers["Content-Length"], str(total))

            received = bytearray()
            async for piece in proxy.stream_bytes(
                "https://cdn.licensed-catalog.example/long.wav",
                plan,
                track_id="licensed:long",
            ):
                received.extend(piece)

            self.assertEqual(bytes(received), _deterministic_slice(0, total - 1))
            # Verify it resumed from cursor 12288 + 5000 = 17288 without ever restarting from byte 0
            self.assertGreaterEqual(len(transport.get_requests), 6)
            self.assertEqual(transport.get_requests[0], "bytes=0-16383")
            self.assertEqual(transport.get_requests[1], "bytes=12288-28671")
            self.assertEqual(transport.get_requests[2], "bytes=17288-33671")
            self.assertFalse(any(r.startswith("bytes=0-") for r in transport.get_requests[1:]))

    async def test_proxy_three_hour_seek_near_end_without_reading_from_zero(self) -> None:
        # Virtual 3-hour stream: 10,800s * 8,000 bytes/s = 86,400,000 bytes
        three_hours_bytes = 86_400_000
        transport = FakeUpstreamRangeTransport(
            total_length=three_hours_bytes,
            byte_generator=_deterministic_slice,
            max_bytes_per_request=8_192,
        )
        async with httpx.AsyncClient(transport=transport) as client:
            proxy = AuthorizedRangeProxy(http_client=client, upstream_chunk_bytes=16_384)
            timeout = proxy.build_timeout()
            # Ensure connect+idle timeouts are configured and total timeout is disabled
            self.assertIsNotNone(timeout.connect)
            self.assertIsNotNone(timeout.read)

            probe = await proxy.probe("https://cdn.licensed-catalog.example/3h_podcast.wav", track_id="rss:3h")
            # Seek directly to 02:59:00 -> last 12,000 bytes
            seek_start = three_hours_bytes - 12_000
            seek_end = three_hours_bytes - 1
            plan = proxy.build_plan(probe, f"bytes={seek_start}-{seek_end}")
            self.assertEqual(plan.status_code, 206)

            received = bytearray()
            async for piece in proxy.stream_bytes(
                "https://cdn.licensed-catalog.example/3h_podcast.wav",
                plan,
                track_id="rss:3h",
            ):
                received.extend(piece)

            self.assertEqual(bytes(received), _deterministic_slice(seek_start, seek_end))
            self.assertEqual(transport.get_requests[0], f"bytes={seek_start}-{seek_end}")
            self.assertFalse(any(r.startswith("bytes=0-") for r in transport.get_requests))

    async def test_resolver_prefers_full_length_and_rejects_preview_only_formats(self) -> None:
        settings = Settings(
            licensed_api_base_url="https://api.licensed-catalog.example",
            licensed_api_token="test-token",
            licensed_allowed_hosts="api.licensed-catalog.example,cdn.licensed-catalog.example",
        )
        adapter = LicensedCatalogPlaybackAdapter(settings=settings)
        req = PlaybackResolutionRequest(
            source=SourceType.LICENSED_CATALOG,
            source_id="trk_210",
            track_id="licensed:trk_210",
            quality=StreamQuality.HIGH,
            request_id="req_12345678",
            metadata_duration_seconds=210,
        )

        # Case 1: Provider supplies both a 30s preview (higher bitrate) and a 210s full format
        mixed_body = {
            "entitled": True,
            "formats": [
                {
                    "playback_uri": "https://cdn.licensed-catalog.example/preview30s.m4a",
                    "mime_type": "audio/mp4",
                    "codec": "aac",
                    "bitrate_kbps": 320,
                    "duration_seconds": 30,
                },
                {
                    "playback_uri": "https://cdn.licensed-catalog.example/full210s.m4a",
                    "mime_type": "audio/mp4",
                    "codec": "aac",
                    "bitrate_kbps": 256,
                    "duration_seconds": 210,
                },
            ],
        }
        chosen = adapter._map_provider_descriptor(req, mixed_body)
        self.assertEqual(chosen.status, PlaybackStatus.READY)
        self.assertEqual(chosen.playback_uri, "https://cdn.licensed-catalog.example/full210s.m4a")
        self.assertEqual(chosen.duration_seconds, 210)

        # Case 2: Provider supplies ONLY a 30s preview -> rejected with preview_only
        preview_only_body = {
            "entitled": True,
            "playback_uri": "https://cdn.licensed-catalog.example/preview30s.m4a",
            "mime_type": "audio/mp4",
            "codec": "aac",
            "bitrate_kbps": 128,
            "duration_seconds": 30,
        }
        rejected = adapter._map_provider_descriptor(req, preview_only_body)
        self.assertEqual(rejected.status, PlaybackStatus.UNAVAILABLE)
        self.assertEqual(rejected.error_code, "preview_only")


if __name__ == "__main__":
    unittest.main()
