package com.example.data.fake

import com.example.R
import com.example.data.contract.AlbumRefDto
import com.example.data.contract.ArtistRefDto
import com.example.data.contract.ResultType
import com.example.data.contract.SourceType
import com.example.data.contract.TrackDto
import com.example.data.contract.YtdlpSearchItemDto
import com.example.data.contract.YtdlpSearchResponseDto
import com.example.data.contract.YtdlpEpisodeItemDto
import com.example.data.contract.YtdlpEpisodeListResponseDto
import com.example.data.contract.YtdlpResolvedStreamDto
import com.example.data.contract.StreamKindDto
import com.example.data.contract.SearchKindDto
import com.example.data.contract.SearchSortDto
import com.example.data.contract.StreamQuality
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiArtist
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import com.example.ui.model.UiTrack
import com.example.ui.model.toUiTrack

object FakeCatalogRepository {
    private val artMidnight = R.drawable.img_album_midnight_echo_1795789382133
    private val artSolar = R.drawable.img_album_solar_drift_1795789382308
    private val artVelvet = R.drawable.img_album_velvet_static_1795789382118
    private val artAbyssal = R.drawable.img_album_abyssal_bloom_1795789384016

    // Sample TrackDto fixtures verifying unified contract mapping before Phase 3 backend integration.
    val sampleDtos: List<TrackDto> = listOf(
        TrackDto(
            id = "sample:t1",
            source = SourceType.YOUTUBE_MUSIC,
            sourceId = "sample_t1",
            resultType = ResultType.SONG,
            title = "Rain on Concrete",
            artists = listOf(ArtistRefDto(id = "art_kestrel", name = "Kestrel & The Wires")),
            album = AlbumRefDto(id = "alb_midnight", title = "Midnight Echo", year = 2024),
            durationSeconds = 236,
            badgeLabel = "Preview",
        ),
        TrackDto(
            id = "sample:t2",
            source = SourceType.YOUTUBE_MUSIC,
            sourceId = "sample_t2",
            resultType = ResultType.SONG,
            title = "Sodium Streetlights",
            artists = listOf(ArtistRefDto(id = "art_kestrel", name = "Kestrel & The Wires")),
            album = AlbumRefDto(id = "alb_midnight", title = "Midnight Echo", year = 2024),
            durationSeconds = 246,
            badgeLabel = "Preview",
        ),
        TrackDto(
            id = "sample:t3",
            source = SourceType.YOUTUBE_MUSIC,
            sourceId = "sample_t3",
            resultType = ResultType.SONG,
            title = "Corona Halo",
            artists = listOf(ArtistRefDto(id = "art_solaris", name = "Maren Vane")),
            album = AlbumRefDto(id = "alb_solar", title = "Solar Drift", year = 2025),
            durationSeconds = 214,
            badgeLabel = "Preview",
        ),
        TrackDto(
            id = "sample:t4",
            source = SourceType.YOUTUBE_MUSIC,
            sourceId = "sample_t4",
            resultType = ResultType.SONG,
            title = "Crimson Refraction",
            artists = listOf(ArtistRefDto(id = "art_velvet", name = "Nadia Thorne")),
            album = AlbumRefDto(id = "alb_velvet", title = "Velvet Static", year = 2023),
            durationSeconds = 260,
            badgeLabel = "Preview",
        ),
        TrackDto(
            id = "sample:t5",
            source = SourceType.LOCAL,
            sourceId = "local_5",
            resultType = ResultType.SONG,
            title = "Trench Bioluminescence",
            artists = listOf(ArtistRefDto(id = "art_abyss", name = "Vespera")),
            album = AlbumRefDto(id = "alb_abyssal", title = "Abyssal Bloom", year = 2024),
            durationSeconds = 267,
            badgeLabel = "Local WAV 44.1k",
        ),
        TrackDto(
            id = "sample:t6",
            source = SourceType.YOUTUBE_MUSIC,
            sourceId = "sample_t6",
            resultType = ResultType.SONG,
            title = "Glass Oscillations",
            artists = listOf(ArtistRefDto(id = "art_velvet", name = "Nadia Thorne")),
            album = AlbumRefDto(id = "alb_velvet", title = "Velvet Static", year = 2023),
            durationSeconds = 198,
            badgeLabel = "Preview",
        ),
        TrackDto(
            id = "sample:t7",
            source = SourceType.YOUTUBE_MUSIC,
            sourceId = "sample_t7",
            resultType = ResultType.SONG,
            title = "Dunes at Dusk",
            artists = listOf(ArtistRefDto(id = "art_solaris", name = "Maren Vane")),
            album = AlbumRefDto(id = "alb_solar", title = "Solar Drift", year = 2025),
            durationSeconds = 228,
            badgeLabel = "Preview",
        ),
        TrackDto(
            id = "sample:t8",
            source = SourceType.LOCAL,
            sourceId = "local_8",
            resultType = ResultType.SONG,
            title = "Deep Current IV",
            artists = listOf(ArtistRefDto(id = "art_abyss", name = "Vespera")),
            album = AlbumRefDto(id = "alb_abyssal", title = "Abyssal Bloom", year = 2024),
            durationSeconds = 304,
            badgeLabel = "Local WAV 44.1k",
        ),
    )

    private val artworkByAlbum = mapOf(
        "alb_midnight" to artMidnight,
        "alb_solar" to artSolar,
        "alb_velvet" to artVelvet,
        "alb_abyssal" to artAbyssal,
    )

    val tracks: List<UiTrack> = sampleDtos.mapIndexed { index, dto ->
        val art = artworkByAlbum[dto.album?.id] ?: artMidnight
        dto.toUiTrack(fallbackArtworkRes = art).copy(
            trackNumber = (index % 4) + 1,
            credits = "Produced & Mixed in Cadence Sample Catalog · Mastering Preview",
        )
    }

    val albums: List<UiAlbum> = listOf(
        UiAlbum(
            id = "alb_midnight",
            title = "Midnight Echo",
            artistId = "art_kestrel",
            artistName = "Kestrel & The Wires",
            year = 2024,
            artworkRes = artMidnight,
            tracks = tracks.filter { it.albumId == "alb_midnight" }
                .mapIndexed { i, t -> t.copy(trackNumber = i + 1) },
            otherVersionTitles = listOf(
                "Midnight Echo (Instrumental Edition)",
                "Midnight Echo (Late Night Session)",
            ),
        ),
        UiAlbum(
            id = "alb_solar",
            title = "Solar Drift",
            artistId = "art_solaris",
            artistName = "Maren Vane",
            year = 2025,
            artworkRes = artSolar,
            tracks = tracks.filter { it.albumId == "alb_solar" }
                .mapIndexed { i, t -> t.copy(trackNumber = i + 1) },
            otherVersionTitles = listOf("Solar Drift (Acoustic Rework)"),
        ),
        UiAlbum(
            id = "alb_velvet",
            title = "Velvet Static",
            artistId = "art_velvet",
            artistName = "Nadia Thorne",
            year = 2023,
            artworkRes = artVelvet,
            tracks = tracks.filter { it.albumId == "alb_velvet" }
                .mapIndexed { i, t -> t.copy(trackNumber = i + 1) },
            otherVersionTitles = listOf("Velvet Static (Deluxe Remaster)"),
        ),
        UiAlbum(
            id = "alb_abyssal",
            title = "Abyssal Bloom",
            artistId = "art_abyss",
            artistName = "Vespera",
            year = 2024,
            artworkRes = artAbyssal,
            tracks = tracks.filter { it.albumId == "alb_abyssal" }
                .mapIndexed { i, t -> t.copy(trackNumber = i + 1) },
            otherVersionTitles = listOf("Abyssal Bloom (24-bit Studio Master)"),
        ),
    )

    val artists: List<UiArtist> = listOf(
        UiArtist(
            id = "art_kestrel",
            name = "Kestrel & The Wires",
            monthlyListenersLabel = "420K monthly listeners",
            artworkRes = artMidnight,
            topTracks = tracks.filter { it.artistId == "art_kestrel" },
            albums = albums.filter { it.artistId == "art_kestrel" },
            relatedArtistIds = listOf("art_solaris", "art_velvet"),
        ),
        UiArtist(
            id = "art_solaris",
            name = "Maren Vane",
            monthlyListenersLabel = "615K monthly listeners",
            artworkRes = artSolar,
            topTracks = tracks.filter { it.artistId == "art_solaris" },
            albums = albums.filter { it.artistId == "art_solaris" },
            relatedArtistIds = listOf("art_kestrel", "art_abyss"),
        ),
        UiArtist(
            id = "art_velvet",
            name = "Nadia Thorne",
            monthlyListenersLabel = "1.1M monthly listeners",
            artworkRes = artVelvet,
            topTracks = tracks.filter { it.artistId == "art_velvet" },
            albums = albums.filter { it.artistId == "art_velvet" },
            relatedArtistIds = listOf("art_kestrel", "art_abyss"),
        ),
        UiArtist(
            id = "art_abyss",
            name = "Vespera",
            monthlyListenersLabel = "290K monthly listeners",
            artworkRes = artAbyssal,
            topTracks = tracks.filter { it.artistId == "art_abyss" },
            albums = albums.filter { it.artistId == "art_abyss" },
            relatedArtistIds = listOf("art_solaris", "art_velvet"),
        ),
    )

    val playlists: List<UiPlaylist> = listOf(
        UiPlaylist(
            id = "pl_night_drive",
            title = "Night Architecture",
            subtitle = "Curated atmospheric & electronic cuts",
            artworkRes = artMidnight,
            tracks = listOf(tracks[0], tracks[2], tracks[4], tracks[1]),
        ),
        UiPlaylist(
            id = "pl_crimson",
            title = "Analog Warmth",
            subtitle = "Vocal & downtempo vinyl textures",
            artworkRes = artVelvet,
            tracks = listOf(tracks[3], tracks[5], tracks[6]),
        ),
        UiPlaylist(
            id = "pl_deep_focus",
            title = "Deep Listening",
            subtitle = "Ambient & sub-bass study mix",
            artworkRes = artAbyssal,
            tracks = listOf(tracks[4], tracks[7], tracks[2]),
        ),
    )

    val podcastShows: List<UiPodcastShow> = listOf(
        UiPodcastShow(
            id = "pod_1",
            title = "Signal & Tape",
            host = "Sound Engineering Weekly",
            artworkRes = artVelvet,
            description = "Weekly conversations on mastering converters, analog tape alignment, and studio acoustics.",
            episodeCount = 3,
            latestEpisodeTitle = "Episode 24 · Mastering for 24-bit DACs",
        ),
        UiPodcastShow(
            id = "pod_2",
            title = "Modular Conversations",
            host = "Studio Notes",
            artworkRes = artSolar,
            description = "Composers and synth designers unpack hardware patches and algorithmic composition.",
            episodeCount = 2,
            latestEpisodeTitle = "Episode 12 · Spatial Reverb Design",
        ),
    )

    val podcastEpisodes: List<UiPodcastEpisode> = listOf(
        UiPodcastEpisode(
            id = "sample_pod:ep_24",
            showId = "pod_1",
            showTitle = "Signal & Tape",
            title = "Episode 24 · Mastering for 24-bit DACs",
            description = "Inter-sample peak headroom, delta-sigma oversampling filters, and bit-perfect USB audio.",
            publishedLabel = "2 days ago",
            durationSeconds = 2460,
            artworkRes = artVelvet,
        ),
        UiPodcastEpisode(
            id = "sample_pod:ep_23",
            showId = "pod_1",
            showTitle = "Signal & Tape",
            title = "Episode 23 · Dynamic Range & ReplayGain",
            description = "How EBU R128 loudness normalization preserves punch without brickwall fatigue.",
            publishedLabel = "9 days ago",
            durationSeconds = 1980,
            artworkRes = artVelvet,
            resumePositionMs = 420_000L,
        ),
        UiPodcastEpisode(
            id = "sample_pod:ep_22",
            showId = "pod_1",
            showTitle = "Signal & Tape",
            title = "Episode 22 · Room Modes & Nearfield Monitors",
            description = "Measuring first reflections and low-end decay in compact studio rooms.",
            publishedLabel = "16 days ago",
            durationSeconds = 2140,
            artworkRes = artVelvet,
            isPlayed = true,
        ),
        UiPodcastEpisode(
            id = "sample_pod:ep_12",
            showId = "pod_2",
            showTitle = "Modular Conversations",
            title = "Episode 12 · Spatial Reverb Design",
            description = "Convolution vs algorithmic feedback delay networks in electronic music.",
            publishedLabel = "4 days ago",
            durationSeconds = 2710,
            artworkRes = artSolar,
        ),
        UiPodcastEpisode(
            id = "sample_pod:ep_11",
            showId = "pod_2",
            showTitle = "Modular Conversations",
            title = "Episode 11 · West Coast Wavefolders",
            description = "Complex oscillators, low-pass gates, and organic harmonic overtones.",
            publishedLabel = "18 days ago",
            durationSeconds = 2320,
            artworkRes = artSolar,
        ),
    )

    // yt-dlp test fixtures (E6)
    val ytdlpSearchResponse: YtdlpSearchResponseDto = YtdlpSearchResponseDto(
        query = "radiohead creep",
        kind = SearchKindDto.MUSIC,
        sort = SearchSortDto.RELEVANCE,
        items = listOf(
            YtdlpSearchItemDto(
                source = SourceType.YOUTUBE_MUSIC,
                sourceId = "YE7VzlLtp-4",
                resultType = ResultType.SONG,
                title = "Radiohead - Creep",
                channelOrAuthor = "Radiohead",
                durationSeconds = 235,
                publishedAt = "2009-06-16T00:00:00Z",
                thumbnailUrl = "https://i.ytimg.com/vi/YE7VzlLtp-4/hqdefault.jpg",
                kind = StreamKindDto.MUSIC,
            ),
            YtdlpSearchItemDto(
                source = SourceType.YOUTUBE_MUSIC,
                sourceId = "dQw4w9WgXcQ",
                resultType = ResultType.SONG,
                title = "Rick Astley - Never Gonna Give You Up",
                channelOrAuthor = "RickAstleyVEVO",
                durationSeconds = 213,
                publishedAt = "2009-10-25T00:00:00Z",
                thumbnailUrl = "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
                kind = StreamKindDto.MUSIC,
            ),
        ),
        cached = false,
        resolverVersion = "2026.12.6",
    )

    val ytdlpEpisodeListResponse: YtdlpEpisodeListResponseDto = YtdlpEpisodeListResponseDto(
        playlistId = "PLrAXtmErMPwOxq2jJkqV8jZjQjKqKqKqK",
        title = "The Joe Rogan Experience",
        episodes = listOf(
            YtdlpEpisodeItemDto(
                videoId = "ep1_abc123",
                title = "Joe Rogan Experience #1 - Brian Redban",
                durationSeconds = 7200,
                publishedAt = "2009-12-24T00:00:00Z",
                channelOrAuthor = "PowerfulJRE",
            ),
            YtdlpEpisodeItemDto(
                videoId = "ep2_def456",
                title = "Joe Rogan Experience #2 - Eddie Bravo",
                durationSeconds = 6800,
                publishedAt = "2010-01-14T00:00:00Z",
                channelOrAuthor = "PowerfulJRE",
            ),
        ),
        cached = false,
    )

    val ytdlpResolvedStream: YtdlpResolvedStreamDto = YtdlpResolvedStreamDto(
        videoId = "YE7VzlLtp-4",
        kind = StreamKindDto.MUSIC,
        codec = "opus",
        container = "webm",
        bitrateKbps = 128,
        sampleRate = 48000,
        channels = 2,
        durationS = 235.5f,
        contentLength = 3780000L,
        loudness = -14.5f,
        chapters = listOf(
            com.example.data.contract.YtdlpChapterDto("Intro", 0f, 30f),
            com.example.data.contract.YtdlpChapterDto("Verse 1", 30f, 60f),
        ),
        expiresAt = "2026-12-14T15:00:00Z",
        resolverVersion = "2026.12.6",
        resolvedAt = "2026-12-14T10:00:00Z",
        quality = StreamQuality.HIGH,
        mimeType = "audio/webm",
    )
}
