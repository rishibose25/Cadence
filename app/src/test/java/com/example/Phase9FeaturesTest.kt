package com.example

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.test.core.app.ApplicationProvider
import com.example.data.contract.AlbumDetailResponseDto
import com.example.data.contract.ArtistDetailResponseDto
import com.example.data.contract.ArtistRefDto
import com.example.data.contract.CatalogSearchRequestDto
import com.example.data.contract.ClipResolutionDto
import com.example.data.contract.FeaturedResponseDto
import com.example.data.contract.FeaturedSectionDto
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
import com.example.data.fake.FakeCatalogRepository
import com.example.data.local.DatabaseBackupManager
import com.example.data.local.PersistedPreferencesSnapshot
import com.example.data.local.PreferencesRepository
import com.example.data.remote.CadenceApiService
import com.example.data.repository.CatalogRepository
import com.example.data.repository.CatalogSyncStatus
import com.example.playback.BatteryOptimizationHelper
import com.example.playback.ClipLifecyclePolicy
import com.example.playback.ClipPolicyInput
import com.example.playback.MediaItemMapper
import com.example.playback.PlaybackPreferencesStore
import com.example.ui.model.AnimatedClipMode
import com.example.ui.model.FeaturedSectionKind
import com.example.ui.navigation.DeepLinkAction
import com.example.ui.navigation.DeepLinkRouter
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase9FeaturesTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun clipLifecyclePolicy_enforcesEveryGateAndQualityCap() {
        val base = ClipPolicyInput(
            clipMode = AnimatedClipMode.WIFI_ONLY,
            isFullPlayerVisible = true,
            isAppInForeground = true,
            isScreenOn = true,
            isOfflineMode = false,
            isPodcastEpisode = false,
            isMeteredNetwork = false,
            isBatterySaverActive = false,
            isDataSaverEnabled = false,
            isReduceMotionEnabled = false,
        )

        val wifiAllowed = ClipLifecyclePolicy.evaluate(base)
        assertTrue(wifiAllowed.allowed)
        assertEquals(480, wifiAllowed.maxHeight)

        assertFalse(ClipLifecyclePolicy.evaluate(base.copy(clipMode = AnimatedClipMode.OFF)).allowed)
        assertFalse(ClipLifecyclePolicy.evaluate(base.copy(isFullPlayerVisible = false)).allowed)
        assertFalse(ClipLifecyclePolicy.evaluate(base.copy(isAppInForeground = false)).allowed)
        assertFalse(ClipLifecyclePolicy.evaluate(base.copy(isScreenOn = false)).allowed)
        assertFalse(ClipLifecyclePolicy.evaluate(base.copy(isOfflineMode = true)).allowed)
        assertFalse(ClipLifecyclePolicy.evaluate(base.copy(isPodcastEpisode = true)).allowed)
        assertFalse(ClipLifecyclePolicy.evaluate(base.copy(isBatterySaverActive = true)).allowed)
        assertFalse(ClipLifecyclePolicy.evaluate(base.copy(isReduceMotionEnabled = true)).allowed)
        assertFalse(
            ClipLifecyclePolicy.evaluate(
                base.copy(isMeteredNetwork = true, isDataSaverEnabled = true),
            ).allowed,
        )
        assertFalse(ClipLifecyclePolicy.evaluate(base.copy(isMeteredNetwork = true)).allowed)

        val alwaysCellular = ClipLifecyclePolicy.evaluate(
            base.copy(clipMode = AnimatedClipMode.ALWAYS, isMeteredNetwork = true),
        )
        assertTrue(alwaysCellular.allowed)
        assertEquals(360, alwaysCellular.maxHeight)

        assertFalse(
            ClipLifecyclePolicy.evaluate(
                base.copy(
                    clipMode = AnimatedClipMode.ALWAYS,
                    isMeteredNetwork = true,
                    isDataSaverEnabled = true,
                ),
            ).allowed,
        )
    }

    @Test
    fun clipLifecyclePolicy_audioSyncThresholdRespects300ms() {
        // loop window 0..8000ms, audio at 2500ms -> expected clip pos = 2500ms
        assertNull(
            ClipLifecyclePolicy.computeSyncSeekTargetMs(
                audioPositionMs = 2_500L,
                clipPositionMs = 2_650L, // 150ms drift <= 300ms
                loopStartMs = 0L,
                loopEndMs = 8_000L,
            ),
        )
        assertEquals(
            2_500L,
            ClipLifecyclePolicy.computeSyncSeekTargetMs(
                audioPositionMs = 2_500L,
                clipPositionMs = 3_100L, // 600ms drift > 300ms
                loopStartMs = 0L,
                loopEndMs = 8_000L,
            ),
        )
    }

    @Test
    fun deepLinkRouter_parsesCadenceAndExternalMusicUrls() {
        assertEquals(
            DeepLinkAction.OpenTrack(trackId = "ytm:abc123"),
            DeepLinkRouter.parseUriString("cadence://track/abc123"),
        )
        assertEquals(
            DeepLinkAction.OpenAlbum(albumId = "ytm:MPREb_99"),
            DeepLinkRouter.parseUriString("cadence://album/MPREb_99"),
        )
        assertEquals(
            DeepLinkAction.OpenArtist(artistId = "ytm:UCartist1"),
            DeepLinkRouter.parseUriString("cadence://artist/UCartist1"),
        )
        assertEquals(
            DeepLinkAction.OpenPlaylist(playlistId = "pl_favorites"),
            DeepLinkRouter.parseUriString("cadence://playlist/pl_favorites"),
        )
        assertEquals(
            DeepLinkAction.ImportLink("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"),
            DeepLinkRouter.parseUriString(
                "cadence://import?url=https%3A%2F%2Fopen.spotify.com%2Fplaylist%2F37i9dQZF1DXcBWIGoYBM5M",
            ),
        )
        assertEquals(
            DeepLinkAction.OpenSearch("Nadia Thorne"),
            DeepLinkRouter.parseUriString("cadence://search?q=Nadia%20Thorne"),
        )

        val ytmWatch = DeepLinkRouter.parseUriString("https://music.youtube.com/watch?v=dQw4w9WgXcQ")
        assertTrue(ytmWatch is DeepLinkAction.OpenTrack)
        assertEquals("ytm:dQw4w9WgXcQ", (ytmWatch as DeepLinkAction.OpenTrack).trackId)

        assertEquals(
            DeepLinkAction.ImportLink("https://www.youtube.com/playlist?list=PL999"),
            DeepLinkRouter.parseUriString("https://www.youtube.com/playlist?list=PL999"),
        )
        assertEquals(
            DeepLinkAction.ImportLink("https://open.spotify.com/track/6rqhFgbbKwnb9MLmUQDhG6"),
            DeepLinkRouter.parseUriString("https://open.spotify.com/track/6rqhFgbbKwnb9MLmUQDhG6"),
        )

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Listen to https://youtu.be/xyz987 on Cadence")
        }
        val parsedShare = DeepLinkRouter.parseIntent(shareIntent)
        assertTrue(parsedShare is DeepLinkAction.OpenTrack)
        assertEquals("ytm:xyz987", (parsedShare as DeepLinkAction.OpenTrack).trackId)
    }

    @Test
    fun lockScreenCoverToggle_stripsSessionArtworkUriWhilePreservingInAppArtwork() {
        val baseTrack = FakeCatalogRepository.tracks.first().copy(
            artworkUrl = "https://cdn.example.com/cover.jpg",
        )
        val itemWithCover: MediaItem = MediaItemMapper.toMediaItem(
            track = baseTrack,
            virtualUri = Uri.parse("cadence://stream/track/${baseTrack.id}"),
            includeLockScreenCover = true,
        )
        assertEquals("https://cdn.example.com/cover.jpg", itemWithCover.mediaMetadata.artworkUri?.toString())
        assertEquals(
            "https://cdn.example.com/cover.jpg",
            itemWithCover.mediaMetadata.extras?.getString(MediaItemMapper.EXTRA_ARTWORK_URL),
        )

        val hiddenCoverItem = MediaItemMapper.withLockScreenCoverApplied(itemWithCover, showCover = false)
        assertNull(hiddenCoverItem.mediaMetadata.artworkUri)
        assertEquals(
            "https://cdn.example.com/cover.jpg",
            hiddenCoverItem.mediaMetadata.extras?.getString(MediaItemMapper.EXTRA_ARTWORK_URL),
        )
        assertEquals("https://cdn.example.com/cover.jpg", MediaItemMapper.toUiTrack(hiddenCoverItem).artworkUrl)

        val restoredCoverItem = MediaItemMapper.withLockScreenCoverApplied(hiddenCoverItem, showCover = true)
        assertEquals("https://cdn.example.com/cover.jpg", restoredCoverItem.mediaMetadata.artworkUri?.toString())
    }

    @Test
    fun phase9Preferences_roundTripAndLegacyDecodeBackwardsCompatible() {
        val prefsRepo = PreferencesRepository(context)
        val json = Json { ignoreUnknownKeys = true }

        val phase9Snapshot = PersistedPreferencesSnapshot(
            animatedClipMode = AnimatedClipMode.ALWAYS.name,
            animatedClipAudioSync = true,
            lockScreenCoverEnabled = false,
            resumeOnDeviceConnect = false,
            startPlayingOnLaunch = true,
            keepPlayingOnTaskRemoved = false,
            preferredAudioOutputDeviceId = 42,
        )
        val encoded = json.encodeToString(phase9Snapshot)
        val decoded = json.decodeFromString<PersistedPreferencesSnapshot>(encoded)
        assertEquals(phase9Snapshot, decoded)

        prefsRepo.applySnapshotToRuntimeStore(decoded)
        val runtime = PlaybackPreferencesStore.state.value
        assertEquals(AnimatedClipMode.ALWAYS, runtime.animatedClipMode)
        assertTrue(runtime.animatedClipAudioSync)
        assertFalse(runtime.lockScreenCoverEnabled)
        assertFalse(runtime.resumeOnDeviceConnect)
        assertTrue(runtime.startPlayingOnLaunch)
        assertFalse(runtime.keepPlayingOnTaskRemoved)
        assertEquals(42, runtime.preferredAudioOutputDeviceId)

        // Legacy backup without Phase 9 fields must still parse cleanly with defaults
        val legacyBackupJson = """
            {
              "format": "cadence_db_backup",
              "schema_version": 4,
              "app_version": "0.1.0",
              "exported_at_ms": 1700000000000,
              "preferences": {
                "podcastsTabEnabled": true,
                "dynamicColorEnabled": false
              }
            }
        """.trimIndent()
        val parsedBackup = DatabaseBackupManager.validateAndParseBackup(legacyBackupJson).getOrThrow()
        assertNotNull(parsedBackup.preferences)
        assertEquals(AnimatedClipMode.WIFI_ONLY.name, parsedBackup.preferences?.animatedClipMode)
        assertTrue(parsedBackup.preferences?.lockScreenCoverEnabled == true)
        assertTrue(parsedBackup.preferences?.keepPlayingOnTaskRemoved == true)
    }

    @Test
    fun catalogRepository_mapsFeaturedSectionsAndFiltersAudioOnlyClips() = runTest {
        val repo = CatalogRepository(
            preferDirectInnerTubeProvider = { false },
            serviceProvider = { Phase9FakeApiService() },
        )
        val (sections, status) = repo.fetchFeaturedSections("https://cadence.test")
        assertTrue(status is CatalogSyncStatus.LiveBackend)
        assertEquals(3, sections.size)
        assertEquals(FeaturedSectionKind.PLAYLISTS, sections[0].kind)
        assertEquals(1, sections[0].playlists.size)
        assertEquals(FeaturedSectionKind.ALBUMS, sections[1].kind)
        assertEquals(1, sections[1].albums.size)
        assertEquals(FeaturedSectionKind.TRACKS, sections[2].kind)
        assertEquals(1, sections[2].tracks.size)
        assertEquals("ytm:feat_song_1", sections[2].tracks.first().id)

        val clip = repo.resolveClip("https://cadence.test", "ytm:feat_song_1", maxHeight = 480)
        assertNotNull(clip)
        assertEquals("https://video.example/clip_360.webm", clip?.clipUrl)
        assertEquals(360, clip?.maxHeight)

        // Non-video-only rejection check
        val rejected = repo.resolveClip("https://cadence.test", "ytm:unsafe_muxed", maxHeight = 480)
        assertNull(rejected)
    }

    @Test
    fun batteryOptimizationHelper_matchesAllMajorOems() {
        assertEquals("xiaomi", BatteryOptimizationHelper.matchOemGuide("Xiaomi").brandKey)
        assertEquals("xiaomi", BatteryOptimizationHelper.matchOemGuide("Redmi").brandKey)
        assertEquals("oppo", BatteryOptimizationHelper.matchOemGuide("OPPO").brandKey)
        assertEquals("oppo", BatteryOptimizationHelper.matchOemGuide("realme").brandKey)
        assertEquals("vivo", BatteryOptimizationHelper.matchOemGuide("vivo").brandKey)
        assertEquals("samsung", BatteryOptimizationHelper.matchOemGuide("samsung").brandKey)
        assertEquals("oneplus", BatteryOptimizationHelper.matchOemGuide("OnePlus").brandKey)
        assertEquals("huawei", BatteryOptimizationHelper.matchOemGuide("HUAWEI").brandKey)
        assertEquals("stock", BatteryOptimizationHelper.matchOemGuide("Google").brandKey)
        assertEquals(7, BatteryOptimizationHelper.allOemGuides().size)
    }

    private class Phase9FakeApiService : CadenceApiService {
        override suspend fun getHealth(): HealthResponseDto = HealthResponseDto(
            status = "ok",
            service = "cadence",
            version = "0.1.0",
            contractVersion = "1.0.0",
            musicFilterActive = true,
            databaseConfigured = false,
            redisConfigured = false,
        )

        override suspend fun searchCatalog(
            query: String,
            category: String,
            includeMusicVideos: Boolean,
            acceptCodecs: String?,
        ): SearchResponseDto = SearchResponseDto(query = query, filterCategory = category)

        override suspend fun getQuickPicks(limit: Int, acceptCodecs: String?): SearchResponseDto =
            SearchResponseDto(query = "", filterCategory = "quick_picks")

        override suspend fun getFeaturedCatalog(limitPerSection: Int, acceptCodecs: String?): FeaturedResponseDto =
            FeaturedResponseDto(
                sections = listOf(
                    FeaturedSectionDto(
                        id = "sec_playlists",
                        title = "Curated Mixes",
                        kind = "playlists",
                        items = listOf(
                            TrackDto(
                                id = "ytm:PL123",
                                source = SourceType.YOUTUBE_MUSIC,
                                sourceId = "PL123",
                                resultType = ResultType.PLAYLIST,
                                title = "Night Drive",
                                artists = listOf(ArtistRefDto(name = "Cadence Picks")),
                                isAudioOnly = true,
                            ),
                        ),
                    ),
                    FeaturedSectionDto(
                        id = "sec_albums",
                        title = "New Releases",
                        kind = "albums",
                        items = listOf(
                            TrackDto(
                                id = "ytm:MPRE_1",
                                source = SourceType.YOUTUBE_MUSIC,
                                sourceId = "MPRE_1",
                                resultType = ResultType.ALBUM,
                                title = "Midnight Signal",
                                artists = listOf(ArtistRefDto(id = "a1", name = "Kestrel")),
                                isAudioOnly = true,
                            ),
                        ),
                    ),
                    FeaturedSectionDto(
                        id = "sec_tracks",
                        title = "Top Tracks",
                        kind = "tracks",
                        items = listOf(
                            TrackDto(
                                id = "ytm:feat_song_1",
                                source = SourceType.YOUTUBE_MUSIC,
                                sourceId = "feat_song_1",
                                resultType = ResultType.SONG,
                                title = "Glass Horizon",
                                artists = listOf(ArtistRefDto(id = "a2", name = "Vesper")),
                                durationSeconds = 195,
                                isAudioOnly = true,
                            ),
                            TrackDto(
                                id = "non_audio_skip",
                                source = SourceType.YOUTUBE_MUSIC,
                                sourceId = "non_audio_skip",
                                resultType = ResultType.VIDEO,
                                title = "Skipped",
                                isAudioOnly = false,
                            ),
                        ),
                    ),
                ),
            )

        override suspend fun resolveDecorativeClip(trackId: String, maxHeight: Int): ClipResolutionDto {
            if (trackId == "ytm:unsafe_muxed") {
                return ClipResolutionDto(
                    trackId = trackId,
                    sourceId = "unsafe_muxed",
                    videoOnly = false,
                    clipUrl = "https://video.example/muxed.mp4",
                    maxHeight = maxHeight,
                )
            }
            return ClipResolutionDto(
                trackId = trackId,
                sourceId = trackId.removePrefix("ytm:"),
                videoOnly = true,
                clipUrl = "https://video.example/clip_360.webm",
                mimeType = "video/webm",
                width = 640,
                height = 360,
                maxHeight = maxHeight,
                loopStartMs = 0L,
                loopEndMs = 8_000L,
            )
        }

        override suspend fun getTrackMetadata(trackId: String): TrackDto = error("Unused")
        override suspend fun getAlbumDetail(albumId: String): AlbumDetailResponseDto = error("Unused")
        override suspend fun getArtistDetail(artistId: String): ArtistDetailResponseDto = error("Unused")
        override suspend fun getRadioQueue(trackId: String, limit: Int): SearchResponseDto = error("Unused")
        override suspend fun getPlaylist(playlistId: String): PlaylistSummaryDto = error("Unused")
        override suspend fun searchPodcasts(query: String, limit: Int): PodcastSearchResponseDto =
            PodcastSearchResponseDto(query = query)

        override suspend fun getPodcastShow(showId: String, limit: Int): PodcastShowDetailDto = error("Unused")
        override suspend fun getRssPodcastFeed(feedUrl: String): PodcastShowDetailDto = error("Unused")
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
        override suspend fun searchCatalogV1(request: CatalogSearchRequestDto): SearchResponseDto = error("Unused")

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
                sourceId = trackId,
                audioOnly = true,
                streamUrl = "https://stream.example/audio.opus",
                quality = StreamQuality.HIGH,
            )
    }
}
