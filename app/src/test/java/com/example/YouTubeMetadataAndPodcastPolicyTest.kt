package com.example

import com.example.data.contract.ArtistRefDto
import com.example.data.contract.SourceType
import com.example.data.contract.TrackDto
import com.example.playback.InvalidPlaybackUriException
import com.example.playback.PlaybackUriValidator
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.toUiTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeMetadataAndPodcastPolicyTest {

    @Test
    fun enclosureValidatorAcceptsHttpsAndBlocksHttpLocalAndYouTube() {
        val valid = PlaybackUriValidator.validateHttpsEnclosureUri(
            "https://cdn.example.org/podcasts/episode42.mp3",
        )
        assertEquals("https://cdn.example.org/podcasts/episode42.mp3", valid)

        val rejectedUris = listOf(
            "http://cdn.example.org/podcasts/episode42.mp3",
            "https://localhost/podcasts/episode42.mp3",
            "https://127.0.0.1/podcasts/episode42.mp3",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://rr2---sn.googlevideo.com/videoplayback",
        )
        for (bad in rejectedUris) {
            var threw = false
            try {
                PlaybackUriValidator.validateHttpsEnclosureUri(bad)
            } catch (_: InvalidPlaybackUriException) {
                threw = true
            }
            assertTrue("Expected InvalidPlaybackUriException for $bad", threw)
        }
    }

    @Test
    fun youtubeTrackDtoWithoutAuthorizedStreamRemainsMetadataOnly() {
        val dto = TrackDto(
            id = "ytm:dQw4w9WgXcQ",
            source = SourceType.YOUTUBE_MUSIC,
            sourceId = "dQw4w9WgXcQ",
            title = "Official Live Video",
            artists = listOf(ArtistRefDto(id = "art_1", name = "Sample Artist")),
            playbackUri = null,
            badgeLabel = "Metadata only",
        )

        val uiTrack = dto.toUiTrack(fallbackArtworkRes = 0)
        assertTrue(uiTrack.isMetadataOnly)
        assertEquals("Metadata only", uiTrack.qualityLabel)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", uiTrack.resolvedYouTubeWatchUrl())
        assertNull(uiTrack.copy(id = "local:123", officialWatchUrl = null).resolvedYouTubeWatchUrl())
    }

    @Test
    fun podcastEpisodeWithYouTubeIdAndNoEnclosureNeverInfersAudioUrl() {
        val ytPodcastEpisode = UiPodcastEpisode(
            id = "ytm:dQw4w9WgXcQ",
            showId = "ytm:PL_PODCAST_01",
            showTitle = "YouTube Video Podcast",
            title = "Video Podcast Interview",
            durationSeconds = 1800,
            artworkRes = 0,
            isMetadataOnly = true,
            enclosureUrl = null,
        )
        assertTrue(ytPodcastEpisode.effectiveMetadataOnly)
        val asTrack = ytPodcastEpisode.toUiTrack()
        assertTrue(asTrack.isMetadataOnly)
        assertEquals("Metadata only", asTrack.qualityLabel)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", asTrack.resolvedYouTubeWatchUrl())

        val rssEpisode = UiPodcastEpisode(
            id = "rss_ep:abc12345",
            showId = "rss:rss_show_xyz",
            showTitle = "Engineering Audio Weekly",
            title = "Episode 1: Dynamics",
            durationSeconds = 2535,
            artworkRes = 0,
            isMetadataOnly = false,
            enclosureUrl = "https://cdn.example.org/episodes/ep1.mp3",
        )
        assertFalse(rssEpisode.isMetadataOnly)
        val rssTrack = rssEpisode.toUiTrack()
        assertFalse(rssTrack.isMetadataOnly)
        assertEquals("Podcast", rssTrack.qualityLabel)
    }
}
