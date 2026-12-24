"""Typed error model for InnerTube operations.

Reuses ErrorEnvelope-compatible codes so the Android client handles InnerTube and
yt-dlp errors through one uniform contract.
"""

from __future__ import annotations

from dataclasses import dataclass
from enum import Enum

from fastapi import HTTPException


class InnerTubeErrorCode(str, Enum):
    UNAVAILABLE = "Unavailable"
    PRIVATE = "Private"
    AGE_RESTRICTED = "AgeRestricted"
    GEO_BLOCKED = "GeoBlocked"
    RATE_LIMITED = "RateLimited"
    BOT_CHECK = "BotCheck"
    CIPHER_PROTECTED = "NoAudioFormat"
    NO_AUDIO_FORMAT = "NoAudioFormat"
    LIVE_STREAM = "LiveStream"
    NETWORK = "Network"
    TIMEOUT = "Timeout"
    INVALID_INPUT = "InvalidInput"
    UNKNOWN = "Unknown"


@dataclass(frozen=True)
class InnerTubeError(RuntimeError):
    """Typed, HTTP-mappable error raised by InnerTube client/parser/service."""

    code: InnerTubeErrorCode
    http_status: int
    message: str
    recovery_action: str
    retryable: bool
    is_cipher_protected: bool = False
    is_fallback_eligible: bool = False

    def __str__(self) -> str:
        return self.message


def raise_innertube_http_error(err: InnerTubeError, request_id: str) -> None:
    """Converts InnerTubeError into the standard ErrorEnvelope HTTPException."""
    raise HTTPException(
        status_code=err.http_status,
        detail={
            "code": err.code.value,
            "message": err.message,
            "recovery_action": err.recovery_action,
            "retryable": err.retryable,
            "request_id": request_id,
        },
    )


def map_playability_error(playability: dict) -> InnerTubeError | None:
    """Inspects an InnerTube playabilityStatus payload and maps non-OK states."""
    status = str(playability.get("status") or "").upper()
    if status in ("", "OK"):
        return None

    reason = str(playability.get("reason") or "Track is unplayable.").strip()
    reason_lower = reason.lower()

    if status == "LOGIN_REQUIRED":
        if any(tok in reason_lower for tok in ("age", "confirm your age", "verify")):
            return InnerTubeError(
                code=InnerTubeErrorCode.AGE_RESTRICTED,
                http_status=403,
                message="Age-restricted content requires sign-in on the official client.",
                recovery_action="show_age_restricted",
                retryable=False,
            )
        if any(tok in reason_lower for tok in ("bot", "not a bot", "automated")):
            return InnerTubeError(
                code=InnerTubeErrorCode.BOT_CHECK,
                http_status=503,
                message="Temporarily blocked by YouTube; retry later.",
                recovery_action="retry_later",
                retryable=True,
                is_fallback_eligible=True,
            )
        return InnerTubeError(
            code=InnerTubeErrorCode.PRIVATE,
            http_status=403,
            message=reason or "Sign-in required to play this item.",
            recovery_action="show_private",
            retryable=False,
        )

    if status == "LIVE_STREAM_OFFLINE":
        return InnerTubeError(
            code=InnerTubeErrorCode.LIVE_STREAM,
            http_status=422,
            message="Live or upcoming streams are not supported.",
            recovery_action="show_live_unsupported",
            retryable=False,
        )

    if "private" in reason_lower:
        return InnerTubeError(
            code=InnerTubeErrorCode.PRIVATE,
            http_status=403,
            message="Video is private.",
            recovery_action="show_private",
            retryable=False,
        )

    if any(tok in reason_lower for tok in ("country", "region", "geo", "not made this video available")):
        return InnerTubeError(
            code=InnerTubeErrorCode.GEO_BLOCKED,
            http_status=403,
            message=reason or "Content is not available in your region.",
            recovery_action="show_geo_blocked",
            retryable=False,
        )

    return InnerTubeError(
        code=InnerTubeErrorCode.UNAVAILABLE,
        http_status=404,
        message=reason or "Track is unavailable.",
        recovery_action="remove_from_queue",
        retryable=False,
    )
