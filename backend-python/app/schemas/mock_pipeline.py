"""Typed models for the offline mock source-resolution pipeline.

All client identities, headers, formats, and fixtures are synthetic.
No real client names, user agents, API keys, visitor tokens, or live
service endpoints are defined.
"""

from dataclasses import asdict, dataclass, field
from enum import Enum
from typing import Any


class MockPlayabilityStatus(str, Enum):
    """Synthetic playability status observed in the mock control flow."""

    OK = "OK"
    UNPLAYABLE = "UNPLAYABLE"
    LOGIN_REQUIRED = "LOGIN_REQUIRED"
    RATE_LIMITED = "RATE_LIMITED"
    BOT_CHALLENGE = "BOT_CHALLENGE"
    AGE_RESTRICTED = "AGE_RESTRICTED"


@dataclass(frozen=True)
class MockAudioFormat:
    """Adaptive audio format descriptor in fixture data."""

    format_id: int
    mime_type: str
    bitrate_kbps: int
    sample_rate_hz: int = 48000
    loudness_db: float | None = None
    content_length_bytes: int | None = None
    duration_seconds: int | None = None
    is_audio_only: bool = True

    def is_usable_audio(self) -> bool:
        """Confirm MIME type starts with audio/ and format is marked audio-only."""
        return self.is_audio_only and self.mime_type.strip().lower().startswith("audio/")


@dataclass(frozen=True)
class MockClientContext:
    """Synthetic client profile descriptor (no real tokens, keys, or live UAs)."""

    client_name: str
    client_version: str
    hl: str = "en"
    gl: str = "US"
    synthetic_headers: dict[str, str] = field(default_factory=dict)


@dataclass(frozen=True)
class MockPlayerRequest:
    """Request model for player endpoint in the offline mock flow."""

    video_id: str
    client_context: MockClientContext
    request_id: str


@dataclass
class MockPlayerResponse:
    """Synthetic response from the mock player fixture."""

    video_id: str
    client_name: str
    playability_status: MockPlayabilityStatus
    status_reason: str | None = None
    duration_seconds: int = 0
    formats: list[MockAudioFormat] = field(default_factory=list)
    retry_after_seconds: int | None = None


@dataclass(frozen=True)
class MockCatalogItem:
    """Audio-only catalog search candidate item."""

    video_id: str
    title: str
    artist: str
    duration_seconds: int
    is_audio_only: bool = True


@dataclass
class MockCatalogResponse:
    """Synthetic catalog discovery response."""

    query: str
    items: list[MockCatalogItem] = field(default_factory=list)


@dataclass(frozen=True)
class FormatSelectionResult:
    """Outcome of audio-only format negotiation."""

    selected_format: MockAudioFormat | None
    selection_reason: str
    preferred_itag_matched: bool


@dataclass
class MockPipelineResolution:
    """Typed result of the synthetic source-resolution pipeline."""

    request_id: str
    video_id: str
    playability_status: MockPlayabilityStatus
    winning_client_name: str | None
    profiles_attempted: list[str] = field(default_factory=list)
    selected_format: MockAudioFormat | None = None
    playback_uri: str | None = None
    loudness_db: float | None = None
    duration_seconds: int = 0
    error_code: str | None = None
    error_message: str | None = None
    retry_after_seconds: int | None = None

    def to_dict(self) -> dict[str, Any]:
        """Convert resolution to dictionary without secrets."""
        return asdict(self)
