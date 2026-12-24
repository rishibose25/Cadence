"""Unit and router tests for the tombulled/innertube backend integration."""

from __future__ import annotations

import asyncio
import time
from typing import Any

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from app.config import Settings, get_settings
from app.routers import health, innertube
from app.services.innertube.cache import InnerTubeCache
from app.services.innertube.errors import InnerTubeError, InnerTubeErrorCode
from app.services.innertube.parser import (
    parse_duration_label,
    parse_player_stream,
    parse_search_items,
    parse_watch_next_items,
)
from app.services.innertube.service import InnerTubeService


class FakeInnerTubeClient:
    def __init__(self, delay_s: float = 0.0) -> None:
        self.delay_s = delay_s
        self.search_calls = 0
        self.player_calls = 0
        self.browse_calls = 0
        self.next_calls = 0
        self.player_payload: dict[str, Any] = _sample_player_payload()

    @property
    def library_available(self) -> bool:
        return True

    @property
    def library_version(self) -> str | None:
        return "2.2.0-test"

    async def search(self, query: str, params: str | None = None) -> dict[str, Any]:
        self.search_calls += 1
        if self.delay_s:
            await asyncio.sleep(self.delay_s)
        return _sample_search_payload()

    async def browse(self, browse_id: str, params: str | None = None) -> dict[str, Any]:
        self.browse_calls += 1
        return _sample_search_payload()

    async def player(self, video_id: str) -> dict[str, Any]:
        self.player_calls += 1
        if self.delay_s:
            await asyncio.sleep(self.delay_s)
        return self.player_payload

    async def next(self, video_id: str, playlist_id: str | None = None) -> dict[str, Any]:
        self.next_calls += 1
        return _sample_next_payload()


def _sample_search_payload() -> dict[str, Any]:
    return {
        "contents": {
            "tabbedSearchResultsRenderer": {
                "tabs": [
                    {
                        "tabRenderer": {
                            "content": {
                                "sectionListRenderer": {
                                    "contents": [
                                        {
                                            "musicShelfRenderer": {
                                                "contents": [
                                                    {
                                                        "musicResponsiveListItemRenderer": {
                                                            "playlistItemData": {"videoId": "YE7VzlLtp-4"},
                                                            "flexColumns": [
                                                                {
                                                                    "musicResponsiveListItemFlexColumnRenderer": {
                                                                        "text": {"runs": [{"text": "Big Buck Bunny"}]}
                                                                    }
                                                                },
                                                                {
                                                                    "musicResponsiveListItemFlexColumnRenderer": {
                                                                        "text": {
                                                                            "runs": [
                                                                                {"text": "Song"},
                                                                                {"text": " • "},
                                                                                {"text": "Blender Foundation"},
                                                                                {"text": " • "},
                                                                                {"text": "3:45"},
                                                                            ]
                                                                        }
                                                                    }
                                                                },
                                                            ],
                                                            "thumbnail": {
                                                                "musicThumbnailRenderer": {
                                                                    "thumbnail": {
                                                                        "thumbnails": [
                                                                            {
                                                                                "url": "https://i.ytimg.com/vi/YE7VzlLtp-4/hqdefault.jpg",
                                                                                "width": 480,
                                                                                "height": 360,
                                                                            }
                                                                        ]
                                                                    }
                                                                }
                                                            },
                                                        }
                                                    },
                                                    {
                                                        "playlistRenderer": {
                                                            "playlistId": "PL1234567890ABCD",
                                                            "title": {"simpleText": "Chill Mix"},
                                                            "shortBylineText": {"simpleText": "Curator"},
                                                        }
                                                    },
                                                ]
                                            }
                                        }
                                    ]
                                }
                            }
                        }
                    }
                ]
            }
        }
    }


def _sample_next_payload() -> dict[str, Any]:
    return {
        "contents": {
            "playlistPanelRenderer": {
                "contents": [
                    {
                        "playlistPanelVideoRenderer": {
                            "videoId": "dQw4w9WgXcQ",
                            "title": {"simpleText": "Up Next Track"},
                            "shortBylineText": {"simpleText": "Artist"},
                            "lengthText": {"simpleText": "3:32"},
                        }
                    }
                ]
            }
        }
    }


def _sample_player_payload(*, cipher_only: bool = False, drm: bool = False, live: bool = False) -> dict[str, Any]:
    exp = int(time.time()) + 7200
    adaptive: list[dict[str, Any]]
    if cipher_only:
        adaptive = [
            {
                "mimeType": 'audio/webm; codecs="opus"',
                "bitrate": 160000,
                "signatureCipher": "s=redacted&url=https://rr1---sn.googlevideo.com/videoplayback",
            }
        ]
    elif drm:
        adaptive = [
            {
                "mimeType": 'audio/mp4; codecs="mp4a.40.2"',
                "bitrate": 128000,
                "drmFamilies": ["WIDEVINE"],
                "url": f"https://rr1---sn.googlevideo.com/videoplayback?expire={exp}",
            }
        ]
    else:
        adaptive = [
            {
                "mimeType": 'audio/webm; codecs="opus"',
                "bitrate": 160000,
                "audioSampleRate": "48000",
                "audioChannels": 2,
                "contentLength": "4200000",
                "loudnessDb": -14.2,
                "url": f"https://rr1---sn.googlevideo.com/videoplayback?expire={exp}&itag=251",
            },
            {
                "mimeType": 'audio/mp4; codecs="mp4a.40.2"',
                "bitrate": 128000,
                "audioSampleRate": "44100",
                "audioChannels": 2,
                "contentLength": "3400000",
                "url": f"https://rr1---sn.googlevideo.com/videoplayback?expire={exp}&itag=140",
            },
        ]

    return {
        "playabilityStatus": {"status": "OK"},
        "videoDetails": {
            "videoId": "YE7VzlLtp-4",
            "title": "Test Track",
            "lengthSeconds": "225",
            "isLiveContent": live,
            "isLive": live,
        },
        "streamingData": {
            "expiresInSeconds": "7200",
            "adaptiveFormats": adaptive,
        },
    }


def test_parse_duration_label():
    assert parse_duration_label("3:45") == 225.0
    assert parse_duration_label("1:02:10") == 3730.0
    assert parse_duration_label("invalid") is None
    assert parse_duration_label(None) is None


def test_parse_search_items_extracts_music_and_playlist():
    items = parse_search_items(_sample_search_payload(), kind="all", limit=10)
    assert len(items) == 2
    assert items[0].video_id == "YE7VzlLtp-4"
    assert items[0].title == "Big Buck Bunny"
    assert items[0].channel_or_author == "Blender Foundation"
    assert items[0].duration_s == 225.0
    assert items[0].kind == "music"
    assert items[1].playlist_id == "PL1234567890ABCD"
    assert items[1].result_type == "playlist"


def test_parse_watch_next_items():
    items = parse_watch_next_items(_sample_next_payload(), limit=10)
    assert len(items) == 1
    assert items[0].video_id == "dQw4w9WgXcQ"
    assert items[0].duration_s == 212.0


def test_parse_player_stream_selects_direct_opus_and_respects_codecs():
    opus = parse_player_stream(
        _sample_player_payload(),
        video_id="YE7VzlLtp-4",
        kind="music",
        quality="high",
        accept_codecs=["opus", "aac"],
        resolver_version="innertube/test",
        fallback_ttl_s=3600,
    )
    assert opus.codec == "opus"
    assert opus.bitrate_kbps == 160
    assert opus.upstream_url is not None

    aac = parse_player_stream(
        _sample_player_payload(),
        video_id="YE7VzlLtp-4",
        kind="music",
        quality="high",
        accept_codecs=["aac"],
        resolver_version="innertube/test",
        fallback_ttl_s=3600,
    )
    assert aac.codec == "aac"
    assert aac.container == "m4a"


def test_parse_player_stream_refuses_cipher_drm_and_live():
    with pytest.raises(InnerTubeError) as cipher_exc:
        parse_player_stream(
            _sample_player_payload(cipher_only=True),
            video_id="YE7VzlLtp-4",
            kind="music",
            quality="high",
            accept_codecs=None,
            resolver_version="innertube/test",
            fallback_ttl_s=3600,
        )
    assert cipher_exc.value.is_cipher_protected is True
    assert cipher_exc.value.is_fallback_eligible is True

    with pytest.raises(InnerTubeError) as drm_exc:
        parse_player_stream(
            _sample_player_payload(drm=True),
            video_id="YE7VzlLtp-4",
            kind="music",
            quality="high",
            accept_codecs=None,
            resolver_version="innertube/test",
            fallback_ttl_s=3600,
        )
    assert drm_exc.value.is_cipher_protected is True

    with pytest.raises(InnerTubeError) as live_exc:
        parse_player_stream(
            _sample_player_payload(live=True),
            video_id="YE7VzlLtp-4",
            kind="music",
            quality="high",
            accept_codecs=None,
            resolver_version="innertube/test",
            fallback_ttl_s=3600,
        )
    assert live_exc.value.code == InnerTubeErrorCode.LIVE_STREAM


@pytest.mark.asyncio
async def test_service_caches_and_singleflights_requests():
    settings = Settings(innertube_enabled=True, innertube_search_ttl_s=180)
    fake = FakeInnerTubeClient(delay_s=0.05)
    service = InnerTubeService(settings=settings, client=fake, cache=InnerTubeCache(settings))

    first, second = await asyncio.gather(
        service.search("big buck bunny", kind="all", limit=10),
        service.search("big buck bunny", kind="all", limit=10),
    )
    assert fake.search_calls == 1
    assert first.items[0].video_id == second.items[0].video_id

    cached = await service.search("big buck bunny", kind="all", limit=10)
    assert cached.cached is True
    assert fake.search_calls == 1
    block = service.health_block()
    assert block.cache_hits == 1
    assert block.singleflight_hits == 1


def test_innertube_router_endpoints():
    settings = Settings(innertube_enabled=True, ytdlp_rate_limit_per_minute=0)
    app = FastAPI()
    app.dependency_overrides[get_settings] = lambda: settings
    fake = FakeInnerTubeClient()
    app.state.innertube_service = InnerTubeService(
        settings=settings,
        client=fake,
        cache=InnerTubeCache(settings),
    )
    app.include_router(innertube.router)
    app.include_router(health.router)

    client = TestClient(app)

    resp = client.get("/v1/innertube/search?q=bunny")
    assert resp.status_code == 200
    body = resp.json()
    assert body["resolver_version"] == "innertube/2.2.0-test"
    assert len(body["items"]) == 2

    qp = client.get("/v1/innertube/quick-picks?limit=5")
    assert qp.status_code == 200
    assert len(qp.json()["items"]) == 2

    radio = client.get("/v1/innertube/radio/YE7VzlLtp-4?limit=5")
    assert radio.status_code == 200
    assert radio.json()["items"][0]["video_id"] == "dQw4w9WgXcQ"

    meta = client.get("/v1/innertube/stream/YE7VzlLtp-4?metadata_only=true&accept_codecs=opus")
    assert meta.status_code == 200
    meta_json = meta.json()
    assert meta_json["codec"] == "opus"
    assert "upstream_url" not in meta_json
    assert "upstream_headers" not in meta_json

    bad = client.get("/v1/innertube/stream/not-valid-id?metadata_only=true")
    assert bad.status_code == 400
