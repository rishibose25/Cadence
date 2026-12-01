package com.example

import com.example.data.contract.SourceType
import com.example.data.contract.StreamQuality
import com.example.playback.AudioStreamCandidate
import com.example.playback.BackoffPolicy
import com.example.playback.NetworkTransport
import com.example.playback.PlaybackPreferencesState
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.StreamQualityPolicy
import com.example.playback.UrlExpiryEvaluator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamQualityAndBackoffTest {
    private val sampleFormats = listOf(
        AudioStreamCandidate(
            url = "https://cdn.example/video_muxed",
            mimeType = "video/mp4",
            bitrateKbps = 1500,
            codec = "avc1",
            isAudioOnly = false,
        ),
        AudioStreamCandidate(
            url = "https://cdn.example/audio_low",
            mimeType = "audio/mp4; codecs=\"mp4a.40.2\"",
            bitrateKbps = 64,
            codec = "aac",
            isAudioOnly = true,
        ),
        AudioStreamCandidate(
            url = "https://cdn.example/audio_norm",
            mimeType = "audio/mp4; codecs=\"mp4a.40.2\"",
            bitrateKbps = 128,
            codec = "aac",
            isAudioOnly = true,
        ),
        AudioStreamCandidate(
            url = "https://cdn.example/audio_high",
            mimeType = "audio/webm; codecs=\"opus\"",
            bitrateKbps = 160,
            codec = "opus",
            isAudioOnly = true,
        ),
        AudioStreamCandidate(
            url = "https://cdn.example/audio_best",
            mimeType = "audio/webm; codecs=\"opus\"",
            bitrateKbps = 256,
            codec = "opus",
            isAudioOnly = true,
        ),
    )

    @Test
    fun selectAudioCandidateStrictlyRejectsVideoAndRespectsQualityTier() {
        val low = StreamQualityPolicy.selectAudioCandidate(sampleFormats, StreamQuality.LOW)
        val normal = StreamQualityPolicy.selectAudioCandidate(sampleFormats, StreamQuality.NORMAL)
        val high = StreamQualityPolicy.selectAudioCandidate(sampleFormats, StreamQuality.HIGH)
        val best = StreamQualityPolicy.selectAudioCandidate(sampleFormats, StreamQuality.BEST)

        assertNotNull(low)
        assertEquals(64, low!!.bitrateKbps)
        assertEquals(128, normal!!.bitrateKbps)
        assertEquals(160, high!!.bitrateKbps)
        assertEquals(256, best!!.bitrateKbps)
        assertTrue(best.isAudioOnly)
    }

    @Test
    fun selectAudioCandidateReturnsNullWhenOnlyVideoStreamsPresent() {
        val videoOnly = sampleFormats.filter { !it.isAudioOnly }
        assertNull(StreamQualityPolicy.selectAudioCandidate(videoOnly, StreamQuality.BEST))
    }

    @Test
    fun youtubeMusicQualityLabelNeverClaimsLossless() {
        val label = StreamQualityPolicy.formatQualityLabel(
            source = SourceType.YOUTUBE_MUSIC,
            codec = "opus",
            bitrateKbps = 160,
            fallbackLabel = "Audio",
        )
        assertEquals("Opus 160k", label)
        assertFalse(label.contains("FLAC", ignoreCase = true))
        assertFalse(label.contains("Lossless", ignoreCase = true))
    }

    @Test
    fun backoffPolicyScalesExponentiallyAndCapsAtMaxDelay() {
        val policy = BackoffPolicy(initialDelayMs = 500L, multiplier = 2.0, maxDelayMs = 3_000L)
        assertEquals(500L, policy.delayForAttempt(0))
        assertEquals(1_000L, policy.delayForAttempt(1))
        assertEquals(2_000L, policy.delayForAttempt(2))
        assertEquals(3_000L, policy.delayForAttempt(5))
    }

    @Test
    fun urlExpiryEvaluatorDetectsProactiveRefreshWindow() {
        val now = 1_700_000_000_000L
        assertFalse(UrlExpiryEvaluator.isExpiredOrExpiringSoon(now + 10 * 60_000L, now))
        assertTrue(UrlExpiryEvaluator.isExpiredOrExpiringSoon(now + 4 * 60_000L, now))
        assertTrue(UrlExpiryEvaluator.isExpiredOrExpiringSoon(now - 1_000L, now))
        assertFalse(UrlExpiryEvaluator.isExpiredOrExpiringSoon(null, now))
    }

    @Test
    fun playbackPreferencesSelectsSeparateQualityPerTransport() {
        PlaybackPreferencesStore.setWifiQuality(StreamQuality.BEST)
        PlaybackPreferencesStore.setMobileQuality(StreamQuality.LOW)
        assertEquals(
            StreamQuality.BEST,
            PlaybackPreferencesStore.activeQualityFor(NetworkTransport.WIFI_UNMETERED),
        )
        assertEquals(
            StreamQuality.LOW,
            PlaybackPreferencesStore.activeQualityFor(NetworkTransport.MOBILE_METERED),
        )
        // Reset to defaults
        val defaults = PlaybackPreferencesState()
        PlaybackPreferencesStore.setWifiQuality(defaults.wifiQuality)
        PlaybackPreferencesStore.setMobileQuality(defaults.mobileQuality)
    }
}
