package com.example

import androidx.media3.common.PlaybackException
import com.example.core.ffi.CadenceEngineBackend
import com.example.core.ffi.NativeBridgeResult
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
import com.example.data.local.PersistedPreferencesSnapshot
import com.example.data.remote.BackendClientFactory
import com.example.data.remote.CadenceApiService
import com.example.data.repository.CatalogRepository
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.playback.InvalidPlaybackUriException
import com.example.playback.MediaResolutionException
import com.example.playback.MediaResolutionState
import com.example.playback.PlaybackError
import com.example.playback.PlaybackErrorMapper
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.PlaybackUriValidator
import com.example.playback.ResolutionStrategy
import com.example.updater.ExtractorRulesManifest
import com.example.updater.ExtractorRulesManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class Phase11bResolverOrchestrationTest {

    @After
    fun tearDown() {
        RustCoreBridge.setTestEngineBackendOverride(null)
        PlaybackPreferencesStore.setResolutionStrategy(ResolutionStrategy.SERVER_FIRST)
        CadenceDiagnosticsLog.clear()
    }

    @Test
    fun playbackUriValidator_enforcesHttpsAndBlocksSsrfHosts() {
        val allowed = setOf("cdn.licensed-catalog.example", "audio.licensed-catalog.example")
        val accepted = PlaybackUriValidator.validateAuthorizedHttpsUri(
            "https://cdn.licensed-catalog.example/tracks/song_1.flac?expires=1899999999&signature=opaque",
            allowed,
        )
        assertTrue(accepted.startsWith("https://cdn.licensed-catalog.example/"))

        val rejected = listOf(
            "http://cdn.licensed-catalog.example/song.flac",
            "https://127.0.0.1/song.flac",
            "https://169.254.169.254/latest/meta-data",
            "https://10.0.0.1/song.flac",
            "https://localhost/song.flac",
            "https://internal.local/song.flac",
            "https://user:pass@cdn.licensed-catalog.example/song.flac",
            "https://cdn.licensed-catalog.example:8443/song.flac",
            "https://untrusted.other.example/song.flac",
        )
        for (uri in rejected) {
            var threw = false
            try {
                PlaybackUriValidator.validateAuthorizedHttpsUri(uri, allowed)
            } catch (_: InvalidPlaybackUriException) {
                threw = true
            }
            assertTrue("Expected InvalidPlaybackUriException for $uri", threw)
        }
    }

    @Test
    fun playbackErrorMapper_treats401And403AsNonRetryAndMapsTypedStates() {
        assertFalse(PlaybackErrorMapper.isRecoverableStatusCode(401))
        assertFalse(PlaybackErrorMapper.isRecoverableStatusCode(403))
        assertTrue(PlaybackErrorMapper.isRecoverableStatusCode(410))

        for (code in listOf(401, 403)) {
            val cause = IOException("Unexpected response code $code")
            assertFalse(
                PlaybackErrorMapper.isRecoverableCause(
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                    cause,
                ),
            )
            assertTrue(
                PlaybackErrorMapper.isAuthorizationDeniedCause(
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                    cause,
                ),
            )
            val mapped = PlaybackErrorMapper.mapErrorCode(
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                errorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
                cause = cause,
                backendUrl = "https://10.0.2.2:8443",
            )
            assertTrue(mapped is PlaybackError.NotAuthorized)
            assertFalse(mapped.canRetry)
        }

        val authState = MediaResolutionState.NotAuthorized(trackId = "licensed:1")
        val authErr = PlaybackErrorMapper.fromResolutionState(authState)
        assertTrue(authErr is PlaybackError.NotAuthorized)
        assertFalse(authErr!!.canRetry)
        assertTrue(
            PlaybackErrorMapper.isAuthorizationDeniedCause(
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                MediaResolutionException(authState),
            ),
        )

        val unsupportedErr = PlaybackErrorMapper.fromResolutionState(
            MediaResolutionState.UnsupportedSource(trackId = "ytm:abc"),
        )
        assertTrue(unsupportedErr is PlaybackError.UnsupportedSource)
        assertFalse(unsupportedErr!!.canRetry)

        val unavailErr = PlaybackErrorMapper.fromResolutionState(
            MediaResolutionState.Unavailable(trackId = "licensed:missing"),
        )
        assertTrue(unavailErr is PlaybackError.SourceUnavailable)
        assertFalse(unavailErr!!.canRetry)

        val expiredErr = PlaybackErrorMapper.fromResolutionState(
            MediaResolutionState.Expired(trackId = "licensed:exp", refreshSupported = true),
        )
        assertTrue(expiredErr is PlaybackError.StreamExpired)
        assertTrue(expiredErr!!.canRetry)

        assertNull(
            PlaybackErrorMapper.fromResolutionState(
                MediaResolutionState.UnsupportedSource(trackId = "ytm:x"),
            )?.takeIf { it.canRetry },
        )
    }

    @Test
    fun resolutionStrategySnapshot_serializesAndParsesCleanly() {
        val snapshot = PersistedPreferencesSnapshot(
            resolutionStrategy = ResolutionStrategy.LOCAL_OR_AUTHORIZED.name,
        )
        val strategy = ResolutionStrategy.entries.firstOrNull {
            it.name == snapshot.resolutionStrategy || it.serializedName == snapshot.resolutionStrategy
        } ?: ResolutionStrategy.SERVER_FIRST
        assertEquals(ResolutionStrategy.LOCAL_OR_AUTHORIZED, strategy)

        PlaybackPreferencesStore.setResolutionStrategy(strategy)
        assertEquals(ResolutionStrategy.LOCAL_OR_AUTHORIZED, PlaybackPreferencesStore.state.value.resolutionStrategy)

        val fallbackSnapshot = PersistedPreferencesSnapshot(resolutionStrategy = "unknown_mode")
        val resolvedFallback = ResolutionStrategy.entries.firstOrNull {
            it.name == fallbackSnapshot.resolutionStrategy ||
                it.serializedName == fallbackSnapshot.resolutionStrategy
        } ?: ResolutionStrategy.SERVER_FIRST
        assertEquals(ResolutionStrategy.SERVER_FIRST, resolvedFallback)
    }

    @Test
    fun diagnosticsAndBackendRedaction_stripsSignedParamsAndAuthTokens() {
        val rawUrl =
            "https://cdn.licensed-catalog.example/track.flac?sig=secretSig&X-Amz-Signature=deadbeef&" +
                "X-Amz-Credential=AKIAKEY/20261202&X-Goog-Signature=gcp123&Key-Pair-Id=KPID1&" +
                "Policy=pol99&Expires=1899999999&token=tok_abc&codec=flac"
        val redactedUrl = BackendClientFactory.redactSensitiveUrl(rawUrl)
        assertFalse(redactedUrl.contains("secretSig"))
        assertFalse(redactedUrl.contains("deadbeef"))
        assertFalse(redactedUrl.contains("AKIAKEY"))
        assertFalse(redactedUrl.contains("gcp123"))
        assertFalse(redactedUrl.contains("KPID1"))
        assertFalse(redactedUrl.contains("pol99"))
        assertFalse(redactedUrl.contains("1899999999"))
        assertFalse(redactedUrl.contains("tok_abc"))
        assertTrue(redactedUrl.contains("codec=flac"))

        val redactedLine = CadenceDiagnosticsLog.redactSensitive(
            "Authorization: Bearer jwt_secret Cookie: SID=cook123 $rawUrl",
        )
        assertFalse(redactedLine.contains("jwt_secret"))
        assertFalse(redactedLine.contains("cook123"))
        assertFalse(redactedLine.contains("secretSig"))
        assertTrue(redactedLine.contains("[REDACTED]"))
    }

    @Test
    fun rustCoreBridgeOverride_supportsHandshakeProbeAndEngineCommands() {
        val fakeBackend = object : CadenceEngineBackend {
            override fun helloJson(caller: String): String =
                """{"engine_name":"cadence-core","engine_version":"0.1.0","target_arch":"aarch64","page_alignment_bytes":16384,"greeting":"ok"}"""

            override fun probeAudioJson(path: String): String =
                """{"codec":"FLAC","sample_rate_hz":96000,"channels":2,"bits_per_sample":24,"duration_ms":210000,"is_lossless":true}"""

            override fun engineCommandJson(cmdJson: String): String =
                """{"is_playing":true,"is_active":true,"track_id":"local:hi_res","position_ms":0,"duration_ms":210000,"output_sample_rate_hz":96000,"is_exclusive_mode":true,"is_bit_perfect_usb":true,"is_resampled":false,"quality_badge":"FLAC 24/96"}"""
        }
        RustCoreBridge.setTestEngineBackendOverride(fakeBackend)

        assertTrue(RustCoreBridge.isNativeLibraryLoaded())
        val hello = RustCoreBridge.helloRustCore("Phase11bTest")
        assertTrue(hello is NativeBridgeResult.Connected)
        assertEquals(16384L, (hello as NativeBridgeResult.Connected).handshake.pageAlignmentBytes)

        val probe = RustCoreBridge.probeAudioFile("/tmp/test.flac").getOrThrow()
        assertEquals("FLAC", probe.codec)
        assertEquals(96_000, probe.sampleRateHz)
        assertTrue(probe.isLossless)

        val status = RustCoreBridge.playLocalFile(
            trackId = "local:hi_res",
            filePath = "/tmp/test.flac",
            startPositionMs = 0L,
            preferredSampleRateHz = 96_000,
            requestExclusive = true,
            isBitPerfectUsb = true,
        ).getOrThrow()
        assertTrue(status.isPlaying)
        assertTrue(status.isBitPerfectUsb)
        assertEquals("FLAC 24/96", status.qualityBadge)
    }

    @Test
    fun extractorRulesManifest_canonicalSha256DetectsHostTampering() {
        val base = ExtractorRulesManifest(
            extractorId = "authorized_provider_policy",
            bundleVersion = 20261202,
            clientName = "CADENCE_OFFICIAL",
            clientVersion = "0.1.0",
            audioItagPreference = listOf(251, 140),
            streamUrlHosts = listOf("cdn.licensed-catalog.example"),
        )
        val digest = ExtractorRulesManager.computeCanonicalSha256(base)
        val signed = base.copy(sha256 = digest)
        assertEquals(digest, ExtractorRulesManager.computeCanonicalSha256(signed))

        val tamperedHost = signed.copy(streamUrlHosts = listOf("evil.untrusted.example"))
        assertFalse(digest == ExtractorRulesManager.computeCanonicalSha256(tamperedHost))
    }

    @Test
    fun providerBearerToken_vaultHasNoYtMusicCookieKeysAndRedactsLogs() {
        assertTrue(com.example.security.KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN.isNotBlank())
        assertTrue(com.example.security.KeystoreTokenVault.KEY_LICENSED_PROVIDER_LABEL.isNotBlank())
        assertTrue(com.example.security.KeystoreTokenVault.KEY_YTDLP_API_TOKEN.isNotBlank())
        assertFalse(
            com.example.security.KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN ==
                com.example.security.KeystoreTokenVault.KEY_YTDLP_API_TOKEN,
        )

        val logLine = "Authorization: Bearer prov_tok_12345 url=https://cdn.licensed-catalog.example/audio.flac?sig=xyz"
        val redacted = CadenceDiagnosticsLog.redactSensitive(logLine)
        assertFalse(redacted.contains("prov_tok_12345"))
        assertFalse(redacted.contains("xyz"))
        assertTrue(redacted.contains("[REDACTED]"))

        val standaloneBearer = CadenceDiagnosticsLog.redactSensitive("token header Bearer prov_tok_12345")
        assertFalse(standaloneBearer.contains("prov_tok_12345"))
        assertTrue(standaloneBearer.contains("Bearer [REDACTED]"))
    }

    @Test
    fun playbackRefreshRequestDto_serializesAndDeserializesRoundTrip() {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        val req = PlaybackRefreshRequestDto(
            source = SourceType.LICENSED_CATALOG,
            sourceId = "track_123",
            trackId = "licensed:track_123",
            requestId = "req_abcdef123",
            quality = StreamQuality.BEST,
            acceptCodecs = listOf("opus", "aac"),
            allowTranscode = false,
            preferredCodec = "opus",
        )
        val encoded = json.encodeToString(req)
        assertTrue(encoded.contains("\"source\":\"licensed_catalog\""))
        assertTrue(encoded.contains("\"source_id\":\"track_123\""))
        assertTrue(encoded.contains("\"track_id\":\"licensed:track_123\""))
        assertTrue(encoded.contains("\"request_id\":\"req_abcdef123\""))
        assertTrue(encoded.contains("\"quality\":\"best\""))
        assertTrue(encoded.contains("\"preferred_codec\":\"opus\""))

        val decoded = json.decodeFromString<PlaybackRefreshRequestDto>(encoded)
        assertEquals(req, decoded)
    }

    @Test
    fun catalogSearchRequestDto_serializesAndDeserializesRoundTrip() {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        val req = CatalogSearchRequestDto(
            query = "Miles Davis",
            category = "albums",
            includeMusicVideos = false,
            acceptCodecs = "opus,aac",
        )
        val encoded = json.encodeToString(req)
        assertTrue(encoded.contains("\"query\":\"Miles Davis\""))
        assertTrue(encoded.contains("\"category\":\"albums\""))
        assertTrue(encoded.contains("\"include_music_videos\":false"))
        assertTrue(encoded.contains("\"accept_codecs\":\"opus,aac\""))

        val decoded = json.decodeFromString<CatalogSearchRequestDto>(encoded)
        assertEquals(req, decoded)
    }

    @Test
    fun catalogRepository_refreshPlaybackDispatchesToAuthorizedEndpoint() = runBlocking {
        var capturedRequest: PlaybackRefreshRequestDto? = null
        var capturedAuth: String? = null

        val fakeService = object : CadenceApiService {
            override suspend fun getHealth(): HealthResponseDto = error("unused")
            override suspend fun searchCatalog(
                query: String,
                category: String,
                includeMusicVideos: Boolean,
                acceptCodecs: String?,
            ): SearchResponseDto = error("unused")
            override suspend fun getQuickPicks(limit: Int, acceptCodecs: String?): SearchResponseDto = error("unused")
            override suspend fun getFeaturedCatalog(limitPerSection: Int, acceptCodecs: String?): FeaturedResponseDto = error("unused")
            override suspend fun resolveDecorativeClip(trackId: String, maxHeight: Int): ClipResolutionDto = error("unused")
            override suspend fun getTrackMetadata(trackId: String): TrackDto = error("unused")
            override suspend fun getAlbumDetail(albumId: String): AlbumDetailResponseDto = error("unused")
            override suspend fun getArtistDetail(artistId: String): ArtistDetailResponseDto = error("unused")
            override suspend fun getRadioQueue(trackId: String, limit: Int): SearchResponseDto = error("unused")
            override suspend fun getPlaylist(playlistId: String): PlaylistSummaryDto = error("unused")
            override suspend fun searchPodcasts(query: String, limit: Int): PodcastSearchResponseDto = error("unused")
            override suspend fun getPodcastShow(showId: String, limit: Int): PodcastShowDetailDto = error("unused")
            override suspend fun getRssPodcastFeed(feedUrl: String): PodcastShowDetailDto = error("unused")
            override suspend fun searchYtdlp(query: String, kind: String, limit: Int, sort: String, acceptCodecs: String?, authorization: String?): com.example.data.contract.YtdlpSearchResponseDto = error("unused")
            override suspend fun resolveYtdlpMetadata(videoId: String, metadataOnly: Boolean, kind: String, quality: String, acceptCodecs: String?, authorization: String?, requestId: String): com.example.data.contract.YtdlpResolvedStreamDto = error("unused")
            override suspend fun probeYtdlpStream(videoId: String, kind: String, quality: String, acceptCodecs: String?, rangeHeader: String?, authorization: String?, requestId: String): retrofit2.Response<Unit> = error("unused")
            override suspend fun getYtdlpPodcastEpisodes(playlistId: String, limit: Int, authorization: String?, requestId: String): com.example.data.contract.YtdlpEpisodeListResponseDto = error("unused")
            override suspend fun searchInnerTube(query: String, kind: String, limit: Int, sort: String, authorization: String?, requestId: String): com.example.data.contract.YtdlpSearchResponseDto = error("unused")
            override suspend fun getInnerTubeQuickPicks(limit: Int, authorization: String?, requestId: String): com.example.data.contract.YtdlpSearchResponseDto = error("unused")
            override suspend fun getInnerTubeRadioQueue(videoId: String, limit: Int, authorization: String?, requestId: String): com.example.data.contract.YtdlpSearchResponseDto = error("unused")
            override suspend fun resolveInnerTubeMetadata(videoId: String, metadataOnly: Boolean, kind: String, quality: String, acceptCodecs: String?, authorization: String?, requestId: String): com.example.data.contract.YtdlpResolvedStreamDto = error("unused")
            override suspend fun probeInnerTubeStream(videoId: String, kind: String, quality: String, acceptCodecs: String?, rangeHeader: String?, authorization: String?, requestId: String): retrofit2.Response<Unit> = error("unused")
            override suspend fun resolvePlayback(request: PlaybackResolutionRequestDto, authorization: String?): PlaybackResolutionDto = error("unused")
            override suspend fun refreshPlayback(request: PlaybackRefreshRequestDto, authorization: String?): PlaybackResolutionDto {
                capturedRequest = request
                capturedAuth = authorization
                return PlaybackResolutionDto(
                    requestId = request.requestId,
                    trackId = request.trackId,
                    source = request.source,
                    sourceId = request.sourceId,
                    status = PlaybackResolutionStatusDto.READY,
                    playbackMode = PlaybackModeDto.DIRECT_TLS_STREAM,
                    audioOnly = true,
                    playbackUri = "https://cdn.licensed-catalog.example/audio.opus",
                    codec = "opus",
                    refreshSupported = true,
                )
            }
            override suspend fun searchCatalogV1(request: CatalogSearchRequestDto): SearchResponseDto = error("unused")
            override suspend fun resolveStream(
                trackId: String,
                quality: String,
                acceptCodecs: String?,
                allowTranscode: Boolean,
                preferredCodec: String?,
            ): StreamResolutionDto = error("unused")
        }

        val repo = CatalogRepository(serviceProvider = { fakeService })
        val refreshDto = PlaybackRefreshRequestDto(
            source = SourceType.LICENSED_CATALOG,
            sourceId = "track_456",
            trackId = "licensed:track_456",
            requestId = "req_ref_999",
            quality = StreamQuality.HIGH,
        )

        val result = repo.refreshPlayback(
            baseUrl = "https://backend.example:8443",
            request = refreshDto,
            authorizationHeader = "Bearer secret_token_123",
        )

        assertEquals("licensed:track_456", capturedRequest?.trackId)
        assertEquals("Bearer secret_token_123", capturedAuth)
        assertEquals(PlaybackResolutionStatusDto.READY, result.status)
        assertEquals("opus", result.codec)
        assertTrue(result.refreshSupported)
    }

    @Test
    fun catalogRepository_searchCatalogV1DispatchesToV1Endpoint() = runBlocking {
        var capturedSearch: CatalogSearchRequestDto? = null

        val fakeService = object : CadenceApiService {
            override suspend fun getHealth(): HealthResponseDto = error("unused")
            override suspend fun searchCatalog(
                query: String,
                category: String,
                includeMusicVideos: Boolean,
                acceptCodecs: String?,
            ): SearchResponseDto = error("unused")
            override suspend fun getQuickPicks(limit: Int, acceptCodecs: String?): SearchResponseDto = error("unused")
            override suspend fun getFeaturedCatalog(limitPerSection: Int, acceptCodecs: String?): FeaturedResponseDto = error("unused")
            override suspend fun resolveDecorativeClip(trackId: String, maxHeight: Int): ClipResolutionDto = error("unused")
            override suspend fun getTrackMetadata(trackId: String): TrackDto = error("unused")
            override suspend fun getAlbumDetail(albumId: String): AlbumDetailResponseDto = error("unused")
            override suspend fun getArtistDetail(artistId: String): ArtistDetailResponseDto = error("unused")
            override suspend fun getRadioQueue(trackId: String, limit: Int): SearchResponseDto = error("unused")
            override suspend fun getPlaylist(playlistId: String): PlaylistSummaryDto = error("unused")
            override suspend fun searchPodcasts(query: String, limit: Int): PodcastSearchResponseDto = error("unused")
            override suspend fun getPodcastShow(showId: String, limit: Int): PodcastShowDetailDto = error("unused")
            override suspend fun getRssPodcastFeed(feedUrl: String): PodcastShowDetailDto = error("unused")
            override suspend fun searchYtdlp(query: String, kind: String, limit: Int, sort: String, acceptCodecs: String?, authorization: String?): com.example.data.contract.YtdlpSearchResponseDto = error("unused")
            override suspend fun resolveYtdlpMetadata(videoId: String, metadataOnly: Boolean, kind: String, quality: String, acceptCodecs: String?, authorization: String?, requestId: String): com.example.data.contract.YtdlpResolvedStreamDto = error("unused")
            override suspend fun probeYtdlpStream(videoId: String, kind: String, quality: String, acceptCodecs: String?, rangeHeader: String?, authorization: String?, requestId: String): retrofit2.Response<Unit> = error("unused")
            override suspend fun getYtdlpPodcastEpisodes(playlistId: String, limit: Int, authorization: String?, requestId: String): com.example.data.contract.YtdlpEpisodeListResponseDto = error("unused")
            override suspend fun searchInnerTube(query: String, kind: String, limit: Int, sort: String, authorization: String?, requestId: String): com.example.data.contract.YtdlpSearchResponseDto = error("unused")
            override suspend fun getInnerTubeQuickPicks(limit: Int, authorization: String?, requestId: String): com.example.data.contract.YtdlpSearchResponseDto = error("unused")
            override suspend fun getInnerTubeRadioQueue(videoId: String, limit: Int, authorization: String?, requestId: String): com.example.data.contract.YtdlpSearchResponseDto = error("unused")
            override suspend fun resolveInnerTubeMetadata(videoId: String, metadataOnly: Boolean, kind: String, quality: String, acceptCodecs: String?, authorization: String?, requestId: String): com.example.data.contract.YtdlpResolvedStreamDto = error("unused")
            override suspend fun probeInnerTubeStream(videoId: String, kind: String, quality: String, acceptCodecs: String?, rangeHeader: String?, authorization: String?, requestId: String): retrofit2.Response<Unit> = error("unused")
            override suspend fun resolvePlayback(request: PlaybackResolutionRequestDto, authorization: String?): PlaybackResolutionDto = error("unused")
            override suspend fun refreshPlayback(request: PlaybackRefreshRequestDto, authorization: String?): PlaybackResolutionDto = error("unused")
            override suspend fun searchCatalogV1(request: CatalogSearchRequestDto): SearchResponseDto {
                capturedSearch = request
                return SearchResponseDto(
                    query = request.query,
                    filterCategory = request.category,
                    items = listOf(
                        TrackDto(
                            id = "licensed:jazz_1",
                            source = SourceType.LICENSED_CATALOG,
                            sourceId = "jazz_1",
                            title = "So What",
                            durationSeconds = 562,
                        ),
                    ),
                )
            }
            override suspend fun resolveStream(
                trackId: String,
                quality: String,
                acceptCodecs: String?,
                allowTranscode: Boolean,
                preferredCodec: String?,
            ): StreamResolutionDto = error("unused")
        }

        val repo = CatalogRepository(serviceProvider = { fakeService })
        val searchDto = CatalogSearchRequestDto(
            query = "Kind of Blue",
            category = "songs",
        )

        val response = repo.searchCatalogV1(
            baseUrl = "https://backend.example:8443",
            request = searchDto,
        )

        assertEquals("Kind of Blue", capturedSearch?.query)
        assertEquals("songs", capturedSearch?.category)
        assertEquals(1, response.items.size)
        assertEquals("So What", response.items.first().title)
    }

    @Test
    fun playbackErrorMapper_stopsRetriesOnRateLimitsAndBotChallenges() {
        assertTrue(PlaybackErrorMapper.isPolicyOrBlockStatusCode(401))
        assertTrue(PlaybackErrorMapper.isPolicyOrBlockStatusCode(403))
        assertTrue(PlaybackErrorMapper.isPolicyOrBlockStatusCode(429))
        assertTrue(PlaybackErrorMapper.isPolicyOrBlockStatusCode(451))
        assertFalse(PlaybackErrorMapper.isPolicyOrBlockStatusCode(410))
        assertFalse(PlaybackErrorMapper.isPolicyOrBlockStatusCode(503))

        for (code in listOf(429, 451)) {
            val cause = IOException("Unexpected response code $code")
            assertTrue(
                PlaybackErrorMapper.isPolicyOrBlockCause(
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                    cause,
                ),
            )
            assertFalse(
                PlaybackErrorMapper.isRecoverableCause(
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                    cause,
                ),
            )
        }

        val challengeState = MediaResolutionState.Unavailable(
            trackId = "licensed:chal_1",
            errorCode = "bot_challenge_detected",
            message = "Challenge detected; retries stopped.",
        )
        assertTrue(
            PlaybackErrorMapper.isPolicyOrBlockCause(
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                MediaResolutionException(challengeState),
            ),
        )
        assertFalse(
            PlaybackErrorMapper.isRecoverableCause(
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                MediaResolutionException(challengeState),
            ),
        )
        val mappedChallenge = PlaybackErrorMapper.fromResolutionState(challengeState)
        assertTrue(mappedChallenge is PlaybackError.SourceUnavailable)
        assertFalse(mappedChallenge!!.canRetry)

        val rateLimitState = MediaResolutionState.Unavailable(
            trackId = "licensed:rl_1",
            errorCode = "rate_limit_exceeded",
            message = "Rate limit active; use local files.",
        )
        assertTrue(
            PlaybackErrorMapper.isPolicyOrBlockCause(
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                MediaResolutionException(rateLimitState),
            ),
        )
        val mappedRl = PlaybackErrorMapper.fromResolutionState(rateLimitState)
        assertTrue(mappedRl is PlaybackError.SourceUnavailable)
        assertFalse(mappedRl!!.canRetry)
    }
}
