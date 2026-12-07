from __future__ import annotations

from datetime import datetime, timezone
import json
import logging
import re
from typing import Any
from urllib.parse import urlparse

from app.services.url_security import redact_sensitive_text

_logger = logging.getLogger("cadence.playback_trace")
_INLINE_URL_RE = re.compile(r"https?://[^\s\"'<>]+")


def redact_url(raw_url: str | None) -> str:
    """Redacts any URL down to `scheme://host/<redacted>` (stripping paths, queries, signatures)."""
    if not raw_url or not raw_url.strip():
        return "none"
    cleaned = raw_url.strip()
    parsed = urlparse(cleaned)
    scheme = (parsed.scheme or "").lower()
    host = (parsed.hostname or "").lower()
    if scheme and host:
        return f"{scheme}://{host}/<redacted>"
    if scheme:
        return f"{scheme}://<redacted>"
    return "<redacted_url>"


def _sanitize_value(value: Any) -> Any:
    if isinstance(value, str):
        stripped = value.strip()
        if stripped.startswith(("http://", "https://")):
            return redact_url(stripped)
        scrubbed = _INLINE_URL_RE.sub(lambda m: redact_url(m.group(0)), stripped)
        return redact_sensitive_text(scrubbed)
    if isinstance(value, dict):
        return {str(k): _sanitize_value(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_sanitize_value(v) for v in value]
    return value


def emit_server_trace(
    event: str,
    *,
    track_id: str | None = None,
    upstream_status: int | None = None,
    bytes_streamed: int | None = None,
    elapsed_ms: int | None = None,
    client_disconnected: bool | None = None,
    timeout: bool | None = None,
    error: str | None = None,
    level: int = logging.INFO,
    **extra: Any,
) -> dict[str, Any]:
    """Emits a single redacted JSONL PlaybackTrace record for backend diagnostics."""
    payload: dict[str, Any] = {
        "ts_iso": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        "category": "SERVER",
        "event": event,
    }
    if track_id is not None:
        payload["track_id"] = _sanitize_value(track_id)
    if upstream_status is not None:
        payload["upstream_status"] = upstream_status
    if bytes_streamed is not None:
        payload["bytes_streamed"] = bytes_streamed
    if elapsed_ms is not None:
        payload["elapsed_ms"] = elapsed_ms
    if client_disconnected is not None:
        payload["client_disconnected"] = client_disconnected
    if timeout is not None:
        payload["timeout"] = timeout
    if error is not None:
        payload["error"] = _sanitize_value(error)
    for key, val in extra.items():
        if val is not None:
            payload[key] = _sanitize_value(val)

    _logger.log(level, json.dumps(payload, sort_keys=True, separators=(",", ":")))
    return payload
