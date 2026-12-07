"""Authorized HTTP Range streaming proxy for compliant audio providers.

Strictly proxies ONLY validated, authorized HTTPS audio URLs (never YouTube/InnerTube
streams and never private/loopback SSRF targets). Enforces:
- Exact HTTP Range semantics (`206 Partial Content`, `Content-Range`, `Content-Length`,
  `Accept-Ranges: bytes`, `HEAD`, and `416 Range Not Satisfiable`).
- Bounded upstream chunked Range requests so upstream per-request byte caps cannot
  silently truncate long songs or 3-hour podcasts.
- Transparent upstream resume from the exact last delivered byte on premature EOF,
  connection reset, or chunk read error (never restarting from byte 0).
- Connect + per-chunk idle read timeouts ONLY (no total transfer timeout).
- Response buffering disabled (`X-Accel-Buffering: no`, `Cache-Control: no-store`).
"""

from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator
from dataclasses import dataclass
import logging
import re
import time

import httpx

from app.services.playback_trace import emit_server_trace

_RANGE_RE = re.compile(r"^bytes=(\d*)-(\d*)$")
_CONTENT_RANGE_RE = re.compile(r"^bytes\s+(\d+)-(\d+)/(\d+|\*)$", re.IGNORECASE)

DEFAULT_UPSTREAM_CHUNK_BYTES = 2 * 1024 * 1024  # 2 MiB bounded upstream chunk
DEFAULT_CONNECT_TIMEOUT_SECONDS = 10.0
DEFAULT_IDLE_READ_TIMEOUT_SECONDS = 25.0
DEFAULT_MAX_RESUME_ATTEMPTS = 3


class InvalidRangeError(ValueError):
    """Raised when a client supplies an invalid or unsatisfiable HTTP Range header."""

    def __init__(self, message: str, total_length: int | None = None) -> None:
        super().__init__(message)
        self.total_length = total_length


class UpstreamProxyError(RuntimeError):
    """Raised when the authorized upstream fails unrecoverably."""

    def __init__(self, status_code: int, message: str) -> None:
        super().__init__(message)
        self.status_code = status_code


@dataclass(frozen=True)
class ByteRangeSpec:
    start: int
    end: int | None  # inclusive; None means to end of resource

    @property
    def is_bounded(self) -> bool:
        return self.end is not None


@dataclass(frozen=True)
class UpstreamProbeResult:
    total_length: int | None
    content_type: str
    accept_ranges: bool
    status_code: int


@dataclass(frozen=True)
class ProxyStreamPlan:
    status_code: int
    headers: dict[str, str]
    start_byte: int
    end_byte: int | None  # inclusive when known
    total_length: int | None
    content_type: str


def parse_http_range_header(
    range_header: str | None,
    total_length: int | None,
) -> ByteRangeSpec | None:
    """Parses a single-range `Range: bytes=...` header against optional total_length."""
    if not range_header or not range_header.strip():
        return None

    cleaned = range_header.strip()
    if "," in cleaned:
        raise InvalidRangeError("Multi-range requests are not supported.", total_length)

    match = _RANGE_RE.fullmatch(cleaned)
    if not match:
        raise InvalidRangeError("Malformed Range header.", total_length)

    start_raw, end_raw = match.group(1), match.group(2)
    if not start_raw and not end_raw:
        raise InvalidRangeError("Empty Range bounds.", total_length)

    if not start_raw:
        # Suffix range: bytes=-N
        suffix = int(end_raw)
        if suffix <= 0:
            raise InvalidRangeError("Suffix range must be positive.", total_length)
        if total_length is None:
            raise InvalidRangeError("Suffix range requires known total length.", total_length)
        if total_length == 0:
            raise InvalidRangeError("Resource is empty.", total_length)
        start = max(0, total_length - suffix)
        return ByteRangeSpec(start=start, end=total_length - 1)

    start = int(start_raw)
    if total_length is not None and start >= total_length:
        raise InvalidRangeError(
            f"Requested start byte {start} exceeds resource length {total_length}.",
            total_length,
        )

    if not end_raw:
        end = (total_length - 1) if (total_length is not None and total_length > 0) else None
        return ByteRangeSpec(start=start, end=end)

    end = int(end_raw)
    if end < start:
        raise InvalidRangeError("Range end must be >= start.", total_length)
    if total_length is not None and total_length > 0:
        end = min(end, total_length - 1)
    return ByteRangeSpec(start=start, end=end)


def parse_total_length_from_headers(headers: httpx.Headers) -> int | None:
    """Extracts total resource byte length from Content-Range or Content-Length."""
    content_range = headers.get("content-range")
    if content_range:
        match = _CONTENT_RANGE_RE.fullmatch(content_range.strip())
        if match and match.group(3) != "*":
            return int(match.group(3))
    content_length = headers.get("content-length")
    if content_length and content_length.strip().isdigit():
        return int(content_length.strip())
    return None


class AuthorizedRangeProxy:
    """Range-accurate, chunk-resuming streaming proxy for authorized audio sources."""

    def __init__(
        self,
        *,
        http_client: httpx.AsyncClient | None = None,
        upstream_chunk_bytes: int = DEFAULT_UPSTREAM_CHUNK_BYTES,
        connect_timeout_seconds: float = DEFAULT_CONNECT_TIMEOUT_SECONDS,
        idle_read_timeout_seconds: float = DEFAULT_IDLE_READ_TIMEOUT_SECONDS,
        max_resume_attempts: int = DEFAULT_MAX_RESUME_ATTEMPTS,
        retry_backoff_seconds: float = 0.05,
    ) -> None:
        self._injected_client = http_client
        self.upstream_chunk_bytes = max(1024, int(upstream_chunk_bytes))
        self.connect_timeout_seconds = float(connect_timeout_seconds)
        self.idle_read_timeout_seconds = float(idle_read_timeout_seconds)
        self.max_resume_attempts = max(1, int(max_resume_attempts))
        self.retry_backoff_seconds = max(0.0, float(retry_backoff_seconds))

    def build_timeout(self) -> httpx.Timeout:
        """Connect + per-chunk idle read/write timeout ONLY — no total-duration deadline."""
        return httpx.Timeout(
            timeout=None,
            connect=self.connect_timeout_seconds,
            read=self.idle_read_timeout_seconds,
            write=self.idle_read_timeout_seconds,
            pool=self.connect_timeout_seconds,
        )

    async def probe(
        self,
        upstream_url: str,
        *,
        track_id: str | None = None,
        extra_headers: dict[str, str] | None = None,
    ) -> UpstreamProbeResult:
        headers = dict(extra_headers or {})
        client, owns_client = self._acquire_client()
        try:
            resp = await client.head(upstream_url, headers=headers, timeout=self.build_timeout())
            if resp.status_code == 405 or (
                resp.status_code in (200, 206) and parse_total_length_from_headers(resp.headers) is None
            ):
                # Fallback to a 1-byte Range probe when HEAD is unsupported or omits length.
                probe_headers = {**headers, "Range": "bytes=0-0"}
                async with client.stream(
                    "GET",
                    upstream_url,
                    headers=probe_headers,
                    timeout=self.build_timeout(),
                ) as get_resp:
                    if get_resp.status_code >= 400:
                        raise UpstreamProxyError(
                            get_resp.status_code,
                            f"Upstream probe returned HTTP {get_resp.status_code}.",
                        )
                    total = parse_total_length_from_headers(get_resp.headers)
                    ctype = get_resp.headers.get("content-type", "application/octet-stream")
                    accept_ranges = (
                        get_resp.status_code == 206
                        or get_resp.headers.get("accept-ranges", "").lower() == "bytes"
                    )
                    return UpstreamProbeResult(
                        total_length=total,
                        content_type=ctype,
                        accept_ranges=accept_ranges,
                        status_code=get_resp.status_code,
                    )

            if resp.status_code >= 400:
                raise UpstreamProxyError(
                    resp.status_code,
                    f"Upstream HEAD returned HTTP {resp.status_code}.",
                )
            total = parse_total_length_from_headers(resp.headers)
            ctype = resp.headers.get("content-type", "application/octet-stream")
            accept_ranges = resp.headers.get("accept-ranges", "").lower() == "bytes"
            return UpstreamProbeResult(
                total_length=total,
                content_type=ctype,
                accept_ranges=accept_ranges,
                status_code=resp.status_code,
            )
        except httpx.HTTPError as exc:
            emit_server_trace(
                "proxy_probe_error",
                track_id=track_id,
                error=f"{type(exc).__name__}: {exc}",
                level=logging.WARNING,
            )
            raise UpstreamProxyError(502, f"Upstream probe failed: {type(exc).__name__}") from exc
        finally:
            if owns_client:
                await client.aclose()

    def build_plan(
        self,
        probe: UpstreamProbeResult,
        range_header: str | None,
    ) -> ProxyStreamPlan:
        total = probe.total_length
        spec = parse_http_range_header(range_header, total)
        base_headers: dict[str, str] = {
            "Accept-Ranges": "bytes",
            "Content-Type": probe.content_type,
            "Cache-Control": "no-store",
            "X-Accel-Buffering": "no",
        }

        if spec is None:
            end_byte = (total - 1) if (total is not None and total > 0) else None
            if total is not None:
                base_headers["Content-Length"] = str(total)
            return ProxyStreamPlan(
                status_code=200,
                headers=base_headers,
                start_byte=0,
                end_byte=end_byte,
                total_length=total,
                content_type=probe.content_type,
            )

        start = spec.start
        end = spec.end
        if end is None and total is not None and total > 0:
            end = total - 1
        if end is not None and total is not None:
            length = (end - start) + 1
            base_headers["Content-Range"] = f"bytes {start}-{end}/{total}"
            base_headers["Content-Length"] = str(length)
        elif end is not None:
            length = (end - start) + 1
            base_headers["Content-Range"] = f"bytes {start}-{end}/*"
            base_headers["Content-Length"] = str(length)
        return ProxyStreamPlan(
            status_code=206,
            headers=base_headers,
            start_byte=start,
            end_byte=end,
            total_length=total,
            content_type=probe.content_type,
        )

    async def stream_bytes(
        self,
        upstream_url: str,
        plan: ProxyStreamPlan,
        *,
        track_id: str | None = None,
        extra_headers: dict[str, str] | None = None,
    ) -> AsyncIterator[bytes]:
        """Streams exact bytes [plan.start_byte, plan.end_byte] using bounded upstream ranges
        and transparent resume from the last delivered byte on premature EOF or read errors."""
        started = time.monotonic()
        cursor = plan.start_byte
        target_end = plan.end_byte
        delivered_total = 0
        consecutive_zero_progress = 0
        client, owns_client = self._acquire_client()
        base_headers = dict(extra_headers or {})

        emit_server_trace(
            "proxy_stream_start",
            track_id=track_id,
            requested_range=(
                f"bytes={plan.start_byte}-{plan.end_byte}"
                if plan.end_byte is not None
                else f"bytes={plan.start_byte}-"
            ),
            total_length=plan.total_length,
            upstream_url=upstream_url,
        )

        try:
            while target_end is None or cursor <= target_end:
                chunk_end = cursor + self.upstream_chunk_bytes - 1
                if target_end is not None:
                    chunk_end = min(chunk_end, target_end)

                req_headers = {**base_headers, "Range": f"bytes={cursor}-{chunk_end}"}
                progress_this_attempt = 0

                try:
                    async with client.stream(
                        "GET",
                        upstream_url,
                        headers=req_headers,
                        timeout=self.build_timeout(),
                    ) as resp:
                        if resp.status_code == 416:
                            if target_end is None:
                                break
                            raise UpstreamProxyError(416, "Upstream returned 416 before expected end.")
                        if resp.status_code not in (200, 206):
                            raise UpstreamProxyError(
                                resp.status_code,
                                f"Upstream chunk request returned HTTP {resp.status_code}.",
                            )

                        # If upstream ignored Range and returned 200 from byte 0, skip already-delivered prefix.
                        skip_prefix = cursor if resp.status_code == 200 else 0

                        async for piece in resp.aiter_bytes(chunk_size=65536):
                            if not piece:
                                continue
                            if skip_prefix > 0:
                                if len(piece) <= skip_prefix:
                                    skip_prefix -= len(piece)
                                    continue
                                piece = piece[skip_prefix:]
                                skip_prefix = 0

                            if target_end is not None:
                                remaining = (target_end - cursor) + 1
                                if remaining <= 0:
                                    break
                                if len(piece) > remaining:
                                    piece = piece[:remaining]

                            cursor += len(piece)
                            delivered_total += len(piece)
                            progress_this_attempt += len(piece)
                            yield piece

                            if target_end is not None and cursor > target_end:
                                break

                        if target_end is None:
                            # Unknown total length: stop cleanly if upstream delivered fewer bytes than chunk window.
                            if progress_this_attempt < self.upstream_chunk_bytes:
                                break

                except asyncio.CancelledError:
                    emit_server_trace(
                        "proxy_client_disconnect",
                        track_id=track_id,
                        bytes_delivered=delivered_total,
                        elapsed_ms=int((time.monotonic() - started) * 1000),
                        client_disconnected=True,
                        level=logging.WARNING,
                    )
                    raise
                except (httpx.ReadTimeout, httpx.RemoteProtocolError, httpx.ReadError, httpx.ConnectError) as exc:
                    emit_server_trace(
                        "proxy_upstream_drop_resume",
                        track_id=track_id,
                        resume_cursor=cursor,
                        bytes_delivered=delivered_total,
                        error=f"{type(exc).__name__}: {exc}",
                        timeout=isinstance(exc, httpx.ReadTimeout),
                        level=logging.WARNING,
                    )
                    if progress_this_attempt == 0:
                        consecutive_zero_progress += 1
                    else:
                        consecutive_zero_progress = 0
                    if consecutive_zero_progress >= self.max_resume_attempts:
                        raise UpstreamProxyError(
                            502,
                            f"Upstream aborted repeatedly at byte {cursor} after {consecutive_zero_progress} attempts.",
                        ) from exc
                    if self.retry_backoff_seconds > 0:
                        await asyncio.sleep(self.retry_backoff_seconds * consecutive_zero_progress)
                    continue

                if progress_this_attempt > 0:
                    consecutive_zero_progress = 0
                else:
                    consecutive_zero_progress += 1
                    emit_server_trace(
                        "proxy_upstream_empty_chunk",
                        track_id=track_id,
                        resume_cursor=cursor,
                        attempt=consecutive_zero_progress,
                        level=logging.WARNING,
                    )
                    if consecutive_zero_progress >= self.max_resume_attempts:
                        raise UpstreamProxyError(
                            502,
                            f"Upstream stopped delivering bytes at offset {cursor} (expected end {target_end}).",
                        )
                    if self.retry_backoff_seconds > 0:
                        await asyncio.sleep(self.retry_backoff_seconds * consecutive_zero_progress)

            emit_server_trace(
                "proxy_stream_complete",
                track_id=track_id,
                bytes_delivered=delivered_total,
                elapsed_ms=int((time.monotonic() - started) * 1000),
            )
        finally:
            if owns_client:
                await client.aclose()

    def _acquire_client(self) -> tuple[httpx.AsyncClient, bool]:
        if self._injected_client is not None:
            return self._injected_client, False
        return (
            httpx.AsyncClient(
                timeout=self.build_timeout(),
                follow_redirects=False,
            ),
            True,
        )
