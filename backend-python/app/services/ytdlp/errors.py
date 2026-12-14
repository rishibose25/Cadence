"""Typed error hierarchy and mapping for yt-dlp operations (E2/R5).

Maps yt-dlp exception classes and message patterns to typed backend errors
with user-friendly messages and concrete recovery actions.
"""

from __future__ import annotations

from dataclasses import dataclass
from enum import Enum
import logging
import re
import sys
from typing import Any

from yt_dlp.utils import (
    YoutubeDLError,
    ExtractorError,
    UnsupportedError,
    RegexNotFoundError,
    GeoRestrictedError,
    UserNotLive,
    DownloadError,
    UnavailableVideoError,
    ContentTooShortError,
    PostProcessingError,
)
from yt_dlp.networking.exceptions import (
    RequestError,
    HTTPError,
    TransportError,
    IncompleteRead,
    SSLError,
    CertificateVerifyError,
    ProxyError,
)

from app.services.playback_trace import emit_server_trace

logger = logging.getLogger(__name__)


class YtdlpErrorCode(str, Enum):
    """Typed yt-dlp error codes (R5)."""

    UNAVAILABLE = "Unavailable"
    PRIVATE = "Private"
    AGE_RESTRICTED = "AgeRestricted"
    GEO_BLOCKED = "GeoBlocked"
    RATE_LIMITED = "RateLimited"
    BOT_CHECK = "BotCheck"
    PO_TOKEN_REQUIRED = "PoTokenRequired"
    EXTRACTOR_OUTDATED = "ExtractorOutdated"
    NO_AUDIO_FORMAT = "NoAudioFormat"
    LIVE_STREAM = "LiveStream"
    NETWORK = "Network"
    TIMEOUT = "Timeout"
    UNKNOWN = "Unknown"
    INVALID_INPUT = "InvalidInput"


@dataclass(frozen=True)
class TypedYtdlpError:
    """Fully typed error with HTTP mapping and recovery action."""

    code: YtdlpErrorCode
    http_status: int
    message: str
    recovery_action: str
    retryable: bool
    original_exception: type[Exception] | None = None
    original_message: str | None = None


# --- Recovery action constants ---
RETRY_LATER = "retry_later"
OPEN_BACKEND_UPDATE_NOTICE = "open_backend_update_notice"
REMOVE_FROM_QUEUE = "remove_from_queue"
SHOW_PRIVATE = "show_private"
SHOW_AGE_RESTRICTED = "show_age_restricted"
SHOW_GEO_BLOCKED = "show_geo_blocked"
SHOW_NO_AUDIO = "show_no_audio"
SHOW_LIVE_UNSUPPORTED = "show_live_unsupported"
GENERIC_RETRY = "generic_retry"


# --- Message patterns for yt-dlp exception inspection (U10: UNVERIFIED) ---
# These are DESIGN patterns until pinned-version fixtures/canary confirm actual strings.
# DO NOT treat as verified fact; they live here as the mapping implementation target.
_PRIVATE_PATTERNS = (
    r"private",
    r"video is private",
    r"this video is private",
)
_AGE_RESTRICTED_PATTERNS = (
    r"age.restricted",
    r"confirm.your.age",
    r"age.gate",
    r"age.verification",
)
_BOT_CHECK_PATTERNS = (
    r"bot",
    r"captcha",
    r"sign.in.to.confirm.you",
    r"automated.queries",
    r"unusual.traffic",
    r"are.you.a.robot",
)
_RATE_LIMIT_PATTERNS = (
    r"too.many.requests",
    r"rate.limit",
    r"429",
)
_PO_TOKEN_PATTERNS = (
    r"po.token",
    r"missing.a.pot",
    r"proof.of.origin",
)
_EXTRACTOR_OUTDATED_PATTERNS = (
    r"please.update",
    r"outdated",
    r"no.formats.found",
    r"extractor.+deprecat",
    r"youtube.com.+changed",
)


def _msg_matches(msg: str, patterns: tuple[str, ...]) -> bool:
    if not msg:
        return False
    lowered = msg.lower()
    for pat in patterns:
        if re.search(pat, lowered):
            return True
    return False


def map_ytdlp_exception(
    exc: Exception,
    *,
    video_id: str | None = None,
    operation: str = "resolve",
) -> TypedYtdlpError:
    """Maps a yt-dlp or related exception to a TypedYtdlpError (R5).

    This is the single source of truth for error mapping. Patterns are
    UNVERIFIED (U10) until E5 canary confirms actual upstream strings.
    """
    # Emit redacted server trace for observability
    request_id = getattr(exc, "request_id", None) or "unknown"
    emit_server_trace(
        "ytdlp_error_mapped",
        video_id=video_id or "unknown",
        operation=operation,
        error_code=type(exc).__name__,
        error_message=str(exc)[:500],
        level=logging.WARNING,
    )

    # yt-dlp specific exceptions (V10 verified)
    if isinstance(exc, GeoRestrictedError):
        countries = getattr(exc, "countries", None)
        msg = f"Not available in your region{f' ({countries})' if countries else ''}."
        return TypedYtdlpError(
            code=YtdlpErrorCode.GEO_BLOCKED,
            http_status=403,
            message=msg,
            recovery_action=SHOW_GEO_BLOCKED,
            retryable=False,
            original_exception=type(exc),
            original_message=str(exc),
        )

    if isinstance(exc, UnavailableVideoError):
        return TypedYtdlpError(
            code=YtdlpErrorCode.UNAVAILABLE,
            http_status=404,
            message="Video is not available.",
            recovery_action=REMOVE_FROM_QUEUE,
            retryable=False,
            original_exception=type(exc),
            original_message=str(exc),
        )

    if isinstance(exc, RegexNotFoundError):
        # Could indicate extractor breakage
        msg = str(exc)
        if _msg_matches(msg, _EXTRACTOR_OUTDATED_PATTERNS):
            return TypedYtdlpError(
                code=YtdlpErrorCode.EXTRACTOR_OUTDATED,
                http_status=503,
                message="YouTube extractor is outdated; backend update required.",
                recovery_action=OPEN_BACKEND_UPDATE_NOTICE,
                retryable=False,
                original_exception=type(exc),
                original_message=msg,
            )
        return TypedYtdlpError(
            code=YtdlpErrorCode.UNKNOWN,
            http_status=500,
            message="Failed to extract video info.",
            recovery_action=GENERIC_RETRY,
            retryable=False,
            original_exception=type(exc),
            original_message=msg,
        )

    if isinstance(exc, UserNotLive):
        return TypedYtdlpError(
            code=YtdlpErrorCode.LIVE_STREAM,
            http_status=422,
            message="Live streams are not supported.",
            recovery_action=SHOW_LIVE_UNSUPPORTED,
            retryable=False,
            original_exception=type(exc),
            original_message=str(exc),
        )

    if isinstance(exc, UnsupportedError):
        # Unsupported URL — could be outdated extractor
        msg = str(exc)
        if _msg_matches(msg, _EXTRACTOR_OUTDATED_PATTERNS):
            return TypedYtdlpError(
                code=YtdlpErrorCode.EXTRACTOR_OUTDATED,
                http_status=503,
                message="YouTube extractor is outdated; backend update required.",
                recovery_action=OPEN_BACKEND_UPDATE_NOTICE,
                retryable=False,
                original_exception=type(exc),
                original_message=msg,
            )
        return TypedYtdlpError(
            code=YtdlpErrorCode.INVALID_INPUT,
            http_status=400,
            message="Unsupported URL or video ID.",
            recovery_action=REMOVE_FROM_QUEUE,
            retryable=False,
            original_exception=type(exc),
            original_message=msg,
        )

    if isinstance(exc, ExtractorError):
        msg = str(exc)
        expected = getattr(exc, "expected", False)

        # Check specific patterns (order matters: most specific first)
        if _msg_matches(msg, _PO_TOKEN_PATTERNS):
            return TypedYtdlpError(
                code=YtdlpErrorCode.PO_TOKEN_REQUIRED,
                http_status=503,
                message="Playback requires Proof-of-Origin token; backend configuration needed.",
                recovery_action=OPEN_BACKEND_UPDATE_NOTICE,
                retryable=False,
                original_exception=type(exc),
                original_message=msg,
            )

        if _msg_matches(msg, _AGE_RESTRICTED_PATTERNS):
            return TypedYtdlpError(
                code=YtdlpErrorCode.AGE_RESTRICTED,
                http_status=403,
                message="Age-restricted content; sign-in/cookies required.",
                recovery_action=SHOW_AGE_RESTRICTED,
                retryable=False,
                original_exception=type(exc),
                original_message=msg,
            )

        if _msg_matches(msg, _BOT_CHECK_PATTERNS):
            return TypedYtdlpError(
                code=YtdlpErrorCode.BOT_CHECK,
                http_status=503,
                message="Temporarily blocked by YouTube; retry later.",
                recovery_action=RETRY_LATER,
                retryable=True,
                original_exception=type(exc),
                original_message=msg,
            )

        if _msg_matches(msg, _RATE_LIMIT_PATTERNS) or (
            isinstance(exc, HTTPError) and getattr(exc.response, "status_code", None) == 429
        ):
            return TypedYtdlpError(
                code=YtdlpErrorCode.RATE_LIMITED,
                http_status=429,
                message="YouTube rate limited; retry later.",
                recovery_action=RETRY_LATER,
                retryable=True,
                original_exception=type(exc),
                original_message=msg,
            )

        if _msg_matches(msg, _PRIVATE_PATTERNS) or (
            expected and "private" in msg.lower()
        ):
            return TypedYtdlpError(
                code=YtdlpErrorCode.PRIVATE,
                http_status=403,
                message="Video is private.",
                recovery_action=SHOW_PRIVATE,
                retryable=False,
                original_exception=type(exc),
                original_message=msg,
            )

        if expected:
            # Expected extractor errors (geo, private, unavailable) — generic
            return TypedYtdlpError(
                code=YtdlpErrorCode.UNAVAILABLE,
                http_status=404,
                message="Video is not available.",
                recovery_action=REMOVE_FROM_QUEUE,
                retryable=False,
                original_exception=type(exc),
                original_message=msg,
            )

        # Unexpected ExtractorError — likely extractor breakage
        if _msg_matches(msg, _EXTRACTOR_OUTDATED_PATTERNS):
            return TypedYtdlpError(
                code=YtdlpErrorCode.EXTRACTOR_OUTDATED,
                http_status=503,
                message="YouTube extractor is outdated; backend update required.",
                recovery_action=OPEN_BACKEND_UPDATE_NOTICE,
                retryable=False,
                original_exception=type(exc),
                original_message=msg,
            )

        return TypedYtdlpError(
            code=YtdlpErrorCode.UNKNOWN,
            http_status=500,
            message="Failed to extract video info.",
            recovery_action=GENERIC_RETRY,
            retryable=False,
            original_exception=type(exc),
            original_message=msg,
        )

    if isinstance(exc, ContentTooShortError):
        return TypedYtdlpError(
            code=YtdlpErrorCode.UNAVAILABLE,
            http_status=404,
            message="Video content unavailable (incomplete).",
            recovery_action=REMOVE_FROM_QUEUE,
            retryable=False,
            original_exception=type(exc),
            original_message=str(exc),
        )

    if isinstance(exc, DownloadError):
        msg = str(exc)
        # Network vs other
        if isinstance(exc.exc_info, tuple) and exc.exc_info[1] is not None:
            cause = exc.exc_info[1]
            if isinstance(cause, (TransportError, IncompleteRead, SSLError, CertificateVerifyError, ProxyError)):
                return TypedYtdlpError(
                    code=YtdlpErrorCode.NETWORK,
                    http_status=502,
                    message="Network error contacting YouTube.",
                    recovery_action=RETRY_LATER,
                    retryable=True,
                    original_exception=type(exc),
                    original_message=msg,
                )
        if _msg_matches(msg, _RATE_LIMIT_PATTERNS):
            return TypedYtdlpError(
                code=YtdlpErrorCode.RATE_LIMITED,
                http_status=429,
                message="YouTube rate limited; retry later.",
                recovery_action=RETRY_LATER,
                retryable=True,
                original_exception=type(exc),
                original_message=msg,
            )
        return TypedYtdlpError(
            code=YtdlpErrorCode.UNKNOWN,
            http_status=500,
            message="Download/extraction failed.",
            recovery_action=GENERIC_RETRY,
            retryable=False,
            original_exception=type(exc),
            original_message=msg,
        )

    if isinstance(exc, PostProcessingError):
        return TypedYtdlpError(
            code=YtdlpErrorCode.UNKNOWN,
            http_status=500,
            message="Post-processing failed.",
            recovery_action=GENERIC_RETRY,
            retryable=False,
            original_exception=type(exc),
            original_message=str(exc),
        )

    # Networking exceptions
    if isinstance(exc, (TransportError, IncompleteRead, SSLError, CertificateVerifyError, ProxyError)):
        return TypedYtdlpError(
            code=YtdlpErrorCode.NETWORK,
            http_status=502,
            message="Network error contacting YouTube.",
            recovery_action=RETRY_LATER,
            retryable=True,
            original_exception=type(exc),
            original_message=str(exc),
        )

    if isinstance(exc, HTTPError):
        status = getattr(exc.response, "status_code", 0)
        if status == 429:
            return TypedYtdlpError(
                code=YtdlpErrorCode.RATE_LIMITED,
                http_status=429,
                message="YouTube rate limited; retry later.",
                recovery_action=RETRY_LATER,
                retryable=True,
                original_exception=type(exc),
                original_message=str(exc),
            )
        if status == 403:
            return TypedYtdlpError(
                code=YtdlpErrorCode.GEO_BLOCKED,
                http_status=403,
                message="Access forbidden; possibly geo-blocked.",
                recovery_action=SHOW_GEO_BLOCKED,
                retryable=False,
                original_exception=type(exc),
                original_message=str(exc),
            )
        if status >= 500:
            return TypedYtdlpError(
                code=YtdlpErrorCode.NETWORK,
                http_status=502,
                message="YouTube upstream error.",
                recovery_action=RETRY_LATER,
                retryable=True,
                original_exception=type(exc),
                original_message=str(exc),
            )

    if isinstance(exc, RequestError):
        return TypedYtdlpError(
            code=YtdlpErrorCode.NETWORK,
            http_status=502,
            message="Request error contacting YouTube.",
            recovery_action=RETRY_LATER,
            retryable=True,
            original_exception=type(exc),
            original_message=str(exc),
        )

    # Timeout (from asyncio.wait_for or socket_timeout)
    if isinstance(exc, TimeoutError) or "timeout" in str(exc).lower():
        return TypedYtdlpError(
            code=YtdlpErrorCode.TIMEOUT,
            http_status=504,
            message="Request timed out.",
            recovery_action=RETRY_LATER,
            retryable=True,
            original_exception=type(exc),
            original_message=str(exc),
        )

    # Catch-all for any YoutubeDLError not handled above
    if isinstance(exc, YoutubeDLError):
        return TypedYtdlpError(
            code=YtdlpErrorCode.UNKNOWN,
            http_status=500,
            message="YouTube extraction failed.",
            recovery_action=GENERIC_RETRY,
            retryable=False,
            original_exception=type(exc),
            original_message=str(exc),
        )

    # Completely unknown
    return TypedYtdlpError(
        code=YtdlpErrorCode.UNKNOWN,
        http_status=500,
        message="Unexpected backend error.",
        recovery_action=GENERIC_RETRY,
        retryable=False,
        original_exception=type(exc),
        original_message=str(exc),
    )


# --- HTTP exception factory for FastAPI ---
from fastapi import HTTPException


def raise_typed_error(typed: TypedYtdlpError, request_id: str) -> None:
    """Raises HTTPException with typed error envelope (R5)."""
    raise HTTPException(
        status_code=typed.http_status,
        detail={
            "code": typed.code.value,
            "message": typed.message,
            "recovery_action": typed.recovery_action,
            "retryable": typed.retryable,
            "request_id": request_id,
        },
    )