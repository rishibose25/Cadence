import time
from typing import Any

import httpx
from fastapi.testclient import TestClient

from app.config import Settings
from app.dependencies import get_playback_pipeline
from app.main import create_app
from app.schemas.track import (
    PlaybackMode,
    PlaybackResolutionRequest,
    PlaybackStatus,
    SourceType,
    StreamQuality,
)
from app.services.playback_resolver import (
    LicensedCatalogPlaybackAdapter,
    PlaybackResolutionPipeline,
    YouTubeMusicMetadataOnlyAdapter,
)
from app.services.url_security import (
    InvalidPlaybackHostError,
    redact_sensitive_text,
    validate_authorized_tls_uri,
)


def _settings(base_url: str = "https://audio.licensed-catalog.example") -> Settings:
    return Settings(
        licensed_api_base_url=base_url,
        licensed_api_token="server_side_secret_token",
        licensed_allowed_hosts="audio.licensed-catalog.example,cdn.licensed-catalog.example",
        playback_request_timeout_seconds=5.0,
        playback_max_concurrency=4,
        playback_rate_limit_per_sec=50.0,
    )


def _client_with_mock_provider(handler: Any) -> TestClient:
    settings = _settings()
    transport = httpx.MockTransport(handler)
    mock_http = httpx.AsyncClient(transport=transport)
    adapter = LicensedCatalogPlaybackAdapter(settings=settings, http_client=mock_http)
    pipeline = PlaybackResolutionPipeline(
        settings=settings,
        adapters={
            SourceType.YOUTUBE_MUSIC: YouTubeMusicMetadataOnlyAdapter(),
            SourceType.LICENSED_CATALOG: adapter,
        },
    )
    app = create_app()
    app.dependency_overrides[get_playback_pipeline] = lambda: pipeline
    return TestClient(app)


def test_authorized_provider_resolves_ready_descriptor() -> None:
    calls: list[str] = []
    future_expiry = int((time.time() + 3600) * 1000)

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request.url.path)
        assert request.headers["Authorization"] == "Bearer server_side_secret_token"
        return httpx.Response(
            200,
            json={
                "entitled": True,
                "playback_uri": "https://cdn.licensed-catalog.example/tracks/lic_42.flac",
                "mime_type": "audio/flac",
                "codec": "flac",
                "sample_rate_hz": 48000,
                "bitrate_kbps": 1411,
                "expires_at_epoch_ms": future_expiry,
                "offline_permitted": False,
                "refresh_supported": True,
            },
        )

    with _client_with_mock_provider(handler) as client:
        resp = client.post(
            "/playback/resolve",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_42",
                "track_id": "licensed:lic_42",
                "quality": "best",
                "request_id": "req_12345678",
                "refresh": False,
            },
        )
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "ready"
        assert body["playback_mode"] == "direct_tls_stream"
        assert body["playback_uri"] == "https://cdn.licensed-catalog.example/tracks/lic_42.flac"
        assert body["codec"] == "flac"
        assert body["sample_rate_hz"] == 48000
        assert body["offline_permitted"] is False
        assert calls == ["/v1/playback/resolve"]


def test_youtube_music_metadata_only_returns_unsupported_source() -> None:
    calls: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(str(request.url))
        return httpx.Response(500)

    with _client_with_mock_provider(handler) as client:
        resp = client.post(
            "/playback/resolve",
            json={
                "source": "youtube_music",
                "source_id": "song_001",
                "track_id": "ytm:song_001",
                "quality": "high",
                "request_id": "req_ytm_0001",
            },
        )
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "unsupported_source"
        assert body["playback_mode"] == "none"
        assert body["playback_uri"] is None
        assert body["offline_permitted"] is False
        assert calls == []


def test_401_and_403_return_not_authorized_with_zero_retries() -> None:
    for status_code in (401, 403):
        attempt_count = 0

        def handler(request: httpx.Request) -> httpx.Response:
            nonlocal attempt_count
            attempt_count += 1
            return httpx.Response(status_code, json={"error": "denied"})

        with _client_with_mock_provider(handler) as client:
            resp = client.post(
                "/playback/resolve",
                json={
                    "source": "licensed_catalog",
                    "source_id": "lic_denied",
                    "track_id": "licensed:lic_denied",
                    "quality": "high",
                    "request_id": f"req_auth_{status_code}",
                },
            )
            assert resp.status_code == 200
            body = resp.json()
            assert body["status"] == "not_authorized"
            assert body["playback_uri"] is None
            assert attempt_count == 1


def test_expired_descriptor_refreshes_only_via_documented_refresh_endpoint() -> None:
    paths: list[str] = []
    future_expiry = int((time.time() + 1800) * 1000)

    def handler(request: httpx.Request) -> httpx.Response:
        paths.append(request.url.path)
        if request.url.path == "/v1/playback/resolve":
            return httpx.Response(410, json={"error": "expired"})
        return httpx.Response(
            200,
            json={
                "entitled": True,
                "playback_uri": "https://cdn.licensed-catalog.example/tracks/refreshed.opus",
                "mime_type": "audio/webm",
                "codec": "opus",
                "bitrate_kbps": 160,
                "expires_at_epoch_ms": future_expiry,
                "refresh_supported": True,
            },
        )

    with _client_with_mock_provider(handler) as client:
        first = client.post(
            "/playback/resolve",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_exp",
                "track_id": "licensed:lic_exp",
                "quality": "high",
                "request_id": "req_exp_0001",
                "refresh": False,
            },
        )
        assert first.json()["status"] == "expired"
        assert first.json()["refresh_supported"] is True

        refreshed = client.post(
            "/playback/resolve",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_exp",
                "track_id": "licensed:lic_exp",
                "quality": "high",
                "request_id": "req_exp_0002",
                "refresh": True,
            },
        )
        assert refreshed.json()["status"] == "ready"
        assert refreshed.json()["playback_uri"] == "https://cdn.licensed-catalog.example/tracks/refreshed.opus"
        assert paths == ["/v1/playback/resolve", "/v1/playback/refresh"]


def test_invalid_or_ssrf_playback_hosts_are_rejected() -> None:
    allowed = frozenset({"cdn.licensed-catalog.example"})
    bad_uris = [
        "http://cdn.licensed-catalog.example/audio.flac",
        "https://127.0.0.1/audio.flac",
        "https://169.254.169.254/latest/meta-data",
        "https://localhost/audio.flac",
        "https://evil.untrusted.example/audio.flac",
        "https://user:pass@cdn.licensed-catalog.example/audio.flac",
    ]
    for bad in bad_uris:
        try:
            validate_authorized_tls_uri(bad, allowed_hosts=allowed)
            raise AssertionError(f"Expected rejection for {bad}")
        except InvalidPlaybackHostError:
            pass

    def bad_host_handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            json={
                "entitled": True,
                "playback_uri": "https://169.254.169.254/internal.flac",
            },
        )

    with _client_with_mock_provider(bad_host_handler) as client:
        resp = client.post(
            "/playback/resolve",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_ssrf",
                "track_id": "licensed:lic_ssrf",
                "quality": "high",
                "request_id": "req_ssrf_001",
            },
        )
        body = resp.json()
        assert body["status"] == "unavailable"
        assert body["playback_uri"] is None
        assert body["error_code"] == "invalid_playback_host"


def test_log_redaction_strips_credentials_and_signed_url_params() -> None:
    raw = (
        "GET https://cdn.licensed-catalog.example/audio.opus?sig=abc123&expires=1700000000"
        "&token=topsecret_tok Authorization: Bearer my_jwt_token cookie=SESS=xyz99"
    )
    redacted = redact_sensitive_text(raw)
    assert "abc123" not in redacted
    assert "topsecret_tok" not in redacted
    assert "my_jwt_token" not in redacted
    assert "xyz99" not in redacted
    assert "[REDACTED]" in redacted


def test_network_failure_returns_typed_network_failure_state() -> None:
    def failing_handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectTimeout("timed out", request=request)

    with _client_with_mock_provider(failing_handler) as client:
        resp = client.post(
            "/playback/resolve",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_net",
                "track_id": "licensed:lic_net",
                "quality": "high",
                "request_id": "req_net_0001",
            },
        )
        body = resp.json()
        assert body["status"] == "network_failure"
        assert body["playback_uri"] is None


def test_transient_network_error_uses_bounded_retry_and_recovers() -> None:
    attempts = 0
    future_expiry = int((time.time() + 1800) * 1000)

    def flaky_handler(request: httpx.Request) -> httpx.Response:
        nonlocal attempts
        attempts += 1
        if attempts == 1:
            raise httpx.ConnectTimeout("transient timeout", request=request)
        return httpx.Response(
            200,
            json={
                "entitled": True,
                "playback_uri": "https://cdn.licensed-catalog.example/tracks/recovered.flac",
                "mime_type": "audio/flac",
                "codec": "flac",
                "bitrate_kbps": 1411,
                "loudness_db": -3.2,
                "expires_at_epoch_ms": future_expiry,
                "offline_permitted": False,
                "refresh_supported": True,
            },
        )

    with _client_with_mock_provider(flaky_handler) as client:
        resp = client.post(
            "/playback/resolve",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_retry",
                "track_id": "licensed:lic_retry",
                "quality": "best",
                "request_id": "req_retry_01",
                "accept_codecs": ["flac", "opus"],
            },
        )
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "ready"
        assert body["loudness_db"] == -3.2
        assert body["accepted_codecs"] == ["flac", "opus"]
        assert attempts == 2


def test_multi_format_provider_negotiates_native_codec_over_transcode() -> None:
    future_expiry = int((time.time() + 1800) * 1000)

    def multi_handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            json={
                "entitled": True,
                "formats": [
                    {
                        "playback_uri": "https://cdn.licensed-catalog.example/tracks/multi.opus",
                        "mime_type": "audio/webm; codecs=\"opus\"",
                        "codec": "opus",
                        "bitrate_kbps": 160,
                        "sample_rate_hz": 48000,
                        "is_transcoded": False,
                        "expires_at_epoch_ms": future_expiry,
                    },
                    {
                        "playback_uri": "https://cdn.licensed-catalog.example/tracks/multi.m4a",
                        "mime_type": "audio/mp4; codecs=\"mp4a.40.2\"",
                        "codec": "aac",
                        "bitrate_kbps": 256,
                        "sample_rate_hz": 44100,
                        "is_transcoded": False,
                        "expires_at_epoch_ms": future_expiry,
                    },
                ],
            },
        )

    with _client_with_mock_provider(multi_handler) as client:
        resp = client.post(
            "/playback/resolve",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_multi",
                "track_id": "licensed:lic_multi",
                "quality": "high",
                "request_id": "req_multi_01",
                "accept_codecs": ["opus", "aac"],
                "preferred_codec": "opus",
                "allow_transcode": False,
            },
        )
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "ready"
        assert body["codec"] == "opus"
        assert body["playback_uri"] == "https://cdn.licensed-catalog.example/tracks/multi.opus"
        assert body["is_transcoded"] is False


def test_rate_limit_429_respects_retry_after_and_blocks_repeated_probes() -> None:
    calls: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request.url.path)
        return httpx.Response(
            429,
            headers={"Retry-After": "15"},
            json={"error": "rate_limit_exceeded"},
        )

    with _client_with_mock_provider(handler) as client:
        first = client.post(
            "/v1/playback/resolve",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_rl_01",
                "track_id": "licensed:lic_rl_01",
                "quality": "high",
                "request_id": "req_rl_0001",
            },
        )
        assert first.status_code == 200
        assert first.json()["status"] == "unavailable"
        assert first.json()["error_code"] == "rate_limit_exceeded"
        assert len(calls) == 1

        # Subsequent call during cooldown must not probe upstream again
        second = client.post(
            "/v1/playback/resolve",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_rl_02",
                "track_id": "licensed:lic_rl_02",
                "quality": "high",
                "request_id": "req_rl_0002",
            },
        )
        assert second.status_code == 200
        assert second.json()["status"] == "unavailable"
        assert second.json()["error_code"] == "rate_limit_exceeded"
        assert len(calls) == 1


def test_bot_challenge_and_451_stop_retries_and_mark_cooldown() -> None:
    calls: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request.url.path)
        return httpx.Response(
            451,
            headers={"X-Provider-Challenge": "captcha_required"},
            json={"error_code": "bot_challenge_detected"},
        )

    with _client_with_mock_provider(handler) as client:
        first = client.post(
            "/v1/playback/resolve",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_chal_01",
                "track_id": "licensed:lic_chal_01",
                "quality": "high",
                "request_id": "req_chal_001",
            },
        )
        assert first.status_code == 200
        assert first.json()["status"] == "unavailable"
        assert first.json()["error_code"] == "bot_challenge_detected"
        assert len(calls) == 1

        second = client.post(
            "/v1/playback/refresh",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_chal_01",
                "track_id": "licensed:lic_chal_01",
                "request_id": "req_chal_002",
                "quality": "high",
            },
        )
        assert second.status_code == 200
        assert second.json()["status"] == "unavailable"
        assert second.json()["error_code"] == "bot_challenge_detected"
        assert len(calls) == 1


def test_v1_mock_playback_route_and_v1_refresh_endpoint() -> None:
    calls: list[str] = []
    future_expiry = int((time.time() + 1800) * 1000)

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request.url.path)
        return httpx.Response(
            200,
            json={
                "entitled": True,
                "playback_uri": "https://cdn.licensed-catalog.example/tracks/v1_refresh.opus",
                "mime_type": "audio/webm",
                "codec": "opus",
                "bitrate_kbps": 160,
                "expires_at_epoch_ms": future_expiry,
                "refresh_supported": True,
            },
        )

    with _client_with_mock_provider(handler) as client:
        mock_resp = client.post(
            "/v1/playback/resolve",
            json={
                "source": "licensed_catalog",
                "source_id": "mock_track_001",
                "track_id": "mock:mock_track_001",
                "quality": "high",
                "request_id": "req_mock_v1_01",
            },
        )
        assert mock_resp.status_code == 200
        assert mock_resp.json()["status"] == "ready"
        assert mock_resp.json()["codec"] == "opus"
        assert calls == []

        refresh_resp = client.post(
            "/v1/playback/refresh",
            json={
                "source": "licensed_catalog",
                "source_id": "lic_ref_99",
                "track_id": "licensed:lic_ref_99",
                "request_id": "req_v1_ref_01",
                "quality": "high",
            },
        )
        assert refresh_resp.status_code == 200
        assert refresh_resp.json()["status"] == "ready"
        assert calls == ["/v1/playback/refresh"]


