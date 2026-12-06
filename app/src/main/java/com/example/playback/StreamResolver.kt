package com.example.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import com.example.core.ffi.RustCoreBridge
import com.example.data.contract.PlaybackModeDto
import com.example.data.contract.PlaybackResolutionDto
import com.example.data.contract.PlaybackResolutionRequestDto
import com.example.data.contract.PlaybackResolutionStatusDto
import com.example.data.contract.SourceType
import com.example.data.contract.StreamQuality
import com.example.data.local.db.CadenceDatabase
import com.example.data.local.db.DownloadedTrackEntity
import com.example.data.remote.BackendClientFactory
import com.example.data.remote.PublicMusicCatalogClient
import com.example.data.repository.CatalogRepository
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.security.KeystoreTokenVault
import com.example.updater.ExtractorRulesManager
import kotlinx.coroutines.CompletableDeferred
import retrofit2.HttpException
import java.io.File
import java.io.IOException
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ResolvedStreamEntry(
    val uri: Uri,
    val localFilePath: String?,
    val qualityLabel: String,
    val transportLabel: String,
    val engineRoute: AudioEngineRoute,
    val expiresAtEpochMs: Long?,
    val qualityTier: StreamQuality,
    val codec: String? = null,
    val mimeType: String? = null,
    val sampleRateHz: Int? = null,
    val loudnessDb: Float? = null,
    val isTranscoded: Boolean = false,
    val isBluetoothOutput: Boolean = false,
    val transitionKind: TransitionKind = TransitionKind.GAPLESS,
    val offlinePermitted: Boolean = false,
    val refreshSupported: Boolean = false,
)

sealed interface MediaResolutionState {
    data class Ready(val entry: ResolvedStreamEntry) : MediaResolutionState

    data class NotAuthorized(
        val trackId: String,
        val errorCode: String? = "not_authorized",
        val message: String = "Authorization denied by source provider.",
    ) : MediaResolutionState

    data class Unavailable(
        val trackId: String,
        val errorCode: String? = "unavailable",
        val message: String = "Track unavailable from source provider.",
    ) : MediaResolutionState

    data class UnsupportedSource(
        val trackId: String,
        val errorCode: String? = "metadata_only_source",
        val message: String = "Source provides metadata only without an authorized playback interface.",
    ) : MediaResolutionState

    data class Expired(
        val trackId: String,
        val errorCode: String? = "descriptor_expired",
        val message: String = "Playback descriptor expired.",
        val refreshSupported: Boolean = false,
    ) : MediaResolutionState

    data class NetworkFailure(
        val trackId: String,
        val errorCode: String? = "network_failure",
        val message: String = "Network error while resolving playback descriptor.",
    ) : MediaResolutionState
}

class MediaResolutionException(
    val state: MediaResolutionState,
) : IOException(
    when (state) {
        is MediaResolutionState.Ready -> "Resolved"
        is MediaResolutionState.NotAuthorized -> state.message
        is MediaResolutionState.Unavailable -> state.message
        is MediaResolutionState.UnsupportedSource -> state.message
        is MediaResolutionState.Expired -> state.message
        is MediaResolutionState.NetworkFailure -> state.message
    },
)

/**
 * Resolves `cadence://stream/track/<trackId>` virtual URIs with strict priority & S0-S6 pipeline:
 * 1) Completed offline downloads (`filesDir/offline_tracks`)
 * 2) Scanned MediaStore local audio files (`content://`), safely staged for Rust Symphonia/Oboe if lossless
 * 3) Bundled sample local WAV assets (`sample:*`)
 * 4) S0 Gate: Offline Mode check, bounded LRU cache lookup, and in-flight coroutine coalescing
 * 5) Documented FastAPI `POST /playback/resolve` with host/TLS/SSRF validation & zero 401/403 retries
 */
class StreamResolver(
    private val context: Context,
    private val catalogRepository: CatalogRepository = CatalogRepository(),
    private val allowedHostsProvider: () -> Set<String> = {
        ExtractorRulesManager(context).currentManifest().streamUrlHosts.toSet()
    },
    private val transportProvider: () -> NetworkTransport = {
        StreamQualityPolicy.currentTransport(context)
    },
    private val strategyProvider: () -> ResolutionStrategy = {
        PlaybackPreferencesStore.state.value.resolutionStrategy
    },
    private val authorizationTokenProvider: () -> String? = {
        KeystoreTokenVault(context.applicationContext)
            .getSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN)
    },
    private val publicCatalogClient: PublicMusicCatalogClient = PublicMusicCatalogClient(),
) {
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, ResolvedStreamEntry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolvedStreamEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<MediaResolutionState>>()
    private val stagedFilesByTrackId = ConcurrentHashMap<String, File>()
    private val database by lazy { CadenceDatabase.getInstance(context.applicationContext) }

    fun invalidate(trackId: String) {
        synchronized(cacheLock) {
            cache.remove(trackId)
        }
        stagedFilesByTrackId.remove(trackId)?.let { file ->
            runCatching { if (file.exists()) file.delete() }
        }
    }

    fun clearCache() {
        synchronized(cacheLock) {
            cache.clear()
        }
        stagedFilesByTrackId.values.forEach { file ->
            runCatching { if (file.exists()) file.delete() }
        }
        stagedFilesByTrackId.clear()
        val stagedDir = File(context.applicationContext.cacheDir, STAGED_LOCAL_DIR)
        if (stagedDir.exists()) {
            runCatching { stagedDir.deleteRecursively() }
        }
    }

    fun buildVirtualUri(trackId: String): Uri =
        Uri.Builder()
            .scheme(CADENCE_SCHEME)
            .authority(CADENCE_AUTHORITY)
            .appendPath("track")
            .appendPath(trackId)
            .build()

    fun extractTrackId(uri: Uri): String? {
        if (uri.scheme != CADENCE_SCHEME || uri.authority != CADENCE_AUTHORITY) return null
        val segments = uri.pathSegments
        return if (segments.size >= 2 && segments[0] == "track") segments[1] else null
    }

    fun hasCompletedOfflineFile(trackId: String): Boolean {
        val dir = File(
            context.applicationContext.filesDir,
            com.example.data.local.OfflineDownloadManager.OFFLINE_TRACKS_DIR,
        )
        if (!dir.exists()) return false
        val prefix = com.example.data.local.OfflineDownloadManager.sanitizeFileName(trackId)
        return dir.listFiles()?.any {
            it.name.startsWith(prefix) && !it.name.endsWith(".part") && it.length() > 0L
        } == true
    }

    fun canPreloadRemoteStream(): Boolean {
        val prefs = PlaybackPreferencesStore.state.value
        if (prefs.offlineModeEnabled) return false
        val transport = transportProvider()
        if (transport == NetworkTransport.OFFLINE) return false
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            if (cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED) {
                return false
            }
        }
        return true
    }

    suspend fun preloadTrackIfPermitted(trackId: String, preferredCodec: String? = null) {
        if (!canPreloadRemoteStream()) return
        if (trackId.startsWith("sample:") || trackId.startsWith("local:") || hasCompletedOfflineFile(trackId)) {
            return
        }
        when (val state = resolveTyped(trackId = trackId, forceRefresh = false, preferredCodec = preferredCodec)) {
            is MediaResolutionState.Ready -> {
                val entry = state.entry
                CadenceDiagnosticsLog.info(
                    "Preload",
                    "Pre-resolved $trackId (${entry.codec ?: "audio"}, route=${entry.engineRoute.name})",
                )
            }
            else -> Unit
        }
    }

    suspend fun resolve(
        trackId: String,
        forceRefresh: Boolean = false,
        preferredCodec: String? = null,
    ): ResolvedStreamEntry {
        return when (val state = resolveTyped(trackId, forceRefresh, preferredCodec)) {
            is MediaResolutionState.Ready -> state.entry
            else -> throw MediaResolutionException(state)
        }
    }

    suspend fun resolveTyped(
        trackId: String,
        forceRefresh: Boolean = false,
        preferredCodec: String? = null,
    ): MediaResolutionState {
        val safeTrackId = try {
            PlaybackUriValidator.validateSafeIdentifier(trackId, "trackId")
        } catch (err: InvalidPlaybackUriException) {
            return MediaResolutionState.Unavailable(
                trackId = trackId,
                errorCode = "invalid_track_id",
                message = err.message ?: "Invalid track identifier.",
            )
        }

        // Strict YouTube metadata-only policy: never extract, separate, or resolve YouTube audio streams.
        if (AudioEffectsPolicy.isYouTubeMetadataOnlyId(safeTrackId)) {
            return MediaResolutionState.UnsupportedSource(
                trackId = safeTrackId,
                errorCode = "metadata_only_source",
                message = "YouTube Data API provides catalog metadata only. Open the official YouTube app/site or choose a local or authorized audio source.",
            )
        }

        val prefs = PlaybackPreferencesStore.state.value
        val dsp = prefs.dsp.clamped()
        val transport = transportProvider()
        val targetQuality = PlaybackPreferencesStore.activeQualityFor(transport)
        val caps = AudioOutputCapabilities.inspect(context)
        val btActive = caps.isBluetoothOutputActive
        val transitionKind = when {
            dsp.djModeEnabled -> TransitionKind.DJ_CROSSFADE
            dsp.crossfadeSeconds > 0 -> TransitionKind.CROSSFADE
            else -> TransitionKind.GAPLESS
        }

        // 1. Offline downloaded file takes highest priority (zero network required)
        val downloaded = runCatching { database.downloadedTrackDao().getByTrackId(safeTrackId) }.getOrNull()
        if (downloaded != null &&
            downloaded.status == DownloadedTrackEntity.STATUS_COMPLETED &&
            downloaded.localFilePath.isNotBlank()
        ) {
            val file = File(downloaded.localFilePath)
            if (file.exists() && file.length() > 0L) {
                val fileUri = Uri.fromFile(file)
                val ext = downloaded.localFilePath.substringAfterLast('.', "").lowercase()
                val route = AudioPathRouter.selectRoute(
                    trackId = safeTrackId,
                    resolvedUriString = fileUri.toString(),
                    rustNativeLoaded = RustCoreBridge.isNativeLibraryLoaded(),
                    experimentalRustForAllFormats = prefs.rustEngineForAllFormats,
                )
                val baseLabel = downloaded.qualityLabel.ifBlank { "Offline" }
                val label = if (btActive && !baseLabel.contains("Bluetooth", ignoreCase = true)) {
                    "$baseLabel · Bluetooth (re-encoded)"
                } else {
                    baseLabel
                }
                return MediaResolutionState.Ready(
                    ResolvedStreamEntry(
                        uri = fileUri,
                        localFilePath = file.absolutePath,
                        qualityLabel = label,
                        transportLabel = if (btActive) "Bluetooth (re-encoded)" else "Offline",
                        engineRoute = route,
                        expiresAtEpochMs = null,
                        qualityTier = targetQuality,
                        codec = ext.ifBlank { null },
                        mimeType = downloaded.mimeType,
                        isBluetoothOutput = btActive,
                        transitionKind = transitionKind,
                        offlinePermitted = true,
                        refreshSupported = false,
                    ),
                )
            }
        }

        // 2. Scanned MediaStore local audio track (`content://`)
        val localTrack = runCatching { database.localTrackDao().getById(safeTrackId) }.getOrNull()
        if (localTrack != null && localTrack.contentUri.isNotBlank()) {
            val contentUri = Uri.parse(localTrack.contentUri)
            val mimeLower = localTrack.mimeType?.lowercase().orEmpty()
            val ext = when {
                "wav" in mimeLower -> "wav"
                "flac" in mimeLower -> "flac"
                "alac" in mimeLower -> "m4a"
                "aif" in mimeLower -> "aiff"
                "opus" in mimeLower -> "opus"
                "ogg" in mimeLower || "vorbis" in mimeLower -> "ogg"
                "mpeg" in mimeLower || "mp3" in mimeLower -> "mp3"
                else -> localTrack.contentUri.substringAfterLast('.', "wav").lowercase()
                    .takeIf { it.length in 2..5 } ?: "wav"
            }
            val rustLoaded = RustCoreBridge.isNativeLibraryLoaded()
            val shouldStageForRust = rustLoaded && (
                ext in setOf("flac", "alac", "wav", "aif", "aiff") ||
                    prefs.rustEngineForAllFormats ||
                    safeTrackId.startsWith("local:")
                )
            val stagedFile = if (shouldStageForRust) {
                stageContentUriToCache(safeTrackId, contentUri, ext)
            } else {
                null
            }
            val resolvedUri = stagedFile?.let(Uri::fromFile) ?: contentUri
            val route = if (stagedFile != null) {
                AudioPathRouter.selectRoute(
                    trackId = safeTrackId,
                    resolvedUriString = resolvedUri.toString(),
                    rustNativeLoaded = true,
                    experimentalRustForAllFormats = prefs.rustEngineForAllFormats,
                )
            } else {
                AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK
            }
            val baseLabel = localTrack.qualityLabel.ifBlank { "Local" }
            val label = if (btActive && !baseLabel.contains("Bluetooth", ignoreCase = true)) {
                "$baseLabel · Bluetooth (re-encoded)"
            } else {
                baseLabel
            }
            return MediaResolutionState.Ready(
                ResolvedStreamEntry(
                    uri = resolvedUri,
                    localFilePath = stagedFile?.absolutePath,
                    qualityLabel = label,
                    transportLabel = if (btActive) "Bluetooth (re-encoded)" else "Device",
                    engineRoute = route,
                    expiresAtEpochMs = null,
                    qualityTier = targetQuality,
                    codec = ext,
                    mimeType = localTrack.mimeType,
                    sampleRateHz = localTrack.sampleRateHz,
                    isBluetoothOutput = btActive,
                    transitionKind = transitionKind,
                    offlinePermitted = true,
                    refreshSupported = false,
                ),
            )
        }

        // 3. Built-in sample WAV preview/lossless demo tracks (or sample podcast episodes)
        if (safeTrackId.startsWith("sample:") || safeTrackId.startsWith("sample_pod:") || safeTrackId.startsWith("local:")) {
            val sampleAssetId = if (safeTrackId.startsWith("sample_pod:")) "sample:t4" else safeTrackId
            val localUri = SampleAudioAssetGenerator.ensureSampleAudioUri(context, sampleAssetId)
            val localPath = localUri.path
            val rustLoaded = RustCoreBridge.isNativeLibraryLoaded()
            val route = AudioPathRouter.selectRoute(
                trackId = sampleAssetId,
                resolvedUriString = localUri.toString(),
                rustNativeLoaded = rustLoaded,
                experimentalRustForAllFormats = prefs.rustEngineForAllFormats,
            )
            val label = when {
                safeTrackId.startsWith("sample_pod:") -> "Podcast · Preview WAV"
                safeTrackId == "sample:t5" || safeTrackId == "sample:t8" || safeTrackId.startsWith("local:") ->
                    QualityBadgeFormatter.formatLocalOrNative(
                        codec = "WAV",
                        bitsPerSample = 16,
                        sourceSampleRateHz = 44_100,
                        outputSampleRateHz = caps.hardwareSampleRateHz,
                        apiLevel = Build.VERSION.SDK_INT,
                        isBitPerfectUsbActive = false,
                        isLossless = true,
                        viaRustOboe = route == AudioEngineRoute.RUST_SYMPHONIA_OBOE,
                        isBluetoothOutput = btActive,
                        transitionLabel = transitionKind.label,
                    )
                else -> {
                    val base = "Preview WAV · ${caps.hardwareSampleRateHz / 1000}k"
                    if (btActive) "$base · Bluetooth (re-encoded)" else base
                }
            }

            return MediaResolutionState.Ready(
                ResolvedStreamEntry(
                    uri = localUri,
                    localFilePath = localPath,
                    qualityLabel = label,
                    transportLabel = if (route == AudioEngineRoute.RUST_SYMPHONIA_OBOE && !safeTrackId.startsWith("sample_pod:")) {
                        caps.outputPathSummary()
                    } else if (btActive) {
                        "Bluetooth (re-encoded)"
                    } else {
                        "Local"
                    },
                    engineRoute = if (safeTrackId.startsWith("sample_pod:")) AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK else route,
                    expiresAtEpochMs = null,
                    qualityTier = targetQuality,
                    codec = "wav",
                    mimeType = "audio/wav",
                    sampleRateHz = 44_100,
                    isBluetoothOutput = btActive,
                    transitionKind = transitionKind,
                    offlinePermitted = true,
                    refreshSupported = false,
                ),
            )
        }

        // 4. S0 Gate: Offline mode, resolved cache, strategy policy, & network state
        if (prefs.offlineModeEnabled) {
            return MediaResolutionState.NetworkFailure(
                trackId = safeTrackId,
                errorCode = "offline_mode",
                message = "Offline mode is active for $safeTrackId.",
            )
        }

        if (!forceRefresh) {
            val cached = synchronized(cacheLock) { cache[safeTrackId] }
            if (
                cached != null &&
                cached.qualityTier == targetQuality &&
                !UrlExpiryEvaluator.isExpiredOrExpiringSoon(cached.expiresAtEpochMs)
            ) {
                return MediaResolutionState.Ready(cached)
            }
        }

        if (AudioEffectsPolicy.isYouTubeMetadataOnlyId(safeTrackId)) {
            return MediaResolutionState.UnsupportedSource(
                trackId = safeTrackId,
                errorCode = "metadata_only_source",
                message = "YouTube Data API provides catalog metadata only without an authorized audio stream.",
            )
        }

        if (transport == NetworkTransport.OFFLINE) {
            return MediaResolutionState.NetworkFailure(
                trackId = safeTrackId,
                errorCode = "network_offline",
                message = "Network unavailable while resolving $safeTrackId.",
            )
        }

        // S0 In-Flight Coroutine Coalescing per (trackId, quality, forceRefresh, preferredCodec)
        val inFlightKey = "$safeTrackId|${targetQuality.name}|$forceRefresh|${preferredCodec.orEmpty()}"
        val myDeferred = CompletableDeferred<MediaResolutionState>()
        val existingDeferred = inFlight.putIfAbsent(inFlightKey, myDeferred)
        if (existingDeferred != null) {
            return existingDeferred.await()
        }

        return try {
            // Re-check cache once we own the leader slot
            if (!forceRefresh) {
                val cachedAfterLock = synchronized(cacheLock) { cache[safeTrackId] }
                if (
                    cachedAfterLock != null &&
                    cachedAfterLock.qualityTier == targetQuality &&
                    !UrlExpiryEvaluator.isExpiredOrExpiringSoon(cachedAfterLock.expiresAtEpochMs)
                ) {
                    val ready = MediaResolutionState.Ready(cachedAfterLock)
                    myDeferred.complete(ready)
                    return ready
                }
            }

            val resolvedState = resolveDirectAuthorizedPublicStream(
                trackId = safeTrackId,
                targetQuality = targetQuality,
                transport = transport,
                btActive = btActive,
                transitionKind = transitionKind,
            ) ?: resolveRemoteAuthorized(
                trackId = safeTrackId,
                forceRefresh = forceRefresh,
                preferredCodec = preferredCodec,
                targetQuality = targetQuality,
                transport = transport,
                btActive = btActive,
                transitionKind = transitionKind,
                allowServerTranscoding = prefs.allowServerTranscoding,
                baseUrl = prefs.backendBaseUrl,
            )
            myDeferred.complete(resolvedState)
            resolvedState
        } catch (t: Throwable) {
            val failureState = MediaResolutionState.NetworkFailure(
                trackId = safeTrackId,
                errorCode = "network_failure",
                message = t.message ?: "Stream resolution failed for $safeTrackId",
            )
            myDeferred.complete(failureState)
            failureState
        } finally {
            inFlight.remove(inFlightKey, myDeferred)
            if (!myDeferred.isCompleted) {
                myDeferred.complete(
                    MediaResolutionState.NetworkFailure(
                        trackId = safeTrackId,
                        errorCode = "cancelled",
                        message = "Playback resolution cancelled.",
                    ),
                )
            }
        }
    }

    private suspend fun resolveDirectAuthorizedPublicStream(
        trackId: String,
        targetQuality: StreamQuality,
        transport: NetworkTransport,
        btActive: Boolean,
        transitionKind: TransitionKind,
    ): MediaResolutionState? {
        // Strictly never fabricate or resolve YouTube audio streams directly.
        if (trackId.startsWith("ytm:") || trackId.startsWith("yt:")) {
            return null
        }

        val descriptor: AuthorizedStreamDescriptor? = when {
            trackId.startsWith("audius:") -> {
                val streamUri = runCatching {
                    PublicMusicCatalogClient.buildAudiusStreamUri(trackId)
                }.getOrNull() ?: return MediaResolutionState.Unavailable(
                    trackId = trackId,
                    errorCode = "invalid_audius_id",
                    message = "Invalid Audius track identifier.",
                )
                AuthorizedStreamDescriptor(
                    trackId = trackId,
                    playbackUri = streamUri,
                    qualityLabel = "Audius · Full Stream",
                    codec = "mp3",
                    mimeType = "audio/mpeg",
                    bitrateKbps = 320,
                    offlinePermitted = false,
                )
            }

            trackId.startsWith("itunes:") -> {
                return MediaResolutionState.UnsupportedSource(
                    trackId = trackId,
                    errorCode = "preview_only_excluded",
                    message = "30-second preview-only tracks are disabled; choose a full-length track.",
                )
            }

            else -> AuthorizedPlaybackUriRegistry.get(trackId)
        }

        if (descriptor == null) return null

        val validatedUri = try {
            when {
                trackId.startsWith("audius:") -> PlaybackUriValidator.validateAuthorizedHttpsUri(
                    descriptor.playbackUri,
                    AUDIUS_STREAM_HOSTS,
                )
                else -> PlaybackUriValidator.validatePublicHttpsAudioUri(descriptor.playbackUri)
            }
        } catch (invalid: InvalidPlaybackUriException) {
            CadenceDiagnosticsLog.warn(
                "Resolver",
                "Rejected direct public audio URI for $trackId: ${invalid.message}",
            )
            return MediaResolutionState.Unavailable(
                trackId = trackId,
                errorCode = "invalid_playback_host",
                message = invalid.message ?: "Playback host is not authorized.",
            )
        }

        val label = if (btActive && !descriptor.qualityLabel.contains("Bluetooth", ignoreCase = true)) {
            "${descriptor.qualityLabel} · Bluetooth (re-encoded)"
        } else {
            descriptor.qualityLabel
        }

        CadenceDiagnosticsLog.info(
            "Resolver",
            "Resolved authorized public stream $trackId codec=${descriptor.codec ?: "audio"} url=${BackendClientFactory.redactSensitiveUrl(validatedUri)}",
        )

        val entry = ResolvedStreamEntry(
            uri = Uri.parse(validatedUri),
            localFilePath = null,
            qualityLabel = label,
            transportLabel = if (btActive) "Bluetooth (re-encoded)" else transport.label,
            engineRoute = AudioEngineRoute.EXOPLAYER_STREAM,
            expiresAtEpochMs = System.currentTimeMillis() + DIRECT_STREAM_CACHE_TTL_MS,
            qualityTier = targetQuality,
            codec = descriptor.codec,
            mimeType = descriptor.mimeType,
            sampleRateHz = 44_100,
            loudnessDb = null,
            isTranscoded = false,
            isBluetoothOutput = btActive,
            transitionKind = transitionKind,
            offlinePermitted = descriptor.offlinePermitted,
            refreshSupported = true,
        )
        synchronized(cacheLock) {
            cache[trackId] = entry
        }
        return MediaResolutionState.Ready(entry)
    }

    private suspend fun resolveRemoteAuthorized(
        trackId: String,
        forceRefresh: Boolean,
        preferredCodec: String?,
        targetQuality: StreamQuality,
        transport: NetworkTransport,
        btActive: Boolean,
        transitionKind: TransitionKind,
        allowServerTranscoding: Boolean,
        baseUrl: String,
    ): MediaResolutionState {
        val (source, sourceId) = parseSourceAndId(trackId)
        val matrix = CodecCapabilityMatrix.inspect(context)
        val acceptCodecs = matrix.acceptCodecsList()
        val request = PlaybackResolutionRequestDto(
            source = source,
            sourceId = sourceId,
            trackId = trackId,
            quality = targetQuality,
            requestId = UUID.randomUUID().toString(),
            refresh = forceRefresh,
            acceptCodecs = acceptCodecs,
            allowTranscode = allowServerTranscoding,
            preferredCodec = preferredCodec,
        )

        return executeAuthorizedResolve(
            request = request,
            allowSingleRefreshOnExpiry = !forceRefresh,
            targetQuality = targetQuality,
            transport = transport,
            btActive = btActive,
            transitionKind = transitionKind,
            baseUrl = baseUrl,
        )
    }

    private suspend fun executeAuthorizedResolve(
        request: PlaybackResolutionRequestDto,
        allowSingleRefreshOnExpiry: Boolean,
        targetQuality: StreamQuality,
        transport: NetworkTransport,
        btActive: Boolean,
        transitionKind: TransitionKind,
        baseUrl: String,
    ): MediaResolutionState {
        val bearerHeader = authorizationTokenProvider()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { raw ->
                if (raw.startsWith("Bearer ", ignoreCase = true)) raw else "Bearer $raw"
            }
        val dto: PlaybackResolutionDto = try {
            catalogRepository.resolvePlayback(
                baseUrl = baseUrl,
                request = request,
                authorizationHeader = bearerHeader,
            )
        } catch (httpErr: HttpException) {
            return when (val code = httpErr.code()) {
                401, 403 -> MediaResolutionState.NotAuthorized(
                    trackId = request.trackId,
                    errorCode = "http_$code",
                    message = "Authorization denied by source provider (HTTP $code).",
                )
                410 -> {
                    if (allowSingleRefreshOnExpiry) {
                        return executeAuthorizedResolve(
                            request = request.copy(
                                requestId = UUID.randomUUID().toString(),
                                refresh = true,
                            ),
                            allowSingleRefreshOnExpiry = false,
                            targetQuality = targetQuality,
                            transport = transport,
                            btActive = btActive,
                            transitionKind = transitionKind,
                            baseUrl = baseUrl,
                        )
                    }
                    MediaResolutionState.Expired(
                        trackId = request.trackId,
                        errorCode = "descriptor_expired",
                        message = "Playback descriptor expired (HTTP 410).",
                        refreshSupported = false,
                    )
                }
                422 -> MediaResolutionState.UnsupportedSource(
                    trackId = request.trackId,
                    errorCode = "http_422",
                    message = "No compatible authorized audio format for ${request.trackId}.",
                )
                404 -> MediaResolutionState.Unavailable(
                    trackId = request.trackId,
                    errorCode = "not_found",
                    message = "Track not found on source provider.",
                )
                else -> MediaResolutionState.Unavailable(
                    trackId = request.trackId,
                    errorCode = "http_$code",
                    message = "Provider returned HTTP $code for ${request.trackId}.",
                )
            }
        } catch (ioErr: IOException) {
            return MediaResolutionState.NetworkFailure(
                trackId = request.trackId,
                errorCode = "network_failure",
                message = ioErr.message ?: "Network failure resolving ${request.trackId}.",
            )
        }

        return when (dto.status) {
            PlaybackResolutionStatusDto.READY -> {
                if (!dto.audioOnly || dto.playbackMode == PlaybackModeDto.NONE) {
                    return MediaResolutionState.UnsupportedSource(
                        trackId = request.trackId,
                        errorCode = dto.errorCode ?: "non_audio_or_none_mode",
                        message = dto.errorMessage ?: "Source does not provide an authorized audio-only stream.",
                    )
                }
                val rawUri = dto.playbackUri?.trim().orEmpty()
                if (rawUri.isEmpty()) {
                    return MediaResolutionState.Unavailable(
                        trackId = request.trackId,
                        errorCode = "missing_playback_uri",
                        message = "Authorized descriptor omitted playback_uri.",
                    )
                }
                val validatedUri = try {
                    PlaybackUriValidator.validateAuthorizedHttpsUri(rawUri, allowedHostsProvider())
                } catch (invalid: InvalidPlaybackUriException) {
                    CadenceDiagnosticsLog.warn(
                        "Resolver",
                        "Rejected playback URI for ${request.trackId}: ${invalid.message}",
                    )
                    return MediaResolutionState.Unavailable(
                        trackId = request.trackId,
                        errorCode = "invalid_playback_host",
                        message = invalid.message ?: "Playback host is not authorized.",
                    )
                }

                val effectiveTransition = if (dto.isTranscoded) {
                    TransitionKind.TRANSCODED
                } else {
                    transitionKind
                }
                val label = if (dto.isTranscoded || btActive) {
                    QualityBadgeFormatter.formatUnifiedBadge(
                        codec = dto.codec,
                        bitrateKbps = dto.bitrateKbps,
                        bitsPerSample = null,
                        sampleRateHz = dto.sampleRateHz,
                        pathLabel = if (btActive) "Bluetooth" else "ExoPlayer",
                        transition = effectiveTransition,
                        isBluetoothOutput = btActive,
                        isTranscoded = dto.isTranscoded,
                    )
                } else {
                    QualityBadgeFormatter.formatRemote(
                        source = dto.source,
                        codec = dto.codec,
                        bitrateKbps = dto.bitrateKbps,
                        fallbackLabel = "Audio ${targetQuality.name.lowercase()}",
                    )
                }

                CadenceDiagnosticsLog.info(
                    "Resolver",
                    "Resolved ${request.trackId} source=${dto.source.name} codec=${dto.codec ?: "unknown"} url=${BackendClientFactory.redactSensitiveUrl(validatedUri)}",
                )

                val entry = ResolvedStreamEntry(
                    uri = Uri.parse(validatedUri),
                    localFilePath = null,
                    qualityLabel = label,
                    transportLabel = if (btActive) "Bluetooth (re-encoded)" else transport.label,
                    engineRoute = AudioEngineRoute.EXOPLAYER_STREAM,
                    expiresAtEpochMs = dto.expiresAtEpochMs,
                    qualityTier = targetQuality,
                    codec = dto.codec,
                    mimeType = dto.mimeType,
                    sampleRateHz = dto.sampleRateHz,
                    loudnessDb = dto.loudnessDb,
                    isTranscoded = dto.isTranscoded,
                    isBluetoothOutput = btActive,
                    transitionKind = effectiveTransition,
                    offlinePermitted = dto.offlinePermitted,
                    refreshSupported = dto.refreshSupported,
                )
                synchronized(cacheLock) {
                    cache[request.trackId] = entry
                }
                MediaResolutionState.Ready(entry)
            }
            PlaybackResolutionStatusDto.EXPIRED -> {
                if (dto.refreshSupported && allowSingleRefreshOnExpiry) {
                    executeAuthorizedResolve(
                        request = request.copy(
                            requestId = UUID.randomUUID().toString(),
                            refresh = true,
                        ),
                        allowSingleRefreshOnExpiry = false,
                        targetQuality = targetQuality,
                        transport = transport,
                        btActive = btActive,
                        transitionKind = transitionKind,
                        baseUrl = baseUrl,
                    )
                } else {
                    MediaResolutionState.Expired(
                        trackId = request.trackId,
                        errorCode = dto.errorCode ?: "descriptor_expired",
                        message = dto.errorMessage ?: "Playback URL expired.",
                        refreshSupported = dto.refreshSupported,
                    )
                }
            }
            PlaybackResolutionStatusDto.NOT_AUTHORIZED -> MediaResolutionState.NotAuthorized(
                trackId = request.trackId,
                errorCode = dto.errorCode ?: "not_authorized",
                message = dto.errorMessage ?: "Authorization denied by source provider.",
            )
            PlaybackResolutionStatusDto.UNAVAILABLE -> MediaResolutionState.Unavailable(
                trackId = request.trackId,
                errorCode = dto.errorCode ?: "unavailable",
                message = dto.errorMessage ?: "Track unavailable from this source.",
            )
            PlaybackResolutionStatusDto.UNSUPPORTED_SOURCE -> MediaResolutionState.UnsupportedSource(
                trackId = request.trackId,
                errorCode = dto.errorCode ?: "metadata_only_source",
                message = dto.errorMessage ?: "Source supplies metadata only without an authorized playback interface.",
            )
            PlaybackResolutionStatusDto.NETWORK_FAILURE -> MediaResolutionState.NetworkFailure(
                trackId = request.trackId,
                errorCode = dto.errorCode ?: "network_failure",
                message = dto.errorMessage ?: "Provider network failure.",
            )
        }
    }

    private fun stageContentUriToCache(trackId: String, contentUri: Uri, extension: String): File? {
        return runCatching {
            val stagedDir = File(context.applicationContext.cacheDir, STAGED_LOCAL_DIR)
            if (!stagedDir.exists()) stagedDir.mkdirs()
            val safeName = trackId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val dest = File(stagedDir, "$safeName.$extension")
            val tracked = stagedFilesByTrackId[trackId]
            if (tracked != null && tracked == dest && dest.exists() && dest.length() > 0L) {
                dest.setLastModified(System.currentTimeMillis())
                return dest
            }
            evictExcessStagedFiles(stagedDir, excludeName = dest.name)
            val input = context.contentResolver.openInputStream(contentUri) ?: return null
            input.use { src ->
                dest.outputStream().use { out -> src.copyTo(out) }
            }
            if (dest.exists() && dest.length() > 0L) {
                stagedFilesByTrackId[trackId] = dest
                dest
            } else {
                null
            }
        }.getOrNull()
    }

    private fun evictExcessStagedFiles(stagedDir: File, excludeName: String) {
        val files = stagedDir.listFiles()?.filter { it.isFile && it.name != excludeName }.orEmpty()
        if (files.size < MAX_STAGED_LOCAL_FILES) return
        val toDeleteCount = files.size - MAX_STAGED_LOCAL_FILES + 1
        val victims = files.sortedBy { it.lastModified() }.take(toDeleteCount)
        victims.forEach { victim ->
            stagedFilesByTrackId.entries.removeIf { it.value.absolutePath == victim.absolutePath }
            runCatching { victim.delete() }
        }
    }

    private fun parseSourceAndId(trackId: String): Pair<SourceType, String> = when {
        trackId.startsWith("ytm:") -> SourceType.YOUTUBE_MUSIC to trackId.removePrefix("ytm:")
        trackId.startsWith("licensed:") -> SourceType.LICENSED_CATALOG to trackId.removePrefix("licensed:")
        trackId.startsWith("local:") -> SourceType.LOCAL to trackId.removePrefix("local:")
        ":" in trackId -> SourceType.LICENSED_CATALOG to trackId.substringAfter(':')
        else -> SourceType.LICENSED_CATALOG to trackId
    }

    companion object {
        const val CADENCE_SCHEME = "cadence"
        const val CADENCE_AUTHORITY = "stream"
        private const val STAGED_LOCAL_DIR = "staged_local_audio"
        private const val MAX_CACHE_ENTRIES = 256
        private const val MAX_STAGED_LOCAL_FILES = 16
        private const val DIRECT_STREAM_CACHE_TTL_MS = 30 * 60 * 1000L
        private val AUDIUS_STREAM_HOSTS = setOf("api.audius.co")
    }
}
