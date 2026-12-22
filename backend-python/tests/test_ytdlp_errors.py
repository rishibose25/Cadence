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
    YtdlpWorkerError,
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

    def test_download_error_bot_check_live_verified(self):
        # E9 E2E live message, wrapped in DownloadError (not ExtractorError).
        exc = DownloadError(
            "ERROR: [youtube] YE7VzlLtp-4: Sign in to confirm you're not a bot. "
            "Use --cookies-from-browser or --cookies for the authentication."
        )
        typed = map_ytdlp_exception(exc, video_id="YE7VzlLtp-4", operation="resolve")
        assert typed.code == YtdlpErrorCode.BOT_CHECK
        assert typed.http_status == 503
        assert typed.retryable is True

    def test_download_error_unavailable_live_verified(self):
        exc = DownloadError("ERROR: [youtube] aaaaaaaaaaa: This video is unavailable")
        typed = map_ytdlp_exception(exc, video_id="aaaaaaaaaaa", operation="resolve")
        assert typed.code == YtdlpErrorCode.UNAVAILABLE
        assert typed.http_status == 404

    def test_download_error_playlist_does_not_exist_live_verified(self):
        exc = DownloadError("ERROR: [youtube:tab] PLxxx: YouTube said: The playlist does not exist.")
        typed = map_ytdlp_exception(exc, operation="episodes")
        assert typed.code == YtdlpErrorCode.UNAVAILABLE
        assert typed.http_status == 404

    def test_download_error_private(self):
        exc = DownloadError("ERROR: [youtube] abc: Private video. Sign in if you've been granted access")
        typed = map_ytdlp_exception(exc, video_id="TEST1234567", operation="resolve")
        assert typed.code == YtdlpErrorCode.PRIVATE
        assert typed.http_status == 403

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

    def test_string_code_is_coerced_not_crash(self):
        # Regression (E9 E2E): raw string codes (code="InvalidInput") crashed
        # raise_typed_error with AttributeError: 'str' object has no attribute 'value'.
        from fastapi import HTTPException
        typed = TypedYtdlpError(
            code="InvalidInput",  # type: ignore[arg-type]
            http_status=400,
            message="bad id",
            recovery_action="fix_input",
            retryable=False,
        )
        assert typed.code is YtdlpErrorCode.INVALID_INPUT
        with pytest.raises(HTTPException) as exc_info:
            raise_typed_error(typed, "req_str")
        assert exc_info.value.detail["code"] == "InvalidInput"

    def test_unknown_string_code_coerces_to_unknown(self):
        typed = TypedYtdlpError(
            code="NotACode",  # type: ignore[arg-type]
            http_status=500,
            message="x",
            recovery_action="generic_retry",
            retryable=False,
        )
        assert typed.code is YtdlpErrorCode.UNKNOWN


class TestYtdlpWorkerErrorPickling:
    """Regression (E9 E2E): raw yt-dlp exceptions don't pickle across the
    ProcessPoolExecutor boundary (unpicklable _YDLLogger refs in the context
    chain), so worker entry points must map to YtdlpWorkerError(child-side)."""

    def test_pickle_round_trip(self):
        import pickle
        typed = TypedYtdlpError(
            code=YtdlpErrorCode.NETWORK,
            http_status=503,
            message="Network failure.",
            recovery_action=RETRY_LATER,
            retryable=True,
            original_message="ssl fail",
        )
        err = YtdlpWorkerError.from_typed(typed)
        restored = pickle.loads(pickle.dumps(err))
        assert isinstance(restored, YtdlpWorkerError)
        assert restored.code == "Network"
        assert restored.http_status == 503
        assert restored.to_typed().code is YtdlpErrorCode.NETWORK

    def test_raised_from_none_excludes_unpicklable_context(self):
        import pickle

        class Bad(Exception):
            def __init__(self, msg):
                super().__init__(msg)
                self.junk = lambda: None  # unpicklable, like yt-dlp logger refs

        caught = None
        try:
            try:
                raise Bad("boom")
            except Bad:
                typed = TypedYtdlpError(
                    code=YtdlpErrorCode.UNKNOWN,
                    http_status=500,
                    message="Unexpected backend error.",
                    recovery_action="generic_retry",
                    retryable=False,
                )
                raise YtdlpWorkerError.from_typed(typed) from None
        except YtdlpWorkerError as exc:
            caught = exc
        assert caught is not None
        restored = pickle.loads(pickle.dumps(caught))
        assert restored.code == "Unknown"
        assert restored.__context__ is None

    def test_map_ytdlp_exception_unpacks_worker_error(self):
        err = YtdlpWorkerError.from_typed(
            TypedYtdlpError(
                code=YtdlpErrorCode.NO_AUDIO_FORMAT,
                http_status=422,
                message="No audio-only stream available for this video.",
                recovery_action="show_no_audio",
                retryable=False,
            )
        )
        typed = map_ytdlp_exception(err, video_id="TEST1234567", operation="resolve")
        assert typed.code is YtdlpErrorCode.NO_AUDIO_FORMAT
        assert typed.http_status == 422

    def test_guarded_extract_maps_unpicklable_yt_dlp_error(self):
        # End-to-end of the child-side guard used by resolve/search/episodes.
        from app.services.ytdlp.client import _guarded_extract

        def boom():
            exc = DownloadError("Unable to download webpage: This video is unavailable")
            exc.junk = lambda: None  # type: ignore[attr-defined]
            raise exc

        with pytest.raises(YtdlpWorkerError) as exc_info:
            _guarded_extract("resolve", "TEST1234567", boom)
        assert exc_info.value.http_status in (404, 500)
        # And it must survive the process boundary pickle:
        import pickle
        restored = pickle.loads(pickle.dumps(exc_info.value))
        assert restored.code == exc_info.value.code