from typing import Any

from fastapi.testclient import TestClient

from app.config import Settings
from app.dependencies import get_catalog_source
from app.main import create_app
from app.services.ffmpeg_transcoder import (
    build_ffmpeg_transcode_args,
    redact_stream_url,
    select_transcode_target,
)
from app.services.ytmusic_source import YouTubeMusicCatalogSource
from tests.test_api_contract import FakeYTMusicClient


class ExoticCodecYTMClient(FakeYTMusicClient):
    """Simulates a source that only offers an incompatible codec unless transcoded."""

    def get_song(self, videoId: str) -> dict[str, Any]:
        base = super().get_song(videoId)
        if not base:
            return base
        if videoId == "exotic_ac3":
            base["playerConfig"] = {"audioConfig": {"loudnessDb": -5.4}}
            base["streamingData"]["adaptiveFormats"] = [
                {
                    "itag": 328,
                    "mimeType": 'audio/mp4; codecs="ec-3"',
                    "bitrate": 384000,
                    "audioSampleRate": "48000",
                    "url": "https://stream.example.invalid/audio/exotic_ac3?sig=TOPSECRET&ip=198.51.100.2",
                }
            ]
        return base


def _client() -> TestClient:
    app = create_app()
    source = YouTubeMusicCatalogSource(settings=Settings(), client=ExoticCodecYTMClient())
    app.dependency_overrides[get_catalog_source] = lambda: source
    return TestClient(app)


def test_accept_codecs_prefers_native_compatible_format_without_transcode() -> None:
    with _client() as client:
        resp = client.get(
            "/stream/song_001",
            params={"quality": "high", "accept_codecs": "aac,mp3", "allow_transcode": True},
        )
        assert resp.status_code == 200
        body = resp.json()
        assert body["codec"] == "aac"
        assert body["is_transcoded"] is False
        assert body["accepted_codecs"] == ["aac", "mp3"]


def test_opt_in_transcode_triggers_only_when_incompatible() -> None:
    with _client() as client:
        blocked = client.get(
            "/stream/exotic_ac3",
            params={"quality": "high", "accept_codecs": "opus,aac", "allow_transcode": False},
        )
        assert blocked.status_code == 422

        transcoded = client.get(
            "/stream/exotic_ac3",
            params={"quality": "high", "accept_codecs": "opus,aac", "allow_transcode": True},
        )
        assert transcoded.status_code == 200
        body = transcoded.json()
        assert body["is_transcoded"] is True
        assert body["codec"] == "opus"
        assert body["sample_rate_hz"] == 48000
        assert body["loudness_db"] == -5.4


def test_transcode_policy_and_url_redaction() -> None:
    # Lossless -> FLAC, Lossy -> Opus, never lossy-to-lossy if compatible exists
    assert select_transcode_target("opus", ["opus", "aac"]) is None
    assert select_transcode_target("ape", ["opus", "aac"]) == "opus"
    assert select_transcode_target("flac", ["alac", "opus"]) == "alac"

    args = build_ffmpeg_transcode_args("https://example.invalid/audio", "opus", 160)
    assert "-c:a" in args and "libopus" in args

    redacted = redact_stream_url("https://example.invalid/a?sig=SECRET&n=THROTTLE&ip=192.0.2.5&itag=251")
    assert "SECRET" not in (redacted or "")
    assert "THROTTLE" not in (redacted or "")
    assert "192.0.2.5" not in (redacted or "")
    assert "itag=251" in (redacted or "")
