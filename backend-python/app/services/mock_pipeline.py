"""Offline mock source-resolution pipeline for ViTune-style control flow.

Recreates the observed fallback profile sequence, playability checks,
format prioritization (251/140 preference, bitrate fallback), and
rate-limit/bot-challenge handling using purely synthetic data fixtures.
Never contacts YouTube, sends live requests, or derives real stream URLs.
"""

import math
import random
import re
from typing import Callable, Protocol

from app.schemas.mock_pipeline import (
    FormatSelectionResult,
    MockAudioFormat,
    MockClientContext,
    MockPipelineResolution,
    MockPlayabilityStatus,
    MockPlayerRequest,
    MockPlayerResponse,
)


class MediaUriProvider(Protocol):
    """Abstract provider for safe local or mock media URIs.

    Decouples player response metadata from actual media delivery.
    Mock responses never construct live stream URLs.
    """

    def get_media_uri(self, video_id: str, format_id: int) -> str | None:
        """Return a safe local or mock playback URI for the selected audio format."""
        ...


class LocalSampleMediaUriProvider:
    """Default URI provider resolving to synthetic local virtual schemes.

    Ensures that mock tests use only mock references or project-owned samples.
    """

    def __init__(self, scheme_prefix: str = "cadence://mock/audio") -> None:
        self._scheme_prefix = scheme_prefix.rstrip("/")

    def get_media_uri(self, video_id: str, format_id: int) -> str | None:
        clean_id = re.sub(r"[^A-Za-z0-9._-]", "_", video_id)
        return f"{self._scheme_prefix}/{clean_id}?fmt={format_id}"


def select_audio_format(formats: list[MockAudioFormat]) -> FormatSelectionResult:
    """Select the best audio format following observed ViTune-style heuristics.

    Selection rules:
    1. Filter audio-only formats: MIME type must start with audio/ and is_audio_only is True.
    2. Check preferred format itag 251 (Opus, ~160kbps).
    3. Check preferred format itag 140 (AAC, ~128kbps).
    4. Fall back to the audio format with the highest bitrate_kbps.
    5. Reject if no valid audio format exists.
    """
    audio_candidates = [fmt for fmt in formats if fmt.is_usable_audio()]
    if not audio_candidates:
        return FormatSelectionResult(
            selected_format=None,
            selection_reason="no_usable_audio_formats",
            preferred_itag_matched=False,
        )

    # 1. Preferred Opus itag 251
    for fmt in audio_candidates:
        if fmt.format_id == 251:
            return FormatSelectionResult(
                selected_format=fmt,
                selection_reason="preferred_format_251_opus",
                preferred_itag_matched=True,
            )

    # 2. Preferred AAC itag 140
    for fmt in audio_candidates:
        if fmt.format_id == 140:
            return FormatSelectionResult(
                selected_format=fmt,
                selection_reason="preferred_format_140_aac",
                preferred_itag_matched=True,
            )

    # 3. Fallback: highest audio bitrate
    highest_bitrate_format = max(audio_candidates, key=lambda f: f.bitrate_kbps)
    return FormatSelectionResult(
        selected_format=highest_bitrate_format,
        selection_reason="highest_bitrate_fallback",
        preferred_itag_matched=False,
    )


class BackoffCalculator:
    """Computes bounded exponential backoff with jitter and Retry-After support."""

    def __init__(
        self,
        base_delay_ms: float = 50.0,
        max_delay_ms: float = 2000.0,
        jitter_factor: float = 0.1,
    ) -> None:
        self.base_delay_ms = base_delay_ms
        self.max_delay_ms = max_delay_ms
        self.jitter_factor = jitter_factor

    def compute_delay_ms(
        self,
        attempt: int,
        retry_after_seconds: int | None = None,
    ) -> float:
        if retry_after_seconds is not None and retry_after_seconds > 0:
            return min(retry_after_seconds * 1000.0, self.max_delay_ms)

        raw = self.base_delay_ms * math.pow(2, max(0, attempt - 1))
        capped = min(raw, self.max_delay_ms)
        jitter = capped * self.jitter_factor * (random.random() * 2.0 - 1.0)
        return max(0.0, capped + jitter)


def default_synthetic_profiles() -> list[MockClientContext]:
    """Default ordered sequence of synthetic client profiles for fallback testing.

    Uses abstract synthetic labels; contains zero real client identities,
    user-agents, API keys, visitor data, or secret headers.
    """
    return [
        MockClientContext(
            client_name="SYNTH_CLIENT_MOBILE_V1",
            client_version="1.0.0",
            hl="en",
            gl="US",
            synthetic_headers={"X-Mock-Client": "SynthMobile/1.0"},
        ),
        MockClientContext(
            client_name="SYNTH_CLIENT_DESKTOP_V2",
            client_version="2.0.0",
            hl="en",
            gl="US",
            synthetic_headers={"X-Mock-Client": "SynthDesktop/2.0"},
        ),
        MockClientContext(
            client_name="SYNTH_CLIENT_EMBED_V3",
            client_version="3.0.0",
            hl="en",
            gl="US",
            synthetic_headers={"X-Mock-Client": "SynthEmbed/3.0"},
        ),
    ]


class MockFixtureRegistry:
    """In-memory fixture repository mapping (video_id, client_name) to mock player responses."""

    def __init__(self) -> None:
        self._fixtures: dict[tuple[str, str], MockPlayerResponse] = {}

    def register(self, response: MockPlayerResponse) -> None:
        self._fixtures[(response.video_id, response.client_name)] = response

    def get(self, video_id: str, client_name: str) -> MockPlayerResponse | None:
        return self._fixtures.get((video_id, client_name))

    def clear(self) -> None:
        self._fixtures.clear()


def redact_mock_log(message: str) -> str:
    """Redact any potential credentials, tokens, or private playback URLs from logs."""
    cleaned = re.sub(r"(?i)bearer\s+[A-Za-z0-9\-._~+/]+=*", "Bearer [REDACTED]", message)
    cleaned = re.sub(r"(?i)(token|key|sig|secret|cookie)\s*=\s*[^&\s]+", r"\1=[REDACTED]", cleaned)
    return cleaned


class MockPipelineResolver:
    """Offline pipeline coordinator testing fallback profile selection and playability logic."""

    def __init__(
        self,
        profiles: list[MockClientContext] | None = None,
        fixture_registry: MockFixtureRegistry | None = None,
        uri_provider: MediaUriProvider | None = None,
        backoff: BackoffCalculator | None = None,
    ) -> None:
        self.profiles = profiles or default_synthetic_profiles()
        self.fixture_registry = fixture_registry or MockFixtureRegistry()
        self.uri_provider = uri_provider or LocalSampleMediaUriProvider()
        self.backoff = backoff or BackoffCalculator()

    def resolve(
        self,
        video_id: str,
        request_id: str,
    ) -> MockPipelineResolution:
        """Execute the synthetic profile-fallback loop for the given video_id."""
        clean_video_id = video_id.strip()
        if not clean_video_id or not re.match(r"^[A-Za-z0-9._\-:]{1,64}$", clean_video_id):
            return MockPipelineResolution(
                request_id=request_id,
                video_id=video_id,
                playability_status=MockPlayabilityStatus.UNPLAYABLE,
                winning_client_name=None,
                error_code="invalid_identifier",
                error_message="Video identifier is empty or contains invalid characters.",
            )

        profiles_attempted: list[str] = []
        last_error_status: MockPlayabilityStatus = MockPlayabilityStatus.UNPLAYABLE
        last_error_reason: str = "No synthetic profiles responded."

        for attempt_idx, client_context in enumerate(self.profiles, start=1):
            client_name = client_context.client_name
            profiles_attempted.append(client_name)

            response = self.fixture_registry.get(clean_video_id, client_name)
            if response is None:
                continue

            # 1. Rate-limit detection: respect Retry-After, calculate backoff
            if response.playability_status == MockPlayabilityStatus.RATE_LIMITED:
                delay_ms = self.backoff.compute_delay_ms(
                    attempt=attempt_idx,
                    retry_after_seconds=response.retry_after_seconds,
                )
                return MockPipelineResolution(
                    request_id=request_id,
                    video_id=clean_video_id,
                    playability_status=MockPlayabilityStatus.RATE_LIMITED,
                    winning_client_name=None,
                    profiles_attempted=profiles_attempted,
                    error_code="rate_limit_exceeded",
                    error_message=f"Rate limit hit on profile {client_name}. Backoff {delay_ms:.0f}ms.",
                    retry_after_seconds=response.retry_after_seconds or int(delay_ms / 1000.0),
                )

            # 2. Bot challenge / restriction detection: immediately stop, never probe further
            if response.playability_status == MockPlayabilityStatus.BOT_CHALLENGE:
                return MockPipelineResolution(
                    request_id=request_id,
                    video_id=clean_video_id,
                    playability_status=MockPlayabilityStatus.BOT_CHALLENGE,
                    winning_client_name=None,
                    profiles_attempted=profiles_attempted,
                    error_code="bot_challenge_detected",
                    error_message=response.status_reason
                    or f"Provider bot challenge raised for {client_name}; halting retries.",
                )

            if response.playability_status == MockPlayabilityStatus.AGE_RESTRICTED:
                return MockPipelineResolution(
                    request_id=request_id,
                    video_id=clean_video_id,
                    playability_status=MockPlayabilityStatus.AGE_RESTRICTED,
                    winning_client_name=None,
                    profiles_attempted=profiles_attempted,
                    error_code="age_restricted",
                    error_message=response.status_reason or "Track is age-restricted; bypass is not permitted.",
                )

            # 3. Unplayable / login required: continue fallback loop to next profile
            if response.playability_status in (
                MockPlayabilityStatus.UNPLAYABLE,
                MockPlayabilityStatus.LOGIN_REQUIRED,
            ):
                last_error_status = response.playability_status
                last_error_reason = (
                    response.status_reason or f"Profile {client_name} unplayable ({response.playability_status.value})"
                )
                continue

            # 4. Playable: negotiate audio format
            if response.playability_status == MockPlayabilityStatus.OK:
                format_result = select_audio_format(response.formats)
                if format_result.selected_format is None:
                    # Usable format missing on this profile; try subsequent profile
                    last_error_status = MockPlayabilityStatus.UNPLAYABLE
                    last_error_reason = f"Profile {client_name} had no valid audio formats."
                    continue

                fmt = format_result.selected_format
                playback_uri = self.uri_provider.get_media_uri(clean_video_id, fmt.format_id)

                return MockPipelineResolution(
                    request_id=request_id,
                    video_id=clean_video_id,
                    playability_status=MockPlayabilityStatus.OK,
                    winning_client_name=client_name,
                    profiles_attempted=profiles_attempted,
                    selected_format=fmt,
                    playback_uri=playback_uri,
                    loudness_db=fmt.loudness_db,
                    duration_seconds=response.duration_seconds,
                )

        # All profiles exhausted without a playable response
        return MockPipelineResolution(
            request_id=request_id,
            video_id=clean_video_id,
            playability_status=last_error_status,
            winning_client_name=None,
            profiles_attempted=profiles_attempted,
            error_code="all_profiles_unplayable",
            error_message=last_error_reason,
        )
