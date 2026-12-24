package com.example

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import android.net.Uri
import com.example.data.contract.AlbumDetailResponseDto
import com.example.data.contract.ArtistDetailResponseDto
import com.example.data.contract.ArtistRefDto
import com.example.data.contract.CatalogSearchRequestDto
import com.example.data.contract.ClipResolutionDto
import com.example.data.contract.FeaturedResponseDto
import com.example.data.contract.HealthResponseDto
import com.example.data.contract.PlaybackRefreshRequestDto
import com.example.data.contract.PlaybackResolutionDto
import com.example.data.contract.PlaybackResolutionRequestDto
import com.example.data.contract.PlaylistSummaryDto
import com.example.data.contract.PodcastSearchResponseDto
import com.example.data.contract.PodcastShowDetailDto
import com.example.data.contract.ResultType
import com.example.data.contract.SearchResponseDto
import com.example.data.contract.SourceType
import com.example.data.contract.StreamQuality
import com.example.data.contract.StreamResolutionDto
import com.example.data.contract.TrackDto
import com.example.data.remote.CadenceApiService
import com.example.data.repository.CatalogRepository
import com.example.data.repository.CatalogSyncStatus
import com.example.playback.PlaybackError
import com.example.playback.PlaybackErrorMapper
import com.example.ui.model.SearchCategory
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

private class FakeCadenceApiService(
    private val shouldFail: Boolean = false,
) : CadenceApiService {
    override suspend fun getHealth(): HealthResponseDto {
        if (shouldFail) throw IOException("Connection refused")
        return HealthResponseDto(
            status = "ok",
            service = "cadence-backend",
            version = "0.1.0",
            contractVersion = "1.0.0",
            musicFilterActive = true,
            databaseConfigured = false,
            redisConfigured = false,
        )
    }

    override suspend fun searchCatalog(
        query: String,
        category: String,
        includeMusicVideos: Boolean,
        acceptCodecs: String?,
    ): SearchResponseDto {
        if (shouldFail) throw IOException("Connection refused")
        val items = buildList {
            add(
                TrackDto(
                    id = "ytm:s1",
                    source = SourceType.YOUTUBE_MUSIC,
                    sourceId = "s1",
                    resultType = ResultType.SONG,
                    title = "$query Song",
                    artists = listOf(ArtistRefDto(id = "a1", name = "Kestrel")),
                    durationSeconds = 210,
                    isAudioOnly = true,
                ),
            )
            if (includeMusicVideos) {
                add(
                    TrackDto(
                        id = "ytm:v1",
                        source = SourceType.YOUTUBE_MUSIC,
                        sourceId = "v1",
                        resultType = ResultType.VIDEO,
                        title = "$query Video",
                        artists = listOf(ArtistRefDto(id = "a1", name = "Kestrel")),
                        durationSeconds = 240,
                        isAudioOnly = true,
                        badgeLabel = "Video",
                    ),
                )
            }
        }
        return SearchResponseDto(
            query = query,
            filterCategory = category,
            items = items,
            musicFilterApplied = true,
        )
    }

    override suspend fun getQuickPicks(limit: Int, acceptCodecs: String?): SearchResponseDto = SearchResponseDto(
        query = "",
        filterCategory = "quick_picks",
        items = emptyList(),
    )

    override suspend fun getTrackMetadata(trackId: String): TrackDto =
        throw UnsupportedOperationException()

    override suspend fun getAlbumDetail(albumId: String): AlbumDetailResponseDto =
        throw UnsupportedOperationException()

    override suspend fun getArtistDetail(artistId: String): ArtistDetailResponseDto =
        throw UnsupportedOperationException()

    override suspend fun getRadioQueue(trackId: String, limit: Int): SearchResponseDto =
        throw UnsupportedOperationException()

    override suspend fun getPlaylist(playlistId: String): PlaylistSummaryDto =
        throw UnsupportedOperationException()

    override suspend fun searchPodcasts(query: String, limit: Int): PodcastSearchResponseDto =
        PodcastSearchResponseDto(query = query)

    override suspend fun getPodcastShow(showId: String, limit: Int): PodcastShowDetailDto =
        throw UnsupportedOperationException()

    override suspend fun getRssPodcastFeed(feedUrl: String): PodcastShowDetailDto =
        throw UnsupportedOperationException()

    override suspend fun searchYtdlp(
        query: String,
        kind: String,
        limit: Int,
        sort: String,
        acceptCodecs: String?,
        authorization: String?,
    ): com.example.data.contract.YtdlpSearchResponseDto = throw UnsupportedOperationException()

    override suspend fun resolveYtdlpMetadata(
        videoId: String,
        metadataOnly: Boolean,
        kind: String,
        quality: String,
        acceptCodecs: String?,
        authorization: String?,
        requestId: String,
    ): com.example.data.contract.YtdlpResolvedStreamDto = throw UnsupportedOperationException()

    override suspend fun probeYtdlpStream(
        videoId: String,
        kind: String,
        quality: String,
        acceptCodecs: String?,
        rangeHeader: String?,
        authorization: String?,
        requestId: String,
    ): retrofit2.Response<Unit> = throw UnsupportedOperationException()

    override suspend fun getYtdlpPodcastEpisodes(
        playlistId: String,
        limit: Int,
        authorization: String?,
        requestId: String,
    ): com.example.data.contract.YtdlpEpisodeListResponseDto = throw UnsupportedOperationException()

    override suspend fun searchInnerTube(
        query: String,
        kind: String,
        limit: Int,
        sort: String,
        authorization: String?,
        requestId: String,
    ): com.example.data.contract.YtdlpSearchResponseDto = throw UnsupportedOperationException()

    override suspend fun getInnerTubeQuickPicks(
        limit: Int,
        authorization: String?,
        requestId: String,
    ): com.example.data.contract.YtdlpSearchResponseDto = throw UnsupportedOperationException()

    override suspend fun getInnerTubeRadioQueue(
        videoId: String,
        limit: Int,
        authorization: String?,
        requestId: String,
    ): com.example.data.contract.YtdlpSearchResponseDto = throw UnsupportedOperationException()

    override suspend fun resolveInnerTubeMetadata(
        videoId: String,
        metadataOnly: Boolean,
        kind: String,
        quality: String,
        acceptCodecs: String?,
        authorization: String?,
        requestId: String,
    ): com.example.data.contract.YtdlpResolvedStreamDto = throw UnsupportedOperationException()

    override suspend fun probeInnerTubeStream(
        videoId: String,
        kind: String,
        quality: String,
        acceptCodecs: String?,
        rangeHeader: String?,
        authorization: String?,
        requestId: String,
    ): retrofit2.Response<Unit> = throw UnsupportedOperationException()

    override suspend fun resolvePlayback(
        request: PlaybackResolutionRequestDto,
        authorization: String?,
    ): PlaybackResolutionDto = throw UnsupportedOperationException()

    override suspend fun refreshPlayback(
        request: PlaybackRefreshRequestDto,
        authorization: String?,
    ): PlaybackResolutionDto = throw UnsupportedOperationException()

    override suspend fun searchCatalogV1(request: CatalogSearchRequestDto): SearchResponseDto =
        throw UnsupportedOperationException()

    override suspend fun resolveStream(
        trackId: String,
        quality: String,
        acceptCodecs: String?,
        allowTranscode: Boolean,
        preferredCodec: String?,
    ): StreamResolutionDto =
        StreamResolutionDto(
            trackId = trackId,
            source = SourceType.YOUTUBE_MUSIC,
            sourceId = trackId.removePrefix("ytm:"),
            audioOnly = true,
            streamUrl = "https://stream.example/audio/$trackId",
            codec = "opus",
            bitrateKbps = 160,
            quality = StreamQuality.HIGH,
            requiresClientResolver = false,
        )

    override suspend fun getFeaturedCatalog(limitPerSection: Int, acceptCodecs: String?): FeaturedResponseDto =
        FeaturedResponseDto(sections = emptyList())

    override suspend fun resolveDecorativeClip(trackId: String, maxHeight: Int): ClipResolutionDto =
        ClipResolutionDto(
            trackId = trackId,
            sourceId = trackId.removePrefix("ytm:"),
            videoOnly = true,
            clipUrl = null,
            maxHeight = maxHeight,
        )
}

class CatalogMappingAndErrorTest {
    @Test
    fun repositorySearchMapsLiveResultsAndPreservesVideoBadge() = runTest {
        val repo = CatalogRepository(
            preferDirectInnerTubeProvider = { false },
            serviceProvider = { FakeCadenceApiService(shouldFail = false) },
        )
        val result = repo.search(
            baseUrl = "https://10.0.2.2:8443",
            query = "Midnight",
            category = SearchCategory.SONGS,
            includeMusicVideos = true,
        )
        assertTrue(result.status is CatalogSyncStatus.LiveBackend)
        assertEquals(2, result.tracks.size)
        assertEquals("Metadata only", result.tracks[0].qualityLabel)
        assertEquals("Video", result.tracks[1].qualityLabel)
    }

    @Test
    fun repositoryFallsBackExplicitlyWhenBackendUnreachable() = runTest {
        val repo = CatalogRepository(
            directInnerTubeClient = null,
            serviceProvider = { FakeCadenceApiService(shouldFail = true) },
        )
        val result = repo.search(
            baseUrl = "https://10.0.2.2:8443",
            query = "Midnight",
            category = SearchCategory.SONGS,
            includeMusicVideos = false,
        )
        assertTrue(result.status is CatalogSyncStatus.OfflineFallback)
        assertTrue(result.tracks.isNotEmpty())
    }

    @Test
    fun playbackErrorMapperDetectsHttp410Expiry403NotAuthorizedAndTypedFailures() {
        assertFalse(PlaybackErrorMapper.isRecoverableStatusCode(401))
        assertFalse(PlaybackErrorMapper.isRecoverableStatusCode(403))
        assertTrue(PlaybackErrorMapper.isRecoverableStatusCode(410))

        val expiryCause = IOException("Unexpected response code 410 Gone")
        assertTrue(
            PlaybackErrorMapper.isRecoverableCause(
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                expiryCause,
            ),
        )
        assertTrue(
            PlaybackErrorMapper.mapErrorCode(
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                errorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
                cause = expiryCause,
                backendUrl = "https://10.0.2.2:8443",
            ) is PlaybackError.StreamExpired,
        )

        val deniedCause = IOException("Unexpected response code 403 Forbidden")
        assertFalse(
            PlaybackErrorMapper.isRecoverableCause(
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                deniedCause,
            ),
        )
        assertTrue(
            PlaybackErrorMapper.isAuthorizationDeniedCause(
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                deniedCause,
            ),
        )
        val mapped403 = PlaybackErrorMapper.mapErrorCode(
            errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            errorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
            cause = deniedCause,
            backendUrl = "https://10.0.2.2:8443",
        )
        assertTrue(mapped403 is PlaybackError.NotAuthorized)
        assertFalse(mapped403.canRetry)

        assertTrue(
            PlaybackErrorMapper.mapErrorCode(
                errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
                cause = IOException("timeout"),
                backendUrl = "https://10.0.2.2:8443",
            ) is PlaybackError.NetworkUnavailable,
        )

        assertTrue(
            PlaybackErrorMapper.mapErrorCode(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                errorCodeName = "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED",
                cause = null,
                backendUrl = "https://10.0.2.2:8443",
            ) is PlaybackError.UnsupportedAudioFormat,
        )

        assertTrue(
            PlaybackErrorMapper.mapErrorCode(
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                errorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
                cause = IOException("Stream resolution failed: backend returned requires_client_resolver=true"),
                backendUrl = "https://10.0.2.2:8443",
            ) is PlaybackError.SourceNeedsUpdate,
        )
    }
}
