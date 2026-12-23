package com.example

import com.example.data.fake.FakeCatalogRepository
import com.example.data.local.OfflineDownloadManager
import com.example.playback.StreamResolver
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiYtdlpSearchItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * E10: offline downloads for yt-dlp tracks (via backend Range proxy).
 */
@RunWith(RobolectricTestRunner::class)
class YtdlpOfflineDownloadTest {

    @Test
    fun ytTracksAreDownloadableViaBackendProxy() {
        assertFalse(OfflineDownloadManager.isDownloadBlocked("yt:dQw4w9WgXcQ"))
        assertFalse(OfflineDownloadManager.isDownloadBlocked("ytm:dQw4w9WgXcQ"))
        assertTrue(OfflineDownloadManager.isYtdlpDownloadable("yt:dQw4w9WgXcQ"))
        assertTrue(OfflineDownloadManager.isYtdlpDownloadable("ytm:dQw4w9WgXcQ"))
        assertFalse(OfflineDownloadManager.isYtdlpDownloadable("licensed:track_01"))
    }

    @Test
    fun ytdlpPodcastEpisodeConvertsToDownloadableTrack() {
        // The yt-dlp podcast sheet wires onDownloadEpisode -> downloadPodcastEpisode
        // -> toggleTrackDownload(episode.toUiTrack()); the yt: id must survive conversion.
        val episode = UiPodcastEpisode(
            id = "yt:dQw4w9WgXcQ",
            showId = "yt:playlist:PL12345678901",
            showTitle = "Some Show",
            title = "Episode 1",
            durationSeconds = 1800,
            artworkRes = FakeCatalogRepository.tracks.first().artworkRes,
            isMetadataOnly = true,
            enclosureUrl = null,
        )
        assertTrue(episode.effectiveMetadataOnly)
        val track = episode.toUiTrack()
        assertEquals("yt:dQw4w9WgXcQ", track.id)
        assertFalse(OfflineDownloadManager.isDownloadBlocked(track.id))
        assertTrue(OfflineDownloadManager.isYtdlpDownloadable(track.id))
    }

    @Test
    fun ytdlpSearchItemTrackIdsAreDownloadable() {
        val item = UiYtdlpSearchItem(
            id = "yt:YE7VzlLtp-4",
            title = "Song",
            artistName = "Channel",
            durationSeconds = 200,
            artworkRes = FakeCatalogRepository.tracks.first().artworkRes,
        )
        assertFalse(item.id.startsWith("yt:playlist:"))
        assertFalse(OfflineDownloadManager.isDownloadBlocked(item.id))
    }

    @Test
    fun sanitizeFileNameProducesStableOfflineFileNames() {
        assertEquals("yt_dQw4w9WgXcQ", OfflineDownloadManager.sanitizeFileName("yt:dQw4w9WgXcQ"))
        assertEquals("ytm_dQw4w9WgXcQ", OfflineDownloadManager.sanitizeFileName("ytm:dQw4w9WgXcQ"))
    }

    @Test
    fun extensionForMimeCoversYtdlpCodecs() {
        assertEquals("webm", OfflineDownloadManager.extensionForMime("audio/webm; codecs=\"opus\""))
        assertEquals("m4a", OfflineDownloadManager.extensionForMime("audio/mp4"))
        assertEquals("ogg", OfflineDownloadManager.extensionForMime("audio/ogg; codecs=opus"))
        assertEquals("mp3", OfflineDownloadManager.extensionForMime("audio/mpeg"))
    }

    @Test
    fun parseContentRangeTotalHandlesResumeHeaders() {
        assertEquals(4_260_000L, OfflineDownloadManager.parseContentRangeTotal("bytes 10240-4259999/4260000"))
        assertNull(OfflineDownloadManager.parseContentRangeTotal("bytes 0-10239/*"))
        assertNull(OfflineDownloadManager.parseContentRangeTotal(null))
        assertNull(OfflineDownloadManager.parseContentRangeTotal(""))
        assertNull(OfflineDownloadManager.parseContentRangeTotal("garbage"))
    }

    @Test
    fun buildYtdlpProxyUriTargetsBackendProxyNotUpstream() {
        val resolver = StreamResolver(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
        )
        val uri = resolver.buildYtdlpProxyUri(
            baseUrl = "https://backend.example.com/",
            videoId = "dQw4w9WgXcQ",
            kind = "music",
            quality = "high",
            acceptCodecs = "opus,aac",
        )
        assertEquals(
            "https://backend.example.com/v1/stream/dQw4w9WgXcQ?kind=music&quality=high&accept_codecs=opus%2Caac",
            uri,
        )
    }

    @Test
    fun buildYtdlpProxyUriAllowsLanBackendWithoutCodecs() {
        val resolver = StreamResolver(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
        )
        val uri = resolver.buildYtdlpProxyUri(
            baseUrl = "http://192.168.1.50:8000",
            videoId = "YE7VzlLtp-4",
            kind = "podcast",
            quality = "normal",
            acceptCodecs = null,
        )
        assertEquals(
            "http://192.168.1.50:8000/v1/stream/YE7VzlLtp-4?kind=podcast&quality=normal",
            uri,
        )
    }

    @Test
    fun parseIso8601ToEpochMsParsesBackendTimestamps() {
        val resolver = StreamResolver(
            context = org.robolectric.RuntimeEnvironment.getApplication(),
        )
        assertEquals(0L, resolver.parseIso8601ToEpochMs("1970-01-01T00:00:00Z"))
        assertEquals(
            1_700_000_000_000L,
            resolver.parseIso8601ToEpochMs("2023-11-14T22:13:20Z"),
        )
        assertNull(resolver.parseIso8601ToEpochMs("not-a-date"))
        assertNull(resolver.parseIso8601ToEpochMs(null))
        assertNull(resolver.parseIso8601ToEpochMs(""))
    }
}
