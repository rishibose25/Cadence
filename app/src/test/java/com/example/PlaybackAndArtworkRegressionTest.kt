package com.example

import android.content.Context
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CacheManager
import com.example.data.local.db.PlaylistEntity
import com.example.data.local.db.PlaylistTrackEntity
import com.example.data.local.db.PodcastEpisodeEntity
import com.example.data.local.db.PodcastShowEntity
import com.example.data.local.db.QueueItemEntity
import com.example.data.local.db.TrackEntity
import com.example.data.local.db.toUiPlaylist
import com.example.data.local.db.toUiPodcastEpisode
import com.example.data.local.db.toUiPodcastShow
import com.example.data.local.db.toUiTrack
import com.example.data.remote.BackendClientFactory
import com.example.playback.CadencePlaybackService
import com.example.playback.MediaItemMapper
import com.example.playback.StreamResolver
import com.example.playback.TracingHttpDataSource
import com.example.ui.model.ArtworkResResolver
import com.example.widget.CadenceWidgetStateStore
import com.example.widget.WidgetPlaybackState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(UnstableApi::class)
class PlaybackAndArtworkRegressionTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        CacheManager.releaseAudioCache()
        CacheManager.clearAudioCache(context)
        CadenceWidgetStateStore.clear(context)
    }

    @After
    fun tearDown() {
        CacheManager.releaseAudioCache()
        CacheManager.clearAudioCache(context)
        CadenceWidgetStateStore.clear(context)
    }

    @Test
    fun lookupMetadataDurationMsFromBackgroundThreadDoesNotThrowWrongThreadException() {
        val controller = Robolectric.buildService(CadencePlaybackService::class.java).create()
        val service = controller.get()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Long?> {
                service.lookupMetadataDurationMs("sample:t1")
            }
            val durationMs = future.get(5, TimeUnit.SECONDS)
            assertEquals(236_000L, durationMs)
        } finally {
            executor.shutdownNow()
            controller.destroy()
        }
    }

    @Test
    fun resolvingSampleTrackOnBackgroundThreadReadsValidWavHeader() {
        val streamResolver = StreamResolver(context)
        val rawHttpFactory = OkHttpDataSource.Factory(BackendClientFactory.streamingOkHttpClient)
        val upstreamFactory = DefaultDataSource.Factory(context, TracingHttpDataSource.Factory(rawHttpFactory))
        val resolvingFactory = ResolvingDataSource.Factory(upstreamFactory) { spec ->
            val trackId = streamResolver.extractTrackId(spec.uri) ?: return@Factory spec
            val resolved = runBlocking { streamResolver.resolve(trackId = trackId, metadataDurationMs = 236_000L) }
            spec.buildUpon().setUri(resolved.uri).build()
        }
        val cachedFactory = CacheManager.buildAudioCacheDataSourceFactory(context, resolvingFactory, maxSizeMb = 128)
        val routingSource = CadencePlaybackService.RoutingCacheDataSource(
            streamResolver = streamResolver,
            uncachedSource = resolvingFactory.createDataSource(),
            cachedSource = cachedFactory.createDataSource(),
        )

        val executor = Executors.newSingleThreadExecutor()
        try {
            val header = executor.submit<String> {
                val spec = DataSpec(streamResolver.buildVirtualUri("sample:t1"))
                val openedLen = routingSource.open(spec)
                assertTrue("Expected non-empty WAV length", openedLen > 44L)
                val buf = ByteArray(12)
                var totalRead = 0
                while (totalRead < buf.size) {
                    val n = routingSource.read(buf, totalRead, buf.size - totalRead)
                    assertTrue("Unexpected EOF reading WAV header", n > 0)
                    totalRead += n
                }
                routingSource.close()
                String(buf, 0, 4, Charsets.US_ASCII) + ":" + String(buf, 8, 4, Charsets.US_ASCII)
            }.get(10, TimeUnit.SECONDS)

            assertEquals("RIFF:WAVE", header)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun staleShiftedDrawableIdsInRoomEntitiesAreHealedToTrueAlbumCovers() {
        // Simulate a Room DB upgraded after adding a drawable shifted R.drawable IDs by -1:
        // sample:t5 ("Trench Bioluminescence") stored R.drawable.ic_widget_previous,
        // sample:t1 ("Rain on Concrete") stored img_album_abyssal_bloom instead of midnight_echo.
        val shiftedT5 = TrackEntity(
            id = "sample:t5",
            source = "local",
            sourceId = "local_5",
            resultType = "song",
            title = "Trench Bioluminescence",
            artistId = "art_abyss",
            artistName = "Vespera",
            albumId = "alb_abyssal",
            albumTitle = "Abyssal Bloom",
            durationSeconds = 267,
            artworkRes = R.drawable.ic_widget_previous,
            artworkUrl = null,
            trackNumber = 1,
            year = 2024,
            qualityLabel = "Local WAV 44.1k",
            credits = "",
            isExplicit = false,
            isLiked = false,
            addedAtMs = 1L,
        ).toUiTrack()
        assertEquals(R.drawable.img_album_abyssal_bloom_1795789384016, shiftedT5.artworkRes)

        val shiftedT1 = TrackEntity(
            id = "sample:t1",
            source = "youtube_music",
            sourceId = "sample_t1",
            resultType = "song",
            title = "Rain on Concrete",
            artistId = "art_kestrel",
            artistName = "Kestrel & The Wires",
            albumId = "alb_midnight",
            albumTitle = "Midnight Echo",
            durationSeconds = 236,
            artworkRes = R.drawable.img_album_abyssal_bloom_1795789384016,
            artworkUrl = null,
            trackNumber = 1,
            year = 2024,
            qualityLabel = "Preview",
            credits = "",
            isExplicit = false,
            isLiked = true,
            addedAtMs = 1L,
        ).toUiTrack()
        assertEquals(R.drawable.img_album_midnight_echo_1795789382133, shiftedT1.artworkRes)

        val queueT3 = QueueItemEntity(
            positionIndex = 0,
            trackId = "sample:t3",
            title = "Corona Halo",
            artistId = "art_solaris",
            artistName = "Maren Vane",
            albumId = "alb_solar",
            albumTitle = "Solar Drift",
            durationSeconds = 214,
            artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
            artworkUrl = null,
            year = 2025,
            qualityLabel = "Preview",
            isExplicit = false,
            addedAtMs = 1L,
        ).toUiTrack()
        assertEquals(R.drawable.img_album_solar_drift_1795789382308, queueT3.artworkRes)

        // Custom non-bundled track with a stale non-artwork icon ID must fall back to a valid album cover.
        val customWithStaleIcon = TrackEntity(
            id = "custom:track_99",
            source = "local",
            sourceId = "track_99",
            resultType = "song",
            title = "Custom Track",
            artistId = "art_custom",
            artistName = "Custom Artist",
            albumId = "alb_custom",
            albumTitle = "Custom Album",
            durationSeconds = 180,
            artworkRes = R.drawable.ic_notif_effects_eq,
            artworkUrl = null,
            trackNumber = 1,
            year = 2025,
            qualityLabel = "Local",
            credits = "",
            isExplicit = false,
            isLiked = false,
            addedAtMs = 1L,
        ).toUiTrack()
        assertTrue(customWithStaleIcon.artworkRes in ArtworkResResolver.VALID_ARTWORK_RES_IDS)

        // Playlist, podcast show, and podcast episode entities with shifted icon IDs are also healed.
        val playlist = PlaylistEntity(
            id = "pl_deep_focus",
            title = "Deep Listening",
            subtitle = "Ambient",
            source = "sample",
            artworkRes = R.drawable.ic_widget_previous,
            createdAtMs = 1L,
            updatedAtMs = 1L,
        ).toUiPlaylist(
            listOf(
                PlaylistTrackEntity(
                    playlistId = "pl_deep_focus",
                    positionIndex = 0,
                    trackId = "sample:t5",
                    title = "Trench Bioluminescence",
                    artistId = "art_abyss",
                    artistName = "Vespera",
                    albumId = "alb_abyssal",
                    albumTitle = "Abyssal Bloom",
                    durationSeconds = 267,
                    artworkRes = R.drawable.ic_widget_previous,
                    artworkUrl = null,
                    year = 2024,
                    qualityLabel = "Local WAV 44.1k",
                    isExplicit = false,
                    addedAtMs = 1L,
                ),
            ),
        )
        assertEquals(R.drawable.img_album_abyssal_bloom_1795789384016, playlist.artworkRes)
        assertEquals(R.drawable.img_album_abyssal_bloom_1795789384016, playlist.tracks.first().artworkRes)

        val podShow = PodcastShowEntity(
            showId = "pod_1",
            title = "Signal & Tape",
            host = "Sound Engineering Weekly",
            description = "",
            artworkRes = R.drawable.ic_widget_previous,
            artworkUrl = null,
            updatedAtMs = 1L,
        ).toUiPodcastShow()
        assertEquals(R.drawable.img_album_velvet_static_1795789382118, podShow.artworkRes)

        val podEp = PodcastEpisodeEntity(
            episodeId = "sample_pod:ep_12",
            showId = "pod_2",
            showTitle = "Modular Conversations",
            title = "Episode 12",
            description = "",
            publishedLabel = "4 days ago",
            durationSeconds = 2710,
            artworkRes = R.drawable.ic_widget_previous,
            artworkUrl = null,
            updatedAtMs = 1L,
        ).toUiPodcastEpisode()
        assertEquals(R.drawable.img_album_solar_drift_1795789382308, podEp.artworkRes)

        // MediaItemMapper and WidgetStateStore also reject stale icon IDs.
        val staleExtras = Bundle().apply {
            putInt(MediaItemMapper.EXTRA_ARTWORK_RES, R.drawable.ic_widget_previous)
            putString(MediaItemMapper.EXTRA_ALBUM_ID, "alb_abyssal")
        }
        val mediaItem = MediaItem.Builder()
            .setMediaId("sample:t5")
            .setMediaMetadata(MediaMetadata.Builder().setTitle("Trench Bioluminescence").setExtras(staleExtras).build())
            .build()
        assertEquals(
            R.drawable.img_album_abyssal_bloom_1795789384016,
            MediaItemMapper.toUiTrack(mediaItem).artworkRes,
        )

        CadenceWidgetStateStore.save(
            context,
            WidgetPlaybackState(
                trackId = "custom:99",
                title = "Widget Track",
                artworkRes = R.drawable.ic_widget_previous,
            ),
        )
        assertEquals(R.drawable.ic_widget_music_note, CadenceWidgetStateStore.load(context).artworkRes)
    }
}
