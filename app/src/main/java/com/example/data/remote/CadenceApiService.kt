package com.example.data.remote

import com.example.data.contract.AlbumDetailResponseDto
import com.example.data.contract.ArtistDetailResponseDto
import com.example.data.contract.ClipResolutionDto
import com.example.data.contract.CatalogSearchRequestDto
import com.example.data.contract.FeaturedResponseDto
import com.example.data.contract.HealthResponseDto
import com.example.data.contract.PlaybackRefreshRequestDto
import com.example.data.contract.PlaybackResolutionDto
import com.example.data.contract.PlaybackResolutionRequestDto
import com.example.data.contract.PlaylistSummaryDto
import com.example.data.contract.PodcastSearchResponseDto
import com.example.data.contract.PodcastShowDetailDto
import com.example.data.contract.SearchResponseDto
import com.example.data.contract.StreamResolutionDto
import com.example.data.contract.TrackDto
import com.example.data.contract.YtdlpEpisodeListResponseDto
import com.example.data.contract.YtdlpResolvedStreamDto
import com.example.data.contract.YtdlpSearchResponseDto
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.HEAD
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * Retrofit HTTPS API contract mirroring `backend-python/app/routers/`.
 * Includes additive `/v1` yt-dlp paths (E2-E4).
 */
interface CadenceApiService {
    @GET("v1/health")
    suspend fun getHealth(): HealthResponseDto

    @GET("search")
    suspend fun searchCatalog(
        @Query("q") query: String,
        @Query("category") category: String = "songs",
        @Query("include_music_videos") includeMusicVideos: Boolean = false,
        @Query("accept_codecs") acceptCodecs: String? = null,
    ): SearchResponseDto

    @GET("catalog/quick-picks")
    suspend fun getQuickPicks(
        @Query("limit") limit: Int = 12,
        @Query("accept_codecs") acceptCodecs: String? = null,
    ): SearchResponseDto

    @GET("catalog/featured")
    suspend fun getFeaturedCatalog(
        @Query("limit_per_section") limitPerSection: Int = 12,
        @Query("accept_codecs") acceptCodecs: String? = null,
    ): FeaturedResponseDto

    @GET("catalog/clip/{track_id}")
    suspend fun resolveDecorativeClip(
        @Path("track_id") trackId: String,
        @Query("max_height") maxHeight: Int = 480,
    ): ClipResolutionDto

    @GET("catalog/tracks/{track_id}")
    suspend fun getTrackMetadata(
        @Path("track_id") trackId: String,
    ): TrackDto

    @GET("catalog/albums/{album_id}")
    suspend fun getAlbumDetail(
        @Path("album_id") albumId: String,
    ): AlbumDetailResponseDto

    @GET("catalog/artists/{artist_id}")
    suspend fun getArtistDetail(
        @Path("artist_id") artistId: String,
    ): ArtistDetailResponseDto

    @GET("catalog/radio/{track_id}")
    suspend fun getRadioQueue(
        @Path("track_id") trackId: String,
        @Query("limit") limit: Int = 25,
    ): SearchResponseDto

    @GET("playlists/{playlist_id}")
    suspend fun getPlaylist(
        @Path("playlist_id") playlistId: String,
    ): PlaylistSummaryDto

    @GET("podcasts/search")
    suspend fun searchPodcasts(
        @Query("q") query: String,
        @Query("limit") limit: Int = 20,
    ): PodcastSearchResponseDto

    @GET("podcasts/{show_id}")
    suspend fun getPodcastShow(
        @Path("show_id") showId: String,
        @Query("limit") limit: Int = 30,
    ): PodcastShowDetailDto

    @GET("podcasts/rss")
    suspend fun getRssPodcastFeed(
        @Query("feed_url") feedUrl: String,
    ): PodcastShowDetailDto

    @POST("playback/resolve")
    suspend fun resolvePlayback(
        @Body request: PlaybackResolutionRequestDto,
        @Header("Authorization") authorization: String? = null,
    ): PlaybackResolutionDto

    @POST("v1/playback/refresh")
    suspend fun refreshPlayback(
        @Body request: PlaybackRefreshRequestDto,
        @Header("Authorization") authorization: String? = null,
    ): PlaybackResolutionDto

    @POST("v1/catalog/search")
    suspend fun searchCatalogV1(
        @Body request: CatalogSearchRequestDto,
    ): SearchResponseDto

    @GET("stream/{track_id}")
    suspend fun resolveStream(
        @Path("track_id") trackId: String,
        @Query("quality") quality: String = "high",
        @Query("accept_codecs") acceptCodecs: String? = null,
        @Query("allow_transcode") allowTranscode: Boolean = false,
        @Query("preferred_codec") preferredCodec: String? = null,
    ): StreamResolutionDto

    // ===== yt-dlp endpoints (additive /v1 paths) =====

    @GET("v1/search")
    suspend fun searchYtdlp(
        @Query("q") query: String,
        @Query("kind") kind: String = "all",
        @Query("limit") limit: Int = 20,
        @Query("sort") sort: String = "relevance",
        @Query("accept_codecs") acceptCodecs: String? = null,
        @Header("Authorization") authorization: String? = null,
    ): YtdlpSearchResponseDto

    @GET("v1/stream/{video_id}")
    suspend fun resolveYtdlpMetadata(
        @Path("video_id") videoId: String,
        @Query("metadata_only") metadataOnly: Boolean = true,
        @Query("kind") kind: String = "music",
        @Query("quality") quality: String = "high",
        @Query("accept_codecs") acceptCodecs: String? = null,
        @Header("Authorization") authorization: String? = null,
        @Header("X-Request-Id") requestId: String = "android",
    ): YtdlpResolvedStreamDto

    @HEAD("v1/stream/{video_id}")
    suspend fun probeYtdlpStream(
        @Path("video_id") videoId: String,
        @Query("kind") kind: String = "music",
        @Query("quality") quality: String = "high",
        @Query("accept_codecs") acceptCodecs: String? = null,
        @Header("Range") rangeHeader: String? = null,
        @Header("Authorization") authorization: String? = null,
        @Header("X-Request-Id") requestId: String = "android",
    ): retrofit2.Response<Unit>

    @GET("v1/podcasts/{id}/episodes")
    suspend fun getYtdlpPodcastEpisodes(
        @Path("id") playlistId: String,
        @Query("limit") limit: Int = 50,
        @Header("Authorization") authorization: String? = null,
        @Header("X-Request-Id") requestId: String = "android",
    ): YtdlpEpisodeListResponseDto

    // ===== InnerTube endpoints (tombulled/innertube backend) =====

    @GET("v1/innertube/search")
    suspend fun searchInnerTube(
        @Query("q") query: String,
        @Query("kind") kind: String = "all",
        @Query("limit") limit: Int = 20,
        @Query("sort") sort: String = "relevance",
        @Header("Authorization") authorization: String? = null,
        @Header("X-Request-Id") requestId: String = "android",
    ): YtdlpSearchResponseDto

    @GET("v1/innertube/quick-picks")
    suspend fun getInnerTubeQuickPicks(
        @Query("limit") limit: Int = 16,
        @Header("Authorization") authorization: String? = null,
        @Header("X-Request-Id") requestId: String = "android",
    ): YtdlpSearchResponseDto

    @GET("v1/innertube/radio/{video_id}")
    suspend fun getInnerTubeRadioQueue(
        @Path("video_id") videoId: String,
        @Query("limit") limit: Int = 25,
        @Header("Authorization") authorization: String? = null,
        @Header("X-Request-Id") requestId: String = "android",
    ): YtdlpSearchResponseDto

    @GET("v1/innertube/stream/{video_id}")
    suspend fun resolveInnerTubeMetadata(
        @Path("video_id") videoId: String,
        @Query("metadata_only") metadataOnly: Boolean = true,
        @Query("kind") kind: String = "music",
        @Query("quality") quality: String = "high",
        @Query("accept_codecs") acceptCodecs: String? = null,
        @Header("Authorization") authorization: String? = null,
        @Header("X-Request-Id") requestId: String = "android",
    ): YtdlpResolvedStreamDto

    @HEAD("v1/innertube/stream/{video_id}")
    suspend fun probeInnerTubeStream(
        @Path("video_id") videoId: String,
        @Query("kind") kind: String = "music",
        @Query("quality") quality: String = "high",
        @Query("accept_codecs") acceptCodecs: String? = null,
        @Header("Range") rangeHeader: String? = null,
        @Header("Authorization") authorization: String? = null,
        @Header("X-Request-Id") requestId: String = "android",
    ): retrofit2.Response<Unit>
}
