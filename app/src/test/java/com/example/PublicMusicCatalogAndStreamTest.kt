package com.example

import com.example.data.remote.PublicMusicCatalogClient
import com.example.playback.AuthorizedPlaybackUriRegistry
import com.example.playback.AuthorizedStreamDescriptor
import com.example.playback.InvalidPlaybackUriException
import com.example.playback.PlaybackUriValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PublicMusicCatalogAndStreamTest {

    @Before
    fun clearRegistry() {
        AuthorizedPlaybackUriRegistry.clear()
    }

    @Test
    fun audiusParserProducesPlayableFullStreamTracksAndFiltersNonStreamable() {
        val sampleJson = """
            {
              "data": [
                {
                  "id": "D7KyD",
                  "title": "Midnight Horizon",
                  "duration": 245,
                  "genre": "Electronic",
                  "is_streamable": true,
                  "release_date": "2025-04-12T00:00:00Z",
                  "artwork": {
                    "480x480": "https://creatornode.audius.co/content/abc/480x480.jpg"
                  },
                  "user": {
                    "id": "u42",
                    "name": "Kestrel Wave"
                  }
                },
                {
                  "id": "Blocked1",
                  "title": "Not Streamable",
                  "duration": 180,
                  "is_streamable": false,
                  "user": {
                    "id": "u99",
                    "name": "Locked Artist"
                  }
                }
              ]
            }
        """.trimIndent()

        val client = PublicMusicCatalogClient()
        val tracks = client.parseAudiusTracksJson(sampleJson)
        assertEquals(1, tracks.size)
        val track = tracks.first()
        assertEquals("audius:D7KyD", track.id)
        assertEquals("Midnight Horizon", track.title)
        assertEquals("Kestrel Wave", track.artistName)
        assertEquals(245, track.durationSeconds)
        assertEquals(2025, track.year)
        assertEquals("https://creatornode.audius.co/content/abc/480x480.jpg", track.artworkUrl)

        val registered = AuthorizedPlaybackUriRegistry.get("audius:D7KyD")
        assertNotNull(registered)
        assertEquals(
            "https://api.audius.co/v1/tracks/D7KyD/stream?app_name=Cadence",
            registered?.playbackUri,
        )
        assertEquals("mp3", registered?.codec)
    }

    @Test
    fun itunesParserUpgradesArtworkAndRegistersAuthorizedPreviewUri() {
        val sampleJson = """
            {
              "resultCount": 2,
              "results": [
                {
                  "wrapperType": "track",
                  "kind": "song",
                  "trackId": 1440857781,
                  "artistId": 5468295,
                  "collectionId": 1440857780,
                  "trackName": "Instant Crush",
                  "artistName": "Daft Punk",
                  "collectionName": "Random Access Memories",
                  "previewUrl": "https://audio-ssl.itunes.apple.com/itunes-assets/Audio125/v4/test.m4a",
                  "artworkUrl100": "https://is1-ssl.mzstatic.com/image/thumb/Music/100x100bb.jpg",
                  "trackTimeMillis": 337560,
                  "trackNumber": 5,
                  "releaseDate": "2013-05-17T12:00:00Z",
                  "primaryGenreName": "Electronic",
                  "trackExplicitness": "notExplicit"
                },
                {
                  "wrapperType": "track",
                  "kind": "music-video",
                  "trackId": 99999,
                  "trackName": "Excluded Video",
                  "previewUrl": "https://video-ssl.itunes.apple.com/test.m4v"
                }
              ]
            }
        """.trimIndent()

        val client = PublicMusicCatalogClient()
        val tracks = client.parseItunesSongsJson(sampleJson)
        assertEquals(1, tracks.size)
        val track = tracks.first()
        assertEquals("itunes:1440857781", track.id)
        assertEquals("Instant Crush", track.title)
        assertEquals("Daft Punk", track.artistName)
        assertEquals("itunes_alb:1440857780", track.albumId)
        assertEquals("itunes_art:5468295", track.artistId)
        assertEquals("https://is1-ssl.mzstatic.com/image/thumb/Music/600x600bb.jpg", track.artworkUrl)
        assertEquals(2013, track.year)

        val registered = AuthorizedPlaybackUriRegistry.get("itunes:1440857781")
        assertNotNull(registered)
        assertEquals(
            "https://audio-ssl.itunes.apple.com/itunes-assets/Audio125/v4/test.m4a",
            registered?.playbackUri,
        )
        assertEquals("aac", registered?.codec)
    }

    @Test
    fun rssPodcastParserRegistersPublisherAudioEnclosureAndSkipsNonAudio() {
        val sampleRss = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
              <channel>
                <title>Sound Engineering Weekly</title>
                <itunes:author>Cadence Labs</itunes:author>
                <itunes:image href="https://feeds.publisher.org/cover.jpg" />
                <item>
                  <title>Biquad Filter Design</title>
                  <itunes:duration>25:30</itunes:duration>
                  <enclosure url="https://cdn.publisher.org/episodes/ep1.mp3" type="audio/mpeg" length="123456" />
                </item>
                <item>
                  <title>Video Bonus</title>
                  <enclosure url="https://cdn.publisher.org/episodes/vid1.mp4" type="video/mp4" length="999999" />
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val client = PublicMusicCatalogClient()
        val (show, episodes) = client.parseRssPodcastFeedXml(
            xml = sampleRss,
            feedUrl = "https://feeds.publisher.org/rss.xml",
        )
        assertEquals("Sound Engineering Weekly", show.title)
        assertEquals(1, episodes.size)
        val ep = episodes.first()
        assertEquals("Biquad Filter Design", ep.title)
        assertEquals(1530, ep.durationSeconds)
        assertEquals("https://cdn.publisher.org/episodes/ep1.mp3", ep.audioFeedUrl)
        assertNotNull(AuthorizedPlaybackUriRegistry.get(ep.id))
    }

    @Test
    fun publicHttpsValidatorAcceptsAuthorizedHostsAndBlocksHttpPrivateAndYouTube() {
        val okAudius = PlaybackUriValidator.validatePublicHttpsAudioUri(
            "https://api.audius.co/v1/tracks/D7KyD/stream?app_name=Cadence",
        )
        assertTrue(okAudius.startsWith("https://api.audius.co/"))

        val okItunes = PlaybackUriValidator.validatePublicHttpsAudioUri(
            "https://audio-ssl.itunes.apple.com/itunes-assets/test.m4a",
        )
        assertTrue(okItunes.startsWith("https://audio-ssl.itunes.apple.com/"))

        val invalidUrls = listOf(
            "http://api.audius.co/v1/tracks/D7KyD/stream",
            "https://127.0.0.1/audio.mp3",
            "https://localhost/audio.mp3",
            "https://user:pass@api.audius.co/audio.mp3",
            "https://api.audius.co:8443/audio.mp3",
            "https://rr1---sn-test.googlevideo.com/videoplayback",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtube.googleapis.com/youtube/v3/videos",
        )
        invalidUrls.forEach { bad ->
            val thrown = runCatching {
                PlaybackUriValidator.validatePublicHttpsAudioUri(bad)
            }.exceptionOrNull()
            assertTrue("Expected rejection for $bad", thrown is InvalidPlaybackUriException)
        }
    }

    @Test
    fun registryRefusesYouTubeTrackIdsAndBlockedUrls() {
        AuthorizedPlaybackUriRegistry.register(
            AuthorizedStreamDescriptor(
                trackId = "ytm:abc123",
                playbackUri = "https://api.audius.co/v1/tracks/abc/stream",
                qualityLabel = "Forbidden",
            ),
        )
        assertNull(AuthorizedPlaybackUriRegistry.get("ytm:abc123"))

        AuthorizedPlaybackUriRegistry.register(
            AuthorizedStreamDescriptor(
                trackId = "custom:bad",
                playbackUri = "https://rr2---sn.googlevideo.com/videoplayback",
                qualityLabel = "Forbidden",
            ),
        )
        assertNull(AuthorizedPlaybackUriRegistry.get("custom:bad"))

        // Also confirm BuildConfig never leaks YouTube API keys into the Android app.
        val fields = BuildConfig::class.java.declaredFields.map { it.name }
        assertFalse(fields.any { it.contains("YOUTUBE", ignoreCase = true) })
    }
}
