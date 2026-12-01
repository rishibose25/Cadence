from typing import Any

from fastapi.testclient import TestClient

from app.config import Settings
from app.dependencies import get_catalog_source
from app.main import create_app
from app.services.ytmusic_source import YouTubeMusicCatalogSource


class FakeYTMusicClient:
    """Deterministic in-memory stand-in for ytmusicapi.YTMusic for FastAPI contract tests."""

    def search(self, query: str, filter: str | None = None, limit: int = 20) -> list[dict[str, Any]]:
        if filter == "podcasts":
            return [
                {
                    "browseId": "MPSPpod_001",
                    "title": f"{query} Audio Talk",
                    "resultType": "podcast",
                    "author": "Synth Lab",
                    "thumbnails": [{"url": "https://example.invalid/pod.jpg", "width": 544, "height": 544}],
                },
                {
                    "videoId": "song_leak",
                    "title": "Music Track Should Be Excluded",
                    "resultType": "song",
                    "duration": "3:20",
                },
            ]
        if filter == "episodes":
            return [
                {
                    "videoId": "ep_001",
                    "title": f"{query} Episode 1",
                    "resultType": "episode",
                    "videoType": "MUSIC_VIDEO_TYPE_PODCAST_EPISODE",
                    "duration": "45:10",
                    "date": "Nov 2026",
                    "podcast": {"id": "MPSPpod_001", "name": f"{query} Audio Talk"},
                }
            ]
        if filter == "videos":
            return [
                {
                    "videoId": "vid_001",
                    "title": f"{query} (Official Video)",
                    "resultType": "video",
                    "videoType": "MUSIC_VIDEO_TYPE_OMV",
                    "duration": "4:05",
                    "artists": [{"id": "art_1", "name": "Kestrel & The Wires"}],
                }
            ]
        return [
            {
                "videoId": "song_001",
                "title": f"{query} Echo",
                "resultType": "song",
                "videoType": "MUSIC_VIDEO_TYPE_ATV",
                "duration": "3:56",
                "artists": [{"id": "art_1", "name": "Kestrel & The Wires"}],
                "album": {"id": "alb_1", "name": "Midnight Echo"},
                "thumbnails": [{"url": "https://example.invalid/art.jpg", "width": 544, "height": 544}],
            },
            {
                "videoId": "vid_blocked",
                "title": "Long Live Broadcast",
                "resultType": "video",
                "videoType": "MUSIC_VIDEO_TYPE_UGC",
                "duration": "LIVE",
                "artists": [{"id": "art_2", "name": "Streamers"}],
            },
            {
                "videoId": "mix_blocked",
                "title": "60 Minute Nonstop Mix",
                "resultType": "song",
                "duration": "60:00",
                "artists": [{"id": "art_3", "name": "DJ"}],
            },
        ]

    def get_home(self, limit: int = 6) -> list[dict[str, Any]]:
        return [
            {
                "title": "Quick picks",
                "contents": [
                    {
                        "videoId": "qp_001",
                        "title": "Sodium Streetlights",
                        "resultType": "song",
                        "duration": "4:06",
                        "artists": [{"id": "art_1", "name": "Kestrel"}],
                    },
                    {
                        "videoId": "qp_pod",
                        "title": "Talk Show Episode",
                        "resultType": "episode",
                        "duration": "25:00",
                    },
                ],
            },
            {
                "title": "Featured playlists",
                "contents": [
                    {
                        "playlistId": "RDCLAK5uy_night",
                        "title": "Afterglow Frequencies",
                        "resultType": "playlist",
                        "thumbnails": [{"url": "https://example.invalid/pl.jpg", "width": 544, "height": 544}],
                    },
                ],
            },
            {
                "title": "New releases",
                "contents": [
                    {
                        "browseId": "MPREb_001",
                        "title": "Midnight Echo",
                        "resultType": "album",
                        "artists": [{"id": "art_1", "name": "Kestrel & The Wires"}],
                        "thumbnails": [{"url": "https://example.invalid/alb.jpg", "width": 544, "height": 544}],
                    },
                ],
            },
        ]

    def get_song(self, videoId: str) -> dict[str, Any]:
        if videoId == "missing":
            return {}
        return {
            "videoDetails": {
                "videoId": videoId,
                "title": "Sodium Streetlights",
                "author": "Kestrel & The Wires",
                "channelId": "art_1",
                "lengthSeconds": "246",
                "musicVideoType": "MUSIC_VIDEO_TYPE_ATV",
                "isLiveContent": False,
                "thumbnail": {"thumbnails": [{"url": "https://example.invalid/cover.jpg", "width": 544, "height": 544}]},
            },
            "playabilityStatus": {"status": "OK"},
            "streamingData": {
                "expiresInSeconds": "21600",
                "adaptiveFormats": [
                    {
                        "itag": 251,
                        "mimeType": "audio/webm; codecs=\"opus\"",
                        "bitrate": 160000,
                        "url": f"https://stream.example.invalid/audio/{videoId}?itag=251",
                    },
                    {
                        "itag": 140,
                        "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                        "bitrate": 128000,
                        "url": f"https://stream.example.invalid/audio/{videoId}?itag=140",
                    },
                    {
                        "itag": 134,
                        "mimeType": "video/mp4; codecs=\"avc1.4d401e\"",
                        "bitrate": 450000,
                        "width": 640,
                        "height": 360,
                        "url": f"https://stream.example.invalid/clip/{videoId}?h=360",
                    },
                    {
                        "itag": 135,
                        "mimeType": "video/mp4; codecs=\"avc1.4d401f\"",
                        "bitrate": 780000,
                        "width": 854,
                        "height": 480,
                        "url": f"https://stream.example.invalid/clip/{videoId}?h=480",
                    },
                    {
                        "itag": 136,
                        "mimeType": "video/mp4; codecs=\"avc1.4d401f\"",
                        "bitrate": 1600000,
                        "width": 1280,
                        "height": 720,
                        "url": f"https://stream.example.invalid/clip/{videoId}?h=720",
                    },
                ],
            },
        }

    def get_album(self, browseId: str) -> dict[str, Any]:
        return {
            "title": "Midnight Echo",
            "year": "2024",
            "artists": [{"id": "art_1", "name": "Kestrel & The Wires"}],
            "thumbnails": [{"url": "https://example.invalid/alb.jpg", "width": 544, "height": 544}],
            "tracks": [
                {
                    "videoId": "song_001",
                    "title": "Rain on Concrete",
                    "duration": "3:56",
                    "artists": [{"id": "art_1", "name": "Kestrel & The Wires"}],
                }
            ],
            "other_versions": [{"browseId": "alb_1_inst", "title": "Midnight Echo (Instrumental)", "year": "2024"}],
        }

    def get_artist(self, channelId: str) -> dict[str, Any]:
        return {
            "name": "Kestrel & The Wires",
            "subscribers": "420K subscribers",
            "songs": {
                "results": [
                    {"videoId": "song_001", "title": "Rain on Concrete", "duration": "3:56"}
                ]
            },
            "albums": {
                "results": [{"browseId": "alb_1", "title": "Midnight Echo", "year": "2024"}]
            },
            "related": {"results": [{"browseId": "art_2", "title": "Maren Vane"}]},
        }

    def get_playlist(self, playlistId: str, limit: int = 100) -> dict[str, Any]:
        return {
            "title": "Night Architecture",
            "tracks": [
                {"videoId": "song_001", "title": "Rain on Concrete", "resultType": "song", "duration": "3:56"},
                {"videoId": "vid_999", "title": "Vlog", "resultType": "video", "duration": "8:00"},
            ],
        }

    def get_watch_playlist(self, videoId: str, limit: int = 25) -> dict[str, Any]:
        return {
            "tracks": [
                {"videoId": "song_002", "title": "Sodium Streetlights", "resultType": "song", "duration": "4:06"},
                {"videoId": "ep_99", "title": "Interview", "resultType": "episode", "duration": "18:00"},
            ]
        }

    def get_podcast(self, playlistId: str, limit: int = 100) -> dict[str, Any]:
        if playlistId == "missing_show":
            return {}
        return {
            "title": "Synth Lab Weekly",
            "author": {"id": "ch_1", "name": "Synth Lab"},
            "description": "Deep dives into analog & DSP synthesis.",
            "thumbnails": [{"url": "https://example.invalid/pod.jpg", "width": 544, "height": 544}],
            "episodes": [
                {
                    "videoId": "ep_001",
                    "title": "Episode 1: Analog Filters",
                    "duration": "42:15",
                    "date": "Nov 2026",
                },
                {
                    "videoId": "ep_live",
                    "title": "Live Stream",
                    "duration": "LIVE",
                    "isLive": True,
                },
            ],
        }


def _client_with_fake_ytm() -> TestClient:
    app = create_app()
    fake_source = YouTubeMusicCatalogSource(settings=Settings(), client=FakeYTMusicClient())
    app.dependency_overrides[get_catalog_source] = lambda: fake_source
    return TestClient(app)


def test_search_enforces_music_filter_and_video_toggle() -> None:
    with _client_with_fake_ytm() as client:
        default_resp = client.get("/search", params={"q": "Midnight", "category": "songs"})
        assert default_resp.status_code == 200
        body = default_resp.json()
        assert body["music_filter_applied"] is True
        assert [item["source_id"] for item in body["items"]] == ["song_001"]

        with_videos = client.get(
            "/search",
            params={"q": "Midnight", "category": "songs", "include_music_videos": True},
        )
        assert with_videos.status_code == 200
        items = with_videos.json()["items"]
        assert [item["source_id"] for item in items] == ["song_001", "vid_001"]
        assert items[1]["badge_label"] == "Video"
        assert items[1]["is_audio_only"] is True


def test_quick_picks_radio_album_artist_playlist_contracts() -> None:
    with _client_with_fake_ytm() as client:
        qp = client.get("/catalog/quick-picks")
        assert qp.status_code == 200
        assert [i["source_id"] for i in qp.json()["items"]] == ["qp_001"]

        radio = client.get("/catalog/radio/song_001")
        assert radio.status_code == 200
        assert [i["source_id"] for i in radio.json()["items"]] == ["song_002"]

        album = client.get("/catalog/albums/alb_1")
        assert album.status_code == 200
        assert album.json()["title"] == "Midnight Echo"
        assert len(album.json()["tracks"]) == 1

        artist = client.get("/catalog/artists/art_1")
        assert artist.status_code == 200
        assert artist.json()["name"] == "Kestrel & The Wires"
        assert len(artist.json()["top_tracks"]) == 1

        playlist = client.get("/playlists/pl_1")
        assert playlist.status_code == 200
        assert playlist.json()["track_count"] == 1
        assert playlist.json()["music_filter_applied"] is True


def test_stream_resolution_respects_quality_and_returns_audio_only() -> None:
    with _client_with_fake_ytm() as client:
        normal_res = client.get("/stream/song_001", params={"quality": "normal"})
        assert normal_res.status_code == 200
        normal_json = normal_res.json()
        assert normal_json["audio_only"] is True
        assert normal_json["bitrate_kbps"] == 128
        assert normal_json["codec"] == "aac"

        high_res = client.get("/stream/song_001", params={"quality": "high"})
        assert high_res.status_code == 200
        high_json = high_res.json()
        assert high_json["audio_only"] is True
        assert high_json["bitrate_kbps"] == 160
        assert high_json["codec"] == "opus"

        not_found = client.get("/stream/missing")
        assert not_found.status_code == 404


def test_podcasts_endpoints_isolated_from_music_catalog() -> None:
    with _client_with_fake_ytm() as client:
        pod_search = client.get("/podcasts/search", params={"q": "Synth"})
        assert pod_search.status_code == 200
        body = pod_search.json()
        assert body["podcast_isolation_active"] is True
        assert [s["source_id"] for s in body["shows"]] == ["MPSPpod_001"]
        assert [e["source_id"] for e in body["episodes"]] == ["ep_001"]

        show = client.get("/podcasts/MPSPpod_001")
        assert show.status_code == 200
        show_json = show.json()
        assert show_json["title"] == "Synth Lab Weekly"
        assert [e["source_id"] for e in show_json["episodes"]] == ["ep_001"]

        missing_show = client.get("/podcasts/missing_show")
        assert missing_show.status_code == 404


def test_featured_and_clip_endpoints() -> None:
    with _client_with_fake_ytm() as client:
        featured = client.get("/catalog/featured")
        assert featured.status_code == 200
        f_json = featured.json()
        assert f_json["music_filter_applied"] is True
        section_titles = [s["title"] for s in f_json["sections"]]
        assert "Featured playlists" in section_titles
        assert "New releases" in section_titles
        all_item_ids = [item["source_id"] for s in f_json["sections"] for item in s["items"]]
        assert "qp_pod" not in all_item_ids

        clip_480 = client.get("/catalog/clip/song_001", params={"max_height": 480})
        assert clip_480.status_code == 200
        c480 = clip_480.json()
        assert c480["video_only"] is True
        assert c480["height"] == 480
        assert "h=480" in c480["clip_url"]

        clip_360 = client.get("/catalog/clip/song_001", params={"max_height": 360})
        assert clip_360.status_code == 200
        c360 = clip_360.json()
        assert c360["video_only"] is True
        assert c360["height"] == 360
        assert "h=360" in c360["clip_url"]


def test_extractor_rules_endpoint_returns_verified_descriptor() -> None:
    with _client_with_fake_ytm() as client:
        resp = client.get("/system/extractor-rules")
        assert resp.status_code == 200
        body = resp.json()
        assert body["extractor_id"] == "ytmusic_audio_rules"
        assert body["bundle_version"] >= 20261201
        assert len(body["sha256"]) == 64
        assert 251 in body["audio_itag_preference"]


