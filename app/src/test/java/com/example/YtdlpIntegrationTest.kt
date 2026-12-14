package com.example

import com.example.data.contract.*
import com.example.playback.PlaybackUriValidator
import com.example.playback.PlaybackUriValidator.InvalidPlaybackUriException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class YtdlpIntegrationTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun testYtdlpHealthBlockDtoDeserialization() {
        val jsonStr = """
            {
                "version": "2026.12.6",
                "enabled": true,
                "last_successful_resolve_at": "2026-12-14T10:00:00Z",
                "last_search_at": "2026-12-14T09:30:00Z",
                "last_resolve_at": "2026-12-14T09:45:00Z",
                "last_upgrade_status": "success",
                "last_upgrade_at": "2026-12-01T00:00:00Z",
                "canary_status": "passed",
                "workers_busy": 2,
                "cache": {"search_entries": 50, "resolve_entries": 100}
            }
        """.trimIndent()

        val dto = json.decodeFromString<YtdlpHealthBlockDto>(jsonStr)
        assertEquals("2026.12.6", dto.version)
        assertTrue(dto.enabled)
        assertEquals("2026-12-14T10:00:00Z", dto.lastSuccessfulResolveAt)
        assertEquals("2026-12-14T09:30:00Z", dto.lastSearchAt)
        assertEquals("2026-12-14T09:45:00Z", dto.lastResolveAt)
        assertEquals("success", dto.lastUpgradeStatus)
        assertEquals("2026-12-01T00:00:00Z", dto.lastUpgradeAt)
        assertEquals("passed", dto.canaryStatus)
        assertEquals(2, dto.workersBusy)
        assertEquals(50, dto.cache["search_entries"])
        assertEquals(100, dto.cache["resolve_entries"])
    }

    @Test
    fun testYtdlpSearchResponseDtoDeserialization() {
        val jsonStr = """
            {
                "query": "radiohead creep",
                "kind": "music",
                "sort": "relevance",
                "items": [
                    {
                        "source": "youtube_music",
                        "source_id": "YE7VzlLtp-4",
                        "result_type": "song",
                        "title": "Radiohead - Creep",
                        "channel_or_author": "Radiohead",
                        "duration_seconds": 235,
                        "published_at": "2009-06-16T00:00:00Z",
                        "thumbnail_url": "https://i.ytimg.com/vi/YE7VzlLtp-4/hqdefault.jpg",
                        "kind": "music",
                        "schema_version": "1.0.0"
                    }
                ],
                "cached": false,
                "resolver_version": "2026.12.6",
                "schema_version": "1.0.0"
            }
        """.trimIndent()

        val dto = json.decodeFromString<YtdlpSearchResponseDto>(jsonStr)
        assertEquals("radiohead creep", dto.query)
        assertEquals(SearchKindDto.MUSIC, dto.kind)
        assertEquals(SearchSortDto.RELEVANCE, dto.sort)
        assertEquals(1, dto.items.size)
        assertEquals("YE7VzlLtp-4", dto.items[0].sourceId)
        assertEquals("Radiohead - Creep", dto.items[0].title)
        assertEquals(StreamKindDto.MUSIC, dto.items[0].kind)
    }

    @Test
    fun testYtdlpEpisodeListResponseDtoDeserialization() {
        val jsonStr = """
            {
                "playlist_id": "PLrAXtmErMPwOxq2jJkqV8jZjQjKqKqKqK",
                "title": "The Joe Rogan Experience",
                "episodes": [
                    {
                        "video_id": "dQw4w9WgXcQ",
                        "title": "Joe Rogan Experience #1 - Brian Redban",
                        "duration_seconds": 7200,
                        "published_at": "2009-12-24T00:00:00Z",
                        "channel_or_author": "PowerfulJRE",
                        "schema_version": "1.0.0"
                    }
                ],
                "cached": false,
                "schema_version": "1.0.0"
            }
        """.trimIndent()

        val dto = json.decodeFromString<YtdlpEpisodeListResponseDto>(jsonStr)
        assertEquals("PLrAXtmErMPwOxq2jJkqV8jZjQjKqKqKqK", dto.playlistId)
        assertEquals("The Joe Rogan Experience", dto.title)
        assertEquals(1, dto.episodes.size)
        assertEquals("dQw4w9WgXcQ", dto.episodes[0].videoId)
        assertEquals(7200, dto.episodes[0].durationSeconds)
    }

    @Test
    fun testYtdlpResolvedStreamDtoDeserialization() {
        val jsonStr = """
            {
                "video_id": "YE7VzlLtp-4",
                "kind": "music",
                "codec": "opus",
                "container": "webm",
                "bitrate_kbps": 128,
                "sample_rate": 48000,
                "channels": 2,
                "duration_s": 235.5,
                "content_length": 3780000,
                "loudness": -14.5,
                "chapters": [
                    {"title": "Intro", "start_s": 0.0, "end_s": 30.0},
                    {"title": "Verse 1", "start_s": 30.0, "end_s": 60.0}
                ],
                "expires_at": "2026-12-14T15:00:00Z",
                "resolver_version": "2026.12.6",
                "resolved_at": "2026-12-14T10:00:00Z",
                "quality": "high",
                "mime_type": "audio/webm",
                "schema_version": "1.0.0"
            }
        """.trimIndent()

        val dto = json.decodeFromString<YtdlpResolvedStreamDto>(jsonStr)
        assertEquals("YE7VzlLtp-4", dto.videoId)
        assertEquals(StreamKindDto.MUSIC, dto.kind)
        assertEquals("opus", dto.codec)
        assertEquals("webm", dto.container)
        assertEquals(128, dto.bitrateKbps)
        assertEquals(48000, dto.sampleRate)
        assertEquals(2, dto.channels)
        assertEquals(235.5f, dto.durationS, 0.01f)
        assertEquals(3780000L, dto.contentLength)
        assertEquals(-14.5f, dto.loudness, 0.01f)
        assertEquals(2, dto.chapters?.size ?: 0)
        assertEquals("Intro", dto.chapters!![0].title)
        assertEquals(StreamQuality.HIGH, dto.quality)
    }

    @Test
    fun testYtdlpErrorEnvelopeDtoDeserialization() {
        val jsonStr = """
            {
                "code": "ExtractorOutdated",
                "message": "YouTube extractor is outdated; please update the backend.",
                "recovery_action": "open_backend_update_notice",
                "retryable": true,
                "request_id": "req_abc123"
            }
        """.trimIndent()

        val dto = json.decodeFromString<YtdlpErrorEnvelopeDto>(jsonStr)
        assertEquals("ExtractorOutdated", dto.code)
        assertEquals("YouTube extractor is outdated; please update the backend.", dto.message)
        assertEquals("open_backend_update_notice", dto.recoveryAction)
        assertTrue(dto.retryable)
        assertEquals("req_abc123", dto.requestId)
    }

    @Test
    fun testValidateYtdlpUpstreamUriValid() {
        // googlevideo.com should be allowed (backend proxies)
        val uri = PlaybackUriValidator.validateYtdlpUpstreamUri(
            "https://r1---sn-vgqs7nez.googlevideo.com/videoplayback?expire=123&id=abc&itag=251&source=youtube"
        )
        assertTrue(uri.startsWith("https://"))
        assertTrue(uri.contains("googlevideo.com"))
    }

    @Test
    fun testValidateYtdlpUpstreamUriRejectsHttp() {
        try {
            PlaybackUriValidator.validateYtdlpUpstreamUri(
                "http://r1---sn-vgqs7nez.googlevideo.com/videoplayback"
            )
            fail("Should have thrown InvalidPlaybackUriException")
        } catch (e: InvalidPlaybackUriException) {
            assertTrue(e.message?.contains("HTTPS is required") == true)
        }
    }

    @Test
    fun testValidateYtdlpUpstreamUriRejectsCredentials() {
        try {
            PlaybackUriValidator.validateYtdlpUpstreamUri(
                "https://user:pass@r1---sn-vgqs7nez.googlevideo.com/videoplayback"
            )
            fail("Should have thrown InvalidPlaybackUriException")
        } catch (e: InvalidPlaybackUriException) {
            assertTrue(e.message?.contains("credentials") == true)
        }
    }

    @Test
    fun testValidateYtdlpUpstreamUriRejectsNonStandardPort() {
        try {
            PlaybackUriValidator.validateYtdlpUpstreamUri(
                "https://r1---sn-vgqs7nez.googlevideo.com:8080/videoplayback"
            )
            fail("Should have thrown InvalidPlaybackUriException")
        } catch (e: InvalidPlaybackUriException) {
            assertTrue(e.message?.contains("port") == true)
        }
    }

    @Test
    fun testValidateYtdlpUpstreamUriRejectsLoopback() {
        try {
            PlaybackUriValidator.validateYtdlpUpstreamUri(
                "https://localhost/videoplayback"
            )
            fail("Should have thrown InvalidPlaybackUriException")
        } catch (e: InvalidPlaybackUriException) {
            assertTrue(e.message?.contains("loopback") == true)
        }
    }

    @Test
    fun testValidateYtdlpUpstreamUriRejectsInvalidHost() {
        try {
            PlaybackUriValidator.validateYtdlpUpstreamUri(
                "https://invalidhost"
            )
            fail("Should have thrown InvalidPlaybackUriException")
        } catch (e: InvalidPlaybackUriException) {
            assertTrue(e.message?.contains("valid public domain") == true)
        }
    }

    @Test
    fun testHealthResponseDtoWithYtdlp() {
        val jsonStr = """
            {
                "status": "ok",
                "service": "cadence-backend",
                "version": "1.0.0",
                "contract_version": "1.0.0",
                "music_filter_active": true,
                "database_configured": true,
                "redis_configured": true,
                "data_api": {
                    "enabled": true,
                    "configured": true,
                    "provider_status": "active",
                    "circuit_state": "closed",
                    "search_primary": "innertube",
                    "quota_estimate": {
                        "window_date_pt": "2026-12-14",
                        "resets_at_utc": "2026-12-15T00:00:00Z",
                        "general_used": 10,
                        "general_limit": 10000,
                        "podcast_job_reserved": 500,
                        "search_used": 5,
                        "search_limit": 100,
                        "search_user_reserved": 80
                    },
                    "last_error": null,
                    "last_error_code": null,
                    "last_error_at": null,
                    "metadata_oldest_age_seconds": 3600,
                    "metadata_newest_age_seconds": 60,
                    "cached_entries_count": 50
                },
                "ytdlp": {
                    "version": "2026.12.6",
                    "enabled": true,
                    "workers_busy": 1,
                    "cache": {"search_entries": 25, "resolve_entries": 50}
                }
            }
        """.trimIndent()

        val dto = json.decodeFromString<HealthResponseDto>(jsonStr)
        assertEquals("ok", dto.status)
        assertNotNull(dto.ytdlp)
        assertEquals("2026.12.6", dto.ytdlp!!.version)
        assertTrue(dto.ytdlp!!.enabled)
        assertEquals(1, dto.ytdlp!!.workersBusy)
        assertEquals(25, dto.ytdlp!!.cache["search_entries"])
        assertEquals(50, dto.ytdlp!!.cache["resolve_entries"])
    }
}