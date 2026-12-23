import asyncio
import logging
import math
import random
import time
from collections import deque
from dataclasses import dataclass
from typing import Any, Protocol

import httpx

from app.config import Settings
from app.schemas.track import (
    PlaybackMode,
    PlaybackResolution,
    PlaybackResolutionRequest,
    PlaybackStatus,
    SourceType,
    StreamQuality,
)
from app.services.ffmpeg_transcoder import (
    is_codec_accepted,
    normalize_codec_name,
)
from app.services.url_security import (
    InvalidIdentifierError,
    InvalidPlaybackHostError,
    redact_sensitive_text,
    validate_authorized_tls_uri,
    validate_request_id,
    validate_safe_identifier,
)

logger = logging.getLogger("cadence.playback_resolver")

_MAX_RETRY_AFTER_SECONDS = 300
_DEFAULT_CHALLENGE_COOLDOWN_SECONDS = 60
_DEFAULT_RATE_LIMIT_COOLDOWN_SECONDS = 30


@dataclass(frozen=True)
class CooldownState:
    """Represents a temporary provider-level rate limit or restriction window."""

    until_monotonic: float
    error_code: str
    error_message: str


class ProviderCooldownTracker:
    """Tracks temporary rate limits, bot challenges, and blocks per source without probing repeatedly."""

    def __init__(self) -> None:
        self._active: dict[SourceType, CooldownState] = {}

    def get_active(self, source: SourceType, now_monotonic: float | None = None) -> CooldownState | None:
        now = time.monotonic() if now_monotonic is None else now_monotonic
        state = self._active.get(source)
        if state is None:
            return None
        if now >= state.until_monotonic:
            self._active.pop(source, None)
            return None
        return state

    def record(
        self,
        source: SourceType,
        duration_seconds: int,
        error_code: str,
        error_message: str,
        now_monotonic: float | None = None,
    ) -> None:
        now = time.monotonic() if now_monotonic is None else now_monotonic
        clamped = max(1, min(duration_seconds, _MAX_RETRY_AFTER_SECONDS))
        self._active[source] = CooldownState(
            until_monotonic=now + float(clamped),
            error_code=error_code,
            error_message=error_message,
        )

    def clear(self, source: SourceType) -> None:
        self._active.pop(source, None)


def parse_retry_after_seconds(raw_value: str | None) -> int | None:
    """Parse integer Retry-After seconds header, clamped safely."""
    if not raw_value:
        return None
    stripped = raw_value.strip()
    if stripped.isdigit():
        return max(1, min(int(stripped), _MAX_RETRY_AFTER_SECONDS))
    return None


def compute_jittered_backoff_seconds(
    attempt: int,
    base_seconds: float = 0.05,
    max_seconds: float = 1.0,
    jitter_ratio: float = 0.2,
    retry_after_seconds: int | None = None,
) -> float:
    """Bounded exponential backoff with symmetric jitter, respecting short Retry-After."""
    if retry_after_seconds is not None and retry_after_seconds > 0:
        return min(float(retry_after_seconds), max_seconds)
    raw = base_seconds * math.pow(2.0, max(0, attempt))
    capped = min(raw, max_seconds)
    jitter = capped * jitter_ratio * (random.random() * 2.0 - 1.0)
    return max(0.0, capped + jitter)


def is_bot_challenge_response(response: httpx.Response) -> bool:
    """Detect explicit provider bot-challenge or restriction indicators without evasion."""
    if response.status_code == 451:
        return True
    challenge_hdr = response.headers.get("x-provider-challenge") or response.headers.get("x-bot-challenge")
    if challenge_hdr and challenge_hdr.strip():
        return True
    try:
        payload = response.json()
        if isinstance(payload, dict):
            code = str(payload.get("error_code") or payload.get("error") or "").strip().lower()
            if code in {"bot_challenge", "bot_challenge_detected", "challenge_required", "source_blocked"}:
                return True
    except ValueError:
        pass
    return False


@dataclass(frozen=True)
class ProviderAuthContext:
    """Ephemeral per-request authorization context (no raw cookies or PII)."""

    bearer_token: str | None = None

    @classmethod
    def from_authorization_header(cls, raw_header: str | None) -> "ProviderAuthContext":
        if not raw_header:
            return cls(bearer_token=None)
        parts = raw_header.strip().split(None, 1)
        if len(parts) == 2 and parts[0].lower() == "bearer" and parts[1].strip():
            return cls(bearer_token=parts[1].strip())
        return cls(bearer_token=None)


class SlidingWindowRateLimiter:
    """Lightweight async rate limiter respecting provider RPS quotas."""

    def __init__(self, max_per_second: float) -> None:
        self._max_calls = max(1, int(max_per_second))
        self._window_seconds = 1.0
        self._timestamps: deque[float] = deque()
        self._lock = asyncio.Lock()

    async def try_acquire(self) -> bool:
        now = time.monotonic()
        async with self._lock:
            while self._timestamps and (now - self._timestamps[0]) >= self._window_seconds:
                self._timestamps.popleft()
            if len(self._timestamps) >= self._max_calls:
                return False
            self._timestamps.append(now)
            return True


class AuthorizedPlaybackAdapter(Protocol):
    """Contract for resolving authorized playback descriptors from a source provider."""

    source_type: SourceType
    allowed_playback_hosts: frozenset[str]

    async def resolve_playback(
        self,
        req: PlaybackResolutionRequest,
        auth_context: ProviderAuthContext,
    ) -> PlaybackResolution: ...


class YouTubeMusicMetadataOnlyAdapter:
    """YouTube Music adapter strictly scoped to catalog metadata (`MusicFilter`).

    Does NOT spoof internal clients, decipher signatures, or extract undocumented
    playable media URLs. Returns a typed `unsupported_source` descriptor with
    an official YouTube watch URL unless an official documented playback interface
    permits playback.
    """

    source_type = SourceType.YOUTUBE_MUSIC
    allowed_playback_hosts: frozenset[str] = frozenset()

    async def resolve_playback(
        self,
        req: PlaybackResolutionRequest,
        auth_context: ProviderAuthContext,
    ) -> PlaybackResolution:
        clean_id = req.source_id.removeprefix("ytm:").removeprefix("yt:").removeprefix("youtube:")
        return PlaybackResolution(
            request_id=req.request_id,
            track_id=req.track_id,
            source=SourceType.YOUTUBE_MUSIC,
            source_id=req.source_id,
            status=PlaybackStatus.UNSUPPORTED_SOURCE,
            playback_mode=PlaybackMode.NONE,
            audio_only=True,
            playback_uri=None,
            quality=req.quality,
            offline_permitted=False,
            refresh_supported=False,
            metadata_only=True,
            official_watch_url=f"https://www.youtube.com/watch?v={clean_id}",
            error_code="metadata_only_source",
            error_message=(
                "YouTube Music provides catalog metadata only; watch in the official "
                "YouTube player or YouTube app."
            ),
        )


class MockPlaybackAdapter:
    """Offline mock playback adapter wrapping the synthetic MockPipelineResolver.

    Allows offline development and contract testing of the full resolution flow
    without live network connections.
    """

    source_type = SourceType.LICENSED_CATALOG
    allowed_playback_hosts: frozenset[str] = frozenset(
        {"mock.cadence.local", "cadence-mock.test", "cdn.licensed-catalog.example"}
    )

    def __init__(self, resolver: Any = None) -> None:
        if resolver is None:
            from app.services.mock_pipeline import (
                LocalSampleMediaUriProvider,
                MockAudioFormat,
                MockFixtureRegistry,
                MockPipelineResolver,
                MockPlayabilityStatus,
                MockPlayerResponse,
            )

            registry = MockFixtureRegistry()
            registry.register(
                MockPlayerResponse(
                    video_id="mock_track_001",
                    client_name="SYNTH_CLIENT_MOBILE_V1",
                    playability_status=MockPlayabilityStatus.OK,
                    duration_seconds=210,
                    formats=[
                        MockAudioFormat(
                            format_id=251,
                            mime_type="audio/webm; codecs=\"opus\"",
                            bitrate_kbps=160,
                            loudness_db=-7.0,
                        ),
                        MockAudioFormat(
                            format_id=140,
                            mime_type="audio/mp4; codecs=\"mp4a.40.2\"",
                            bitrate_kbps=128,
                            loudness_db=-7.0,
                        ),
                    ],
                )
            )
            self._resolver = MockPipelineResolver(
                fixture_registry=registry,
                uri_provider=LocalSampleMediaUriProvider("https://mock.cadence.local/audio"),
            )
        else:
            self._resolver = resolver

    async def resolve_playback(
        self,
        req: PlaybackResolutionRequest,
        auth_context: ProviderAuthContext,
    ) -> PlaybackResolution:
        from app.schemas.mock_pipeline import MockPlayabilityStatus

        res = self._resolver.resolve(req.source_id or req.track_id, req.request_id)
        if res.playability_status == MockPlayabilityStatus.OK and res.selected_format is not None:
            fmt = res.selected_format
            safe_uri = res.playback_uri or f"https://mock.cadence.local/audio/{req.track_id}?fmt={fmt.format_id}"
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.READY,
                playback_mode=PlaybackMode.DIRECT_TLS_STREAM,
                audio_only=True,
                playback_uri=safe_uri,
                mime_type=fmt.mime_type,
                codec="opus" if fmt.format_id == 251 else ("aac" if fmt.format_id == 140 else "webm"),
                sample_rate_hz=fmt.sample_rate_hz,
                bitrate_kbps=fmt.bitrate_kbps,
                loudness_db=res.loudness_db,
                quality=req.quality,
                expires_at_epoch_ms=int(time.time() * 1000) + 3600_000,
                offline_permitted=True,
                refresh_supported=True,
            )
        elif res.playability_status == MockPlayabilityStatus.BOT_CHALLENGE:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code="bot_challenge_detected",
                error_message=res.error_message or "Provider challenge detected; retries stopped.",
            )
        elif res.playability_status == MockPlayabilityStatus.RATE_LIMITED:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code="rate_limit_exceeded",
                error_message=res.error_message or "Provider rate limit reached; backoff required.",
            )
        else:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code=res.error_code or "unplayable",
                error_message=res.error_message or "Synthetic mock profile returned unplayable.",
            )


class LicensedCatalogPlaybackAdapter:
    """Adapter for authorized remote catalog providers implementing a documented TLS API.

    Calls ONLY the provider's configured HTTPS endpoint, enforces strict timeouts,
    respects 401/403 without retry loops, validates returned playback hosts, and
    returns playback URIs only when provider entitlement authorizes client delivery.
    """

    source_type = SourceType.LICENSED_CATALOG

    def __init__(
        self,
        settings: Settings,
        http_client: httpx.AsyncClient | None = None,
        cooldown_tracker: ProviderCooldownTracker | None = None,
    ) -> None:
        self._settings = settings
        self._http_client = http_client
        self._cooldown_tracker = cooldown_tracker or ProviderCooldownTracker()
        self.allowed_playback_hosts: frozenset[str] = settings.allowed_licensed_hosts()

    def _resolve_bearer_token(self, auth_context: ProviderAuthContext) -> str | None:
        if auth_context.bearer_token:
            return auth_context.bearer_token
        configured = self._settings.licensed_api_token
        return configured.strip() if configured and configured.strip() else None

    async def resolve_playback(
        self,
        req: PlaybackResolutionRequest,
        auth_context: ProviderAuthContext,
    ) -> PlaybackResolution:
        active_cooldown = self._cooldown_tracker.get_active(self.source_type)
        if active_cooldown is not None:
            logger.info(
                "Skipping probe while source cooldown active request_id=%s source=%s category=%s",
                req.request_id,
                self.source_type.value,
                active_cooldown.error_code,
            )
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                offline_permitted=False,
                refresh_supported=False,
                error_code=active_cooldown.error_code,
                error_message=active_cooldown.error_message,
            )

        base_url = (self._settings.licensed_api_base_url or "").strip().rstrip("/")
        if not base_url:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                offline_permitted=False,
                refresh_supported=False,
                error_code="provider_not_configured",
                error_message="Authorized remote catalog provider is not configured on this server.",
            )

        try:
            validate_authorized_tls_uri(
                base_url,
                allowed_hosts=self.allowed_playback_hosts,
            )
        except InvalidPlaybackHostError as exc:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code="invalid_provider_endpoint",
                error_message=str(exc),
            )

        token = self._resolve_bearer_token(auth_context)
        if not token:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.NOT_AUTHORIZED,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                offline_permitted=False,
                refresh_supported=False,
                error_code="missing_authorization",
                error_message="Provider authorization credentials are required for playback.",
            )

        endpoint_path = "/v1/playback/refresh" if req.refresh else "/v1/playback/resolve"
        target_url = f"{base_url}{endpoint_path}"
        headers = {
            "Authorization": f"Bearer {token}",
            "Accept": "application/json",
            "X-Request-Id": req.request_id,
        }
        payload: dict[str, Any] = {
            "source_id": req.source_id,
            "track_id": req.track_id,
            "quality": req.quality.value,
            "request_id": req.request_id,
        }
        if req.accept_codecs:
            payload["accept_codecs"] = req.accept_codecs
        if req.allow_transcode:
            payload["allow_transcode"] = True
        if req.preferred_codec:
            payload["preferred_codec"] = req.preferred_codec

        max_transient_attempts = 2
        response: httpx.Response | None = None
        last_network_exc: httpx.RequestError | None = None
        for attempt in range(max_transient_attempts):
            try:
                response = await self._execute_provider_post(target_url, headers=headers, json_body=payload)
                last_network_exc = None
                # Stop immediately on policy, auth, rate-limit, or challenge controls.
                if is_bot_challenge_response(response) or response.status_code in (401, 403, 410, 429, 451):
                    break
                if response.status_code in (502, 503, 504) and attempt + 1 < max_transient_attempts:
                    retry_after = parse_retry_after_seconds(response.headers.get("Retry-After"))
                    if retry_after is not None and retry_after > 2:
                        break
                    await asyncio.sleep(
                        compute_jittered_backoff_seconds(
                            attempt=attempt,
                            base_seconds=0.05,
                            max_seconds=1.0,
                            retry_after_seconds=retry_after,
                        )
                    )
                    continue
                break
            except httpx.RequestError as exc:
                last_network_exc = exc
                if attempt + 1 < max_transient_attempts:
                    await asyncio.sleep(compute_jittered_backoff_seconds(attempt=attempt))
                    continue

        if last_network_exc is not None or response is None:
            safe_detail = redact_sensitive_text(str(last_network_exc or "network error"))
            logger.warning(
                "Provider network failure request_id=%s source=%s category=network_failure detail=%s",
                req.request_id,
                req.source.value,
                safe_detail,
            )
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.NETWORK_FAILURE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code="provider_network_failure",
                error_message="Network failure while contacting the authorized playback provider.",
            )

        # Never retry 401/403; return typed access denial immediately.
        if response.status_code in (401, 403):
            logger.warning(
                "Provider auth denied request_id=%s source=%s status=%s category=not_authorized",
                req.request_id,
                req.source.value,
                response.status_code,
            )
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.NOT_AUTHORIZED,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                offline_permitted=False,
                refresh_supported=False,
                error_code=f"http_{response.status_code}",
                error_message="Playback denied by provider authorization controls.",
            )

        if is_bot_challenge_response(response):
            msg = (
                "Provider flagged a restriction or verification challenge; playback stopped "
                "temporarily. Use local tracks or open the provider app."
            )
            self._cooldown_tracker.record(
                self.source_type,
                duration_seconds=_DEFAULT_CHALLENGE_COOLDOWN_SECONDS,
                error_code="bot_challenge_detected",
                error_message=msg,
            )
            logger.warning(
                "Provider challenge/block detected request_id=%s source=%s status=%s category=bot_challenge_detected",
                req.request_id,
                req.source.value,
                response.status_code,
            )
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                offline_permitted=False,
                refresh_supported=False,
                error_code="bot_challenge_detected",
                error_message=msg,
            )

        if response.status_code == 410:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.EXPIRED,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                offline_permitted=False,
                refresh_supported=True,
                error_code="descriptor_expired",
                error_message="Playback descriptor expired; refresh through authorized provider flow.",
            )

        if response.status_code == 429:
            retry_after = parse_retry_after_seconds(response.headers.get("Retry-After")) or _DEFAULT_RATE_LIMIT_COOLDOWN_SECONDS
            msg = f"Provider rate limit exceeded; try again after {retry_after}s or play local tracks."
            self._cooldown_tracker.record(
                self.source_type,
                duration_seconds=retry_after,
                error_code="rate_limit_exceeded",
                error_message=msg,
            )
            logger.warning(
                "Provider rate limited request_id=%s source=%s status=429 retry_after=%s category=rate_limit_exceeded",
                req.request_id,
                req.source.value,
                retry_after,
            )
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                offline_permitted=False,
                refresh_supported=False,
                error_code="rate_limit_exceeded",
                error_message=msg,
            )

        if response.status_code == 404 or response.status_code >= 500:
            retry_after = parse_retry_after_seconds(response.headers.get("Retry-After"))
            if response.status_code == 503 and retry_after is not None:
                msg = f"Provider temporarily unavailable; Retry-After {retry_after}s."
                self._cooldown_tracker.record(
                    self.source_type,
                    duration_seconds=retry_after,
                    error_code="provider_temporarily_unavailable",
                    error_message=msg,
                )
            logger.warning(
                "Provider unavailable request_id=%s source=%s status=%s category=unavailable",
                req.request_id,
                req.source.value,
                response.status_code,
            )
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                offline_permitted=False,
                error_code=f"http_{response.status_code}",
                error_message=f"Provider playback unavailable (HTTP {response.status_code}).",
            )

        if not response.is_success:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code=f"http_{response.status_code}",
                error_message="Provider did not authorize a playable descriptor.",
            )

        try:
            body: dict[str, Any] = response.json()
        except ValueError:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code="invalid_provider_response",
                error_message="Provider returned malformed JSON.",
            )

        return self._map_provider_descriptor(req=req, body=body)

    async def _execute_provider_post(
        self,
        url: str,
        headers: dict[str, str],
        json_body: dict[str, Any],
    ) -> httpx.Response:
        timeout = httpx.Timeout(
            self._settings.playback_request_timeout_seconds,
            connect=min(5.0, self._settings.playback_request_timeout_seconds),
        )
        if self._http_client is not None:
            return await self._http_client.post(
                url,
                headers=headers,
                json=json_body,
                timeout=timeout,
            )
        async with httpx.AsyncClient(timeout=timeout, follow_redirects=False) as client:
            return await client.post(url, headers=headers, json=json_body)

    def _map_provider_descriptor(
        self,
        req: PlaybackResolutionRequest,
        body: dict[str, Any],
    ) -> PlaybackResolution:
        entitled = bool(body.get("entitled", body.get("authorized", True)))
        if not entitled:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.NOT_AUTHORIZED,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code="entitlement_denied",
                error_message="Account entitlement does not permit playback of this item.",
            )

        selected_descriptor = self._select_format_descriptor(req=req, body=body)
        if selected_descriptor is None:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNSUPPORTED_SOURCE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                accepted_codecs=list(req.accept_codecs),
                error_code="incompatible_audio_codec",
                error_message="Provider offers no compatible native audio format and server transcoding is disabled.",
            )

        raw_uri = selected_descriptor.get("playback_uri") or selected_descriptor.get("stream_url")
        if not isinstance(raw_uri, str) or not raw_uri.strip():
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code="missing_playback_uri",
                error_message="Provider did not supply an authorized playback URI.",
            )

        try:
            validated_uri = validate_authorized_tls_uri(
                raw_uri,
                allowed_hosts=self.allowed_playback_hosts,
            )
        except InvalidPlaybackHostError as exc:
            logger.warning(
                "Rejected invalid playback host request_id=%s source=%s reason=%s",
                req.request_id,
                req.source.value,
                redact_sensitive_text(str(exc)),
            )
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                offline_permitted=False,
                error_code="invalid_playback_host",
                error_message=str(exc),
            )

        expires_at_ms = selected_descriptor.get("expires_at_epoch_ms", body.get("expires_at_epoch_ms"))
        if expires_at_ms is not None:
            expires_at_ms = int(expires_at_ms)
            if expires_at_ms <= int(time.time() * 1000):
                return PlaybackResolution(
                    request_id=req.request_id,
                    track_id=req.track_id,
                    source=SourceType.LICENSED_CATALOG,
                    source_id=req.source_id,
                    status=PlaybackStatus.EXPIRED,
                    playback_mode=PlaybackMode.NONE,
                    quality=req.quality,
                    refresh_supported=bool(body.get("refresh_supported", True)),
                    error_code="descriptor_expired",
                    error_message="Provider returned an already-expired playback descriptor.",
                )

        duration_val = selected_descriptor.get("duration_seconds", body.get("duration_seconds"))
        duration_seconds = int(duration_val) if isinstance(duration_val, (int, float)) and duration_val > 0 else None
        content_len_val = selected_descriptor.get("content_length_bytes", body.get("content_length_bytes"))
        content_length_bytes = (
            int(content_len_val)
            if isinstance(content_len_val, (int, float)) and content_len_val > 0
            else None
        )
        bitrate_val = selected_descriptor.get("bitrate_kbps")
        bitrate_kbps = int(bitrate_val) if bitrate_val else None

        if not self._descriptor_meets_duration_threshold(
            metadata_duration_seconds=req.metadata_duration_seconds,
            duration_seconds=duration_seconds,
            content_length_bytes=content_length_bytes,
            bitrate_kbps=bitrate_kbps,
        ):
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                duration_seconds=duration_seconds,
                content_length_bytes=content_length_bytes,
                bitrate_kbps=bitrate_kbps,
                offline_permitted=False,
                error_code="preview_only",
                error_message=(
                    "Provider only supplied a preview or truncated stream shorter than 90% "
                    "of the expected track duration."
                ),
            )

        mime_type = str(selected_descriptor.get("mime_type") or "").strip() or None
        codec = normalize_codec_name(
            mime_type,
            str(selected_descriptor.get("codec") or "").strip() or None,
        )
        sample_rate_val = selected_descriptor.get("sample_rate_hz")
        sample_rate_hz = int(sample_rate_val) if sample_rate_val else None
        loudness_val = selected_descriptor.get("loudness_db", body.get("loudness_db"))
        loudness_db = float(loudness_val) if isinstance(loudness_val, (int, float)) else None
        offline_permitted = bool(
            selected_descriptor.get("offline_permitted", body.get("offline_permitted", False))
        )
        refresh_supported = bool(body.get("refresh_supported", True))
        is_transcoded = bool(selected_descriptor.get("is_transcoded", body.get("is_transcoded", False)))
        transcode_source_codec = (
            str(
                selected_descriptor.get("transcode_source_codec")
                or body.get("transcode_source_codec")
                or ""
            ).strip()
            or None
        )

        return PlaybackResolution(
            request_id=req.request_id,
            track_id=req.track_id,
            source=SourceType.LICENSED_CATALOG,
            source_id=req.source_id,
            status=PlaybackStatus.READY,
            playback_mode=PlaybackMode.DIRECT_TLS_STREAM,
            audio_only=True,
            playback_uri=validated_uri,
            mime_type=mime_type,
            codec=codec,
            sample_rate_hz=sample_rate_hz,
            bitrate_kbps=bitrate_kbps,
            duration_seconds=duration_seconds,
            content_length_bytes=content_length_bytes,
            loudness_db=loudness_db,
            quality=req.quality,
            expires_at_epoch_ms=expires_at_ms,
            offline_permitted=offline_permitted,
            refresh_supported=refresh_supported,
            is_transcoded=is_transcoded,
            transcode_source_codec=transcode_source_codec,
            accepted_codecs=list(req.accept_codecs),
        )

    @staticmethod
    def _descriptor_meets_duration_threshold(
        *,
        metadata_duration_seconds: int | None,
        duration_seconds: int | None,
        content_length_bytes: int | None,
        bitrate_kbps: int | None,
        min_ratio: float = 0.90,
    ) -> bool:
        if metadata_duration_seconds is None or metadata_duration_seconds < 15:
            return True
        if duration_seconds is not None and duration_seconds > 0:
            return (duration_seconds / metadata_duration_seconds) >= min_ratio
        if (
            content_length_bytes is not None
            and content_length_bytes > 0
            and bitrate_kbps is not None
            and bitrate_kbps > 0
        ):
            estimated_seconds = (content_length_bytes * 8.0) / (bitrate_kbps * 1000.0)
            return (estimated_seconds / metadata_duration_seconds) >= min_ratio
        return True

    @staticmethod
    def _select_format_descriptor(
        req: PlaybackResolutionRequest,
        body: dict[str, Any],
    ) -> dict[str, Any] | None:
        raw_formats = body.get("formats")
        if not isinstance(raw_formats, list) or not raw_formats:
            return body

        accepted = [c.strip().lower() for c in req.accept_codecs if c.strip()]
        preferred = req.preferred_codec.strip().lower() if req.preferred_codec else None

        candidates = [fmt for fmt in raw_formats if isinstance(fmt, dict)]
        if not candidates:
            return body

        # Prefer full-length candidates (>= 90% of metadata duration) over 30s previews.
        full_length_candidates = [
            fmt
            for fmt in candidates
            if LicensedCatalogPlaybackAdapter._descriptor_meets_duration_threshold(
                metadata_duration_seconds=req.metadata_duration_seconds,
                duration_seconds=(
                    int(fmt["duration_seconds"])
                    if isinstance(fmt.get("duration_seconds"), (int, float))
                    and fmt["duration_seconds"] > 0
                    else None
                ),
                content_length_bytes=(
                    int(fmt["content_length_bytes"])
                    if isinstance(fmt.get("content_length_bytes"), (int, float))
                    and fmt["content_length_bytes"] > 0
                    else None
                ),
                bitrate_kbps=int(fmt["bitrate_kbps"]) if fmt.get("bitrate_kbps") else None,
            )
        ]
        if full_length_candidates:
            candidates = full_length_candidates

        native_candidates = [fmt for fmt in candidates if not bool(fmt.get("is_transcoded", False))]
        pool = native_candidates if native_candidates else candidates

        if accepted:
            compatible = [
                fmt
                for fmt in pool
                if is_codec_accepted(
                    normalize_codec_name(
                        str(fmt.get("mime_type") or "").strip() or None,
                        str(fmt.get("codec") or "").strip() or None,
                    ),
                    accepted,
                )
            ]
            if not compatible and req.allow_transcode:
                compatible = [
                    fmt
                    for fmt in candidates
                    if is_codec_accepted(
                        normalize_codec_name(
                            str(fmt.get("mime_type") or "").strip() or None,
                            str(fmt.get("codec") or "").strip() or None,
                        ),
                        accepted,
                    )
                ]
            if not compatible:
                return None
            pool = compatible

        if preferred:
            pref_matches = [
                fmt
                for fmt in pool
                if normalize_codec_name(
                    str(fmt.get("mime_type") or "").strip() or None,
                    str(fmt.get("codec") or "").strip() or None,
                )
                == preferred
            ]
            if pref_matches:
                pool = pref_matches

        return max(pool, key=lambda fmt: int(fmt.get("bitrate_kbps") or 0))


class PlaybackResolutionPipeline:
    """Coordinates validation, authorization checks, concurrency/rate limits, and adapter dispatch."""

    def __init__(
        self,
        settings: Settings,
        adapters: dict[SourceType, AuthorizedPlaybackAdapter] | None = None,
    ) -> None:
        self._settings = settings
        self._semaphore = asyncio.Semaphore(max(1, settings.playback_max_concurrency))
        self._rate_limiter = SlidingWindowRateLimiter(settings.playback_rate_limit_per_sec)
        self._mock_adapter = MockPlaybackAdapter()
        self._adapters: dict[SourceType, AuthorizedPlaybackAdapter] = adapters or {
            SourceType.YOUTUBE_MUSIC: YouTubeMusicMetadataOnlyAdapter(),
            SourceType.LICENSED_CATALOG: LicensedCatalogPlaybackAdapter(settings=settings),
        }

    async def resolve(
        self,
        req: PlaybackResolutionRequest,
        auth_context: ProviderAuthContext | None = None,
    ) -> PlaybackResolution:
        auth = auth_context or ProviderAuthContext()
        try:
            clean_req_id = validate_request_id(req.request_id)
            clean_source_id = validate_safe_identifier(req.source_id, "source_id")
            clean_track_id = validate_safe_identifier(req.track_id, "track_id")
        except InvalidIdentifierError as exc:
            return PlaybackResolution(
                request_id=req.request_id,
                track_id=req.track_id,
                source=req.source,
                source_id=req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=req.quality,
                error_code="invalid_identifier",
                error_message=str(exc),
            )

        normalized_req = req.model_copy(
            update={
                "request_id": clean_req_id,
                "source_id": clean_source_id,
                "track_id": clean_track_id,
            }
        )

        if normalized_req.source == SourceType.LOCAL:
            return PlaybackResolution(
                request_id=normalized_req.request_id,
                track_id=normalized_req.track_id,
                source=SourceType.LOCAL,
                source_id=normalized_req.source_id,
                status=PlaybackStatus.READY,
                playback_mode=PlaybackMode.LOCAL_FILE,
                audio_only=True,
                playback_uri=None,
                quality=StreamQuality.BEST,
                offline_permitted=True,
                refresh_supported=False,
            )

        if (
            normalized_req.source_id.startswith("mock_")
            or normalized_req.track_id.startswith("mock:")
            or normalized_req.source_id.startswith("synth_")
        ):
            adapter = self._mock_adapter
        else:
            adapter = self._adapters.get(normalized_req.source)

        if adapter is None:
            return PlaybackResolution(
                request_id=normalized_req.request_id,
                track_id=normalized_req.track_id,
                source=normalized_req.source,
                source_id=normalized_req.source_id,
                status=PlaybackStatus.UNSUPPORTED_SOURCE,
                playback_mode=PlaybackMode.NONE,
                quality=normalized_req.quality,
                error_code="unsupported_source",
                error_message=f"Source '{normalized_req.source.value}' has no authorized playback adapter.",
            )

        if not await self._rate_limiter.try_acquire():
            return PlaybackResolution(
                request_id=normalized_req.request_id,
                track_id=normalized_req.track_id,
                source=normalized_req.source,
                source_id=normalized_req.source_id,
                status=PlaybackStatus.UNAVAILABLE,
                playback_mode=PlaybackMode.NONE,
                quality=normalized_req.quality,
                error_code="rate_limit_exceeded",
                error_message="Playback resolution rate limit exceeded; retry briefly.",
            )

        async with self._semaphore:
            result = await adapter.resolve_playback(normalized_req, auth)

        # Defense-in-depth post-adapter URI validation
        if result.status == PlaybackStatus.READY and result.playback_mode == PlaybackMode.DIRECT_TLS_STREAM:
            if not result.playback_uri:
                return result.model_copy(
                    update={
                        "status": PlaybackStatus.UNAVAILABLE,
                        "playback_mode": PlaybackMode.NONE,
                        "playback_uri": None,
                        "error_code": "missing_playback_uri",
                        "error_message": "Adapter returned Ready without a playback URI.",
                    }
                )
            try:
                safe_uri = validate_authorized_tls_uri(
                    result.playback_uri,
                    allowed_hosts=adapter.allowed_playback_hosts,
                )
                result = result.model_copy(update={"playback_uri": safe_uri})
            except InvalidPlaybackHostError as exc:
                logger.warning(
                    "Post-adapter URI check blocked playback request_id=%s source=%s reason=%s",
                    normalized_req.request_id,
                    normalized_req.source.value,
                    redact_sensitive_text(str(exc)),
                )
                return PlaybackResolution(
                    request_id=normalized_req.request_id,
                    track_id=normalized_req.track_id,
                    source=normalized_req.source,
                    source_id=normalized_req.source_id,
                    status=PlaybackStatus.UNAVAILABLE,
                    playback_mode=PlaybackMode.NONE,
                    quality=normalized_req.quality,
                    offline_permitted=False,
                    error_code="invalid_playback_host",
                    error_message=str(exc),
                )

        logger.info(
            "Playback resolved request_id=%s source=%s status=%s mode=%s",
            result.request_id,
            result.source.value,
            result.status.value,
            result.playback_mode.value,
        )
        return result
