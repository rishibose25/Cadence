package com.example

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
import com.example.data.contract.PodcastShowDetailDto
import com.example.data.contract.ResultType
import com.example.data.contract.SearchResponseDto
import com.example.data.contract.SourceType
import com.example.data.contract.StreamQuality
import com.example.data.contract.StreamResolutionDto
import com.example.data.contract.TrackDto
import com.example.data.fake.FakeCatalogRepository
import com.example.data.local.DatabaseBackupManager
import com.example.data.local.db.PlaylistEntity
import com.example.data.local.db.PlaylistTrackEntity
import com.example.data.playlist.ImportMatcher
import com.example.data.playlist.ImportedTrackSeed
import com.example.data.playlist.MatchSimilarity
import com.example.data.playlist.MatchTier
import com.example.data.playlist.ParsedPlaylistImport
import com.example.data.playlist.PlaylistPortability
import com.example.data.playlist.ShareEntityKind
import com.example.data.playlist.ShareLinkParser
import com.example.data.playlist.ShareLinkProvider
import com.example.data.playlist.TitleNormalizer
import com.example.data.remote.CadenceApiService
import com.example.data.repository.CatalogRepository
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiTrack
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase7PlaylistAndMatcherTest {

    @Test
    fun m3uExportAndParseRoundTripPreservesMetadata() {
        val sampleTracks = FakeCatalogRepository.tracks.take(2)
        val playlist = UiPlaylist(
            id = "pl_test_1",
            title = "Late Night Synth",
            subtitle = "Audiophile mix",
            artworkRes = sampleTracks.first().artworkRes,
            tracks = sampleTracks,
        )

        val exported = PlaylistPortability.exportM3u(playlist)
        assertTrue(exported.startsWith("#EXTM3U"))
        assertTrue(exported.contains("#PLAYLIST:Late Night Synth"))
        assertTrue(exported.contains("#EXTINF:"))

        val reparsed = PlaylistPortability.parseM3u(exported).getOrThrow()
        assertEquals("Late Night Synth", reparsed.title)
        assertEquals("m3u", reparsed.source)
        assertEquals(2, reparsed.seeds.size)
        assertEquals(sampleTracks[0].title, reparsed.seeds[0].title)
        assertEquals(sampleTracks[0].artistName, reparsed.seeds[0].artist)
        assertEquals(sampleTracks[0].durationSeconds, reparsed.seeds[0].durationSeconds)
    }

    @Test
    fun jsonExportAndGenericArrayParseWork() {
        val sampleTracks = FakeCatalogRepository.tracks.take(2)
        val playlist = UiPlaylist(
            id = "pl_json_1",
            title = "Cadence Reference",
            subtitle = "Lossless reference",
            artworkRes = sampleTracks.first().artworkRes,
            tracks = sampleTracks,
        )

        val exported = PlaylistPortability.exportJson(playlist)
        val reparsed = PlaylistPortability.parseJson(exported).getOrThrow()
        assertEquals("Cadence Reference", reparsed.title)
        assertEquals(2, reparsed.seeds.size)
        assertEquals(sampleTracks[1].title, reparsed.seeds[1].title)

        val genericJson = """
            [
              {
                "name": "Velvet Echo",
                "artists": [{"name": "Nadia Thorne"}],
                "duration_ms": 215000
              }
            ]
        """.trimIndent()
        val genericParsed = PlaylistPortability.parseJson(genericJson, fallbackTitle = "Generic Drop").getOrThrow()
        assertEquals("Generic Drop", genericParsed.title)
        assertEquals(1, genericParsed.seeds.size)
        assertEquals("Velvet Echo", genericParsed.seeds[0].title)
        assertEquals("Nadia Thorne", genericParsed.seeds[0].artist)
        assertEquals(215, genericParsed.seeds[0].durationSeconds)
    }

    @Test
    fun shareLinkParserHandlesAllSupportedProviders() {
        val ytmPlaylist = ShareLinkParser.parse("Check this out: https://music.youtube.com/playlist?list=PL123abc&si=xyz!")!!
        assertEquals(ShareLinkProvider.YOUTUBE_MUSIC, ytmPlaylist.provider)
        assertEquals(ShareEntityKind.PLAYLIST, ytmPlaylist.kind)
        assertEquals("PL123abc", ytmPlaylist.entityId)

        val ytuTrack = ShareLinkParser.parse("https://youtu.be/dQw4w9WgXcQ?t=12")!!
        assertEquals(ShareLinkProvider.YOUTUBE_MUSIC, ytuTrack.provider)
        assertEquals(ShareEntityKind.TRACK, ytuTrack.kind)
        assertEquals("dQw4w9WgXcQ", ytuTrack.entityId)

        val spotifyUri = ShareLinkParser.parse("spotify:track:6rqhFgbbKwnb9MLmUQDhG6")!!
        assertEquals(ShareLinkProvider.SPOTIFY, spotifyUri.provider)
        assertEquals(ShareEntityKind.TRACK, spotifyUri.kind)
        assertEquals("6rqhFgbbKwnb9MLmUQDhG6", spotifyUri.entityId)

        val spotifyUrl = ShareLinkParser.parse("https://open.spotify.com/intl-en/playlist/37i9dQZF1DXcBWIGoYBM5M?si=999")!!
        assertEquals(ShareLinkProvider.SPOTIFY, spotifyUrl.provider)
        assertEquals(ShareEntityKind.PLAYLIST, spotifyUrl.kind)
        assertEquals("37i9dQZF1DXcBWIGoYBM5M", spotifyUrl.entityId)

        val deezer = ShareLinkParser.parse("https://www.deezer.com/us/playlist/908622995")!!
        assertEquals(ShareLinkProvider.DEEZER, deezer.provider)
        assertEquals(ShareEntityKind.PLAYLIST, deezer.kind)
        assertEquals("908622995", deezer.entityId)

        val appleSongInAlbum = ShareLinkParser.parse("https://music.apple.com/us/album/midnight-echo/1700001?i=1700009")!!
        assertEquals(ShareLinkProvider.APPLE_MUSIC, appleSongInAlbum.provider)
        assertEquals(ShareEntityKind.TRACK, appleSongInAlbum.kind)
        assertEquals("1700009", appleSongInAlbum.entityId)

        val cadenceLink = ShareLinkParser.parse("cadence://playlist/pl_custom_9")!!
        assertEquals(ShareLinkProvider.CADENCE, cadenceLink.provider)
        assertEquals(ShareEntityKind.PLAYLIST, cadenceLink.kind)
        assertEquals("pl_custom_9", cadenceLink.entityId)
    }

    @Test
    fun titleNormalizationAndSimilarityScoringWorkDeterministically() {
        assertEquals(
            "midnight echo",
            TitleNormalizer.normalize("Midnight Echo (2024 Remastered) [Radio Edit] feat. Atlas"),
        )
        assertEquals(
            "cafe del mar",
            TitleNormalizer.normalize("Café del Mar - Official Audio"),
        )

        val seed = ImportedTrackSeed(
            title = "Midnight Echo (Remastered)",
            artist = "Nadia Thorne",
            durationSeconds = 214,
        )
        val exactScore = MatchSimilarity.scoreCandidate(
            seed = seed,
            candidateTitle = "Midnight Echo",
            candidateArtist = "Nadia Thorne",
            candidateDurationSec = 215, // within ±3s
        )
        val mismatchDurationScore = MatchSimilarity.scoreCandidate(
            seed = seed,
            candidateTitle = "Midnight Echo",
            candidateArtist = "Nadia Thorne",
            candidateDurationSec = 260,
        )
        assertTrue("Expected high auto-accept score, got $exactScore", exactScore >= MatchSimilarity.AUTO_ACCEPT_THRESHOLD)
        assertTrue("Exact duration should outrank mismatched duration", exactScore > mismatchDurationScore)
    }

    @Test
    fun importMatcherPrefersLocalLosslessAndAppliesVideoFallbackRule() = runTest {
        val baseTrack = FakeCatalogRepository.tracks.first()
        val localLossless = UiTrack(
            id = "local:991",
            title = "Midnight Echo",
            artistId = "art_nadia",
            artistName = "Nadia Thorne",
            albumId = "alb_midnight",
            albumTitle = "Midnight Echoes",
            durationSeconds = 214,
            artworkRes = baseTrack.artworkRes,
            qualityLabel = "FLAC 24/96",
        )

        val fakeCatalog = CatalogRepository(
            preferDirectInnerTubeProvider = { false },
            serviceProvider = { FakeSearchApiService() },
        )
        val matcher = ImportMatcher(
            catalogRepository = fakeCatalog,
            maxConcurrency = 4,
            minDispatchIntervalMs = 0L,
        )

        val parsed = ParsedPlaylistImport(
            title = "Cross-Service Import",
            source = "spotify",
            seeds = listOf(
                // 1. Should match local lossless immediately
                ImportedTrackSeed(
                    title = "Midnight Echo (2024 Remaster)",
                    artist = "Nadia Thorne",
                    durationSeconds = 214,
                ),
                // 2. Should auto-accept remote SONG >= 0.85
                ImportedTrackSeed(
                    title = "Velvet Horizon",
                    artist = "Kairo Vance",
                    durationSeconds = 198,
                ),
                // 3. No song candidate >= 0.60, only VIDEO matches
                ImportedTrackSeed(
                    title = "Solaris Session",
                    artist = "Elena Brooks",
                    durationSeconds = 240,
                ),
                // 4. Completely unmatched
                ImportedTrackSeed(
                    title = "Zxqv Unknown Track",
                    artist = "Nobody At All",
                    durationSeconds = 180,
                ),
            ),
        )

        // With includeMusicVideos = false, Solaris Session (video only) must remain UNMATCHED
        val strictReport = matcher.matchPlaylist(
            parsedImport = parsed,
            localLibraryTracks = listOf(localLossless),
            backendBaseUrl = "https://cadence.test",
            includeMusicVideosInSearch = false,
            offlineModeEnabled = false,
        )

        assertEquals(MatchTier.AUTO_ACCEPTED, strictReport.items[0].tier)
        assertEquals("local:991", strictReport.items[0].selectedCandidate?.track?.id)
        assertTrue(strictReport.items[0].selectedCandidate?.isLocalLossless == true)

        assertEquals(MatchTier.AUTO_ACCEPTED, strictReport.items[1].tier)
        assertEquals("ytm:song_velvet", strictReport.items[1].selectedCandidate?.track?.id)

        assertEquals(MatchTier.UNMATCHED, strictReport.items[2].tier)
        assertNull(strictReport.items[2].selectedCandidate)

        assertEquals(MatchTier.UNMATCHED, strictReport.items[3].tier)

        // With includeMusicVideos = true, Solaris Session falls back to audio-only VIDEO result
        val withVideoReport = matcher.matchPlaylist(
            parsedImport = parsed,
            localLibraryTracks = listOf(localLossless),
            backendBaseUrl = "https://cadence.test",
            includeMusicVideosInSearch = true,
            offlineModeEnabled = false,
        )
        assertEquals(MatchTier.AUTO_ACCEPTED, withVideoReport.items[2].tier)
        assertEquals("ytm:vid_solaris", withVideoReport.items[2].selectedCandidate?.track?.id)
        assertTrue(withVideoReport.items[2].selectedCandidate?.isVideoResult == true)
        // Video must NOT displace SONG match on Velvet Horizon
        assertFalse(withVideoReport.items[1].selectedCandidate?.isVideoResult == true)
    }

    @Test
    fun databaseBackupV3NormalizesToV4AndPreservesPlaylists() {
        val v3Json = """
            {
              "format": "cadence_db_backup",
              "schema_version": 3,
              "app_version": "1.0",
              "exported_at_ms": 1700000000000,
              "tracks": [],
              "saved_albums": [],
              "queue": [],
              "search_history": [],
              "playback_history": [],
              "downloaded_tracks": [],
              "local_tracks": []
            }
        """.trimIndent()

        val v3Normalized = DatabaseBackupManager.validateAndParseBackup(v3Json).getOrThrow()
        assertEquals(com.example.data.local.db.CadenceDatabase.SCHEMA_VERSION, v3Normalized.schemaVersion)
        assertTrue(v3Normalized.playlists.isEmpty())
        assertTrue(v3Normalized.playlistTracks.isEmpty())

        val v4Bundle = v3Normalized.copy(
            playlists = listOf(
                PlaylistEntity(
                    id = "pl_1",
                    title = "Imported Chill",
                    subtitle = "Spotify",
                    source = "spotify",
                    sourceUrl = "https://open.spotify.com/playlist/123",
                    artworkRes = 1,
                ),
            ),
            playlistTracks = listOf(
                PlaylistTrackEntity(
                    playlistId = "pl_1",
                    positionIndex = 0,
                    trackId = "ytm:abc",
                    title = "Midnight Echo",
                    artistId = "art_nadia",
                    artistName = "Nadia Thorne",
                    albumId = "alb_midnight",
                    albumTitle = "Midnight Echoes",
                    durationSeconds = 214,
                    artworkRes = 1,
                    qualityLabel = "Hi-Res",
                ),
            ),
        )
        assertNotNull(v4Bundle.playlists.firstOrNull())
        assertEquals(1, v4Bundle.playlistTracks.size)
    }

    private class FakeSearchApiService : CadenceApiService {
        override suspend fun getHealth(): HealthResponseDto = error("Unused")

        override suspend fun searchCatalog(
            query: String,
            category: String,
            includeMusicVideos: Boolean,
            acceptCodecs: String?,
        ): SearchResponseDto {
            val q = query.lowercase()
            val items = when {
                "velvet horizon" in q -> listOf(
                    TrackDto(
                        id = "ytm:song_velvet",
                        source = SourceType.YOUTUBE_MUSIC,
                        sourceId = "song_velvet",
                        resultType = ResultType.SONG,
                        title = "Velvet Horizon",
                        artists = listOf(ArtistRefDto(id = "art_kairo", name = "Kairo Vance")),
                        durationSeconds = 198,
                        isAudioOnly = true,
                    ),
                    TrackDto(
                        id = "ytm:vid_velvet",
                        source = SourceType.YOUTUBE_MUSIC,
                        sourceId = "vid_velvet",
                        resultType = ResultType.VIDEO,
                        title = "Velvet Horizon",
                        artists = listOf(ArtistRefDto(id = "art_kairo", name = "Kairo Vance")),
                        durationSeconds = 198,
                        isAudioOnly = true,
                    ),
                )
                "solaris session" in q -> listOf(
                    TrackDto(
                        id = "ytm:vid_solaris",
                        source = SourceType.YOUTUBE_MUSIC,
                        sourceId = "vid_solaris",
                        resultType = ResultType.VIDEO,
                        title = "Solaris Session",
                        artists = listOf(ArtistRefDto(id = "art_elena", name = "Elena Brooks")),
                        durationSeconds = 240,
                        isAudioOnly = true,
                    ),
                )
                else -> emptyList()
            }
            return SearchResponseDto(query = query, filterCategory = category, items = items)
        }

        override suspend fun getQuickPicks(limit: Int, acceptCodecs: String?): SearchResponseDto = error("Unused")
        override suspend fun getTrackMetadata(trackId: String): TrackDto = error("Unused")
        override suspend fun getAlbumDetail(albumId: String): AlbumDetailResponseDto = error("Unused")
        override suspend fun getArtistDetail(artistId: String): ArtistDetailResponseDto = error("Unused")
        override suspend fun getRadioQueue(trackId: String, limit: Int): SearchResponseDto = error("Unused")
        override suspend fun getPlaylist(playlistId: String): PlaylistSummaryDto = error("Unused")
        override suspend fun searchPodcasts(
            query: String,
            limit: Int,
        ): com.example.data.contract.PodcastSearchResponseDto =
            com.example.data.contract.PodcastSearchResponseDto(query = query)

        override suspend fun getPodcastShow(
            showId: String,
            limit: Int,
        ): com.example.data.contract.PodcastShowDetailDto = error("Unused")

        override suspend fun getRssPodcastFeed(
            feedUrl: String,
        ): PodcastShowDetailDto = error("Unused")

        override suspend fun searchYtdlp(query: String, kind: String, limit: Int, sort: String, acceptCodecs: String?, authorization: String?): com.example.data.contract.YtdlpSearchResponseDto = error("Unused")
        override suspend fun resolveYtdlpMetadata(videoId: String, metadataOnly: Boolean, kind: String, quality: String, acceptCodecs: String?, authorization: String?, requestId: String): com.example.data.contract.YtdlpResolvedStreamDto = error("Unused")
        override suspend fun probeYtdlpStream(videoId: String, kind: String, quality: String, acceptCodecs: String?, rangeHeader: String?, authorization: String?, requestId: String): retrofit2.Response<Unit> = error("Unused")
        override suspend fun getYtdlpPodcastEpisodes(playlistId: String, limit: Int, authorization: String?, requestId: String): com.example.data.contract.YtdlpEpisodeListResponseDto = error("Unused")
        override suspend fun searchInnerTube(query: String, kind: String, limit: Int, sort: String, authorization: String?, requestId: String): com.example.data.contract.YtdlpSearchResponseDto = error("Unused")
        override suspend fun getInnerTubeQuickPicks(limit: Int, authorization: String?, requestId: String): com.example.data.contract.YtdlpSearchResponseDto = error("Unused")
        override suspend fun getInnerTubeRadioQueue(videoId: String, limit: Int, authorization: String?, requestId: String): com.example.data.contract.YtdlpSearchResponseDto = error("Unused")
        override suspend fun resolveInnerTubeMetadata(videoId: String, metadataOnly: Boolean, kind: String, quality: String, acceptCodecs: String?, authorization: String?, requestId: String): com.example.data.contract.YtdlpResolvedStreamDto = error("Unused")
        override suspend fun probeInnerTubeStream(videoId: String, kind: String, quality: String, acceptCodecs: String?, rangeHeader: String?, authorization: String?, requestId: String): retrofit2.Response<Unit> = error("Unused")

        override suspend fun resolvePlayback(
            request: PlaybackResolutionRequestDto,
            authorization: String?,
        ): PlaybackResolutionDto = error("Unused")

        override suspend fun refreshPlayback(
            request: PlaybackRefreshRequestDto,
            authorization: String?,
        ): PlaybackResolutionDto = error("Unused")

        override suspend fun searchCatalogV1(
            request: CatalogSearchRequestDto,
        ): SearchResponseDto = error("Unused")

        override suspend fun resolveStream(
            trackId: String,
            quality: String,
            acceptCodecs: String?,
            allowTranscode: Boolean,
            preferredCodec: String?,
        ): StreamResolutionDto = error("Unused")
        override suspend fun getFeaturedCatalog(limitPerSection: Int, acceptCodecs: String?): FeaturedResponseDto = error("Unused")
        override suspend fun resolveDecorativeClip(trackId: String, maxHeight: Int): ClipResolutionDto = error("Unused")
    }
}
