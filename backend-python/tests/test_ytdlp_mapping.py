"""Unit tests for yt-dlp info_dict -> response model mapping (E2)."""

import pytest
import json
import copy
from datetime import datetime, timezone

from app.services.ytdlp.mapping import (
    map_resolved_stream,
    map_search_results,
    map_episodes,
    ResolveContext,
)
from app.services.ytdlp.validation import ValidatedResolveParams
from app.schemas.ytdlp import ResolvedStream, SearchItem, EpisodeItem


# Load fixtures
with open("tests/fixtures/ytdlp/video_info.json") as f:
    VIDEO_INFO = json.load(f)

with open("tests/fixtures/ytdlp/search_result.json") as f:
    SEARCH_RESULT = json.load(f)


def _deepcopy_fixture(fixture):
    """Deep copy fixture to avoid test pollution."""
    return copy.deepcopy(fixture)


class TestMapResolvedStream:
    def test_maps_video_info_to_resolved_stream(self):
        params = ValidatedResolveParams.parse("YE7VzlLtp-4", kind="music", quality="high")
        ctx = ResolveContext(params=params, fallback_ttl_s=18000)
        resolved = map_resolved_stream(VIDEO_INFO, ctx)

        assert isinstance(resolved, ResolvedStream)
        assert resolved.video_id == "YE7VzlLtp-4"
        assert resolved.kind == "music"
        assert resolved.codec == "opus"  # highest ranked
        assert resolved.container == "webm"
        assert resolved.bitrate_kbps == 160
        assert resolved.sample_rate == 48000
        assert resolved.duration_s == 233.5
        assert resolved.content_length == 4260000
        assert resolved.chapters is not None
        assert len(resolved.chapters) == 3
        assert resolved.chapters[0].title == "Intro"
        assert resolved.chapters[0].start_s == 0.0
        assert resolved.chapters[0].end_s == 30.0
        assert resolved.resolver_version != "unknown"
        assert isinstance(resolved.resolved_at, datetime)
        assert isinstance(resolved.expires_at, datetime)

    def test_fractional_bitrate_is_coerced_to_int(self):
        # Regression (E9 E2E live): yt-dlp reports abr like 131.462; passing the
        # float into the int schema field raised ValidationError -> 404 in resolve.
        info = _deepcopy_fixture(VIDEO_INFO)
        for fmt in info["formats"]:
            if isinstance(fmt.get("abr"), (int, float)):
                fmt["abr"] = float(fmt["abr"]) + 0.462
            if isinstance(fmt.get("tbr"), (int, float)):
                fmt["tbr"] = float(fmt["tbr"]) + 0.462
        params = ValidatedResolveParams.parse("YE7VzlLtp-4", kind="music", quality="high")
        ctx = ResolveContext(params=params, fallback_ttl_s=18000)
        resolved = map_resolved_stream(info, ctx)
        assert isinstance(resolved.bitrate_kbps, int)
        assert resolved.bitrate_kbps == 160

    def test_rejects_live_stream(self):
        live_info = _deepcopy_fixture(VIDEO_INFO)
        live_info["live_status"] = "is_live"
        live_info["is_live"] = True
        params = ValidatedResolveParams.parse("YE7VzlLtp-4", kind="music", quality="high")
        ctx = ResolveContext(params=params, fallback_ttl_s=18000)
        with pytest.raises(ValueError, match="Live/upcoming streams not supported"):
            map_resolved_stream(live_info, ctx)

    def test_rejects_upcoming_stream(self):
        live_info = _deepcopy_fixture(VIDEO_INFO)
        live_info["live_status"] = "is_upcoming"
        params = ValidatedResolveParams.parse("YE7VzlLtp-4", kind="music", quality="high")
        ctx = ResolveContext(params=params, fallback_ttl_s=18000)
        with pytest.raises(ValueError, match="Live/upcoming streams not supported"):
            map_resolved_stream(live_info, ctx)

    def test_rejects_private_video(self):
        private_info = _deepcopy_fixture(VIDEO_INFO)
        private_info["availability"] = "private"
        params = ValidatedResolveParams.parse("YE7VzlLtp-4", kind="music", quality="high")
        ctx = ResolveContext(params=params, fallback_ttl_s=18000)
        with pytest.raises(ValueError, match="Video is private"):
            map_resolved_stream(private_info, ctx)

    def test_rejects_invalid_duration(self):
        bad_info = _deepcopy_fixture(VIDEO_INFO)
        bad_info["duration"] = 0
        params = ValidatedResolveParams.parse("YE7VzlLtp-4", kind="music", quality="high")
        ctx = ResolveContext(params=params, fallback_ttl_s=18000)
        with pytest.raises(ValueError, match="Invalid or missing duration"):
            map_resolved_stream(bad_info, ctx)

    def test_rejects_no_audio_format(self):
        no_audio_info = _deepcopy_fixture(VIDEO_INFO)
        no_audio_info["formats"] = [{"format_id": "137", "url": "x", "acodec": "none", "vcodec": "avc1", "ext": "mp4"}]
        params = ValidatedResolveParams.parse("YE7VzlLtp-4", kind="music", quality="high")
        ctx = ResolveContext(params=params, fallback_ttl_s=18000)
        with pytest.raises(ValueError, match="No audio-only format available"):
            map_resolved_stream(no_audio_info, ctx)

    def test_rejects_preview_clip(self):
        # Format with size < 50% of expected
        clip_info = _deepcopy_fixture(VIDEO_INFO)
        clip_info["formats"][0]["filesize"] = 1000  # tiny
        params = ValidatedResolveParams.parse("YE7VzlLtp-4", kind="music", quality="high")
        ctx = ResolveContext(params=params, fallback_ttl_s=18000)
        with pytest.raises(ValueError, match="preview/clip"):
            map_resolved_stream(clip_info, ctx)

    def test_mime_type_mapping(self):
        params = ValidatedResolveParams.parse("YE7VzlLtp-4", kind="music", quality="high")
        ctx = ResolveContext(params=params, fallback_ttl_s=18000)
        resolved = map_resolved_stream(VIDEO_INFO, ctx)
        assert resolved.mime_type == "audio/webm"

    def test_quality_defaults_music_high(self):
        params = ValidatedResolveParams.parse("YE7VzlLtp-4", kind="music")  # default quality=high
        ctx = ResolveContext(params=params, fallback_ttl_s=18000)
        resolved = map_resolved_stream(VIDEO_INFO, ctx)
        assert resolved.quality == "high"


class TestMapSearchResults:
    def test_maps_search_results(self):
        items = map_search_results(SEARCH_RESULT, query="radiohead creep", kind="all", sort="relevance")

        assert len(items) == 2
        # First item: video
        track = items[0]
        assert isinstance(track, SearchItem)
        assert track.video_id == "YE7VzlLtp-4"
        assert track.playlist_id is None
        assert track.result_type == "track"
        assert track.title == "Radiohead - Creep"
        assert track.channel_or_author == "Radiohead"
        assert track.duration_s == 233
        assert track.kind == "music"

        # Second item: playlist
        playlist = items[1]
        assert playlist.video_id is None
        assert playlist.playlist_id == "PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP"
        assert playlist.result_type == "playlist"
        assert playlist.title == "Radiohead Essentials Playlist"
        assert playlist.kind == "music"

    def test_infers_podcast_kind_for_long_duration(self):
        # Simulate a long-form entry (heuristic: >= 1200s)
        # Use valid 11-char video ID
        long_entry = {
            "entries": [{
                "_type": "url",
                "id": "LONGVID1234",  # 11 chars
                "title": "Long Podcast Episode",
                "channel": "Podcast Host",
                "duration": 7200,  # 2 hours
                "thumbnails": [{"url": "https://example.com/thumb.jpg", "width": 480, "height": 360}],
            }]
        }
        items = map_search_results(long_entry, query="test", kind="podcast", sort="relevance")
        assert len(items) == 1
        assert items[0].kind == "podcast"
        assert items[0].result_type == "episode"

    def test_handles_missing_optional_fields(self):
        minimal_entry = {
            "entries": [{
                "_type": "url",
                "id": "YE7VzlLtp-4",
                "title": "Minimal Video",
            }]
        }
        items = map_search_results(minimal_entry, query="test", kind="all", sort="relevance")
        assert len(items) == 1
        assert items[0].channel_or_author is None
        assert items[0].duration_s is None
        assert items[0].published_at is None
        assert items[0].thumbnail_url is None

    def test_drops_unparseable_entries(self):
        bad_entry = {
            "entries": [
                {"_type": "url", "id": "invalid_id", "title": "Bad"},  # invalid video_id
                {"_type": "url", "id": "YE7VzlLtp-4", "title": "Good"},  # valid
            ]
        }
        items = map_search_results(bad_entry, query="test", kind="all", sort="relevance")
        assert len(items) == 1
        assert items[0].video_id == "YE7VzlLtp-4"


class TestMapEpisodes:
    def test_maps_playlist_episodes(self):
        # Use valid 11-char video IDs
        playlist_info = {
            "id": "PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP",
            "title": "Podcast Show Title",
            "entries": [
                {
                    "_type": "url",
                    "id": "EP1VID12345",  # 11 chars
                    "title": "Episode 1: Introduction",
                    "duration": 3600,
                    "timestamp": 1700000000,
                    "channel": "Podcast Host",
                },
                {
                    "_type": "url",
                    "id": "EP2VID12345",  # 11 chars
                    "title": "Episode 2: Deep Dive",
                    "duration": 4200,
                    "upload_date": "20231115",
                    "uploader": "Podcast Host",
                },
            ],
        }
        playlist_title, episodes = map_episodes(playlist_info, "PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP")

        assert playlist_title == "Podcast Show Title"
        assert len(episodes) == 2
        assert episodes[0].video_id == "EP1VID12345"
        assert episodes[0].title == "Episode 1: Introduction"
        assert episodes[0].duration_s == 3600
        assert episodes[0].published_at is not None
        assert episodes[0].channel_or_author == "Podcast Host"

    def test_drops_non_video_entries(self):
        playlist_info = {
            "id": "PLTEST12345",  # valid playlist ID format
            "title": "Test",
            "entries": [
                {"_type": "url", "id": "not-a-video-id", "title": "Bad"},
                {"_type": "url", "id": "GOODVID1234", "title": "Good"},  # 11 chars
            ],
        }
        _, episodes = map_episodes(playlist_info, "PLTEST12345")
        assert len(episodes) == 1
        assert episodes[0].video_id == "GOODVID1234"