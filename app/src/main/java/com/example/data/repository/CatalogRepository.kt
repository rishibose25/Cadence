package com.example.data.repository

import com.example.R
import com.example.data.contract.AlbumDetailResponseDto
import com.example.data.contract.ArtistDetailResponseDto
import com.example.data.contract.CatalogSearchRequestDto
import com.example.data.contract.HealthResponseDto
import com.example.data.contract.PlaybackRefreshRequestDto
import com.example.data.contract.PlaybackResolutionDto
import com.example.data.contract.PlaybackResolutionRequestDto
import com.example.data.contract.PlaylistSummaryDto
import com.example.data.contract.PodcastEpisodeDto
import com.example.data.contract.PodcastShowDetailDto
import com.example.data.contract.PodcastShowSummaryDto
import com.example.data.contract.ResultType
import com.example.data.contract.SearchResponseDto
import com.example.data.contract.SourceType
import com.example.data.contract.StreamQuality
import com.example.data.contract.StreamResolutionDto
import com.example.data.contract.TrackDto
import com.example.data.contract.YtdlpEpisodeItemDto
import com.example.data.contract.YtdlpEpisodeListResponseDto
import com.example.data.contract.YtdlpResolvedStreamDto
import com.example.data.contract.YtdlpSearchResponseDto
import com.example.data.fake.FakeCatalogRepository
import com.example.data.remote.BackendClientFactory
import com.example.data.remote.CadenceApiService
import com.example.data.remote.DirectInnerTubeClient
import com.example.data.remote.DirectInnerTubePlayerResult
import com.example.data.remote.DirectPodcastClient
import com.example.data.remote.PodcastRssFeedClient
import com.example.playback.AuthorizedPlaybackUriRegistry
import com.example.playback.AuthorizedStreamDescriptor
import com.example.ui.model.ClipResolutionInfo
import com.example.ui.model.FeaturedSectionKind
import com.example.ui.model.SearchCategory
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiArtist
import com.example.ui.model.UiFeaturedSection
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import com.example.ui.model.UiTrack
import com.example.ui.model.toUiTrack
import kotlinx.coroutines.CancellationException

private inline fun <T> suspendRunCatching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (ce: CancellationException) {
    throw ce
} catch (t: Throwable) {
    Result.failure(t)
}

sealed interface CatalogSyncStatus {
    data object Idle : CatalogSyncStatus
    data object Loading : CatalogSyncStatus
    data class LiveBackend(val version: String) : CatalogSyncStatus
    data class OfflineFallback(val reason: String) : CatalogSyncStatus
}

data class SearchExecutionResult(
    val tracks: List<UiTrack> = emptyList(),
    val albums: List<UiAlbum> = emptyList(),
    val artists: List<UiArtist> = emptyList(),
    val playlists: List<UiPlaylist> = emptyList(),
    val status: CatalogSyncStatus,
)

data class PodcastSearchExecutionResult(
    val shows: List<UiPodcastShow> = emptyList(),
    val episodes: List<UiPodcastEpisode> = emptyList(),
    val status: CatalogSyncStatus,
)

data class ArtistDetailHydration(
    val artist: UiArtist,
    val relatedArtists: List<UiArtist>,
)

/**
 * Coordinates live HTTPS FastAPI catalog metadata queries (backed by YouTube Data API v3 on the
 * Python backend) and deterministic local sample fallback when the backend is offline or
 * unconfigured. Publisher-provided RSS podcast feeds remain strictly isolated to the opt-in
 * Podcasts section.
 */
class CatalogRepository(
    private val podcastRssClient: PodcastRssFeedClient? = PodcastRssFeedClient(),
    private val directInnerTubeClient: DirectInnerTubeClient? = DirectInnerTubeClient(),
    private val directPodcastClient: DirectPodcastClient? = DirectPodcastClient(),
    private val preferDirectInnerTubeProvider: () -> Boolean = {
        com.example.playback.PlaybackPreferencesStore.state.value.preferDirectInnerTube
    },
    private val serviceProvider: (String) -> CadenceApiService = { url ->
        BackendClientFactory.createApiService(baseUrl = url)
    },
) {
    suspend fun checkHealth(baseUrl: String): Result<HealthResponseDto> = runCatching {
        serviceProvider(baseUrl).getHealth()
    }

    suspend fun fetchQuickPicks(
        baseUrl: String,
        acceptCodecs: String? = null,
    ): Pair<List<UiTrack>, CatalogSyncStatus> {
        val direct = directInnerTubeClient
        val directFirst = direct != null && preferDirectInnerTubeProvider()

        suspend fun tryDirect(): Pair<List<UiTrack>, CatalogSyncStatus>? {
            if (direct == null) return null
            val res = direct.quickPickTracks(limit = 16)
            val tracks = res.getOrNull().orEmpty()
            return if (tracks.isNotEmpty()) {
                tracks to CatalogSyncStatus.LiveBackend(DirectInnerTubeClient.RESOLVER_VERSION)
            } else {
                null
            }
        }

        suspend fun tryBackend(): Pair<List<UiTrack>, CatalogSyncStatus>? = suspendRunCatching {
            val response = serviceProvider(baseUrl).getQuickPicks(limit = 16, acceptCodecs = acceptCodecs)
            val uiTracks = response.items
                .filter { it.isAudioOnly }
                .map { it.toCatalogUiTrack() }
            if (uiTracks.isNotEmpty()) {
                uiTracks to CatalogSyncStatus.LiveBackend(response.schemaVersion)
            } else {
                null
            }
        }.getOrNull()

        val resolved = if (directFirst) {
            tryDirect() ?: tryBackend()
        } else {
            tryBackend() ?: tryDirect()
        }
        if (resolved != null) return resolved

        return FakeCatalogRepository.tracks to CatalogSyncStatus.OfflineFallback(
            "Live catalog unreachable; showing local sample tracks.",
        )
    }

    suspend fun fetchHomeDiscovery(
        moodParams: String? = null,
        includeVideos: Boolean = false,
    ): Pair<com.example.data.remote.HomeDiscoveryPayload?, CatalogSyncStatus> {
        val direct = directInnerTubeClient
            ?: return null to CatalogSyncStatus.OfflineFallback("Direct InnerTube unavailable.")
        val res = direct.homeDiscovery(moodParams = moodParams, includeVideos = includeVideos)
        val payload = res.getOrNull()
        return if (payload != null && (payload.quickPicks.isNotEmpty() || payload.sections.isNotEmpty())) {
            payload to CatalogSyncStatus.LiveBackend(DirectInnerTubeClient.RESOLVER_VERSION)
        } else {
            null to CatalogSyncStatus.OfflineFallback(
                res.exceptionOrNull()?.message ?: "Live catalog unreachable.",
            )
        }
    }

    suspend fun fetchUploads(limit: Int = 50): com.example.data.remote.UploadsBrowseResult {
        val direct = directInnerTubeClient
            ?: return com.example.data.remote.UploadsBrowseResult.Unavailable("Direct InnerTube unavailable.")
        return direct.fetchUploads(limit = limit)
    }

    suspend fun fetchFeaturedSections(
        baseUrl: String,
        acceptCodecs: String? = null,
        moodParams: String? = null,
        includeVideos: Boolean = false,
    ): Pair<List<UiFeaturedSection>, CatalogSyncStatus> {
        val direct = directInnerTubeClient
        val directFirst = direct != null && preferDirectInnerTubeProvider()

        suspend fun tryDirect(): Pair<List<UiFeaturedSection>, CatalogSyncStatus>? {
            if (direct == null) return null
            val sections = direct.featuredSections(
                limitPerSection = 12,
                moodParams = moodParams,
                includeVideos = includeVideos,
            ).getOrNull().orEmpty()
            return if (sections.isNotEmpty()) {
                sections to CatalogSyncStatus.LiveBackend(DirectInnerTubeClient.RESOLVER_VERSION)
            } else {
                null
            }
        }

        suspend fun tryBackend(): Pair<List<UiFeaturedSection>, CatalogSyncStatus>? = suspendRunCatching {
            val response = serviceProvider(baseUrl).getFeaturedCatalog(
                limitPerSection = 12,
                acceptCodecs = acceptCodecs,
            )
            val mapped = response.sections.mapNotNull { sectionDto ->
                val audioItems = sectionDto.items.filter { it.isAudioOnly }
                if (audioItems.isEmpty()) return@mapNotNull null
                val kind = when (sectionDto.kind.lowercase()) {
                    "albums" -> FeaturedSectionKind.ALBUMS
                    "tracks" -> FeaturedSectionKind.TRACKS
                    else -> FeaturedSectionKind.PLAYLISTS
                }
                when (kind) {
                    FeaturedSectionKind.ALBUMS -> UiFeaturedSection(
                        id = sectionDto.id,
                        title = sectionDto.title,
                        kind = kind,
                        albums = audioItems.map { it.toUiAlbum() },
                    )
                    FeaturedSectionKind.PLAYLISTS -> UiFeaturedSection(
                        id = sectionDto.id,
                        title = sectionDto.title,
                        kind = kind,
                        playlists = audioItems.map { it.toUiPlaylist() },
                    )
                    FeaturedSectionKind.TRACKS -> UiFeaturedSection(
                        id = sectionDto.id,
                        title = sectionDto.title,
                        kind = kind,
                        tracks = audioItems.map { it.toCatalogUiTrack() },
                    )
                }
            }
            if (mapped.isNotEmpty()) {
                mapped to CatalogSyncStatus.LiveBackend(response.schemaVersion)
            } else {
                null
            }
        }.getOrNull()

        val resolved = if (directFirst) {
            tryDirect() ?: tryBackend()
        } else {
            tryBackend() ?: tryDirect()
        }
        if (resolved != null) return resolved

        return sampleFeaturedSections() to CatalogSyncStatus.OfflineFallback(
            "Live catalog unreachable; showing local highlights.",
        )
    }

    private fun sampleFeaturedSections(): List<UiFeaturedSection> = listOf(
        UiFeaturedSection(
            id = "featured_sample_playlists",
            title = "Featured playlists",
            kind = FeaturedSectionKind.PLAYLISTS,
            playlists = FakeCatalogRepository.playlists,
        ),
        UiFeaturedSection(
            id = "featured_sample_albums",
            title = "Featured releases",
            kind = FeaturedSectionKind.ALBUMS,
            albums = FakeCatalogRepository.albums,
        ),
        UiFeaturedSection(
            id = "featured_sample_picks",
            title = "Essential rotation",
            kind = FeaturedSectionKind.TRACKS,
            tracks = FakeCatalogRepository.tracks.take(4),
        ),
    )

    suspend fun search(
        baseUrl: String,
        query: String,
        category: SearchCategory,
        includeMusicVideos: Boolean,
        acceptCodecs: String? = null,
    ): SearchExecutionResult {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return SearchExecutionResult(
                tracks = FakeCatalogRepository.tracks,
                albums = FakeCatalogRepository.albums,
                artists = FakeCatalogRepository.artists,
                playlists = FakeCatalogRepository.playlists,
                status = CatalogSyncStatus.Idle,
            )
        }

        val apiCategory = when (category) {
            SearchCategory.SONGS -> "songs"
            SearchCategory.ALBUMS -> "albums"
            SearchCategory.ARTISTS -> "artists"
            SearchCategory.PLAYLISTS -> "playlists"
            SearchCategory.YTDLP -> "songs"
        }

        val direct = directInnerTubeClient
        val directFirst = direct != null && preferDirectInnerTubeProvider()

        suspend fun tryDirect(): Result<SearchExecutionResult>? =
            direct?.searchCatalog(
                query = trimmed,
                category = category,
                includeMusicVideos = includeMusicVideos,
            )

        suspend fun tryBackend(): Result<SearchExecutionResult> = suspendRunCatching {
            val response = serviceProvider(baseUrl).searchCatalog(
                query = trimmed,
                category = apiCategory,
                includeMusicVideos = includeMusicVideos,
                acceptCodecs = acceptCodecs,
            )
            val dtos = response.items.filter { it.isAudioOnly }
            when (category) {
                SearchCategory.SONGS,
                SearchCategory.YTDLP -> SearchExecutionResult(
                    tracks = dtos.map { it.toCatalogUiTrack() },
                    status = CatalogSyncStatus.LiveBackend(response.schemaVersion),
                )

                SearchCategory.ALBUMS -> SearchExecutionResult(
                    albums = dtos.map { it.toUiAlbum() },
                    status = CatalogSyncStatus.LiveBackend(response.schemaVersion),
                )

                SearchCategory.ARTISTS -> SearchExecutionResult(
                    artists = dtos.map { it.toUiArtist() },
                    status = CatalogSyncStatus.LiveBackend(response.schemaVersion),
                )

                SearchCategory.PLAYLISTS -> SearchExecutionResult(
                    playlists = dtos.map { it.toUiPlaylist() },
                    status = CatalogSyncStatus.LiveBackend(response.schemaVersion),
                )
            }
        }

        val firstAttempt = if (directFirst) tryDirect() else tryBackend()
        if (firstAttempt != null && firstAttempt.isSuccess) {
            return firstAttempt.getOrThrow()
        }
        val secondAttempt = if (directFirst) tryBackend() else tryDirect()
        if (secondAttempt != null && secondAttempt.isSuccess) {
            return secondAttempt.getOrThrow()
        }

        return localSampleSearch(
            query = trimmed,
            reason = secondAttempt?.exceptionOrNull()?.message
                ?: firstAttempt?.exceptionOrNull()?.message
                ?: "Live catalog unreachable",
        )
    }

    suspend fun fetchSearchSuggestions(query: String, limit: Int = 8): Result<List<String>> {
        val direct = directInnerTubeClient ?: return Result.success(emptyList())
        return direct.searchSuggestions(query = query, limit = limit)
    }

    suspend fun searchCatalogCandidates(
        baseUrl: String,
        query: String,
        includeMusicVideos: Boolean,
        acceptCodecs: String? = null,
    ): Result<List<TrackDto>> = runCatching {
        serviceProvider(baseUrl)
            .searchCatalog(
                query = query.trim(),
                category = "songs",
                includeMusicVideos = includeMusicVideos,
                acceptCodecs = acceptCodecs,
            )
            .items
            .filter { it.isAudioOnly }
    }

    suspend fun fetchPlaylist(
        baseUrl: String,
        playlistId: String,
    ): Result<PlaylistSummaryDto> = runCatching {
        serviceProvider(baseUrl).getPlaylist(playlistId)
    }

    suspend fun fetchTrackMetadata(
        baseUrl: String,
        trackId: String,
    ): Result<TrackDto> = runCatching {
        serviceProvider(baseUrl).getTrackMetadata(trackId)
    }

    suspend fun fetchAlbumDetail(
        baseUrl: String,
        albumId: String,
    ): Result<UiAlbum> {
        val direct = directInnerTubeClient
        val directFirst = direct != null && preferDirectInnerTubeProvider()

        suspend fun tryDirect(): Result<UiAlbum>? =
            direct?.albumDetail(albumId)

        suspend fun tryBackend(): Result<UiAlbum> = suspendRunCatching {
            val dto: AlbumDetailResponseDto = serviceProvider(baseUrl).getAlbumDetail(albumId)
            val primaryArtist = dto.artists.firstOrNull()
            val mappedTracks = dto.tracks.filter { it.isAudioOnly }.mapIndexed { index, trackDto ->
                trackDto.toCatalogUiTrack().copy(
                    albumId = dto.id,
                    albumTitle = dto.title,
                    artworkUrl = trackDto.artworkUrl ?: dto.artworkUrl,
                    trackNumber = index + 1,
                    year = dto.year ?: trackDto.album?.year ?: 2024,
                )
            }
            UiAlbum(
                id = dto.id,
                title = dto.title,
                artistId = primaryArtist?.id ?: mappedTracks.firstOrNull()?.artistId ?: "artist_unknown",
                artistName = dto.artists.joinToString(", ") { it.name }.ifBlank { "Various Artists" },
                year = dto.year ?: 2024,
                artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
                artworkUrl = dto.artworkUrl,
                description = dto.description,
                tracks = mappedTracks,
                otherVersionTitles = dto.otherVersions.map { it.title },
            )
        }

        val first = if (directFirst) tryDirect() else tryBackend()
        if (first != null && first.isSuccess) return first
        val second = if (directFirst) tryBackend() else tryDirect()
        return second ?: first ?: Result.failure(IllegalStateException("Album detail unavailable"))
    }

    suspend fun fetchArtistDetail(
        baseUrl: String,
        artistId: String,
    ): Result<ArtistDetailHydration> {
        val direct = directInnerTubeClient
        val directFirst = direct != null && preferDirectInnerTubeProvider()

        suspend fun tryDirect(): Result<ArtistDetailHydration>? =
            direct?.artistDetail(artistId)

        suspend fun tryBackend(): Result<ArtistDetailHydration> = suspendRunCatching {
            val dto: ArtistDetailResponseDto = serviceProvider(baseUrl).getArtistDetail(artistId)
            val topTracks = dto.topTracks.filter { it.isAudioOnly }.map { it.toCatalogUiTrack() }
            val albums = dto.albums.mapIndexed { idx, ref ->
                UiAlbum(
                    id = ref.id ?: "${dto.id}_album_$idx",
                    title = ref.title,
                    artistId = dto.id,
                    artistName = dto.name,
                    year = ref.year ?: 2024,
                    artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
                    artworkUrl = ref.artworkUrl ?: dto.artworkUrl,
                    tracks = emptyList(),
                )
            }
            val related = dto.relatedArtists.mapIndexed { idx, rel ->
                UiArtist(
                    id = rel.id ?: "rel_${dto.id}_$idx",
                    name = rel.name,
                    monthlyListenersLabel = "Related artist",
                    artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                    artworkUrl = null,
                    topTracks = emptyList(),
                    albums = emptyList(),
                    relatedArtistIds = emptyList(),
                )
            }
            val artist = UiArtist(
                id = dto.id,
                name = dto.name,
                monthlyListenersLabel = dto.subscribersLabel ?: "Catalog Artist",
                artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                artworkUrl = dto.artworkUrl,
                description = dto.description,
                topTracks = topTracks,
                albums = albums,
                relatedArtistIds = related.map { it.id },
            )
            ArtistDetailHydration(artist = artist, relatedArtists = related)
        }

        val first = if (directFirst) tryDirect() else tryBackend()
        if (first != null && first.isSuccess) return first
        val second = if (directFirst) tryBackend() else tryDirect()
        return second ?: first ?: Result.failure(IllegalStateException("Artist detail unavailable"))
    }

    suspend fun fetchPlaylistDetail(
        baseUrl: String,
        playlistId: String,
    ): Result<UiPlaylist> {
        val direct = directInnerTubeClient
        val directFirst = direct != null && preferDirectInnerTubeProvider()

        suspend fun tryDirect(): Result<UiPlaylist>? =
            direct?.playlistDetail(playlistId)

        suspend fun tryBackend(): Result<UiPlaylist> = suspendRunCatching {
            val dto = serviceProvider(baseUrl).getPlaylist(playlistId)
            UiPlaylist(
                id = dto.id,
                title = dto.title,
                subtitle = dto.description ?: "Playlist",
                artworkRes = R.drawable.img_album_abyssal_bloom_1795789384016,
                artworkUrl = dto.artworkUrl,
                tracks = dto.tracks.filter { it.isAudioOnly }.map { it.toCatalogUiTrack() },
            )
        }

        val first = if (directFirst) tryDirect() else tryBackend()
        if (first != null && first.isSuccess) return first
        val second = if (directFirst) tryBackend() else tryDirect()
        return second ?: first ?: Result.failure(IllegalStateException("Playlist detail unavailable"))
    }

    suspend fun fetchRadioQueue(
        baseUrl: String,
        trackId: String,
        limit: Int = 25,
        @Suppress("UNUSED_PARAMETER") seedArtistName: String? = null,
    ): Result<List<UiTrack>> {
        val isYt = trackId.startsWith("yt:") || trackId.startsWith("ytm:")
        val direct = directInnerTubeClient
        val directFirst = isYt && direct != null && preferDirectInnerTubeProvider()

        suspend fun tryDirect(): Result<List<UiTrack>>? =
            if (isYt) direct?.radioTracks(trackId, limit = limit) else null

        suspend fun tryBackend(): Result<List<UiTrack>> = suspendRunCatching {
            serviceProvider(baseUrl)
                .getRadioQueue(trackId = trackId, limit = limit)
                .items
                .filter { it.isAudioOnly }
                .map { it.toCatalogUiTrack() }
        }

        val first = if (directFirst) tryDirect() else tryBackend()
        if (first != null && first.isSuccess && first.getOrNull()?.isNotEmpty() == true) return first
        val second = if (directFirst) tryBackend() else tryDirect()
        if (second != null && second.isSuccess) return second
        return first ?: second ?: Result.failure(IllegalStateException("Radio queue unavailable"))
    }

    suspend fun searchPodcasts(
        baseUrl: String,
        query: String,
    ): PodcastSearchExecutionResult {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return PodcastSearchExecutionResult(
                shows = FakeCatalogRepository.podcastShows,
                episodes = FakeCatalogRepository.podcastEpisodes,
                status = CatalogSyncStatus.Idle,
            )
        }

        val directFirst = preferDirectInnerTubeProvider()

        suspend fun tryDirectFeedUrl(): PodcastSearchExecutionResult? {
            if (!trimmed.startsWith("https://", ignoreCase = true)) return null
            val rssClient = podcastRssClient ?: return null
            val feedRes = suspendRunCatching {
                rssClient.fetchRssPodcastFeed(feedUrl = trimmed, limit = 30)
            }
            val pair = feedRes.getOrNull() ?: return null
            return PodcastSearchExecutionResult(
                shows = listOf(pair.first),
                episodes = pair.second,
                status = CatalogSyncStatus.LiveBackend("podcast-direct/rss"),
            )
        }

        suspend fun tryDirectDirectory(): PodcastSearchExecutionResult? {
            val directoryResult = directPodcastClient?.search(trimmed)
            val pair = directoryResult?.getOrNull()
            if (pair != null && (pair.first.isNotEmpty() || pair.second.isNotEmpty())) {
                return PodcastSearchExecutionResult(
                    shows = pair.first,
                    episodes = pair.second,
                    status = CatalogSyncStatus.LiveBackend("podcast-direct/itunes"),
                )
            }
            // Fallback to InnerTube podcast/episode search if iTunes returned nothing
            val ytResult = directInnerTubeClient?.searchItems(query = trimmed, kind = "podcast", limit = 15)
                ?.getOrNull()
            val ytEpisodes = ytResult?.items.orEmpty().mapNotNull { dto ->
                val videoId = dto.videoId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                UiPodcastEpisode(
                    id = "yt:$videoId",
                    showId = "yt:podcast:${dto.channelOrAuthor ?: "youtube"}",
                    showTitle = dto.channelOrAuthor ?: "YouTube Podcast",
                    title = dto.title,
                    publishedLabel = null,
                    durationSeconds = dto.durationSeconds ?: 0,
                    artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                    artworkUrl = dto.thumbnailUrl,
                )
            }
            if (ytEpisodes.isNotEmpty()) {
                return PodcastSearchExecutionResult(
                    shows = emptyList(),
                    episodes = ytEpisodes,
                    status = CatalogSyncStatus.LiveBackend(DirectInnerTubeClient.RESOLVER_VERSION),
                )
            }
            return if (directoryResult?.isSuccess == true) {
                PodcastSearchExecutionResult(
                    shows = emptyList(),
                    episodes = emptyList(),
                    status = CatalogSyncStatus.LiveBackend("podcast-direct/itunes"),
                )
            } else {
                null
            }
        }

        suspend fun tryBackend(): Result<PodcastSearchExecutionResult> = suspendRunCatching {
            val response = serviceProvider(baseUrl).searchPodcasts(query = trimmed, limit = 20)
            PodcastSearchExecutionResult(
                shows = response.shows.map { it.toUiPodcastShow() },
                episodes = response.episodes.filter { it.isAudioOnly }.map { it.toUiPodcastEpisode() },
                status = CatalogSyncStatus.LiveBackend(response.schemaVersion),
            )
        }

        tryDirectFeedUrl()?.let { return it }

        val backendResult = if (directFirst) {
            tryDirectDirectory()?.let { return it }
            tryBackend()
        } else {
            val backend = tryBackend()
            if (backend.isSuccess) return backend.getOrThrow()
            tryDirectDirectory()?.let { return it }
            backend
        }

        if (backendResult.isSuccess) {
            return backendResult.getOrThrow()
        }

        val matchedShows = FakeCatalogRepository.podcastShows.filter {
            it.title.contains(trimmed, ignoreCase = true) ||
                it.host.contains(trimmed, ignoreCase = true)
        }
        val matchedEpisodes = FakeCatalogRepository.podcastEpisodes.filter {
            it.title.contains(trimmed, ignoreCase = true) ||
                it.showTitle.contains(trimmed, ignoreCase = true)
        }
        return PodcastSearchExecutionResult(
            shows = matchedShows,
            episodes = matchedEpisodes,
            status = CatalogSyncStatus.OfflineFallback(
                backendResult.exceptionOrNull()?.message ?: "Podcast search unreachable",
            ),
        )
    }

    suspend fun fetchPodcastShow(
        baseUrl: String,
        showId: String,
    ): Result<Pair<UiPodcastShow, List<UiPodcastEpisode>>> {
        if (showId.startsWith("yt:playlist:")) {
            return fetchYtdlpPodcastEpisodes(
                baseUrl = baseUrl,
                playlistId = showId.removePrefix("yt:playlist:"),
            )
        }
        return suspendRunCatching {
            val dto: PodcastShowDetailDto = serviceProvider(baseUrl).getPodcastShow(showId = showId, limit = 30)
            dto.toUiPodcastShowWithEpisodes()
        }
    }

    suspend fun fetchPodcastFeed(
        baseUrl: String,
        feedUrl: String,
        limit: Int = 30,
    ): Result<Pair<UiPodcastShow, List<UiPodcastEpisode>>> = suspendRunCatching {
        val cleanedUrl = feedUrl.trim()
        val directClient = podcastRssClient
        val directFirst = directClient != null && preferDirectInnerTubeProvider()

        if (directFirst) {
            val directAttempt = suspendRunCatching {
                directClient!!.fetchRssPodcastFeed(feedUrl = cleanedUrl, limit = limit)
            }
            if (directAttempt.isSuccess) {
                return@suspendRunCatching directAttempt.getOrThrow()
            }
        }

        val backendAttempt = suspendRunCatching {
            val dto: PodcastShowDetailDto = serviceProvider(baseUrl).getRssPodcastFeed(feedUrl = cleanedUrl)
            dto.toUiPodcastShowWithEpisodes()
        }
        if (backendAttempt.isSuccess) {
            return@suspendRunCatching backendAttempt.getOrThrow()
        }

        if (!directFirst && directClient != null) {
            return@suspendRunCatching directClient.fetchRssPodcastFeed(feedUrl = cleanedUrl, limit = limit)
        }
        throw backendAttempt.exceptionOrNull() ?: IllegalStateException("Unable to load RSS feed.")
    }

    private fun PodcastShowDetailDto.toUiPodcastShowWithEpisodes(): Pair<UiPodcastShow, List<UiPodcastEpisode>> {
        val episodes = this.episodes.filter { it.isAudioOnly }.map { it.toUiPodcastEpisode() }
        val show = UiPodcastShow(
            id = id,
            title = title,
            host = host ?: "Podcast",
            artworkRes = R.drawable.img_album_velvet_static_1795789382118,
            artworkUrl = artworkUrl,
            description = description,
            episodeCount = episodes.size,
            latestEpisodeTitle = episodes.firstOrNull()?.title.orEmpty(),
        )
        return show to episodes
    }

    suspend fun resolvePlayback(
        baseUrl: String,
        request: PlaybackResolutionRequestDto,
        authorizationHeader: String? = null,
    ): PlaybackResolutionDto = serviceProvider(baseUrl).resolvePlayback(
        request = request,
        authorization = authorizationHeader,
    )

    suspend fun refreshPlayback(
        baseUrl: String,
        request: PlaybackRefreshRequestDto,
        authorizationHeader: String? = null,
    ): PlaybackResolutionDto = serviceProvider(baseUrl).refreshPlayback(
        request = request,
        authorization = authorizationHeader,
    )

    suspend fun searchCatalogV1(
        baseUrl: String,
        request: CatalogSearchRequestDto,
    ): SearchResponseDto = serviceProvider(baseUrl).searchCatalogV1(request = request)

    suspend fun resolveStream(
        baseUrl: String,
        trackId: String,
        quality: StreamQuality,
        acceptCodecs: String? = null,
        allowTranscode: Boolean = false,
        preferredCodec: String? = null,
    ): StreamResolutionDto = serviceProvider(baseUrl).resolveStream(
        trackId = trackId,
        quality = quality.name.lowercase(),
        acceptCodecs = acceptCodecs,
        allowTranscode = allowTranscode,
        preferredCodec = preferredCodec,
    )

    suspend fun resolveYtdlpMetadata(
        baseUrl: String,
        videoId: String,
        kind: String,
        quality: String,
        acceptCodecs: String? = null,
        authorizationHeader: String? = null,
    ): YtdlpResolvedStreamDto = serviceProvider(baseUrl).resolveYtdlpMetadata(
        videoId = videoId,
        metadataOnly = true,
        kind = kind,
        quality = quality,
        acceptCodecs = acceptCodecs,
        authorization = authorizationHeader?.trim()?.takeIf { it.isNotEmpty() },
        requestId = java.util.UUID.randomUUID().toString(),
    )

    suspend fun fetchYtdlpPodcastEpisodes(
        baseUrl: String,
        playlistId: String,
        limit: Int = 50,
        authorizationHeader: String? = null,
    ): Result<Pair<UiPodcastShow, List<UiPodcastEpisode>>> {
        val direct = directInnerTubeClient
        val directFirst = direct != null && preferDirectInnerTubeProvider()

        suspend fun tryDirectPlaylist(): Result<Pair<UiPodcastShow, List<UiPodcastEpisode>>>? {
            if (direct == null) return null
            return direct.playlistDetail(playlistId).map { playlist ->
                val cleanShowId = if (playlist.id.startsWith("yt:playlist:")) {
                    playlist.id
                } else {
                    "yt:playlist:${playlistId.removePrefix("yt:playlist:").removePrefix("VL").trim()}"
                }
                val episodes = playlist.tracks.take(limit).map { track ->
                    UiPodcastEpisode(
                        id = track.id,
                        showId = cleanShowId,
                        showTitle = playlist.title,
                        title = track.title,
                        description = null,
                        publishedLabel = null,
                        durationSeconds = track.durationSeconds,
                        artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                        artworkUrl = track.artworkUrl ?: playlist.artworkUrl,
                        resumePositionMs = 0L,
                        isPlayed = false,
                        enclosureUrl = null,
                    )
                }
                val show = UiPodcastShow(
                    id = cleanShowId,
                    title = playlist.title,
                    host = playlist.subtitle.ifBlank { "YouTube" },
                    artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                    artworkUrl = playlist.artworkUrl,
                    description = playlist.subtitle,
                    episodeCount = episodes.size,
                    latestEpisodeTitle = episodes.firstOrNull()?.title.orEmpty(),
                )
                show to episodes
            }
        }

        suspend fun tryBackendPlaylist(): Result<Pair<UiPodcastShow, List<UiPodcastEpisode>>> = suspendRunCatching {
            val dto: YtdlpEpisodeListResponseDto = serviceProvider(baseUrl).getYtdlpPodcastEpisodes(
                playlistId = playlistId,
                limit = limit,
                authorization = authorizationHeader?.trim()?.takeIf { it.isNotEmpty() },
                requestId = java.util.UUID.randomUUID().toString(),
            )
            dto.toUiPodcastShowWithEpisodes()
        }

        val first = if (directFirst) tryDirectPlaylist() else tryBackendPlaylist()
        if (first != null && first.isSuccess) return first
        val second = if (directFirst) tryBackendPlaylist() else tryDirectPlaylist()
        if (second != null && second.isSuccess) return second
        return first ?: second ?: Result.failure(IllegalStateException("Unable to load podcast playlist episodes."))
    }

    suspend fun searchYtdlp(
        baseUrl: String,
        query: String,
        kind: String = "all",
        limit: Int = 20,
        sort: String = "relevance",
        acceptCodecs: String? = null,
        authorizationHeader: String? = null,
    ): Result<YtdlpSearchResponseDto> = suspendRunCatching {
        serviceProvider(baseUrl).searchYtdlp(
            query = query,
            kind = kind,
            limit = limit,
            sort = sort,
            acceptCodecs = acceptCodecs,
            authorization = authorizationHeader?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    suspend fun searchInnerTube(
        baseUrl: String,
        query: String,
        kind: String = "all",
        limit: Int = 20,
        sort: String = "relevance",
        authorizationHeader: String? = null,
    ): Result<YtdlpSearchResponseDto> {
        val direct = directInnerTubeClient
        val directFirst = direct != null && preferDirectInnerTubeProvider()

        suspend fun tryDirect(): Result<YtdlpSearchResponseDto>? =
            direct?.searchItems(query = query, kind = kind, limit = limit)

        suspend fun tryBackend(): Result<YtdlpSearchResponseDto> = suspendRunCatching {
            serviceProvider(baseUrl).searchInnerTube(
                query = query,
                kind = kind,
                limit = limit,
                sort = sort,
                authorization = authorizationHeader?.trim()?.takeIf { it.isNotEmpty() },
                requestId = java.util.UUID.randomUUID().toString(),
            )
        }

        val first = if (directFirst) tryDirect() else tryBackend()
        if (first != null && first.isSuccess) return first
        val second = if (directFirst) tryBackend() else tryDirect()
        if (second != null && second.isSuccess) return second
        return first ?: second ?: Result.failure(IllegalStateException("InnerTube search unavailable"))
    }

    suspend fun fetchInnerTubeQuickPicks(
        baseUrl: String,
        limit: Int = 16,
        authorizationHeader: String? = null,
    ): Result<YtdlpSearchResponseDto> {
        val direct = directInnerTubeClient
        val directFirst = direct != null && preferDirectInnerTubeProvider()

        suspend fun tryDirect(): Result<YtdlpSearchResponseDto>? =
            direct?.quickPicks(limit = limit)

        suspend fun tryBackend(): Result<YtdlpSearchResponseDto> = suspendRunCatching {
            serviceProvider(baseUrl).getInnerTubeQuickPicks(
                limit = limit,
                authorization = authorizationHeader?.trim()?.takeIf { it.isNotEmpty() },
                requestId = java.util.UUID.randomUUID().toString(),
            )
        }

        val first = if (directFirst) tryDirect() else tryBackend()
        if (first != null && first.isSuccess) return first
        val second = if (directFirst) tryBackend() else tryDirect()
        return second ?: first ?: Result.failure(IllegalStateException("Quick picks unavailable"))
    }

    suspend fun fetchInnerTubeRadioQueue(
        baseUrl: String,
        videoId: String,
        limit: Int = 25,
        authorizationHeader: String? = null,
    ): Result<YtdlpSearchResponseDto> {
        val direct = directInnerTubeClient
        val directFirst = direct != null && preferDirectInnerTubeProvider()

        suspend fun tryDirect(): Result<YtdlpSearchResponseDto>? =
            direct?.radioQueue(videoId = videoId, limit = limit)

        suspend fun tryBackend(): Result<YtdlpSearchResponseDto> = suspendRunCatching {
            serviceProvider(baseUrl).getInnerTubeRadioQueue(
                videoId = videoId,
                limit = limit,
                authorization = authorizationHeader?.trim()?.takeIf { it.isNotEmpty() },
                requestId = java.util.UUID.randomUUID().toString(),
            )
        }

        val first = if (directFirst) tryDirect() else tryBackend()
        if (first != null && first.isSuccess) return first
        val second = if (directFirst) tryBackend() else tryDirect()
        return second ?: first ?: Result.failure(IllegalStateException("Radio queue unavailable"))
    }

    suspend fun resolveInnerTubeMetadata(
        baseUrl: String,
        videoId: String,
        kind: String,
        quality: String,
        acceptCodecs: String? = null,
        authorizationHeader: String? = null,
    ): YtdlpResolvedStreamDto = serviceProvider(baseUrl).resolveInnerTubeMetadata(
        videoId = videoId,
        metadataOnly = true,
        kind = kind,
        quality = quality,
        acceptCodecs = acceptCodecs,
        authorization = authorizationHeader?.trim()?.takeIf { it.isNotEmpty() },
        requestId = java.util.UUID.randomUUID().toString(),
    )

    suspend fun resolveDirectInnerTubeStream(
        videoId: String,
        quality: String,
        acceptCodecs: String? = null,
    ): DirectInnerTubePlayerResult? =
        directInnerTubeClient?.resolveDirectAudioStream(
            videoId = videoId,
            quality = quality,
            acceptCodecs = acceptCodecs,
        )

    private fun YtdlpEpisodeListResponseDto.toUiPodcastShowWithEpisodes(): Pair<UiPodcastShow, List<UiPodcastEpisode>> {
        val rawEpisodes = this.episodes
        val episodes = rawEpisodes.map { ep ->
            UiPodcastEpisode(
                id = "yt:${ep.videoId}",
                showId = "yt:playlist:$playlistId",
                showTitle = title ?: "YouTube Playlist",
                title = ep.title,
                description = null,
                publishedLabel = ep.publishedAt?.let { formatPublished(it) },
                durationSeconds = ep.durationSeconds ?: 0,
                artworkRes = com.example.R.drawable.img_album_velvet_static_1795789382118,
                artworkUrl = null,
                resumePositionMs = 0L,
                isPlayed = false,
                enclosureUrl = null, // Will be resolved via yt-dlp stream endpoint
            )
        }
        val show = UiPodcastShow(
            id = "yt:playlist:$playlistId",
            title = title ?: "YouTube Playlist",
            host = rawEpisodes.firstOrNull()?.channelOrAuthor ?: "YouTube",
            artworkRes = com.example.R.drawable.img_album_velvet_static_1795789382118,
            artworkUrl = null,
            description = "YouTube playlist imported via yt-dlp",
            episodeCount = episodes.size,
            latestEpisodeTitle = episodes.firstOrNull()?.title.orEmpty(),
        )
        return show to episodes
    }

    private fun formatPublished(iso: String): String? {
        return try {
            val instant = java.time.Instant.parse(iso)
            val now = java.time.Instant.now()
            val diff = java.time.Duration.between(instant, now)
            when {
                diff.toDays() >= 365 -> "${diff.toDays() / 365}y ago"
                diff.toDays() >= 30 -> "${diff.toDays() / 30}mo ago"
                diff.toDays() > 0 -> "${diff.toDays()}d ago"
                diff.toHours() > 0 -> "${diff.toHours()}h ago"
                diff.toMinutes() > 0 -> "${diff.toMinutes()}m ago"
                else -> "Just now"
            }
        } catch (_: java.time.format.DateTimeParseException) {
            null
        }
    }

    suspend fun resolveClip(
        baseUrl: String,
        trackId: String,
        maxHeight: Int,
    ): ClipResolutionInfo? = runCatching {
        val dto = serviceProvider(baseUrl).resolveDecorativeClip(
            trackId = trackId,
            maxHeight = maxHeight.coerceIn(240, 480),
        )
        val url = dto.clipUrl?.takeIf { dto.videoOnly && it.isNotBlank() } ?: return null
        ClipResolutionInfo(
            trackId = dto.trackId,
            clipUrl = url,
            maxHeight = dto.height ?: dto.maxHeight,
            loopStartMs = dto.loopStartMs,
            loopEndMs = dto.loopEndMs,
        )
    }.getOrNull()

    fun dtoToUiTrack(dto: TrackDto): UiTrack = dto.toCatalogUiTrack()

    private fun localSampleSearch(query: String, reason: String): SearchExecutionResult {
        val tracks = FakeCatalogRepository.tracks.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.artistName.contains(query, ignoreCase = true) ||
                it.albumTitle.contains(query, ignoreCase = true)
        }
        val albums = FakeCatalogRepository.albums.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.artistName.contains(query, ignoreCase = true)
        }
        val artists = FakeCatalogRepository.artists.filter {
            it.name.contains(query, ignoreCase = true)
        }
        val playlists = FakeCatalogRepository.playlists.filter {
            it.title.contains(query, ignoreCase = true)
        }
        return SearchExecutionResult(
            tracks = tracks,
            albums = albums,
            artists = artists,
            playlists = playlists,
            status = CatalogSyncStatus.OfflineFallback(reason),
        )
    }

    private fun TrackDto.toCatalogUiTrack(): UiTrack {
        val label = when {
            resultType == ResultType.VIDEO -> "Video"
            !badgeLabel.isNullOrBlank() -> badgeLabel
            source == SourceType.YOUTUBE_MUSIC || id.startsWith("ytm:") || id.startsWith("yt:") -> "Metadata only"
            else -> "Catalog"
        }
        return toUiTrack(fallbackArtworkRes = R.drawable.img_album_midnight_echo_1795789382133)
            .copy(qualityLabel = label)
    }

    private fun TrackDto.toUiAlbum(): UiAlbum = UiAlbum(
        id = id,
        title = title,
        artistId = artists.firstOrNull()?.id ?: "artist_unknown",
        artistName = artists.joinToString(", ") { it.name }.ifBlank { "Various Artists" },
        year = album?.year ?: 2024,
        artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
        artworkUrl = artworkUrl ?: album?.artworkUrl,
        tracks = emptyList(),
    )

    private fun TrackDto.toUiArtist(): UiArtist = UiArtist(
        id = id,
        name = title,
        monthlyListenersLabel = "YouTube Catalog",
        artworkRes = R.drawable.img_album_velvet_static_1795789382118,
        artworkUrl = artworkUrl,
        topTracks = emptyList(),
        albums = emptyList(),
        relatedArtistIds = emptyList(),
    )

    private fun TrackDto.toUiPlaylist(): UiPlaylist = UiPlaylist(
        id = id,
        title = title,
        subtitle = artists.joinToString(", ") { it.name }.ifBlank { "Playlist" },
        artworkRes = R.drawable.img_album_abyssal_bloom_1795789384016,
        artworkUrl = artworkUrl,
        tracks = emptyList(),
    )

    private fun PodcastShowSummaryDto.toUiPodcastShow(): UiPodcastShow = UiPodcastShow(
        id = id,
        title = title,
        host = host ?: "Podcast",
        artworkRes = R.drawable.img_album_velvet_static_1795789382118,
        artworkUrl = artworkUrl,
        description = description,
        episodeCount = 0,
        latestEpisodeTitle = description.orEmpty(),
    )

    private fun PodcastEpisodeDto.toUiPodcastEpisode(): UiPodcastEpisode {
        audioFeedUrl?.trim()?.takeIf { it.startsWith("https://") }?.let { feedAudioUrl ->
            AuthorizedPlaybackUriRegistry.register(
                AuthorizedStreamDescriptor(
                    trackId = id,
                    playbackUri = feedAudioUrl,
                    qualityLabel = "Podcast · RSS Audio",
                    codec = if (feedAudioUrl.contains(".m4a", ignoreCase = true)) "aac" else "mp3",
                    mimeType = if (feedAudioUrl.contains(".m4a", ignoreCase = true)) "audio/mp4" else "audio/mpeg",
                    offlinePermitted = true,
                ),
            )
        }
        return UiPodcastEpisode(
            id = id,
            showId = showId,
            showTitle = showTitle,
            title = title,
            description = description,
            publishedLabel = publishedLabel,
            durationSeconds = durationSeconds ?: 0,
            artworkRes = R.drawable.img_album_velvet_static_1795789382118,
            artworkUrl = artworkUrl,
            enclosureUrl = audioFeedUrl,
        )
    }
}
