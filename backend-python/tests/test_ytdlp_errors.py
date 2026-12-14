"""Unit tests for yt-dlp error mapping (E2/R5).

Uses fake exceptions matching verified yt-dlp classes (V10).
"""

import pytest
from unittest.mock import MagicMock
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
    HTTPError,
    TransportError,
    IncompleteRead,
    SSLError,
)

from app.services.ytdlp.errors import (
    YtdlpErrorCode,
    TypedYtdlpError,
    map_ytdlp_exception,
    raise_typed_error,
    RETRY_LATER,
    OPEN_BACKEND_UPDATE_NOTICE,
    REMOVE_FROM_QUEUE,
)


class TestMapYtdlpException:
    def test_geo_restricted_error(self):
        exc = GeoRestrictedError("Video not available in your country", countries=["US", "CA"])
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.GEO_BLOCKED
        assert typed.http_status == 403
        assert "region" in typed.message.lower()
        assert typed.recovery_action == "show_geo_blocked"
        assert typed.retryable is False

    def test_unavailable_video_error(self):
        exc = UnavailableVideoError("Video unavailable")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.UNAVAILABLE
        assert typed.http_status == 404
        assert typed.recovery_action == REMOVE_FROM_QUEUE

    def test_regex_not_found_error_generic(self):
        exc = RegexNotFoundError("Unable to extract player config")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        # Not matching extractor-outdated patterns -> UNKNOWN
        assert typed.code == YtdlpErrorCode.UNKNOWN
        assert typed.http_status == 500

    def test_regex_not_found_error_extractor_outdated(self):
        exc = RegexNotFoundError("Please update yt-dlp; youtube.com changed")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.EXTRACTOR_OUTDATED
        assert typed.http_status == 503
        assert typed.recovery_action == OPEN_BACKEND_UPDATE_NOTICE

    def test_unsupported_error_extractor_outdated(self):
        # UnsupportedError with extractor-outdated message
        exc = UnsupportedError("Please update yt-dlp; youtube.com changed")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.EXTRACTOR_OUTDATED
        assert typed.http_status == 503

    def test_unsupported_error_invalid_input(self):
        exc = UnsupportedError("https://example.com/video")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.INVALID_INPUT
        assert typed.http_status == 400

    def test_extractor_error_po_token(self):
        exc = ExtractorError("Missing PO token for this format", expected=False)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.PO_TOKEN_REQUIRED
        assert typed.http_status == 503

    def test_extractor_error_bot_check(self):
        exc = ExtractorError("Sign in to confirm you're not a bot", expected=False)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.BOT_CHECK
        assert typed.http_status == 503
        assert typed.retryable is True

    def test_extractor_error_rate_limited(self):
        exc = ExtractorError("Too Many Requests (429)", expected=False)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.RATE_LIMITED
        assert typed.http_status == 429
        assert typed.retryable is True

    def test_extractor_error_age_restricted(self):
        exc = ExtractorError("This video is age-restricted. Sign in to confirm your age.", expected=False)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.AGE_RESTRICTED
        assert typed.http_status == 403
        assert typed.recovery_action == "show_age_restricted"

    def test_extractor_error_private_expected(self):
        exc = ExtractorError("Video is private", expected=True)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.PRIVATE
        assert typed.http_status == 403

    def test_extractor_error_private_message(self):
        exc = ExtractorError("This video is private.", expected=False)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.PRIVATE
        assert typed.http_status == 403

    def test_extractor_error_unexpected_extractor_outdated(self):
        exc = ExtractorError("No formats found; please update yt-dlp", expected=False)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.EXTRACTOR_OUTDATED
        assert typed.http_status == 503

    def test_user_not_live(self):
        exc = UserNotLive("Channel is not live")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.LIVE_STREAM
        assert typed.http_status == 422
        assert typed.recovery_action == "show_live_unsupported"

    def test_content_too_short(self):
        exc = ContentTooShortError(100, 10000)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.UNAVAILABLE
        assert typed.http_status == 404

    def test_download_error_network(self):
        cause = TransportError("Connection reset")
        exc = DownloadError("Failed", exc_info=(TransportError, cause, None))
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.NETWORK
        assert typed.http_status == 502
        assert typed.retryable is True

    def test_download_error_rate_limited(self):
        exc = DownloadError("HTTP Error 429: Too Many Requests")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.RATE_LIMITED
        assert typed.http_status == 429
        assert typed.retryable is True

    def test_post_processing_error(self):
        exc = PostProcessingError("FFmpeg failed")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.UNKNOWN
        assert typed.http_status == 500

    def test_http_error_429(self):
        # HTTPError requires a Response object; create a mock
        mock_response = MagicMock()
        mock_response.status_code = 429
        exc = HTTPError(mock_response)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.RATE_LIMITED
        assert typed.http_status == 429

    def test_http_error_403_geo(self):
        mock_response = MagicMock()
        mock_response.status_code = 403
        exc = HTTPError(mock_response)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.GEO_BLOCKED
        assert typed.http_status == 403

    def test_http_error_5xx(self):
        mock_response = MagicMock()
        mock_response.status_code = 500
        exc = HTTPError(mock_response)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.NETWORK
        assert typed.http_status == 502
        assert typed.retryable is True

    def test_transport_error(self):
        exc = TransportError("Connection timeout")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.NETWORK
        assert typed.http_status == 502
        assert typed.retryable is True

    def test_incomplete_read(self):
        exc = IncompleteRead(100, 1000)
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.NETWORK
        assert typed.http_status == 502
        assert typed.retryable is True

    def test_ssl_error(self):
        exc = SSLError("Certificate verify failed")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.NETWORK
        assert typed.http_status == 502
        assert typed.retryable is True

    def test_timeout_error(self):
        exc = TimeoutError("Operation timed out")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.TIMEOUT
        assert typed.http_status == 504
        assert typed.retryable is True

    def test_unknown_exception(self):
        exc = RuntimeError("Something completely unexpected")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.UNKNOWN
        assert typed.http_status == 500
        assert typed.retryable is False

    def test_request_id_propagation(self):
        exc = GeoRestrictedError("Blocked", countries=["US"])
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.original_exception is not None
        assert typed.original_message is not None


class TestRaiseTypedError:
    def test_raises_http_exception(self):
        from fastapi import HTTPException
        typed = TypedYtdlpError(
            code=YtdlpErrorCode.GEO_BLOCKED,
            http_status=403,
            message="Not available in your region",
            recovery_action="show_geo_blocked",
            retryable=False,
        )
        with pytest.raises(HTTPException) as exc_info:
            raise_typed_error(typed, "req_123")
        assert exc_info.value.status_code == 403
        detail = exc_info.value.detail
        assert detail["code"] == "GeoBlocked"
        assert detail["message"] == "Not available in your region"
        assert detail["recovery_action"] == "show_geo_blocked"
        assert detail["retryable"] is False
        assert detail["request_id"] == "req_123"