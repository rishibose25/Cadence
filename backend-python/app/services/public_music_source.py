"""Authorized public music streaming adapter (Audius Public API + iTunes Preview Lookup).

Provides documented, zero-key HTTPS audio stream resolution for `audius:*` (full-length
artist-authorized streams) and `itunes:*` (official AAC preview streams) while keeping
YouTube Data API v3 strictly metadata-only.
"""

from __future__ import annotations

import time
from typing import Any

import httpx

from app.schemas.track import (
    PlaybackMode,
    PlaybackResolution,
    PlaybackResolutionRequest,
    PlaybackStatus,
    SourceType,
)
from app.services.url_security import (
    InvalidPlaybackHostError,
    validate_authorized_tls_uri,
    validate_safe_identifier,
)

AUDIUS_API_BASE = "https://api.audius.co/v1"
AUDIUS_APP_NAME = "Cadence"
ITUNES_LOOKUP_BASE = "https://itunes.apple.com/lookup"

PUBLIC_AUDIO_ALLOWED_HOSTS: frozenset[str] = frozenset(
    {
        "api.audius.co",
        "audio-ssl.itunes.apple.com",
        "mzstatic.com",
    }
)


class AuthorizedPublicStreamAdapter:
    """Resolves `audius:*` and `itunes:*` track IDs to validated official HTTPS audio URLs."""

    source_type = SourceType.LICENSED_CATALOG
    allowed_playback_hosts: frozenset[str] = PUBLIC_AUDIO_ALLOWED_HOSTS

    def __init__(
        self,
        timeout_seconds: float = 8.0,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self._timeout_seconds = timeout_seconds
        self._http_client = http_client

    async def resolve_playback(
        self,
        req: PlaybackResolutionRequest,
        auth_context: Any = None,
    ) -> PlaybackResolution:
        track_id = req.track_id.strip()
        if track_id.startswith("audius:"):
            return self._resolve_audius(req)
        if track_id.startswith("itunes:"):
            return await self._resolve_itunes(req)
        return PlaybackResolution(
            request_id=req.request_id,
            track_id=req.track_id,
            source=req.source,
            source_id=req.source_id,
            status=PlaybackStatus.UNSUPPORTED_SOURCE,
            playback_mode=PlaybackMode.NONE,
            quality=req.quality,
            error_code="unsupported_public_source",
            error_message="Track ID does not belong to a supported authorized public streaming catalog.",
        )

    def _resolve_audius(self, req: PlaybackResolutionRequest) -> PlaybackResolution:
        raw_id = req.track_id.removeprefix("audius:").strip() or req.source_id.strip()
        safe_id = validate_safe_identifier(raw_id, "audius_track_id")
        stream_uri = f"{AUDIUS_API_BASE}/tracks/{safe_id}/stream?app_name={AUDIUS_APP_NAME}"
        validated = validate_authorized_tls_uri(
            stream_uri,
            allowed_hosts=frozenset({"api.audius.co"}),
        )
        return PlaybackResolution(
            request_id=req.request_id,
            track_id=req.track_id,
            source=SourceType.LICENSED_CATALOG,
            source_id=safe_id,
            status=PlaybackStatus.READY,
            playback_mode=PlaybackMode.DIRECT_TLS_STREAM,
            audio_only=True,
            playback_uri=validated,
            mime_type="audio/mpeg",
            codec="mp3",
            sample_rate_hz=44100,
            bitrate_kbps=320,
            quality=req.quality,
            expires_at_epoch_ms=int(time.time() * 1000) + 1800_000,
            offline_permitted=False,
            refresh_supported=True,
        )

    async def _resolve_itunes(self, req: PlaybackResolutionRequest) -> PlaybackResolution:
        raw_id = req.track_id.removeprefix("itunes:").strip() or req.source_id.strip()
        safe_id = validate_safe_identifier(raw_id, "itunes_track_id")
        timeout = httpx.Timeout(self._timeout_seconds, connect=min(5.0, self._timeout_seconds))
        try:
            if self._http_client is not None:
                resp = await self._http_client.get(
                    ITUNES_LOOKUP_BASE,
                    params={"id": safe_id},
                    timeout=timeout,
                )
            else:
                async with httpx.AsyncClient(timeout=timeout, follow_redirects=True) as client:
                    resp = await client.get(ITUNES_LOOKUP_BASE, params={"id": safe_id})
        except httpx.RequestError:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=safe_id,
                status=PlaybackStatus.NETWORK_FAILURE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code="public_catalog_network_failure",
                error_message="Network error while looking up authorized iTunes audio preview.",
            )

        if not resp.is_success:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=safe_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code=f"http_{resp.status_code}",
                error_message="Authorized preview lookup failed.",
            )

        payload = resp.json()
        results = payload.get("results") or []
        preview_url = None
        for item in results:
            if isinstance(item, dict) and item.get("previewUrl"):
                preview_url = str(item["previewUrl"]).strip()
                break

        if not preview_url:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=safe_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code="preview_unavailable",
                error_message="Authorized audio preview is unavailable for this item.",
            )

        try:
            validated = validate_authorized_tls_uri(
                preview_url,
                allowed_hosts=frozenset({"audio-ssl.itunes.apple.com", "mzstatic.com"}),
            )
        except InvalidPlaybackHostError as exc:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=safe_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code="invalid_playback_host",
                error_message=str(exc),
            )

        return PlaybackResolution(
            request_id=req.request_id,
            track_id=req.track_id,
            source=SourceType.LICENSED_CATALOG,
            source_id=safe_id,
            status=PlaybackStatus.READY,
            playback_mode=PlaybackMode.DIRECT_TLS_STREAM,
            audio_only=True,
            playback_uri=validated,
            mime_type="audio/mp4",
            codec="aac",
            sample_rate_hz=44100,
            bitrate_kbps=256,
            quality=req.quality,
            expires_at_epoch_ms=int(time.time() * 1000) + 1800_000,
            offline_permitted=False,
            refresh_supported=True,
        )
