import httpx
import pytest

from app.config import Settings
from app.schemas.track import (
    MusicTrack,
    PlaybackMode,
    PlaybackStatus,
    PodcastEpisode,
    ResultType,
    StreamQuality,
)
from app.services.podcast_feed_service import (
    is_audio_enclosure,
    parse_podcast_duration_seconds,
    parse_podcast_feed_xml,
)
from app.services.url_security import InvalidPlaybackHostError, redact_sensitive_text
from app.services.youtube_data_source import (
    YouTubeDataApiCatalogSource,
    parse_iso8601_duration,
)


def test_iso8601_duration_parser():
    assert parse_iso8601_duration("PT4M12S") == 252
    assert parse_iso8601_duration("PT1H2M34S") == 3754
    assert parse_iso8601_duration("PT45S") == 45
    assert parse_iso8601_duration("P0D") is None
    assert parse_iso8601_duration("invalid") is None
    assert parse_iso8601_duration(None) is None


def test_redact_sensitive_text_masks_google_api_keys_and_headers():
    fake_key = "AIzaSyTestRedactionKeyOnlyNotReal987654"
    sample = f"HTTP error X-Goog-Api-Key: {fake_key} key={fake_key} raw={fake_key}"
    sanitized = redact_sensitive_text(sample)
    assert fake_key not in sanitized
    assert "[REDACTED" in sanitized


@pytest.mark.asyncio
async def test_youtube_data_api_sends_key_in_header_uses_field_projection_and_keeps_playback_separate():
    captured_requests: list[httpx.Request] = []
    fake_key = "AIzaSyFakeUnitTestKeyNeverLogged1234567"

    def handler(request: httpx.Request) -> httpx.Response:
        captured_requests.append(request)
        if request.url.path.endswith("/search"):
            return httpx.Response(
                200,
                json={
                    "items": [
                        {
                            "id": {"kind": "youtube#video", "videoId": "vidMusic001"},
                            "snippet": {
                                "title": "Midnight Drive - Official Audio",
                                "channelId": "UCartist001",
                                "channelTitle": "Elena Brooks - Topic",
                                "thumbnails": {"high": {"url": "https://i.ytimg.com/vi/vidMusic001/hqdefault.jpg"}},
                            },
                        },
                        {
                            "id": {"kind": "youtube#video", "videoId": "vidLive999"},
                            "snippet": {
                                "title": "24/7 Live Radio",
                                "channelId": "UCchannel999",
                                "channelTitle": "Live Radio",
                                "liveBroadcastContent": "live",
                            },
                        },
                    ]
                },
            )
        if request.url.path.endswith("/videos"):
            return httpx.Response(
                200,
                json={
                    "items": [
                        {
                            "id": "vidMusic001",
                            "snippet": {
                                "title": "Midnight Drive",
                                "channelId": "UCartist001",
                                "channelTitle": "Elena Brooks - Topic",
                                "categoryId": "10",
                                "liveBroadcastContent": "none",
                                "thumbnails": {"high": {"url": "https://i.ytimg.com/vi/vidMusic001/hqdefault.jpg"}},
                            },
                            "contentDetails": {"duration": "PT3M42S"},
                        },
                        {
                            "id": "vidLive999",
                            "snippet": {
                                "title": "24/7 Live Radio",
                                "channelId": "UCchannel999",
                                "channelTitle": "Live Radio",
                                "categoryId": "10",
                                "liveBroadcastContent": "live",
                            },
                            "contentDetails": {"duration": "P0D"},
                        },
                    ]
                },
            )
        return httpx.Response(404)

    transport = httpx.MockTransport(handler)
    async with httpx.AsyncClient(transport=transport) as client:
        source = YouTubeDataApiCatalogSource(
            settings=Settings(youtube_data_api_key=fake_key),
            http_client=client,
        )
        search_res = await source.search("Midnight Drive", category="songs", limit=10)
        assert search_res.music_filter_applied is True
        assert len(search_res.items) == 1
        track = search_res.items[0]
        assert isinstance(track, MusicTrack)
        assert track.id == "ytm:vidMusic001"
        assert track.duration_seconds == 222
        assert track.artists[0].name == "Elena Brooks"
        assert track.result_type == ResultType.SONG

        # Verify requests hit fixed https://youtube.googleapis.com/youtube/v3/ with key in header only
        assert len(captured_requests) == 2
        for req in captured_requests:
            assert str(req.url).startswith("https://youtube.googleapis.com/youtube/v3/")
            assert req.headers.get("X-Goog-Api-Key") == fake_key
            assert "key" not in req.url.params
            assert fake_key not in str(req.url)
            assert "fields" in req.url.params

        # Verify metadata lookup is strictly separated from playback resolution
        resolution = await source.resolve_stream("ytm:vidMusic001", StreamQuality.HIGH)
        assert resolution.stream_url is None
        assert resolution.status == PlaybackStatus.UNSUPPORTED_SOURCE
        assert resolution.playback_mode == PlaybackMode.NONE
        assert resolution.offline_permitted is False
        assert resolution.error_code == "metadata_only_source"


@pytest.mark.asyncio
async def test_youtube_data_api_makes_no_live_http_calls_without_key(monkeypatch):
    monkeypatch.delenv("YOUTUBE_DATA_API_KEY", raising=False)
    monkeypatch.delenv("CADENCE_YOUTUBE_DATA_API_KEY", raising=False)
    monkeypatch.delenv("YOUTUBE_API_KEY", raising=False)
    monkeypatch.delenv("CADENCE_YOUTUBE_API_KEY", raising=False)

    called = False

    def handler(request: httpx.Request) -> httpx.Response:
        nonlocal called
        called = True
        return httpx.Response(500)

    transport = httpx.MockTransport(handler)
    async with httpx.AsyncClient(transport=transport) as client:
        source = YouTubeDataApiCatalogSource(
            settings=Settings(youtube_data_api_key=None),
            http_client=client,
        )
        res = await source.search("Midnight", category="songs")
        assert called is False
        assert res.music_filter_applied is True


@pytest.mark.asyncio
async def test_youtube_podcast_metadata_is_distinct_and_has_no_fabricated_audio_url():
    fake_key = "AIzaSyFakeUnitTestKeyNeverLogged1234567"

    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path.endswith("/playlists"):
            return httpx.Response(
                200,
                json={
                    "items": [
                        {
                            "id": "PLpod123",
                            "snippet": {
                                "title": "DSP Engineering Podcast",
                                "channelTitle": "Audio Labs",
                                "description": "Weekly audio DSP episodes",
                                "thumbnails": {"high": {"url": "https://i.ytimg.com/vi/ep1/hqdefault.jpg"}},
                            },
                        }
                    ]
                },
            )
        if request.url.path.endswith("/playlistItems"):
            return httpx.Response(
                200,
                json={
                    "items": [
                        {
                            "snippet": {
                                "title": "Episode 1: Biquad Filters",
                                "channelTitle": "Audio Labs",
                                "publishedAt": "2026-01-15T10:00:00Z",
                                "resourceId": {"videoId": "epVid001"},
                                "thumbnails": {"high": {"url": "https://i.ytimg.com/vi/epVid001/hqdefault.jpg"}},
                            },
                            "contentDetails": {"videoId": "epVid001"},
                        }
                    ]
                },
            )
        if request.url.path.endswith("/videos"):
            return httpx.Response(
                200,
                json={
                    "items": [
                        {
                            "id": "epVid001",
                            "snippet": {"title": "Episode 1: Biquad Filters", "channelTitle": "Audio Labs"},
                            "contentDetails": {"duration": "PT42M10S"},
                        }
                    ]
                },
            )
        return httpx.Response(404)

    transport = httpx.MockTransport(handler)
    async with httpx.AsyncClient(transport=transport) as client:
        source = YouTubeDataApiCatalogSource(
            settings=Settings(youtube_data_api_key=fake_key),
            http_client=client,
        )
        show = await source.get_podcast_show("PLpod123", limit=10)
        assert show.title == "DSP Engineering Podcast"
        assert len(show.episodes) == 1
        ep = show.episodes[0]
        assert isinstance(ep, PodcastEpisode)
        assert ep.duration_seconds == 2530
        # YouTube Data API metadata must NEVER fabricate a podcast audio URL
        assert ep.audio_feed_url is None


def test_parse_publisher_rss_podcast_feed_extracts_audio_only_enclosures():
    rss_xml = """<?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
      <channel>
        <title>Sound Craft Weekly</title>
        <itunes:author>Jane Doe</itunes:author>
        <description>Audio engineering stories.</description>
        <itunes:image href="https://cdn.publisher.example/cover.jpg" />
        <item>
          <guid>ep-001</guid>
          <title>Mastering Headroom</title>
          <pubDate>Mon, 02 Feb 2026 08:00:00 GMT</pubDate>
          <itunes:duration>45:10</itunes:duration>
          <enclosure url="https://cdn.publisher.example/audio/ep001.mp3" type="audio/mpeg" length="42000000" />
        </item>
        <item>
          <guid>ep-video-ignored</guid>
          <title>Video Bonus Clip</title>
          <enclosure url="https://cdn.publisher.example/video/bonus.mp4" type="video/mp4" length="90000000" />
        </item>
      </channel>
    </rss>
    """
    show = parse_podcast_feed_xml(rss_xml, feed_url="https://feeds.publisher.example/soundcraft.xml")
    assert show.title == "Sound Craft Weekly"
    assert show.host == "Jane Doe"
    assert len(show.episodes) == 1
    ep = show.episodes[0]
    assert ep.title == "Mastering Headroom"
    assert ep.duration_seconds == 2710
    assert ep.audio_feed_url == "https://cdn.publisher.example/audio/ep001.mp3"


def test_parse_publisher_atom_podcast_feed_and_security_guards():
    atom_xml = """<?xml version="1.0" encoding="UTF-8"?>
    <feed xmlns="http://www.w3.org/2005/Atom">
      <title>Acoustic Sessions Atom</title>
      <author><name>Studio Collective</name></author>
      <entry>
        <id>urn:uuid:session-42</id>
        <title>Session 42: Jazz Trio</title>
        <updated>2026-03-01T12:00:00Z</updated>
        <link rel="enclosure" type="audio/mp4" href="https://cdn.publisher.example/sessions/42.m4a" />
      </entry>
    </feed>
    """
    show = parse_podcast_feed_xml(atom_xml, feed_url="https://feeds.publisher.example/atom.xml")
    assert show.title == "Acoustic Sessions Atom"
    assert len(show.episodes) == 1
    assert show.episodes[0].audio_feed_url == "https://cdn.publisher.example/sessions/42.m4a"

    # Reject XXE DOCTYPE declarations
    xxe_xml = """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><rss><channel/></rss>"""
    with pytest.raises(ValueError):
        parse_podcast_feed_xml(xxe_xml, feed_url="https://feeds.publisher.example/feed.xml")

    # Reject non-HTTPS / local SSRF feed URLs
    with pytest.raises(InvalidPlaybackHostError):
        parse_podcast_feed_xml(atom_xml, feed_url="http://127.0.0.1/feed.xml")
    with pytest.raises(InvalidPlaybackHostError):
        parse_podcast_feed_xml(atom_xml, feed_url="https://localhost/feed.xml")

    # Helper assertions
    assert parse_podcast_duration_seconds("01:02:03") == 3723
    assert is_audio_enclosure("audio/mpeg", "https://cdn.example/a") is True
    assert is_audio_enclosure("video/mp4", "https://cdn.example/v.mp4") is False
