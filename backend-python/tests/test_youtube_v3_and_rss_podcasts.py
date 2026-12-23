import unittest

from app.services.rss_podcast_source import (
    is_youtube_podcast_identifier,
    parse_podcast_feed_xml,
)
from app.services.url_security import (
    InvalidPlaybackHostError,
    is_youtube_watch_or_media_host,
    validate_https_enclosure_uri,
)
from app.services.youtube_data_api_source import (
    parse_iso8601_duration_seconds,
    parse_youtube_v3_search_response,
)


class YouTubeV3AndRssPodcastTests(unittest.TestCase):
    def test_youtube_v3_search_returns_metadata_only_with_watch_url(self) -> None:
        payload = {
            "items": [
                {
                    "id": {"kind": "youtube#video", "videoId": "dQw4w9WgXcQ"},
                    "snippet": {
                        "title": "Sample Official Session",
                        "channelTitle": "Sample Artist Channel",
                        "channelId": "UC_SAMPLE_01",
                        "description": "Live session video",
                        "publishedAt": "2025-02-01T12:00:00Z",
                        "thumbnails": {
                            "high": {"url": "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"}
                        },
                    },
                },
                {
                    "id": {"kind": "youtube#playlist", "playlistId": "PL_SAMPLE_99"},
                    "snippet": {
                        "title": "Official Podcast Playlist",
                        "channelTitle": "Sample Podcast Network",
                        "thumbnails": {
                            "medium": {"url": "https://i.ytimg.com/vi/abc/mqdefault.jpg"}
                        },
                    },
                },
            ]
        }

        items = parse_youtube_v3_search_response(
            payload,
            durations_by_video_id={"dQw4w9WgXcQ": 254},
            treat_as_podcast=True,
        )
        self.assertEqual(len(items), 2)
        video_item = items[0]
        self.assertEqual(video_item.id, "ytm:dQw4w9WgXcQ")
        self.assertEqual(video_item.kind, "podcast_episode")
        self.assertTrue(video_item.metadata_only)
        self.assertEqual(video_item.duration_seconds, 254)
        self.assertEqual(
            video_item.official_watch_url,
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        )

        playlist_item = items[1]
        self.assertEqual(playlist_item.kind, "podcast_show")
        self.assertTrue(playlist_item.metadata_only)
        self.assertEqual(
            playlist_item.official_watch_url,
            "https://www.youtube.com/playlist?list=PL_SAMPLE_99",
        )

    def test_iso8601_duration_parser(self) -> None:
        self.assertEqual(parse_iso8601_duration_seconds("PT4M13S"), 253)
        self.assertEqual(parse_iso8601_duration_seconds("PT1H2M5S"), 3725)
        self.assertIsNone(parse_iso8601_duration_seconds("invalid"))

    def test_rss_2_0_enclosure_parsing_filters_unsafe_or_youtube_links(self) -> None:
        rss_xml = """<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Engineering Audio Weekly</title>
            <description>Independent audio engineering stories</description>
            <itunes:author>Mira Patel</itunes:author>
            <itunes:image href="https://cdn.example.org/show.jpg" />
            <item>
              <title>Episode 1: Headroom and Dynamics</title>
              <guid>ep-001</guid>
              <description>Deep dive into mastering dynamics</description>
              <pubDate>Mon, 03 Feb 2025 10:00:00 GMT</pubDate>
              <itunes:duration>42:15</itunes:duration>
              <enclosure url="https://cdn.example.org/episodes/ep1.mp3" length="42000000" type="audio/mpeg" />
            </item>
            <item>
              <title>Blocked YouTube Link Episode</title>
              <guid>ep-002</guid>
              <enclosure url="https://www.youtube.com/watch?v=dQw4w9WgXcQ" length="1000" type="audio/mpeg" />
            </item>
            <item>
              <title>Blocked Insecure HTTP Episode</title>
              <guid>ep-003</guid>
              <enclosure url="http://cdn.example.org/episodes/ep3.mp3" length="1000" type="audio/mpeg" />
            </item>
          </channel>
        </rss>
        """
        feed = parse_podcast_feed_xml(rss_xml, feed_url="https://feeds.example.org/podcast.xml")
        self.assertEqual(feed.title, "Engineering Audio Weekly")
        self.assertEqual(feed.host, "Mira Patel")
        self.assertEqual(len(feed.episodes), 1)
        ep = feed.episodes[0]
        self.assertEqual(ep.enclosure_url, "https://cdn.example.org/episodes/ep1.mp3")
        self.assertEqual(ep.enclosure_mime_type, "audio/mpeg")
        self.assertEqual(ep.duration_seconds, 42 * 60 + 15)
        self.assertTrue(ep.id.startswith("rss:rss_ep_"))

    def test_atom_enclosure_parsing(self) -> None:
        atom_xml = """<?xml version="1.0" encoding="utf-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>Sound Design Notes</title>
          <subtitle>Weekly spatial notes</subtitle>
          <author><name>Cadence Studio</name></author>
          <entry>
            <title>Spatial Panning Basics</title>
            <id>tag:example.org,2025:ep10</id>
            <published>2025-02-05T08:00:00Z</published>
            <link rel="enclosure" type="audio/mp4" href="https://media.example.org/ep10.m4a" />
          </entry>
        </feed>
        """
        feed = parse_podcast_feed_xml(atom_xml, feed_url="https://feeds.example.org/atom.xml")
        self.assertEqual(feed.title, "Sound Design Notes")
        self.assertEqual(len(feed.episodes), 1)
        self.assertEqual(feed.episodes[0].enclosure_url, "https://media.example.org/ep10.m4a")

    def test_enclosure_uri_validation_and_youtube_id_guard(self) -> None:
        self.assertEqual(
            validate_https_enclosure_uri("https://cdn.example.org/audio/ep.mp3"),
            "https://cdn.example.org/audio/ep.mp3",
        )
        for bad_uri in (
            "http://cdn.example.org/audio/ep.mp3",
            "https://127.0.0.1/ep.mp3",
            "https://localhost/ep.mp3",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://rr1---sn.googlevideo.com/videoplayback",
        ):
            with self.assertRaises(InvalidPlaybackHostError):
                validate_https_enclosure_uri(bad_uri)

        self.assertTrue(is_youtube_watch_or_media_host("music.youtube.com"))
        self.assertTrue(is_youtube_podcast_identifier("ytm:dQw4w9WgXcQ"))
        self.assertTrue(is_youtube_podcast_identifier("dQw4w9WgXcQ"))
        self.assertFalse(is_youtube_podcast_identifier("rss:rss_ep_1234567890"))


if __name__ == "__main__":
    unittest.main()
