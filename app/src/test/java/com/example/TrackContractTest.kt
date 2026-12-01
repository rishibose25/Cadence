package com.example

import com.example.data.contract.AlbumRefDto
import com.example.data.contract.ArtistRefDto
import com.example.data.contract.CONTRACT_VERSION
import com.example.data.contract.HealthResponseDto
import com.example.data.contract.ResultType
import com.example.data.contract.SourceType
import com.example.data.contract.TrackDto
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackContractTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun trackDtoRoundTripMatchesPythonSchema() {
        val rawJson = """
            {
              "id": "youtube_music:dQw4w9WgXcQ",
              "source": "youtube_music",
              "source_id": "dQw4w9WgXcQ",
              "result_type": "song",
              "title": "Sample Track",
              "artists": [{"id": "UC123", "name": "Sample Artist"}],
              "album": {"id": "MPREb_123", "title": "Sample Album", "year": 2024},
              "duration_seconds": 212,
              "is_explicit": false,
              "is_audio_only": true,
              "schema_version": "1.0.0"
            }
        """.trimIndent()

        val decoded = json.decodeFromString<TrackDto>(rawJson)
        assertEquals(SourceType.YOUTUBE_MUSIC, decoded.source)
        assertEquals(ResultType.SONG, decoded.resultType)
        assertEquals("Sample Track", decoded.title)
        assertEquals(1, decoded.artists.size)
        assertEquals(212, decoded.durationSeconds)
        assertTrue(decoded.isAudioOnly)

        val encoded = json.encodeToString(
            TrackDto(
                id = "local:1",
                source = SourceType.LOCAL,
                sourceId = "1",
                title = "Local FLAC",
                artists = listOf(ArtistRefDto(name = "Artist")),
                album = AlbumRefDto(title = "Album", year = 2025),
                durationSeconds = 180,
            ),
        )
        val redecoded = json.decodeFromString<TrackDto>(encoded)
        assertEquals(CONTRACT_VERSION, redecoded.schemaVersion)
        assertEquals(SourceType.LOCAL, redecoded.source)
    }

    @Test
    fun healthResponseDecodesBackendPayload() {
        val payload = """
            {
              "status": "ok",
              "service": "cadence-backend",
              "version": "0.1.0",
              "contract_version": "1.0.0",
              "music_filter_active": true,
              "database_configured": false,
              "redis_configured": false
            }
        """.trimIndent()

        val health = json.decodeFromString<HealthResponseDto>(payload)
        assertEquals("ok", health.status)
        assertEquals("cadence-backend", health.service)
        assertTrue(health.musicFilterActive)
    }
}
