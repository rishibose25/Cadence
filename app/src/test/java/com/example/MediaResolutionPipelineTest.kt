package com.example

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.test.core.app.ApplicationProvider
import com.example.core.ffi.CadenceEngineBackend
import com.example.core.ffi.RustCoreBridge
import com.example.data.contract.AlbumDetailResponseDto
import com.example.data.contract.ArtistDetailResponseDto
import com.example.data.contract.CatalogSearchRequestDto
import com.example.data.contract.ClipResolutionDto
import com.example.data.contract.FeaturedResponseDto
import com.example.data.contract.HealthResponseDto
import com.example.data.contract.PlaybackModeDto
import com.example.data.contract.PlaybackRefreshRequestDto
import com.example.data.contract.PlaybackResolutionDto
import com.example.data.contract.PlaybackResolutionRequestDto
import com.example.data.contract.PlaybackResolutionStatusDto
import com.example.data.contract.PlaylistSummaryDto
import com.example.data.contract.PodcastSearchResponseDto
import com.example.data.contract.PodcastShowDetailDto
import com.example.data.contract.SearchResponseDto
import com.example.data.contract.SourceType
import com.example.data.contract.StreamQuality
import com.example.data.contract.StreamResolutionDto
import com.example.data.contract.TrackDto
import com.example.data.fake.FakeCatalogRepository
import com.example.data.local.OfflineDownloadManager
import com.example.data.local.db.CadenceDatabase
import com.example.data.local.db.DownloadedTrackEntity
import com.example.data.local.db.LocalTrackEntity
import com.example.data.remote.BackendClientFactory
import com.example.data.remote.CadenceApiService
import com.example.data.repository.CatalogRepository
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.playback.AudioEngineRoute
import com.example.playback.DspSettings
import com.example.playback.InvalidPlaybackUriException
import com.example.playback.MediaResolutionException
import com.example.playback.MediaResolutionState
import com.example.playback.NetworkTransport
import com.example.playback.PlaybackError
import com.example.playback.PlaybackErrorMapper
import com.example.playback.PlaybackLockManager
import com.example.playback.PlaybackPreferencesState
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.PlaybackUriValidator
import com.example.playback.RustAudioPlaybackCoordinator
import com.example.playback.SampleAudioAssetGenerator
import com.example.playback.StreamResolver
import com.example.ui.model.UiTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.HttpException
import java.io.File
import java.io.FileInputStream
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaResolutionPipelineTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        CadenceDiagnosticsLog.init(context)
        CadenceDiagnosticsLog.clear()
        val defaults = PlaybackPreferencesState()
        PlaybackPreferencesStore.setOfflineModeEnabled(false)
        PlaybackPreferencesStore.setWifiQuality(defaults.wifiQuality)
        PlaybackPreferencesStore.setMobileQuality(defaults.mobileQuality)
        RustCoreBridge.setTestEngineBackendOverride(null)
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        shadowOf(audioManager).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    @After
    fun tearDown() {
        RustCoreBridge.setTestEngineBackendOverride(null)
        PlaybackPreferencesStore.setOfflineModeEnabled(false)
        runCatching { CadenceDatabase.getInstance(context).clearAllTables() }
        CadenceDiagnosticsLog.clear()
    }

    @Test
    fun authorizedProvider_resolvesReadyDescriptorAndValidatesHostForMedia3() = runTest {
        val futureExpiry = System.currentTimeMillis() + 3_600_000L
        var observedRequest: PlaybackResolutionRequestDto? = null
        val api = MockPlaybackApiService { req ->
            observedRequest = req
            PlaybackResolutionDto(
                requestId = req.requestId,
                trackId = req.trackId,
                source = req.source,
                sourceId = req.sourceId,
                status = PlaybackResolutionStatusDto.READY,
                playbackMode = PlaybackModeDto.DIRECT_TLS_STREAM,
                audioOnly = true,
                playbackUri = "https://cdn.licensed-catalog.example/tracks/${req.sourceId}.flac?expires=1899999999&signature=opaque_sig",
                mimeType = "audio/flac",
                codec = "flac",
                sampleRateHz = 48_000,
                bitrateKbps = 1411,
                quality = req.quality,
                expiresAtEpochMs = futureExpiry,
                offlinePermitted = false,
                refreshSupported = true,
            )
        }

        val resolver = newResolver(api)
        val state = resolver.resolveTyped("licensed:track_42")

        assertTrue(state is MediaResolutionState.Ready)
        val entry = (state as MediaResolutionState.Ready).entry
        assertEquals(
            "https://cdn.licensed-catalog.example/tracks/track_42.flac?expires=1899999999&signature=opaque_sig",
            entry.uri.toString(),
        )
        assertEquals(AudioEngineRoute.EXOPLAYER_STREAM, entry.engineRoute)
        assertEquals(SourceType.LICENSED_CATALOG, observedRequest?.source)
        assertEquals("track_42", observedRequest?.sourceId)
        assertEquals("licensed:track_42", observedRequest?.trackId)
        assertFalse(entry.offlinePermitted)
        assertTrue(entry.refreshSupported)

        // Calling resolve() again uses bounded in-memory cache without re-querying provider
        assertEquals(1, api.resolveCallCount)
        val cachedEntry = resolver.resolve("licensed:track_42")
        assertEquals(entry.uri, cachedEntry.uri)
        assertEquals(1, api.resolveCallCount)

        resolver.clearCache()
    }

    @Test
    fun metadataOnlySource_returnsUnsupportedSourceWithNoRetries() = runTest {
        val api = MockPlaybackApiService { req ->
            PlaybackResolutionDto(
                requestId = req.requestId,
                trackId = req.trackId,
                source = SourceType.YOUTUBE_MUSIC,
                sourceId = req.sourceId,
                status = PlaybackResolutionStatusDto.UNSUPPORTED_SOURCE,
                playbackMode = PlaybackModeDto.NONE,
                audioOnly = true,
                playbackUri = null,
                quality = req.quality,
                offlinePermitted = false,
                refreshSupported = false,
                errorCode = "metadata_only_source",
                errorMessage = "YouTube Music provides catalog metadata only.",
            )
        }

        val resolver = newResolver(api)
        val ytState = resolver.resolveTyped(
            trackId = "ytm:song_001",
            excludedResolvers = setOf(StreamResolver.RESOLVER_INNERTUBE, StreamResolver.RESOLVER_YTDLP),
        )
        assertTrue(ytState is MediaResolutionState.UnsupportedSource)
        assertEquals(0, api.resolveCallCount)

        val uiError = PlaybackErrorMapper.fromResolutionState(ytState)
        assertTrue(uiError is PlaybackError.UnsupportedSource)
        assertFalse(uiError!!.canRetry)

        val backendMetadataState = resolver.resolveTyped("licensed:metadata_only_item")
        assertTrue(backendMetadataState is MediaResolutionState.UnsupportedSource)
        assertEquals(1, api.resolveCallCount)
    }

    @Test
    fun http401And403_returnNotAuthorizedWithZeroRetryLoop() = runTest {
        for (statusCode in listOf(401, 403)) {
            val api = MockPlaybackApiService { _ ->
                val rawResponse = Response.Builder()
                    .request(Request.Builder().url("https://api.cadence.test/playback/resolve").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(statusCode)
                    .message("Denied")
                    .body("""{"error":"denied"}""".toResponseBody("application/json".toMediaType()))
                    .build()
                throw HttpException(retrofit2.Response.error<PlaybackResolutionDto>(statusCode, rawResponse.body!!))
            }

            val resolver = newResolver(api)
            val state = resolver.resolveTyped("licensed:restricted_$statusCode")
            assertTrue("Expected NotAuthorized for HTTP $statusCode", state is MediaResolutionState.NotAuthorized)
            assertEquals("Zero retry attempts expected on HTTP $statusCode", 1, api.resolveCallCount)

            val uiError = PlaybackErrorMapper.fromResolutionState(state)
            assertTrue(uiError is PlaybackError.NotAuthorized)
            assertFalse(uiError!!.canRetry)

            val exception = PlaybackException(
                "HTTP $statusCode",
                MediaResolutionException(state),
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            )
            assertFalse(PlaybackErrorMapper.isRecoverableHttpExpiry(exception))
            assertTrue(PlaybackErrorMapper.isAuthorizationDeniedCause(exception.errorCode, exception.cause))
        }

        val directHttp401 = HttpDataSource.InvalidResponseCodeException(
            401,
            "Unauthorized",
            null,
            emptyMap(),
            androidx.media3.datasource.DataSpec(Uri.parse("https://cdn.licensed-catalog.example/audio.flac")),
            ByteArray(0),
        )
        assertFalse(PlaybackErrorMapper.isRecoverableCause(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, directHttp401))
        val mapped401 = PlaybackErrorMapper.mapErrorCode(
            errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            errorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
            cause = directHttp401,
            backendUrl = "https://10.0.2.2:8443",
        )
        assertTrue(mapped401 is PlaybackError.NotAuthorized)
        assertFalse(mapped401.canRetry)
    }

    @Test
    fun expiredDescriptor_refreshesOnlyThroughDocumentedRefreshFlag() = runTest {
        val futureExpiry = System.currentTimeMillis() + 1_800_000L
        val observedRefreshFlags = mutableListOf<Boolean>()
        val api = MockPlaybackApiService { req ->
            observedRefreshFlags.add(req.refresh)
            if (!req.refresh) {
                PlaybackResolutionDto(
                    requestId = req.requestId,
                    trackId = req.trackId,
                    source = req.source,
                    sourceId = req.sourceId,
                    status = PlaybackResolutionStatusDto.EXPIRED,
                    playbackMode = PlaybackModeDto.NONE,
                    quality = req.quality,
                    refreshSupported = true,
                    errorCode = "descriptor_expired",
                    errorMessage = "Descriptor expired",
                )
            } else {
                PlaybackResolutionDto(
                    requestId = req.requestId,
                    trackId = req.trackId,
                    source = req.source,
                    sourceId = req.sourceId,
                    status = PlaybackResolutionStatusDto.READY,
                    playbackMode = PlaybackModeDto.DIRECT_TLS_STREAM,
                    playbackUri = "https://cdn.licensed-catalog.example/tracks/refreshed.opus",
                    mimeType = "audio/webm",
                    codec = "opus",
                    bitrateKbps = 160,
                    expiresAtEpochMs = futureExpiry,
                    refreshSupported = true,
                )
            }
        }

        val resolver = newResolver(api)
        val resolved = resolver.resolve("licensed:exp_01")
        assertEquals("https://cdn.licensed-catalog.example/tracks/refreshed.opus", resolved.uri.toString())
        assertEquals(listOf(false, true), observedRefreshFlags)
    }

    @Test
    fun invalidAndSsrfPlaybackHosts_areRejectedBeforeMedia3() = runTest {
        val allowed = setOf("cdn.licensed-catalog.example")
        val badUris = listOf(
            "http://cdn.licensed-catalog.example/audio.flac",
            "https://127.0.0.1/audio.flac",
            "https://169.254.169.254/latest/meta-data",
            "https://10.0.0.5/audio.flac",
            "https://localhost/audio.flac",
            "https://audio.internal/stream.flac",
            "https://user:secret@cdn.licensed-catalog.example/audio.flac",
            "https://cdn.licensed-catalog.example:8443/audio.flac",
            "https://evil.untrusted.example/audio.flac",
        )
        for (bad in badUris) {
            var rejected = false
            try {
                PlaybackUriValidator.validateAuthorizedHttpsUri(bad, allowed)
            } catch (_: InvalidPlaybackUriException) {
                rejected = true
            }
            assertTrue("Expected PlaybackUriValidator to reject $bad", rejected)
        }

        val api = MockPlaybackApiService { req ->
            PlaybackResolutionDto(
                requestId = req.requestId,
                trackId = req.trackId,
                source = req.source,
                sourceId = req.sourceId,
                status = PlaybackResolutionStatusDto.READY,
                playbackMode = PlaybackModeDto.DIRECT_TLS_STREAM,
                playbackUri = "https://169.254.169.254/internal/audio.flac",
                expiresAtEpochMs = System.currentTimeMillis() + 60_000L,
            )
        }

        val resolver = newResolver(api)
        val state = resolver.resolveTyped("licensed:ssrf_01")
        assertTrue(state is MediaResolutionState.Unavailable)
        assertEquals("invalid_playback_host", (state as MediaResolutionState.Unavailable).errorCode)
    }

    @Test
    fun secretAndSignedUrlParameters_areRedactedFromLogsAndHttpInterceptor() {
        val rawLine =
            "GET https://cdn.licensed-catalog.example/track.flac?X-Amz-Signature=deadbeef999&" +
                "X-Amz-Credential=AKIATEST/20261201&Expires=1800000000&sig=sigval123&token=tok_secret " +
                "Authorization: Bearer jwt_secret_token cookie=SESS=cook_val"
        val sanitized = CadenceDiagnosticsLog.redactSensitive(rawLine)
        assertFalse(sanitized.contains("deadbeef999"))
        assertFalse(sanitized.contains("AKIATEST"))
        assertFalse(sanitized.contains("sigval123"))
        assertFalse(sanitized.contains("tok_secret"))
        assertFalse(sanitized.contains("jwt_secret_token"))
        assertFalse(sanitized.contains("cook_val"))
        assertTrue(sanitized.contains("[REDACTED]"))

        val baseClient = BackendClientFactory.createOkHttpClient(isDebug = true)
        val client = baseClient.newBuilder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val request = Request.Builder()
            .url("https://cdn.licensed-catalog.example/audio?sig=hidden_sig&token=hidden_tok")
            .header("Authorization", "Bearer top_secret_bearer")
            .header("Cookie", "session=top_secret_cookie")
            .build()
        client.newCall(request).execute().close()

        val logged = CadenceDiagnosticsLog.snapshot().joinToString("\n") { it.message }
        assertTrue(logged.contains("https://cdn.licensed-catalog.example/audio"))
        assertFalse(logged.contains("hidden_sig"))
        assertFalse(logged.contains("hidden_tok"))
        assertFalse(logged.contains("top_secret_bearer"))
        assertFalse(logged.contains("top_secret_cookie"))
        assertTrue(logged.contains("[REDACTED]"))
    }

    @Test
    fun localLosslessContentUri_stagesSafelyAndRoutesThroughRustUniFfiCoordinator() = runTest {
        val commandsObserved = mutableListOf<String>()
        var probedPath: String? = null
        val testBackend = object : CadenceEngineBackend {
            override fun helloJson(caller: String): String =
                """{"engine_name":"cadence-core","engine_version":"0.1.0","target_arch":"x86_64","page_alignment_bytes":16384,"greeting":"ok"}"""

            override fun probeAudioJson(path: String): String {
                probedPath = path
                return """{"path":"$path","codec":"WAV","sample_rate_hz":44100,"bits_per_sample":16,"channels":2,"duration_ms":12000,"is_lossless":true}"""
            }

            override fun engineCommandJson(cmdJson: String): String {
                commandsObserved.add(cmdJson)
                return """{"is_active":true,"is_playing":true,"track_id":"local:ms_wav_1","file_path":"$probedPath","position_ms":0,"duration_ms":12000,"codec":"WAV","sample_rate_hz":44100,"bits_per_sample":16,"is_bit_perfect_usb":false,"quality_badge":"WAV 16/44.1 · Oboe"}"""
            }
        }
        RustCoreBridge.setTestEngineBackendOverride(testBackend)

        val sampleFile = File(
            requireNotNull(SampleAudioAssetGenerator.ensureSampleAudioUri(context, "sample:t5").path),
        )
        val contentUri = Uri.parse("content://media/external/audio/media/9042")
        shadowOf(context.contentResolver).registerInputStream(contentUri, FileInputStream(sampleFile))

        val db = CadenceDatabase.getInstance(context)
        db.localTrackDao().upsertAll(
            listOf(
                LocalTrackEntity(
                    id = "local:ms_wav_1",
                    mediaStoreId = 9042L,
                    contentUri = contentUri.toString(),
                    title = "Master Studio WAV",
                    artistId = "local_art_1",
                    artistName = "Studio Ensemble",
                    albumId = "local_alb_1",
                    albumTitle = "Master Sessions",
                    durationSeconds = 12,
                    mimeType = "audio/wav",
                    sampleRateHz = 44_100,
                    bitsPerSample = 16,
                    qualityLabel = "WAV 16/44.1",
                ),
            ),
        )

        val resolver = newResolver(MockPlaybackApiService { error("Remote API must not be called for local file") })
        val resolved = resolver.resolve("local:ms_wav_1")

        assertEquals(AudioEngineRoute.RUST_SYMPHONIA_OBOE, resolved.engineRoute)
        val stagedLocalPath = requireNotNull(resolved.localFilePath)
        assertTrue(File(stagedLocalPath).exists())

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val coordinator = RustAudioPlaybackCoordinator(
            context = context,
            scope = scope,
            lockManager = PlaybackLockManager(context),
            onTrackCompleted = {},
            onFocusPauseRequested = {},
        )
        val startResult = coordinator.startLocalTrack(
            trackId = "local:ms_wav_1",
            filePath = stagedLocalPath,
            startPositionMs = 0L,
            dspSettings = DspSettings(),
            nextTrackCandidate = null,
        )
        assertTrue(
            "Expected RustAudioPlaybackCoordinator.startLocalTrack to succeed: ${startResult.exceptionOrNull()}",
            startResult.isSuccess,
        )
        assertTrue(coordinator.isNativeActive)
        assertEquals(stagedLocalPath, probedPath)
        assertTrue(commandsObserved.any { it.contains("\"op\":\"play\"") })

        coordinator.stop()
        scope.cancel()
        resolver.clearCache()
        assertFalse(File(stagedLocalPath).exists())
    }

    @Test
    fun kotlinHandlesEveryTypedResolutionStateAndOfflineDownloadGate() = runTest {
        val futureExpiry = System.currentTimeMillis() + 600_000L
        var mode = PlaybackResolutionStatusDto.READY
        val api = MockPlaybackApiService { req ->
            when (mode) {
                PlaybackResolutionStatusDto.READY -> PlaybackResolutionDto(
                    requestId = req.requestId,
                    trackId = req.trackId,
                    source = req.source,
                    sourceId = req.sourceId,
                    status = PlaybackResolutionStatusDto.READY,
                    playbackMode = PlaybackModeDto.DIRECT_TLS_STREAM,
                    playbackUri = "https://cdn.licensed-catalog.example/tracks/all_states.flac",
                    mimeType = "audio/flac",
                    codec = "flac",
                    bitrateKbps = 1411,
                    expiresAtEpochMs = futureExpiry,
                    offlinePermitted = false,
                )
                PlaybackResolutionStatusDto.NOT_AUTHORIZED -> PlaybackResolutionDto(
                    requestId = req.requestId,
                    trackId = req.trackId,
                    source = req.source,
                    sourceId = req.sourceId,
                    status = PlaybackResolutionStatusDto.NOT_AUTHORIZED,
                    errorMessage = "Subscription required.",
                )
                PlaybackResolutionStatusDto.UNAVAILABLE -> PlaybackResolutionDto(
                    requestId = req.requestId,
                    trackId = req.trackId,
                    source = req.source,
                    sourceId = req.sourceId,
                    status = PlaybackResolutionStatusDto.UNAVAILABLE,
                    errorMessage = "Track unavailable in this region.",
                )
                PlaybackResolutionStatusDto.UNSUPPORTED_SOURCE -> PlaybackResolutionDto(
                    requestId = req.requestId,
                    trackId = req.trackId,
                    source = req.source,
                    sourceId = req.sourceId,
                    status = PlaybackResolutionStatusDto.UNSUPPORTED_SOURCE,
                    errorMessage = "Metadata-only source.",
                )
                PlaybackResolutionStatusDto.EXPIRED -> PlaybackResolutionDto(
                    requestId = req.requestId,
                    trackId = req.trackId,
                    source = req.source,
                    sourceId = req.sourceId,
                    status = PlaybackResolutionStatusDto.EXPIRED,
                    refreshSupported = true,
                    errorMessage = "Playback URL expired.",
                )
                PlaybackResolutionStatusDto.NETWORK_FAILURE -> throw IOException("Socket timeout")
            }
        }

        val resolver = newResolver(api)

        mode = PlaybackResolutionStatusDto.READY
        val readyState = resolver.resolveTyped("licensed:state_ready")
        assertTrue(readyState is MediaResolutionState.Ready)
        assertNull(PlaybackErrorMapper.fromResolutionState(readyState))

        // Verify OfflineDownloadManager blocks downloading when offlinePermitted == false
        val downloadManager = OfflineDownloadManager(
            context = context,
            db = CadenceDatabase.getInstance(context),
            streamResolver = resolver,
        )
        val track = UiTrack(
            id = "licensed:state_ready",
            title = "Licensed Track",
            artistId = "art_1",
            artistName = "Artist",
            albumId = "alb_1",
            albumTitle = "Album",
            durationSeconds = 200,
            artworkRes = FakeCatalogRepository.tracks.first().artworkRes,
        )
        val dlResult = downloadManager.executeDownloadForTrack(track)
        assertTrue(dlResult.isFailure)
        val stored = CadenceDatabase.getInstance(context).downloadedTrackDao().getByTrackId(track.id)
        assertEquals(DownloadedTrackEntity.STATUS_FAILED, stored?.status)
        assertTrue(stored?.errorMessage?.contains("not permitted", ignoreCase = true) == true)

        mode = PlaybackResolutionStatusDto.NOT_AUTHORIZED
        val authState = resolver.resolveTyped("licensed:state_auth")
        assertTrue(authState is MediaResolutionState.NotAuthorized)
        assertTrue(PlaybackErrorMapper.fromResolutionState(authState) is PlaybackError.NotAuthorized)

        mode = PlaybackResolutionStatusDto.UNAVAILABLE
        val unavailState = resolver.resolveTyped("licensed:state_unavail")
        assertTrue(unavailState is MediaResolutionState.Unavailable)
        assertTrue(PlaybackErrorMapper.fromResolutionState(unavailState) is PlaybackError.SourceUnavailable)

        mode = PlaybackResolutionStatusDto.UNSUPPORTED_SOURCE
        val unsupportedState = resolver.resolveTyped(
            trackId = "ytm:state_unsupported",
            excludedResolvers = setOf(StreamResolver.RESOLVER_INNERTUBE, StreamResolver.RESOLVER_YTDLP),
        )
        assertTrue(unsupportedState is MediaResolutionState.UnsupportedSource)
        assertTrue(PlaybackErrorMapper.fromResolutionState(unsupportedState) is PlaybackError.UnsupportedSource)

        mode = PlaybackResolutionStatusDto.EXPIRED
        val expiredState = resolver.resolveTyped("licensed:state_expired")
        assertTrue(expiredState is MediaResolutionState.Expired)
        assertTrue(PlaybackErrorMapper.fromResolutionState(expiredState) is PlaybackError.StreamExpired)

        mode = PlaybackResolutionStatusDto.NETWORK_FAILURE
        val networkState = resolver.resolveTyped("licensed:state_network")
        assertTrue(networkState is MediaResolutionState.NetworkFailure)
        val netErr = PlaybackErrorMapper.fromResolutionState(networkState)
        assertTrue(netErr is PlaybackError.NetworkUnavailable)
        assertTrue(netErr!!.canRetry)
    }

    private fun newResolver(api: CadenceApiService): StreamResolver =
        StreamResolver(
            context = context,
            catalogRepository = CatalogRepository { api },
            allowedHostsProvider = { setOf("cdn.licensed-catalog.example", "audio.licensed-catalog.example") },
            transportProvider = { NetworkTransport.WIFI_UNMETERED },
        )

    private class MockPlaybackApiService(
        private val onResolve: (PlaybackResolutionRequestDto) -> PlaybackResolutionDto,
    ) : CadenceApiService {
        var resolveCallCount = 0
            private set

        override suspend fun resolvePlayback(
            request: PlaybackResolutionRequestDto,
            authorization: String?,
        ): PlaybackResolutionDto {
            resolveCallCount += 1
            return onResolve(request)
        }

        override suspend fun getHealth(): HealthResponseDto = error("Unused")
        override suspend fun searchCatalog(
            query: String,
            category: String,
            includeMusicVideos: Boolean,
            acceptCodecs: String?,
        ): SearchResponseDto = error("Unused")
        override suspend fun getQuickPicks(limit: Int, acceptCodecs: String?): SearchResponseDto = error("Unused")
        override suspend fun getFeaturedCatalog(limitPerSection: Int, acceptCodecs: String?): FeaturedResponseDto = error("Unused")
        override suspend fun resolveDecorativeClip(trackId: String, maxHeight: Int): ClipResolutionDto = error("Unused")
        override suspend fun getTrackMetadata(trackId: String): TrackDto = error("Unused")
        override suspend fun getAlbumDetail(albumId: String): AlbumDetailResponseDto = error("Unused")
        override suspend fun getArtistDetail(artistId: String): ArtistDetailResponseDto = error("Unused")
        override suspend fun getRadioQueue(trackId: String, limit: Int): SearchResponseDto = error("Unused")
        override suspend fun getPlaylist(playlistId: String): PlaylistSummaryDto = error("Unused")
        override suspend fun searchPodcasts(query: String, limit: Int): PodcastSearchResponseDto = error("Unused")
        override suspend fun getPodcastShow(showId: String, limit: Int): PodcastShowDetailDto = error("Unused")
        override suspend fun getRssPodcastFeed(feedUrl: String): PodcastShowDetailDto = error("Unused")
        override suspend fun searchYtdlp(
            query: String,
            kind: String,
            limit: Int,
            sort: String,
            acceptCodecs: String?,
            authorization: String?,
        ): com.example.data.contract.YtdlpSearchResponseDto = error("Unused")
        override suspend fun resolveYtdlpMetadata(
            videoId: String,
            metadataOnly: Boolean,
            kind: String,
            quality: String,
            acceptCodecs: String?,
            authorization: String?,
            requestId: String,
        ): com.example.data.contract.YtdlpResolvedStreamDto = error("Unused")
        override suspend fun probeYtdlpStream(
            videoId: String,
            kind: String,
            quality: String,
            acceptCodecs: String?,
            rangeHeader: String?,
            authorization: String?,
            requestId: String,
        ): retrofit2.Response<Unit> = error("Unused")
        override suspend fun getYtdlpPodcastEpisodes(
            playlistId: String,
            limit: Int,
            authorization: String?,
            requestId: String,
        ): com.example.data.contract.YtdlpEpisodeListResponseDto = error("Unused")
        override suspend fun searchInnerTube(
            query: String,
            kind: String,
            limit: Int,
            sort: String,
            authorization: String?,
            requestId: String,
        ): com.example.data.contract.YtdlpSearchResponseDto = error("Unused")
        override suspend fun getInnerTubeQuickPicks(
            limit: Int,
            authorization: String?,
            requestId: String,
        ): com.example.data.contract.YtdlpSearchResponseDto = error("Unused")
        override suspend fun getInnerTubeRadioQueue(
            videoId: String,
            limit: Int,
            authorization: String?,
            requestId: String,
        ): com.example.data.contract.YtdlpSearchResponseDto = error("Unused")
        override suspend fun resolveInnerTubeMetadata(
            videoId: String,
            metadataOnly: Boolean,
            kind: String,
            quality: String,
            acceptCodecs: String?,
            authorization: String?,
            requestId: String,
        ): com.example.data.contract.YtdlpResolvedStreamDto = error("Unused")
        override suspend fun probeInnerTubeStream(
            videoId: String,
            kind: String,
            quality: String,
            acceptCodecs: String?,
            rangeHeader: String?,
            authorization: String?,
            requestId: String,
        ): retrofit2.Response<Unit> = error("Unused")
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
        ): StreamResolutionDto = error("Unused")
    }
}
