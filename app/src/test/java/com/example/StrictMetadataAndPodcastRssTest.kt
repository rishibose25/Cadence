package com.example

import com.example.data.remote.PodcastRssFeedClient
import com.example.playback.AuthorizedPlaybackUriRegistry
import com.example.playback.AuthorizedStreamDescriptor
import com.example.playback.InvalidPlaybackUriException
import com.example.playback.PlaybackUriValidator
import com.example.updater.ExtractorRulesManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StrictMetadataAndPodcastRssTest {

    @Before
    fun setUp() {
        AuthorizedPlaybackUriRegistry.clear()
    }

    @Test
    fun rssPodcastXmlParserExtractsAuthorizedHttpsEnclosuresAndRejectsYouTube() {
        val sampleRss = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
              <channel>
                <title>Sound Engineering Weekly</title>
                <itunes:author>Cadence Labs</itunes:author>
                <itunes:image href="https://feeds.publisher.org/cover.jpg" />
                <item>
                  <title>Episode 1: Lossless Audio</title>
                  <itunes:duration>25:30</itunes:duration>
                  <enclosure url="https://cdn.publisher.org/audio/ep1.mp3" type="audio/mpeg" length="123456" />
                </item>
                <item>
                  <title>Blocked YouTube Enclosure</title>
                  <enclosure url="https://googlevideo.com/videoplayback?id=123" type="audio/mpeg" length="999" />
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val client = PodcastRssFeedClient()
        val (show, episodes) = client.parseRssPodcastFeedXml(
            xml = sampleRss,
            feedUrl = "https://feeds.publisher.org/podcast.xml",
        )
        assertEquals("Sound Engineering Weekly", show.title)
        assertEquals("Cadence Labs", show.host)
        assertEquals(1, episodes.size)
        assertEquals("Episode 1: Lossless Audio", episodes.first().title)
        assertEquals(1530, episodes.first().durationSeconds)
        assertEquals("https://cdn.publisher.org/audio/ep1.mp3", episodes.first().audioFeedUrl)
        assertNotNull(AuthorizedPlaybackUriRegistry.get(episodes.first().id))
    }

    @Test
    fun publicHttpsValidatorAcceptsPublisherRssAndBlocksHttpPrivateAndYouTube() {
        val okPodcast = PlaybackUriValidator.validatePublicHttpsAudioUri(
            "https://cdn.publisher.org/podcasts/ep42.mp3",
        )
        assertEquals("https://cdn.publisher.org/podcasts/ep42.mp3", okPodcast)

        val blocked = listOf(
            "http://cdn.publisher.org/podcasts/ep42.mp3",
            "https://127.0.0.1/audio.mp3",
            "https://10.0.2.2/audio.mp3",
            "https://user:pass@cdn.publisher.org/audio.mp3",
            "https://cdn.publisher.org:8443/audio.mp3",
            "https://r1---sn-abc.googlevideo.com/videoplayback",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtube.googleapis.com/youtube/v3/videos",
        )
        for (url in blocked) {
            val result = runCatching { PlaybackUriValidator.validatePublicHttpsAudioUri(url) }
            assertTrue("Expected $url to be rejected", result.exceptionOrNull() is InvalidPlaybackUriException)
        }
    }

    @Test
    fun registryRefusesYouTubeTrackIdsAndBlockedUrls() {
        AuthorizedPlaybackUriRegistry.register(
            AuthorizedStreamDescriptor(
                trackId = "ytm:abc123",
                playbackUri = "https://cdn.publisher.org/podcasts/ep1.mp3",
                qualityLabel = "Test",
            ),
        )
        assertNull(AuthorizedPlaybackUriRegistry.get("ytm:abc123"))

        AuthorizedPlaybackUriRegistry.register(
            AuthorizedStreamDescriptor(
                trackId = "yt:abc123",
                playbackUri = "https://cdn.publisher.org/podcasts/ep1.mp3",
                qualityLabel = "Test",
            ),
        )
        assertNull(AuthorizedPlaybackUriRegistry.get("yt:abc123"))

        AuthorizedPlaybackUriRegistry.register(
            AuthorizedStreamDescriptor(
                trackId = "rss_ep:bad",
                playbackUri = "https://googlevideo.com/videoplayback?id=1",
                qualityLabel = "Test",
            ),
        )
        assertNull(AuthorizedPlaybackUriRegistry.get("rss_ep:bad"))
    }

    @Test
    fun defaultExtractorRulesExcludeAudiusAndItunesPreviewHosts() {
        val hosts = ExtractorRulesManifest().streamUrlHosts.map { it.lowercase() }
        assertFalse(hosts.any { it.contains("audius") })
        assertFalse(hosts.any { it.contains("itunes") })
        assertFalse(hosts.any { it.contains("mzstatic") })
    }

    @Test
    fun androidBuildConfigNeverExposesYouTubeApiKeys() {
        val fieldNames = BuildConfig::class.java.declaredFields.map { it.name.uppercase() }
        assertFalse(fieldNames.contains("YOUTUBE_DATA_API_KEY"))
        assertFalse(fieldNames.contains("YOUTUBE_API_KEY"))
    }
}
