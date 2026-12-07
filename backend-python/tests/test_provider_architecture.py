import pytest

from app.config import Settings
from app.dependencies import get_catalog_source
from app.services.catalog_source import CatalogSourceUnavailable
from app.services.podcast_feed_service import (
    is_audio_enclosure,
    parse_podcast_duration_seconds,
    parse_podcast_feed_xml,
)
from app.services.providers import (
    ProviderCatalogAdapter,
    ProviderPolicyStatus,
)
from app.services.url_security import InvalidPlaybackHostError, redact_sensitive_text


def test_youtube_data_api_v3_is_metadata_only_and_key_hidden():
    unconfigured_settings = Settings(youtube_data_api_key=None)
    active_source = get_catalog_source(settings=unconfigured_settings)
    assert isinstance(active_source, ProviderCatalogAdapter)
    assert active_source.source_name == "provider_registry"

    descriptor_ids = {d.provider_id: d.status for d in active_source.registry.active_descriptors()}
    assert descriptor_ids["local_media"] == ProviderPolicyStatus.SUPPORTED
    assert descriptor_ids["podcast_rss"] == ProviderPolicyStatus.SUPPORTED
    assert descriptor_ids["recognition_deferred"] == ProviderPolicyStatus.NEEDS_APPROVAL
    assert "youtube_data_api_v3" not in descriptor_ids

    configured_settings = Settings(
        data_api_enabled=True,
        youtube_data_api_key="SERVER_ONLY_KEY_NOT_IN_REPR",
    )
    assert "SERVER_ONLY_KEY_NOT_IN_REPR" not in repr(configured_settings)
    configured_adapter = ProviderCatalogAdapter(settings=configured_settings)
    by_id = {d.provider_id: d for d in configured_adapter.registry.active_descriptors()}
    assert "youtube_data_api_v3" in by_id
    yt = by_id["youtube_data_api_v3"]
    assert yt.status == ProviderPolicyStatus.METADATA_ONLY
    assert yt.supports_playback is False
    assert yt.allows_audio_effects is False


@pytest.mark.asyncio
async def test_unconfigured_remote_music_provider_returns_clean_unavailable():
    adapter = ProviderCatalogAdapter(settings=Settings(licensed_api_base_url=None))
    with pytest.raises(CatalogSourceUnavailable):
        await adapter.search("Miles Davis", category="songs")
    with pytest.raises(CatalogSourceUnavailable):
        await adapter.get_quick_picks(limit=8)

    # Podcast search stays safe and never hits YouTube Data API v3
    podcast_res = await adapter.search_podcasts("audio engineering")
    assert podcast_res.shows == []
    assert podcast_res.episodes == []


def test_redact_sensitive_text_masks_tokens_and_headers():
    fake_secret = "AIzaSyTestRedactionKeyOnlyNotReal987654"
    sample = f"HTTP error Authorization: Bearer {fake_secret} key={fake_secret}"
    sanitized = redact_sensitive_text(sample)
    assert fake_secret not in sanitized
    assert "[REDACTED" in sanitized


def test_parse_publisher_rss_podcast_feed_enclosures():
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

    xxe_xml = """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><rss><channel/></rss>"""
    with pytest.raises(ValueError):
        parse_podcast_feed_xml(xxe_xml, feed_url="https://feeds.publisher.example/feed.xml")

    with pytest.raises(InvalidPlaybackHostError):
        parse_podcast_feed_xml(atom_xml, feed_url="http://127.0.0.1/feed.xml")
    with pytest.raises(InvalidPlaybackHostError):
        parse_podcast_feed_xml(atom_xml, feed_url="https://localhost/feed.xml")

    assert parse_podcast_duration_seconds("01:02:03") == 3723
    assert is_audio_enclosure("audio/mpeg", "https://cdn.example/a") is True
    assert is_audio_enclosure("video/mp4", "https://cdn.example/v.mp4") is False
