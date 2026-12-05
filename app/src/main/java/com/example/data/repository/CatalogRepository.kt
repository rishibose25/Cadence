package com.example.data.repository

import com.example.R
import com.example.data.contract.AlbumDetailResponseDto
import com.example.data.contract.ArtistDetailResponseDto
import com.example.data.contract.HealthResponseDto
import com.example.data.contract.PlaybackResolutionDto
import com.example.data.contract.PlaybackResolutionRequestDto
import com.example.data.contract.PlaylistSummaryDto
import com.example.data.contract.PodcastEpisodeDto
import com.example.data.contract.PodcastShowDetailDto
import com.example.data.contract.PodcastShowSummaryDto
import com.example.data.contract.ResultType
import com.example.data.contract.SourceType
import com.example.data.contract.StreamQuality
import com.example.data.contract.StreamResolutionDto
import com.example.data.contract.TrackDto
import com.example.data.fake.FakeCatalogRepository
import com.example.data.remote.BackendClientFactory
import com.example.data.remote.CadenceApiService
import com.example.data.remote.PublicMusicCatalogClient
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
 * Coordinates live HTTPS FastAPI catalog queries, official zero-key public music catalog
 * APIs (Audius + iTunes Search/Lookup) when no local FastAPI server is reachable, and
 * deterministic local sample fallback when offline.
 */
class CatalogRepository(
    private val publicCatalogClient: PublicMusicCatalogClient? = PublicMusicCatalogClient(),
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
        val backendTracks = runCatching {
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
        if (backendTracks != null) return backendTracks

        val publicTracks = publicCatalogClient?.let { client ->
            runCatching { client.fetchQuickPicks(limit = 16) }.getOrNull()
        }
        if (!publicTracks.isNullOrEmpty()) {
            return publicTracks to CatalogSyncStatus.LiveBackend("public-audio-catalog")
        }

        return FakeCatalogRepository.tracks to CatalogSyncStatus.OfflineFallback(
            "Catalog services unreachable; showing local sample catalog.",
        )
    }

    suspend fun fetchFeaturedSections(
        baseUrl: String,
        acceptCodecs: String? = null,
    ): Pair<List<UiFeaturedSection>, CatalogSyncStatus> {
        val backendSections = runCatching {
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
        if (backendSections != null) return backendSections

        val publicSections = publicCatalogClient?.let { client ->
            runCatching { client.fetchFeaturedSections(limitPerSection = 10) }.getOrNull()
        }
        if (!publicSections.isNullOrEmpty()) {
            return publicSections to CatalogSyncStatus.LiveBackend("public-audio-catalog")
        }

        return sampleFeaturedSections() to CatalogSyncStatus.OfflineFallback(
            "Catalog services unreachable; showing sample highlights.",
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
        }

        val backendResult = runCatching {
            val response = serviceProvider(baseUrl).searchCatalog(
                query = trimmed,
                category = apiCategory,
                includeMusicVideos = includeMusicVideos,
                acceptCodecs = acceptCodecs,
            )
            val dtos = response.items.filter { it.isAudioOnly }
            when (category) {
                SearchCategory.SONGS -> SearchExecutionResult(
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

        if (backendResult.isSuccess) {
            return backendResult.getOrThrow()
        }

        val client = publicCatalogClient
        if (client != null) {
            val publicResult = runCatching {
                client.search(query = trimmed, category = category)
            }
            if (publicResult.isSuccess) {
                val data = publicResult.getOrThrow()
                return SearchExecutionResult(
                    tracks = data.tracks,
                    albums = data.albums,
                    artists = data.artists,
                    playlists = data.playlists,
                    status = CatalogSyncStatus.LiveBackend("public-audio-catalog"),
                )
            }
        }

        return localSampleSearch(
            query = trimmed,
            reason = backendResult.exceptionOrNull()?.message ?: "Catalog service unreachable",
        )
    }

    suspend fun searchCatalogCandidates(
        baseUrl: String,
        query: String,
        includeMusicVideos: Boolean,
        acceptCodecs: String? = null,
    ): Result<List<TrackDto>> = runCatching {
        runCatching {
            serviceProvider(baseUrl)
                .searchCatalog(
                    query = query.trim(),
                    category = "songs",
                    includeMusicVideos = includeMusicVideos,
                    acceptCodecs = acceptCodecs,
                )
                .items
                .filter { it.isAudioOnly }
        }.getOrElse { backendErr ->
            val client = publicCatalogClient ?: throw backendErr
            val publicTracks = client.search(query = query.trim(), category = SearchCategory.SONGS).tracks
            publicTracks.map { ui ->
                TrackDto(
                    id = ui.id,
                    source = SourceType.LICENSED_CATALOG,
                    sourceId = ui.id.substringAfter(':', ui.id),
                    resultType = ResultType.SONG,
                    title = ui.title,
                    artists = listOf(com.example.data.contract.ArtistRefDto(id = ui.artistId, name = ui.artistName)),
                    durationSeconds = ui.durationSeconds,
                    artworkUrl = ui.artworkUrl,
                    isAudioOnly = true,
                    isExplicit = ui.isExplicit,
                    badgeLabel = ui.qualityLabel,
                )
            }
        }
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
    ): Result<UiAlbum> = runCatching {
        if (albumId.startsWith("itunes_alb:") && publicCatalogClient != null) {
            return@runCatching publicCatalogClient.fetchAlbumDetail(albumId)
        }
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

    suspend fun fetchArtistDetail(
        baseUrl: String,
        artistId: String,
    ): Result<ArtistDetailHydration> = runCatching {
        if ((artistId.startsWith("audius_artist:") || artistId.startsWith("itunes_art:")) && publicCatalogClient != null) {
            val (artist, related) = publicCatalogClient.fetchArtistDetail(artistId)
            return@runCatching ArtistDetailHydration(artist = artist, relatedArtists = related)
        }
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

    suspend fun fetchRadioQueue(
        baseUrl: String,
        trackId: String,
        limit: Int = 25,
        seedArtistName: String? = null,
    ): Result<List<UiTrack>> = runCatching {
        runCatching {
            serviceProvider(baseUrl)
                .getRadioQueue(trackId = trackId, limit = limit)
                .items
                .filter { it.isAudioOnly }
                .map { it.toCatalogUiTrack() }
        }.getOrElse { backendErr ->
            val client = publicCatalogClient ?: throw backendErr
            client.fetchRadioQueue(seedTrackId = trackId, seedArtistName = seedArtistName, limit = limit)
        }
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
        val backendResult = runCatching {
            val response = serviceProvider(baseUrl).searchPodcasts(query = trimmed, limit = 20)
            PodcastSearchExecutionResult(
                shows = response.shows.map { it.toUiPodcastShow() },
                episodes = response.episodes.filter { it.isAudioOnly }.map { it.toUiPodcastEpisode() },
                status = CatalogSyncStatus.LiveBackend(response.schemaVersion),
            )
        }
        if (backendResult.isSuccess) {
            return backendResult.getOrThrow()
        }

        val client = publicCatalogClient
        if (client != null) {
            val publicPodcasts = runCatching { client.searchPodcasts(query = trimmed) }
            if (publicPodcasts.isSuccess) {
                val (shows, episodes) = publicPodcasts.getOrThrow()
                return PodcastSearchExecutionResult(
                    shows = shows,
                    episodes = episodes,
                    status = CatalogSyncStatus.LiveBackend("public-podcast-directory"),
                )
            }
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
    ): Result<Pair<UiPodcastShow, List<UiPodcastEpisode>>> = runCatching {
        val dto: PodcastShowDetailDto = serviceProvider(baseUrl).getPodcastShow(showId = showId, limit = 30)
        dto.toUiPodcastShowWithEpisodes()
    }

    suspend fun fetchPodcastFeed(
        baseUrl: String,
        feedUrl: String,
        limit: Int = 30,
    ): Result<Pair<UiPodcastShow, List<UiPodcastEpisode>>> = runCatching {
        runCatching {
            val dto: PodcastShowDetailDto = serviceProvider(baseUrl).fetchPodcastFeed(
                feedUrl = feedUrl.trim(),
                limit = limit,
            )
            dto.toUiPodcastShowWithEpisodes()
        }.getOrElse { backendErr ->
            val client = publicCatalogClient ?: throw backendErr
            client.fetchRssPodcastFeed(feedUrl = feedUrl.trim(), limit = limit)
        }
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
            source == SourceType.YOUTUBE_MUSIC -> "YT Music"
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
        monthlyListenersLabel = "YouTube Music",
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
            audioFeedUrl = audioFeedUrl,
        )
    }
}
