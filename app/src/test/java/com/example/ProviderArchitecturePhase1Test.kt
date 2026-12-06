package com.example

import com.example.data.local.db.LocalTrackEntity
import com.example.data.local.db.PodcastEpisodeEntity
import com.example.data.local.db.TrackEntity
import com.example.data.provider.CatalogContentType
import com.example.data.provider.CatalogItem
import com.example.data.provider.CatalogTrack
import com.example.data.provider.DeferredRecognitionProvider
import com.example.data.provider.ExternalLinkClassification
import com.example.data.provider.ExternalLinkPolicy
import com.example.data.provider.LocalMediaProvider
import com.example.data.provider.PlaybackAuthorizationMode
import com.example.data.provider.PlaybackDescriptor
import com.example.data.provider.PlaybackDescriptorResult
import com.example.data.provider.PlaybackEngineTarget
import com.example.data.provider.PlaybackProvider
import com.example.data.provider.ProviderCoordinator
import com.example.data.provider.ProviderPolicyStatus
import com.example.data.provider.PublisherRssPodcastFeedProvider
import com.example.data.provider.RecognitionOutcome
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderArchitecturePhase1Test {

    private val sampleLocalFlac = LocalTrackEntity(
        id = "local:101",
        mediaStoreId = 101L,
        contentUri = "content://media/external/audio/media/101",
        title = "Blue in Green",
        artistId = "artist_miles",
        artistName = "Miles Davis",
        albumId = "album_kob",
        albumTitle = "Kind of Blue",
        durationSeconds = 337,
        trackNumber = 3,
        year = 1959,
        mimeType = "audio/flac",
        sampleRateHz = 96_000,
        bitsPerSample = 24,
        bitrateKbps = 2_800,
    )

    private val sampleLocalMp3 = LocalTrackEntity(
        id = "local:102",
        mediaStoreId = 102L,
        contentUri = "content://media/external/audio/media/102",
        title = "Nightfall Sketch",
        artistId = "artist_indie",
        artistName = "Harbor Lights",
        albumId = "album_demo",
        albumTitle = "Evening Tapes",
        durationSeconds = 214,
        trackNumber = 1,
        year = 2025,
        mimeType = "audio/mpeg",
        sampleRateHz = 44_100,
        bitrateKbps = 320,
    )

    @Test
    fun localMediaProvider_worksOfflineAndRoutesLosslessToRustAndCompressedToMedia3() = runTest {
        val localProvider = LocalMediaProvider(
            localTracksProvider = { listOf(sampleLocalFlac, sampleLocalMp3) },
            rustNativeAvailable = { true },
            preferRustForAllFormats = { false },
        )

        val coordinator = ProviderCoordinator(
            catalogProviders = listOf(localProvider),
            playbackProviders = mapOf(localProvider.providerId to localProvider),
        )

        val searchResults = coordinator.searchEnabledCatalogs("Miles")
        assertEquals(1, searchResults.size)
        val flacTrack = searchResults.first()
        assertEquals("local:101", flacTrack.id)
        assertEquals(LocalMediaProvider.PROVIDER_ID, flacTrack.providerId)
        assertEquals(CatalogContentType.MUSIC_TRACK, flacTrack.contentType)

        // Queue entry references stable catalog ID only
        val queueItem = coordinator.enqueue(flacTrack)
        assertEquals(flacTrack.id, queueItem.catalogItemId)
        assertEquals(0, queueItem.positionIndex)

        // Lossless local FLAC routes to Rust native DSP path with effects permitted
        val resolved = coordinator.prepareQueueItem(queueItem)
        assertTrue(resolved is PlaybackDescriptorResult.Ready)
        val descriptor = (resolved as PlaybackDescriptorResult.Ready).descriptor
        assertEquals(PlaybackEngineTarget.RUST_NATIVE_DSP, descriptor.engineTarget)
        assertEquals(PlaybackAuthorizationMode.LOCAL_NATIVE, descriptor.authorizationMode)
        assertTrue(descriptor.effectsPermitted)
        assertTrue(coordinator.playbackState.canApplyAudioEffects)
        assertEquals("Blue in Green", coordinator.playbackState.nowPlayingTitle)

        // Compressed local MP3 routes to Media3 local playback with effects still permitted
        val mp3Track = localProvider.getTrack("local:102")!!
        val mp3QueueItem = coordinator.enqueue(mp3Track)
        val mp3Resolved = coordinator.prepareQueueItem(mp3QueueItem) as PlaybackDescriptorResult.Ready
        assertEquals(PlaybackEngineTarget.MEDIA3_LOCAL, mp3Resolved.descriptor.engineTarget)
        assertTrue(mp3Resolved.descriptor.effectsPermitted)
    }

    @Test
    fun podcastFeedProvider_keepsTemporaryEnclosuresOutOfCatalogModelsAndRoutesToMedia3() = runTest {
        val rssProvider = PublisherRssPodcastFeedProvider { _, _ ->
            val show = UiPodcastShow(
                id = "rss:show1",
                title = "Mastering Notes",
                host = "Studio Desk",
                artworkRes = 0,
                artworkUrl = "https://cdn.publisher.example/art.jpg",
            )
            val episodes = listOf(
                UiPodcastEpisode(
                    id = "rss_ep:valid1",
                    showId = "rss:show1",
                    showTitle = "Mastering Notes",
                    title = "Episode 1: Dynamic Range",
                    durationSeconds = 1800,
                    artworkRes = 0,
                    audioFeedUrl = "https://cdn.publisher.example/episodes/ep1.mp3",
                ),
                UiPodcastEpisode(
                    id = "rss_ep:blocked_yt",
                    showId = "rss:show1",
                    showTitle = "Mastering Notes",
                    title = "Invalid YouTube Link",
                    durationSeconds = 900,
                    artworkRes = 0,
                    audioFeedUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                ),
            )
            show to episodes
        }

        val coordinator = ProviderCoordinator(
            catalogProviders = emptyList(),
            playbackProviders = mapOf(rssProvider.providerId to rssProvider),
            podcastFeedProvider = rssProvider,
        )

        val feedResult = coordinator.loadPodcastFeed("https://feeds.publisher.example/mastering.xml")
        assertTrue(feedResult.isSuccess)
        val (_, episodes) = feedResult.getOrThrow()

        // YouTube enclosure must be filtered out; only valid publisher HTTPS audio enclosure remains
        assertEquals(1, episodes.size)
        val episode = episodes.first()
        assertEquals("rss_ep:valid1", episode.id)
        assertEquals(CatalogContentType.PODCAST_EPISODE, episode.contentType)

        // Verify permanent DB entities and CatalogTrack/PodcastEpisode do not store playback URL fields
        val trackEntityFields = TrackEntity::class.java.declaredFields.map { it.name }.toSet()
        val podcastEntityFields = PodcastEpisodeEntity::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("playbackUri" in trackEntityFields)
        assertFalse("streamUrl" in trackEntityFields)
        assertFalse("audioFeedUrl" in podcastEntityFields)
        assertFalse("playbackUri" in podcastEntityFields)

        val queueItem = coordinator.enqueue(episode)
        val resolved = coordinator.prepareQueueItem(queueItem) as PlaybackDescriptorResult.Ready
        assertEquals(PlaybackEngineTarget.MEDIA3_NETWORK, resolved.descriptor.engineTarget)
        assertEquals(PlaybackAuthorizationMode.AUTHORIZED_NETWORK_STREAM, resolved.descriptor.authorizationMode)
        assertFalse(resolved.descriptor.cachePermitted)
        assertTrue(resolved.descriptor.effectsPermitted)
    }

    @Test
    fun descriptorRefresh_stopsRetryingWhenDeniedOrUnsupported() = runTest {
        var callCount = 0
        val expiringNoRefreshProvider = object : PlaybackProvider {
            override val providerId: String = "remote_no_refresh"

            override suspend fun resolvePlayback(
                item: CatalogItem,
                forceRefresh: Boolean,
            ): PlaybackDescriptorResult {
                callCount += 1
                return if (item.id == "remote:denied") {
                    PlaybackDescriptorResult.AuthorizationDenied(
                        catalogItemId = item.id,
                        reason = "Provider denied authorization (HTTP 403).",
                        retryAllowed = false,
                    )
                } else {
                    PlaybackDescriptorResult.Ready(
                        PlaybackDescriptor(
                            catalogItemId = item.id,
                            providerId = providerId,
                            authorizedUri = "https://cdn.licensed-catalog.example/audio/track.opus",
                            authorizationMode = PlaybackAuthorizationMode.AUTHORIZED_NETWORK_STREAM,
                            engineTarget = PlaybackEngineTarget.MEDIA3_NETWORK,
                            expiresAtEpochMs = 1_000_000L,
                            refreshSupported = false,
                            effectsPermitted = false,
                            cachePermitted = false,
                        ),
                    )
                }
            }
        }

        val coordinator = ProviderCoordinator(
            catalogProviders = emptyList(),
            playbackProviders = mapOf(expiringNoRefreshProvider.providerId to expiringNoRefreshProvider),
        )

        val track = CatalogTrack(
            id = "remote:expiring",
            providerId = "remote_no_refresh",
            providerItemId = "expiring",
            title = "Temporary Stream",
            artist = "Test Artist",
            album = "Test Album",
            durationSeconds = 200,
        )
        val q1 = coordinator.enqueue(track)

        // Initial resolve before expiry succeeds
        val first = coordinator.prepareQueueItem(q1, nowEpochMs = 500_000L)
        assertTrue(first is PlaybackDescriptorResult.Ready)
        assertEquals(1, callCount)
        assertFalse("Provider with effectsPermitted=false must block DSP", coordinator.playbackState.canApplyAudioEffects)

        // After expiry, refreshSupported == false so coordinator stops retrying without re-calling provider
        val expired = coordinator.prepareQueueItem(q1, nowEpochMs = 1_000_000L)
        assertTrue(expired is PlaybackDescriptorResult.Expired)
        assertEquals(1, callCount)
        assertNull(coordinator.playbackState.activeDescriptor)
        assertNotNull(coordinator.playbackState.errorMessage)

        // AuthorizationDenied returns immediately without retry
        val deniedTrack = track.copy(id = "remote:denied", providerItemId = "denied")
        val q2 = coordinator.enqueue(deniedTrack)
        val denied = coordinator.prepareQueueItem(q2, nowEpochMs = 500_000L)
        assertTrue(denied is PlaybackDescriptorResult.AuthorizationDenied)
        assertEquals(2, callCount)
    }

    @Test
    fun externalLinkPolicy_treatsYouTubeLinksAsOfficialExternalOnlyAndRecognitionIsDeferred() = runTest {
        val watchLink = ExternalLinkPolicy.classifyUserSuppliedUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        assertTrue(watchLink is ExternalLinkClassification.OfficialExternalOnly)
        assertEquals("YouTube", (watchLink as ExternalLinkClassification.OfficialExternalOnly).providerLabel)

        val shortLink = ExternalLinkPolicy.classifyUserSuppliedUrl("https://youtu.be/dQw4w9WgXcQ")
        assertTrue(shortLink is ExternalLinkClassification.OfficialExternalOnly)

        val ytmLink = ExternalLinkPolicy.classifyUserSuppliedUrl("https://music.youtube.com/watch?v=dQw4w9WgXcQ")
        assertTrue(ytmLink is ExternalLinkClassification.OfficialExternalOnly)

        val rssLink = ExternalLinkPolicy.classifyUserSuppliedUrl("https://feeds.publisher.example/podcast.xml")
        assertTrue(rssLink is ExternalLinkClassification.PublisherPodcastFeedCandidate)

        val recognition = DeferredRecognitionProvider()
        assertEquals(ProviderPolicyStatus.NEEDS_APPROVAL, recognition.policyStatus)
        val outcome = recognition.recognizePcmSample(ByteArray(32), 44_100)
        assertTrue(outcome is RecognitionOutcome.Deferred)

        val buildConfigFields = BuildConfig::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("YOUTUBE_DATA_API_KEY" in buildConfigFields)
        assertFalse("YOUTUBE_API_KEY" in buildConfigFields)
    }
}
