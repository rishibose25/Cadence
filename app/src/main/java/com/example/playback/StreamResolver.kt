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
import com.example.data.remote.DirectInnerTubeClient
import com.example.data.repository.CatalogRepository
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.diagnostics.PlaybackTrace
import com.example.security.KeystoreTokenVault
import com.example.security.YtmAccountSessionStore
import com.example.updater.ExtractorRulesManager
import kotlinx.coroutines.CancellationException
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
    val bitrateKbps: Int? = null,
    val contentLengthBytes: Long? = null,
    val durationMs: Long? = null,
    val resolverName: String = "unknown",
    val userAgent: String? = null,
)

sealed interface MediaResolutionState {
    data class Ready(val entry: ResolvedStreamEntry) : MediaResolutionState

    data class PreviewOnly(
        val trackId: String,
        val reportedDurationMs: Long? = null,
        val metadataDurationMs: Long? = null,
        val errorCode: String? = "preview_only",
        val message: String = "Source only provided a short preview instead of the full audio track.",
    ) : MediaResolutionState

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
        is MediaResolutionState.PreviewOnly -> state.message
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
    private val catalogRepository: CatalogRepository = CatalogRepository(
        directInnerTubeClient = DirectInnerTubeClient(
            sessionProvider = YtmAccountSessionStore(
                KeystoreTokenVault(context.applicationContext),
            )::loadSession,
        ),
    ),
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
        // E11: prefer the dedicated yt-dlp backend token; fall back to the
        // licensed provider token for backends that expect a single bearer.
        val vault = KeystoreTokenVault(context.applicationContext)
        vault.getSecret(KeystoreTokenVault.KEY_YTDLP_API_TOKEN)
            ?: vault.getSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN)
    },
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

    fun hasReadyCachedEntry(trackId: String): Boolean {
        val prefs = PlaybackPreferencesStore.state.value
        val targetQuality = PlaybackPreferencesStore.activeQualityFor(transportProvider())
        val cached = synchronized(cacheLock) { cache[trackId] } ?: return false
        return cached.qualityTier == targetQuality &&
            !UrlExpiryEvaluator.isExpiredOrExpiringSoon(cached.expiresAtEpochMs)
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

    fun hasAlternativeResolver(trackId: String, currentResolver: String?): Boolean {
        if (AudioEffectsPolicy.isYouTubeMetadataOnlyId(trackId)) {
            return currentResolver == RESOLVER_INNERTUBE
        }
        if (trackId.startsWith("sample:") || trackId.startsWith("sample_pod:") || trackId.startsWith("local:")) {
            return false
        }
        return when (currentResolver) {
            RESOLVER_INNERTUBE -> true
            RESOLVER_DIRECT_REGISTRY -> true
            RESOLVER_BACKEND -> AuthorizedPlaybackUriRegistry.get(trackId) != null || trackId.startsWith("audius:")
            else -> false
        }
    }

    suspend fun resolve(
        trackId: String,
        forceRefresh: Boolean = false,
        preferredCodec: String? = null,
        metadataDurationMs: Long? = null,
        excludedResolvers: Set<String> = emptySet(),
    ): ResolvedStreamEntry {
        return when (
            val state = resolveTyped(
                trackId = trackId,
                forceRefresh = forceRefresh,
                preferredCodec = preferredCodec,
                metadataDurationMs = metadataDurationMs,
                excludedResolvers = excludedResolvers,
            )
        ) {
            is MediaResolutionState.Ready -> state.entry
            else -> throw MediaResolutionException(state)
        }
    }

    suspend fun resolveTyped(
        trackId: String,
        forceRefresh: Boolean = false,
        preferredCodec: String? = null,
        metadataDurationMs: Long? = null,
        excludedResolvers: Set<String> = emptySet(),
    ): MediaResolutionState {
        val startedMs = System.currentTimeMillis()
        val state = resolveTypedInternal(
            trackId = trackId,
            forceRefresh = forceRefresh,
            preferredCodec = preferredCodec,
            metadataDurationMs = metadataDurationMs,
            excludedResolvers = excludedResolvers,
        )
        val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        val profile = "${strategyProvider().serializedName}/${transportProvider().name.lowercase()}"
        when (state) {
            is MediaResolutionState.Ready -> {
                val entry = state.entry
                PlaybackTrace.recordResolve(
                    trackId = trackId,
                    resolver = entry.resolverName,
                    clientProfile = "$profile/${entry.engineRoute.name.lowercase()}",
                    status = "ready",
                    metadataDurationMs = metadataDurationMs,
                    contentLengthBytes = entry.contentLengthBytes,
                    bitrateKbps = entry.bitrateKbps,
                    expiresAtEpochMs = entry.expiresAtEpochMs,
                    codec = entry.codec,
                    elapsedMs = elapsedMs,
                    uri = entry.uri.toString(),
                )
            }
            is MediaResolutionState.PreviewOnly -> PlaybackTrace.recordResolve(
                trackId = state.trackId,
                resolver = "duration_validator",
                clientProfile = profile,
                status = "preview_only",
                metadataDurationMs = state.metadataDurationMs ?: metadataDurationMs,
                elapsedMs = elapsedMs,
                errorCode = state.errorCode,
            )
            is MediaResolutionState.NotAuthorized -> PlaybackTrace.recordResolve(
                trackId = state.trackId,
                resolver = "authorized_pipeline",
                clientProfile = profile,
                status = "not_authorized",
                metadataDurationMs = metadataDurationMs,
                elapsedMs = elapsedMs,
                errorCode = state.errorCode,
            )
            is MediaResolutionState.Unavailable -> PlaybackTrace.recordResolve(
                trackId = state.trackId,
                resolver = "authorized_pipeline",
                clientProfile = profile,
                status = "unavailable",
                metadataDurationMs = metadataDurationMs,
                elapsedMs = elapsedMs,
                errorCode = state.errorCode,
            )
            is MediaResolutionState.UnsupportedSource -> PlaybackTrace.recordResolve(
                trackId = state.trackId,
                resolver = "policy_guard",
                clientProfile = profile,
                status = "unsupported_source",
                metadataDurationMs = metadataDurationMs,
                elapsedMs = elapsedMs,
                errorCode = state.errorCode,
            )
            is MediaResolutionState.Expired -> PlaybackTrace.recordResolve(
                trackId = state.trackId,
                resolver = "authorized_pipeline",
                clientProfile = profile,
                status = "expired",
                metadataDurationMs = metadataDurationMs,
                elapsedMs = elapsedMs,
                errorCode = state.errorCode,
            )
            is MediaResolutionState.NetworkFailure -> PlaybackTrace.recordResolve(
                trackId = state.trackId,
                resolver = "authorized_pipeline",
                clientProfile = profile,
                status = "network_failure",
                metadataDurationMs = metadataDurationMs,
                elapsedMs = elapsedMs,
                errorCode = state.errorCode,
            )
        }
        return state
    }

    private suspend fun resolveTypedInternal(
        trackId: String,
        forceRefresh: Boolean = false,
        preferredCodec: String? = null,
        metadataDurationMs: Long? = null,
        excludedResolvers: Set<String> = emptySet(),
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

        // NOTE: yt:/ytm: tracks are no longer hard-blocked here. They resolve through the
        // self-hosted yt-dlp backend (RESOLVER_YTDLP) or a completed offline download below.
        // The metadata-only gate further down only applies when RESOLVER_YTDLP is excluded.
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
                        contentLengthBytes = file.length(),
                        resolverName = "offline_download",
                    ),
                )
            }
        }

        // 2. Scanned MediaStore local audio track (`content://`)
        val localTrack = runCatching { database.localTrackDao().getById(safeTrackId) }.getOrNull()
        if (localTrack != null && localTrack.contentUri.isNotBlank()) {
            val contentUri = Uri.parse(localTrack.contentUri)
            val mimeLower = localTrack.mimeType.lowercase()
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
                    contentLengthBytes = stagedFile?.length(),
                    resolverName = "local_mediastore",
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
                    contentLengthBytes = localPath?.let { File(it).takeIf(File::exists)?.length() },
                    resolverName = "sample_wav",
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

        if (!forceRefresh && excludedResolvers.isEmpty()) {
            val cached = synchronized(cacheLock) { cache[safeTrackId] }
            if (
                cached != null &&
                cached.qualityTier == targetQuality &&
                !UrlExpiryEvaluator.isExpiredOrExpiringSoon(cached.expiresAtEpochMs)
            ) {
                val cachedValidation = StreamDurationValidator.validate(
                    metadataDurationMs = metadataDurationMs,
                    streamDurationMs = cached.durationMs,
                    contentLengthBytes = cached.contentLengthBytes,
                    bitrateKbps = cached.bitrateKbps,
                )
                if (cachedValidation is StreamDurationValidationResult.Valid) {
                    return MediaResolutionState.Ready(cached)
                }
                invalidate(safeTrackId)
            }
        }

        if (AudioEffectsPolicy.isYouTubeMetadataOnlyId(safeTrackId) &&
            RESOLVER_INNERTUBE in excludedResolvers &&
            RESOLVER_YTDLP in excludedResolvers
        ) {
            return MediaResolutionState.UnsupportedSource(
                trackId = safeTrackId,
                errorCode = "metadata_only_source",
                message = "YouTube items are metadata-only when the InnerTube and yt-dlp backend resolvers are unavailable. Choose a local or licensed-catalog track, or enable the backend resolver.",
            )
        }

        if (transport == NetworkTransport.OFFLINE) {
            return MediaResolutionState.NetworkFailure(
                trackId = safeTrackId,
                errorCode = "network_offline",
                message = "Network unavailable while resolving $safeTrackId.",
            )
        }

        // S0 In-Flight Coroutine Coalescing per (trackId, quality, forceRefresh, preferredCodec, excluded)
        val excludedKey = excludedResolvers.sorted().joinToString(",")
        val inFlightKey = "$safeTrackId|${targetQuality.name}|$forceRefresh|${preferredCodec.orEmpty()}|$excludedKey"
        val myDeferred = CompletableDeferred<MediaResolutionState>()
        val existingDeferred = inFlight.putIfAbsent(inFlightKey, myDeferred)
        if (existingDeferred != null) {
            return existingDeferred.await()
        }

        return try {
            // Re-check cache once we own the leader slot
            if (!forceRefresh && excludedResolvers.isEmpty()) {
                val cachedAfterLock = synchronized(cacheLock) { cache[safeTrackId] }
                if (
                    cachedAfterLock != null &&
                    cachedAfterLock.qualityTier == targetQuality &&
                    !UrlExpiryEvaluator.isExpiredOrExpiringSoon(cachedAfterLock.expiresAtEpochMs)
                ) {
                    val cachedValidation = StreamDurationValidator.validate(
                        metadataDurationMs = metadataDurationMs,
                        streamDurationMs = cachedAfterLock.durationMs,
                        contentLengthBytes = cachedAfterLock.contentLengthBytes,
                        bitrateKbps = cachedAfterLock.bitrateKbps,
                    )
                    if (cachedValidation is StreamDurationValidationResult.Valid) {
                        val ready = MediaResolutionState.Ready(cachedAfterLock)
                        myDeferred.complete(ready)
                        return ready
                    }
                    invalidate(safeTrackId)
                }
            }

            val directState = if (RESOLVER_DIRECT_REGISTRY !in excludedResolvers) {
                resolveDirectAuthorizedPublicStream(
                    trackId = safeTrackId,
                    targetQuality = targetQuality,
                    transport = transport,
                    btActive = btActive,
                    transitionKind = transitionKind,
                    metadataDurationMs = metadataDurationMs,
                )
            } else {
                null
            }

            val isYouTubeTrack = safeTrackId.startsWith("yt:") || safeTrackId.startsWith("ytm:")
            val innerTubeStartedMs = System.currentTimeMillis()
            val innerTubeState = if (isYouTubeTrack && prefs.preferInnerTubeResolver && RESOLVER_INNERTUBE !in excludedResolvers) {
                resolveInnerTubeStream(
                    trackId = safeTrackId,
                    forceRefresh = forceRefresh,
                    targetQuality = targetQuality,
                    transport = transport,
                    btActive = btActive,
                    transitionKind = transitionKind,
                    metadataDurationMs = metadataDurationMs,
                    excludedResolvers = excludedResolvers,
                )
            } else {
                null
            }
            val innerTubeElapsedMs = (System.currentTimeMillis() - innerTubeStartedMs).coerceAtLeast(0L)

            val ytdlpState = if (isYouTubeTrack && innerTubeState !is MediaResolutionState.Ready) {
                if (innerTubeState != null) {
                    val (errCode, errMsg) = when (innerTubeState) {
                        is MediaResolutionState.NotAuthorized -> innerTubeState.errorCode to innerTubeState.message
                        is MediaResolutionState.Unavailable -> innerTubeState.errorCode to innerTubeState.message
                        is MediaResolutionState.UnsupportedSource -> innerTubeState.errorCode to innerTubeState.message
                        is MediaResolutionState.Expired -> innerTubeState.errorCode to innerTubeState.message
                        is MediaResolutionState.NetworkFailure -> innerTubeState.errorCode to innerTubeState.message
                        is MediaResolutionState.PreviewOnly -> innerTubeState.errorCode to innerTubeState.message
                        is MediaResolutionState.Ready -> null to null
                    }
                    FallbackReportRecorder.record(
                        PipelineFallbackReport(
                            videoId = safeTrackId,
                            fromResolver = PipelineResolverKind.NATIVE_INNERTUBE,
                            toResolver = PipelineResolverKind.YT_DLP_SIDECAR,
                            reason = FallbackReportRecorder.classifyReason(errCode, errMsg),
                            latencyMs = innerTubeElapsedMs,
                        ),
                    )
                }
                resolveYtdlpStream(
                    trackId = safeTrackId,
                    forceRefresh = forceRefresh,
                    targetQuality = targetQuality,
                    transport = transport,
                    btActive = btActive,
                    transitionKind = transitionKind,
                    metadataDurationMs = metadataDurationMs,
                    excludedResolvers = excludedResolvers,
                )
            } else {
                null
            }

            val isDefaultUnconfiguredBackend = prefs.backendBaseUrl.trim().trimEnd('/') ==
                com.example.BuildConfig.BACKEND_BASE_URL.trim().trimEnd('/')
            val resolvedState = when {
                directState is MediaResolutionState.Ready -> directState
                directState is MediaResolutionState.UnsupportedSource -> directState
                innerTubeState is MediaResolutionState.Ready -> innerTubeState
                ytdlpState is MediaResolutionState.Ready -> ytdlpState
                ytdlpState is MediaResolutionState.UnsupportedSource -> ytdlpState
                ytdlpState is MediaResolutionState.PreviewOnly -> ytdlpState
                innerTubeState is MediaResolutionState.PreviewOnly -> innerTubeState
                innerTubeState is MediaResolutionState.UnsupportedSource -> innerTubeState
                innerTubeState is MediaResolutionState.Unavailable -> innerTubeState
                isYouTubeTrack && innerTubeState != null && prefs.preferDirectInnerTube &&
                    (ytdlpState == null || (ytdlpState is MediaResolutionState.NetworkFailure && isDefaultUnconfiguredBackend)) ->
                    innerTubeState
                // Backend YouTube resolver failures are authoritative for yt:/ytm: tracks;
                // do not fall through to the licensed backend resolver for these IDs.
                isYouTubeTrack && (ytdlpState != null || innerTubeState != null) -> ytdlpState ?: innerTubeState!!
                RESOLVER_BACKEND !in excludedResolvers -> {
                    val backendState = resolveRemoteAuthorized(
                        trackId = safeTrackId,
                        forceRefresh = forceRefresh,
                        preferredCodec = preferredCodec,
                        targetQuality = targetQuality,
                        transport = transport,
                        btActive = btActive,
                        transitionKind = transitionKind,
                        allowServerTranscoding = prefs.allowServerTranscoding,
                        baseUrl = prefs.backendBaseUrl,
                        metadataDurationMs = metadataDurationMs,
                    )
                    // If direct candidate was preview-only and backend also could not produce a full stream,
                    // surface the more informative PreviewOnly state so the user knows why playback refused a 30s clip.
                    if (backendState !is MediaResolutionState.Ready && directState is MediaResolutionState.PreviewOnly) {
                        directState
                    } else {
                        backendState
                    }
                }
                directState != null -> directState
                innerTubeState != null -> innerTubeState
                ytdlpState != null -> ytdlpState
                else -> MediaResolutionState.Unavailable(
                    trackId = safeTrackId,
                    errorCode = "no_remaining_resolvers",
                    message = "All authorized resolvers were exhausted for $safeTrackId.",
                )
            }
            myDeferred.complete(resolvedState)
            resolvedState
        } catch (ce: CancellationException) {
            throw ce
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
        metadataDurationMs: Long? = null,
    ): MediaResolutionState? {
        // Strictly never fabricate or resolve YouTube audio streams directly.
        if (trackId.startsWith("ytm:") || trackId.startsWith("yt:")) {
            return null
        }

        val descriptor: AuthorizedStreamDescriptor? = when {
            trackId.startsWith("audius:") -> {
                val streamUri = runCatching {
                    val safeId = PlaybackUriValidator.validateSafeIdentifier(
                        trackId.removePrefix("audius:"),
                        "audiusTrackId",
                    )
                    "https://api.audius.co/v1/tracks/$safeId/stream?app_name=Cadence"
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
                ?: runCatching { database.podcastDao().getEpisodeById(trackId) }
                    .getOrNull()
                    ?.let { entity ->
                        val url = entity.enclosureUrl?.trim()?.takeIf { it.startsWith("https://") }
                            ?: return@let null
                        val mime = entity.enclosureMimeType?.takeIf { it.isNotBlank() }
                            ?: if (url.contains(".m4a", ignoreCase = true)) "audio/mp4" else "audio/mpeg"
                        val codec = when {
                            mime.contains("mp4") || mime.contains("aac") -> "aac"
                            mime.contains("ogg") || mime.contains("opus") -> "opus"
                            else -> "mp3"
                        }
                        AuthorizedStreamDescriptor(
                            trackId = trackId,
                            playbackUri = url,
                            qualityLabel = "Podcast · RSS Audio",
                            codec = codec,
                            mimeType = mime,
                            durationSeconds = entity.durationSeconds.takeIf { it > 0 },
                            offlinePermitted = true,
                        ).also { AuthorizedPlaybackUriRegistry.register(it) }
                    }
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

        val descriptorDurationMs = descriptor.durationSeconds?.takeIf { it > 0 }?.toLong()?.times(1_000L)
        when (
            val validation = StreamDurationValidator.validate(
                metadataDurationMs = metadataDurationMs,
                streamDurationMs = descriptorDurationMs,
                contentLengthBytes = descriptor.contentLengthBytes,
                bitrateKbps = descriptor.bitrateKbps,
            )
        ) {
            is StreamDurationValidationResult.PreviewOnly -> {
                CadenceDiagnosticsLog.warn("Resolver", "Rejected preview-only direct stream for $trackId: ${validation.reason}")
                return MediaResolutionState.PreviewOnly(
                    trackId = trackId,
                    reportedDurationMs = validation.reportedDurationMs,
                    metadataDurationMs = validation.metadataDurationMs,
                    errorCode = "preview_only",
                    message = validation.reason,
                )
            }
            is StreamDurationValidationResult.TruncatedContentLength -> {
                CadenceDiagnosticsLog.warn("Resolver", "Rejected truncated direct stream for $trackId: ${validation.reason}")
                return MediaResolutionState.PreviewOnly(
                    trackId = trackId,
                    reportedDurationMs = validation.estimatedDurationMs,
                    metadataDurationMs = validation.metadataDurationMs,
                    errorCode = "truncated_content_length",
                    message = validation.reason,
                )
            }
            StreamDurationValidationResult.Valid -> Unit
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
            bitrateKbps = descriptor.bitrateKbps,
            contentLengthBytes = descriptor.contentLengthBytes,
            durationMs = descriptorDurationMs,
            resolverName = RESOLVER_DIRECT_REGISTRY,
        )
        synchronized(cacheLock) {
            cache[trackId] = entry
        }
        return MediaResolutionState.Ready(entry)
    }

    private suspend fun resolveInnerTubeStream(
        trackId: String,
        forceRefresh: Boolean,
        targetQuality: StreamQuality,
        transport: NetworkTransport,
        btActive: Boolean,
        transitionKind: TransitionKind,
        metadataDurationMs: Long? = null,
        excludedResolvers: Set<String>,
    ): MediaResolutionState? {
        if (!trackId.startsWith("yt:") && !trackId.startsWith("ytm:")) return null
        if (RESOLVER_INNERTUBE in excludedResolvers) return null

        val prefs = PlaybackPreferencesStore.state.value
        val videoId = trackId.removePrefix("yt:").removePrefix("ytm:")
        if (!PlaybackUriValidator.validateSafeIdentifierOrNull(videoId, "videoId")) {
            return MediaResolutionState.Unavailable(
                trackId = trackId,
                errorCode = "invalid_video_id",
                message = "Invalid YouTube video identifier.",
            )
        }
        val kind = if ((metadataDurationMs ?: 0L) >= 1_200_000L) "podcast" else "music"
        val acceptCodecs = CodecCapabilityMatrix.inspect(context).acceptCodecsList().joinToString(",")

        if (!forceRefresh && excludedResolvers.isEmpty()) {
            val cached = synchronized(cacheLock) { cache[trackId] }
            if (
                cached != null &&
                cached.qualityTier == targetQuality &&
                cached.resolverName == RESOLVER_INNERTUBE &&
                !UrlExpiryEvaluator.isExpiredOrExpiringSoon(cached.expiresAtEpochMs)
            ) {
                val cachedValidation = StreamDurationValidator.validate(
                    metadataDurationMs = metadataDurationMs,
                    streamDurationMs = cached.durationMs,
                    contentLengthBytes = cached.contentLengthBytes,
                    bitrateKbps = cached.bitrateKbps,
                )
                if (cachedValidation is StreamDurationValidationResult.Valid) {
                    return MediaResolutionState.Ready(cached)
                }
                invalidate(trackId)
            }
        }

        val directAttempt = if (prefs.preferDirectInnerTube) {
            resolveDirectInnerTubeFallback(
                trackId = trackId,
                videoId = videoId,
                targetQuality = targetQuality,
                acceptCodecs = acceptCodecs,
                transport = transport,
                btActive = btActive,
                transitionKind = transitionKind,
            )
        } else {
            null
        }
        if (directAttempt is MediaResolutionState.Ready) {
            return directAttempt
        }

        return try {
            val resolved = catalogRepository.resolveInnerTubeMetadata(
                baseUrl = prefs.backendBaseUrl,
                videoId = videoId,
                kind = kind,
                quality = targetQuality.name.lowercase(),
                acceptCodecs = acceptCodecs,
                authorizationHeader = authorizationTokenProvider()?.let {
                    if (it.startsWith("Bearer ", ignoreCase = true)) it else "Bearer $it"
                },
            )
            val mediaUri = buildInnerTubeProxyUri(
                baseUrl = prefs.backendBaseUrl,
                videoId = videoId,
                kind = kind,
                quality = targetQuality.name.lowercase(),
                acceptCodecs = acceptCodecs,
            ) ?: return directAttempt ?: MediaResolutionState.Unavailable(
                trackId = trackId,
                errorCode = "invalid_backend_url",
                message = "Backend base URL is not configured for InnerTube playback.",
            )

            val resolvedDurationMs = (resolved.durationS * 1000).toLong()
            when (
                val validation = StreamDurationValidator.validate(
                    metadataDurationMs = metadataDurationMs,
                    streamDurationMs = resolvedDurationMs.takeIf { it > 0 },
                    contentLengthBytes = resolved.contentLength,
                    bitrateKbps = resolved.bitrateKbps,
                )
            ) {
                is StreamDurationValidationResult.PreviewOnly -> {
                    CadenceDiagnosticsLog.warn("Resolver", "Rejected preview-only InnerTube stream for $trackId: ${validation.reason}")
                    return MediaResolutionState.PreviewOnly(
                        trackId = trackId,
                        reportedDurationMs = validation.reportedDurationMs,
                        metadataDurationMs = validation.metadataDurationMs,
                        errorCode = "preview_only",
                        message = validation.reason,
                    )
                }
                is StreamDurationValidationResult.TruncatedContentLength -> {
                    CadenceDiagnosticsLog.warn("Resolver", "Rejected truncated InnerTube stream for $trackId: ${validation.reason}")
                    return MediaResolutionState.PreviewOnly(
                        trackId = trackId,
                        reportedDurationMs = validation.estimatedDurationMs,
                        metadataDurationMs = validation.metadataDurationMs,
                        errorCode = "truncated_content_length",
                        message = validation.reason,
                    )
                }
                StreamDurationValidationResult.Valid -> Unit
            }

            val effectiveTransition = if (btActive) TransitionKind.GAPLESS else transitionKind
            val label = QualityBadgeFormatter.formatUnifiedBadge(
                codec = resolved.codec,
                bitrateKbps = resolved.bitrateKbps,
                bitsPerSample = null,
                sampleRateHz = resolved.sampleRate,
                pathLabel = if (btActive) "Bluetooth" else "ExoPlayer (InnerTube)",
                transition = effectiveTransition,
                isBluetoothOutput = btActive,
                isTranscoded = false,
            )

            CadenceDiagnosticsLog.info(
                "Resolver",
                "Resolved InnerTube $trackId codec=${resolved.codec} url=${BackendClientFactory.redactSensitiveUrl(mediaUri)}",
            )

            val entry = ResolvedStreamEntry(
                uri = Uri.parse(mediaUri),
                localFilePath = null,
                qualityLabel = label,
                transportLabel = if (btActive) "Bluetooth (re-encoded)" else transport.label,
                engineRoute = AudioEngineRoute.EXOPLAYER_STREAM,
                expiresAtEpochMs = parseIso8601ToEpochMs(resolved.expiresAt),
                qualityTier = targetQuality,
                codec = resolved.codec,
                mimeType = resolved.mimeType,
                sampleRateHz = resolved.sampleRate,
                loudnessDb = resolved.loudness,
                isTranscoded = false,
                isBluetoothOutput = btActive,
                transitionKind = effectiveTransition,
                offlinePermitted = false,
                refreshSupported = true,
                bitrateKbps = resolved.bitrateKbps,
                contentLengthBytes = resolved.contentLength,
                durationMs = resolvedDurationMs.takeIf { it > 0 },
                resolverName = RESOLVER_INNERTUBE,
            )
            synchronized(cacheLock) {
                cache[trackId] = entry
            }
            MediaResolutionState.Ready(entry)
        } catch (ce: CancellationException) {
            throw ce
        } catch (httpErr: HttpException) {
            when (val code = httpErr.code()) {
                403 -> directAttempt ?: MediaResolutionState.NotAuthorized(
                    trackId = trackId,
                    errorCode = "http_403",
                    message = "Authorization denied by InnerTube backend.",
                )
                404, 502, 503 -> {
                    directAttempt ?: resolveDirectInnerTubeFallback(
                        trackId = trackId,
                        videoId = videoId,
                        targetQuality = targetQuality,
                        acceptCodecs = acceptCodecs,
                        transport = transport,
                        btActive = btActive,
                        transitionKind = transitionKind,
                    ) ?: MediaResolutionState.Unavailable(
                        trackId = trackId,
                        errorCode = "http_$code",
                        message = "InnerTube backend returned HTTP $code for $trackId.",
                    )
                }
                422 -> directAttempt ?: MediaResolutionState.UnsupportedSource(
                    trackId = trackId,
                    errorCode = "no_audio_format",
                    message = "No direct audio-only format available via InnerTube.",
                )
                504 -> directAttempt ?: MediaResolutionState.NetworkFailure(
                    trackId = trackId,
                    errorCode = "timeout",
                    message = "InnerTube backend timed out.",
                )
                else -> directAttempt ?: MediaResolutionState.Unavailable(
                    trackId = trackId,
                    errorCode = "http_$code",
                    message = "InnerTube backend returned HTTP $code for $trackId.",
                )
            }
        } catch (ioErr: IOException) {
            directAttempt ?: resolveDirectInnerTubeFallback(
                trackId = trackId,
                videoId = videoId,
                targetQuality = targetQuality,
                acceptCodecs = acceptCodecs,
                transport = transport,
                btActive = btActive,
                transitionKind = transitionKind,
            ) ?: MediaResolutionState.NetworkFailure(
                trackId = trackId,
                errorCode = "network_failure",
                message = ioErr.message ?: "Network failure resolving InnerTube $trackId.",
            )
        } catch (t: Throwable) {
            directAttempt ?: MediaResolutionState.NetworkFailure(
                trackId = trackId,
                errorCode = "innertube_resolution_failed",
                message = t.message ?: "InnerTube resolution failed for $trackId.",
            )
        }
    }

    private suspend fun resolveDirectInnerTubeFallback(
        trackId: String,
        videoId: String,
        targetQuality: StreamQuality,
        acceptCodecs: String?,
        transport: NetworkTransport,
        btActive: Boolean,
        transitionKind: TransitionKind,
    ): MediaResolutionState? {
        val result = catalogRepository.resolveDirectInnerTubeStream(
            videoId = videoId,
            quality = targetQuality.name.lowercase(),
            acceptCodecs = acceptCodecs,
        ) ?: return null

        return when (result) {
            is com.example.data.remote.DirectInnerTubePlayerResult.Ready -> {
                val stream = result.stream
                val effectiveTransition = if (btActive) TransitionKind.GAPLESS else transitionKind
                val label = QualityBadgeFormatter.formatUnifiedBadge(
                    codec = stream.codec,
                    bitrateKbps = stream.bitrateKbps,
                    bitsPerSample = null,
                    sampleRateHz = stream.sampleRateHz,
                    pathLabel = if (btActive) "Bluetooth" else "ExoPlayer (InnerTube)",
                    transition = effectiveTransition,
                    isBluetoothOutput = btActive,
                    isTranscoded = false,
                )
                val entry = ResolvedStreamEntry(
                    uri = Uri.parse(stream.url),
                    localFilePath = null,
                    qualityLabel = label,
                    transportLabel = if (btActive) "Bluetooth (re-encoded)" else transport.label,
                    engineRoute = AudioEngineRoute.EXOPLAYER_STREAM,
                    expiresAtEpochMs = stream.expiresAtEpochMs,
                    qualityTier = targetQuality,
                    codec = stream.codec,
                    mimeType = stream.mimeType,
                    sampleRateHz = stream.sampleRateHz,
                    loudnessDb = stream.loudnessDb?.toFloat(),
                    isTranscoded = false,
                    isBluetoothOutput = btActive,
                    transitionKind = effectiveTransition,
                    offlinePermitted = false,
                    refreshSupported = true,
                    bitrateKbps = stream.bitrateKbps,
                    contentLengthBytes = stream.contentLengthBytes,
                    durationMs = stream.durationMs,
                    resolverName = RESOLVER_INNERTUBE,
                    userAgent = stream.userAgent,
                )
                synchronized(cacheLock) {
                    cache[trackId] = entry
                }
                MediaResolutionState.Ready(entry)
            }
            is com.example.data.remote.DirectInnerTubePlayerResult.CipherProtected ->
                MediaResolutionState.UnsupportedSource(
                    trackId = trackId,
                    errorCode = "cipher_protected",
                    message = result.message,
                )
            is com.example.data.remote.DirectInnerTubePlayerResult.Unavailable ->
                MediaResolutionState.Unavailable(
                    trackId = trackId,
                    errorCode = result.errorCode,
                    message = result.message,
                )
            is com.example.data.remote.DirectInnerTubePlayerResult.NetworkFailure ->
                MediaResolutionState.NetworkFailure(
                    trackId = trackId,
                    errorCode = "network_failure",
                    message = result.message,
                )
        }
    }

    private suspend fun resolveYtdlpStream(
        trackId: String,
        forceRefresh: Boolean,
        targetQuality: StreamQuality,
        transport: NetworkTransport,
        btActive: Boolean,
        transitionKind: TransitionKind,
        metadataDurationMs: Long? = null,
        excludedResolvers: Set<String>,
    ): MediaResolutionState? {
        // Only handle yt: prefix tracks
        if (!trackId.startsWith("yt:") && !trackId.startsWith("ytm:")) {
            return null
        }

        if (RESOLVER_YTDLP in excludedResolvers) {
            return null
        }

        val prefs = PlaybackPreferencesStore.state.value
        val videoId = trackId.removePrefix("yt:").removePrefix("ytm:")
        val kind = if ((metadataDurationMs ?: 0) >= 1200_000L) "podcast" else "music"
        val acceptCodecs = CodecCapabilityMatrix.inspect(context).acceptCodecsList().joinToString(",")
        if (!PlaybackUriValidator.validateSafeIdentifierOrNull(videoId, "videoId")) {
            return MediaResolutionState.Unavailable(
                trackId = trackId,
                errorCode = "invalid_video_id",
                message = "Invalid YouTube video identifier.",
            )
        }

        // Check if we have a cached resolved stream
        if (!forceRefresh && excludedResolvers.isEmpty()) {
            val cached = synchronized(cacheLock) { cache[trackId] }
            if (
                cached != null &&
                cached.qualityTier == targetQuality &&
                cached.resolverName == RESOLVER_YTDLP &&
                !UrlExpiryEvaluator.isExpiredOrExpiringSoon(cached.expiresAtEpochMs)
            ) {
                val cachedValidation = StreamDurationValidator.validate(
                    metadataDurationMs = metadataDurationMs,
                    streamDurationMs = cached.durationMs,
                    contentLengthBytes = cached.contentLengthBytes,
                    bitrateKbps = cached.bitrateKbps,
                )
                if (cachedValidation is StreamDurationValidationResult.Valid) {
                    return MediaResolutionState.Ready(cached)
                }
                invalidate(trackId)
            }
        }

        return try {
            // Call yt-dlp metadata endpoint (prefetch only; upstream URL/headers stay server-side)
            val resolved = catalogRepository.resolveYtdlpMetadata(
                baseUrl = prefs.backendBaseUrl,
                videoId = videoId,
                kind = kind,
                quality = targetQuality.name.lowercase(),
                acceptCodecs = acceptCodecs,
                authorizationHeader = authorizationTokenProvider()?.let {
                    if (it.startsWith("Bearer ", ignoreCase = true)) it else "Bearer $it"
                },
            )

            // Playback/download always goes through the backend Range proxy; the Android
            // client never contacts GoogleVideo/YouTube stream hosts directly.
            val mediaUri = buildYtdlpProxyUri(
                baseUrl = prefs.backendBaseUrl,
                videoId = videoId,
                kind = kind,
                quality = targetQuality.name.lowercase(),
                acceptCodecs = acceptCodecs,
            ) ?: return MediaResolutionState.Unavailable(
                trackId = trackId,
                errorCode = "invalid_backend_url",
                message = "Backend base URL is not configured for yt-dlp playback.",
            )
            val validatedUri = mediaUri

            val resolvedDurationMs = (resolved.durationS * 1000).toLong()
            when (
                val validation = StreamDurationValidator.validate(
                    metadataDurationMs = metadataDurationMs,
                    streamDurationMs = resolvedDurationMs.takeIf { it > 0 },
                    contentLengthBytes = resolved.contentLength,
                    bitrateKbps = resolved.bitrateKbps,
                )
            ) {
                is StreamDurationValidationResult.PreviewOnly -> {
                    CadenceDiagnosticsLog.warn("Resolver", "Rejected preview-only yt-dlp stream for $trackId: ${validation.reason}")
                    return MediaResolutionState.PreviewOnly(
                        trackId = trackId,
                        reportedDurationMs = validation.reportedDurationMs,
                        metadataDurationMs = validation.metadataDurationMs,
                        errorCode = "preview_only",
                        message = validation.reason,
                    )
                }
                is StreamDurationValidationResult.TruncatedContentLength -> {
                    CadenceDiagnosticsLog.warn("Resolver", "Rejected truncated yt-dlp stream for $trackId: ${validation.reason}")
                    return MediaResolutionState.PreviewOnly(
                        trackId = trackId,
                        reportedDurationMs = validation.estimatedDurationMs,
                        metadataDurationMs = validation.metadataDurationMs,
                        errorCode = "truncated_content_length",
                        message = validation.reason,
                    )
                }
                StreamDurationValidationResult.Valid -> Unit
            }

            val effectiveTransition = if (btActive) TransitionKind.GAPLESS else transitionKind
            val label = QualityBadgeFormatter.formatUnifiedBadge(
                codec = resolved.codec,
                bitrateKbps = resolved.bitrateKbps,
                bitsPerSample = null,
                sampleRateHz = resolved.sampleRate,
                pathLabel = if (btActive) "Bluetooth" else "ExoPlayer (yt-dlp)",
                transition = effectiveTransition,
                isBluetoothOutput = btActive,
                isTranscoded = false,
            )

            CadenceDiagnosticsLog.info(
                "Resolver",
                "Resolved yt-dlp $trackId codec=${resolved.codec} url=${BackendClientFactory.redactSensitiveUrl(validatedUri)}",
            )

            val entry = ResolvedStreamEntry(
                uri = Uri.parse(validatedUri),
                localFilePath = null,
                qualityLabel = label,
                transportLabel = if (btActive) "Bluetooth (re-encoded)" else transport.label,
                engineRoute = AudioEngineRoute.EXOPLAYER_STREAM,
                expiresAtEpochMs = parseIso8601ToEpochMs(resolved.expiresAt),
                qualityTier = targetQuality,
                codec = resolved.codec,
                mimeType = resolved.mimeType,
                sampleRateHz = resolved.sampleRate,
                loudnessDb = resolved.loudness,
                isTranscoded = false,
                isBluetoothOutput = btActive,
                transitionKind = effectiveTransition,
                offlinePermitted = true,
                refreshSupported = true,
                bitrateKbps = resolved.bitrateKbps,
                contentLengthBytes = resolved.contentLength,
                durationMs = resolvedDurationMs.takeIf { it > 0 },
                resolverName = RESOLVER_YTDLP,
            )
            synchronized(cacheLock) {
                cache[trackId] = entry
            }
            MediaResolutionState.Ready(entry)
        } catch (httpErr: retrofit2.HttpException) {
            return when (val code = httpErr.code()) {
                403 -> MediaResolutionState.NotAuthorized(
                    trackId = trackId,
                    errorCode = "http_403",
                    message = "Authorization denied by yt-dlp backend.",
                )
                404 -> MediaResolutionState.Unavailable(
                    trackId = trackId,
                    errorCode = "not_found",
                    message = "Video not found on YouTube.",
                )
                422 -> MediaResolutionState.UnsupportedSource(
                    trackId = trackId,
                    errorCode = "no_audio_format",
                    message = "No audio-only format available for this video.",
                )
                503 -> MediaResolutionState.Unavailable(
                    trackId = trackId,
                    errorCode = "extractor_outdated",
                    message = "YouTube extractor is outdated; backend update required.",
                )
                504 -> MediaResolutionState.NetworkFailure(
                    trackId = trackId,
                    errorCode = "timeout",
                    message = "yt-dlp backend timeout.",
                )
                else -> MediaResolutionState.Unavailable(
                    trackId = trackId,
                    errorCode = "http_$code",
                    message = "yt-dlp backend returned HTTP $code for $trackId.",
                )
            }
        } catch (ioErr: IOException) {
            MediaResolutionState.NetworkFailure(
                trackId = trackId,
                errorCode = "network_failure",
                message = ioErr.message ?: "Network failure resolving yt-dlp $trackId.",
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            MediaResolutionState.NetworkFailure(
                trackId = trackId,
                errorCode = "ytdlp_resolution_failed",
                message = t.message ?: "yt-dlp resolution failed for $trackId.",
            )
        }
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
        metadataDurationMs: Long? = null,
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
            metadataDurationSeconds = metadataDurationMs?.takeIf { it > 0L }?.let { (it / 1_000L).toInt() },
        )

        return executeAuthorizedResolve(
            request = request,
            allowSingleRefreshOnExpiry = !forceRefresh,
            targetQuality = targetQuality,
            transport = transport,
            btActive = btActive,
            transitionKind = transitionKind,
            baseUrl = baseUrl,
            metadataDurationMs = metadataDurationMs,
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
        metadataDurationMs: Long? = null,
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
                            metadataDurationMs = metadataDurationMs,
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

                val dtoDurationMs = dto.durationSeconds?.takeIf { it > 0 }?.toLong()?.times(1_000L)
                when (
                    val validation = StreamDurationValidator.validate(
                        metadataDurationMs = metadataDurationMs,
                        streamDurationMs = dtoDurationMs,
                        contentLengthBytes = dto.contentLengthBytes,
                        bitrateKbps = dto.bitrateKbps,
                    )
                ) {
                    is StreamDurationValidationResult.PreviewOnly -> {
                        CadenceDiagnosticsLog.warn(
                            "Resolver",
                            "Rejected preview-only backend stream for ${request.trackId}: ${validation.reason}",
                        )
                        return MediaResolutionState.PreviewOnly(
                            trackId = request.trackId,
                            reportedDurationMs = validation.reportedDurationMs,
                            metadataDurationMs = validation.metadataDurationMs,
                            errorCode = "preview_only",
                            message = validation.reason,
                        )
                    }
                    is StreamDurationValidationResult.TruncatedContentLength -> {
                        CadenceDiagnosticsLog.warn(
                            "Resolver",
                            "Rejected truncated backend stream for ${request.trackId}: ${validation.reason}",
                        )
                        return MediaResolutionState.PreviewOnly(
                            trackId = request.trackId,
                            reportedDurationMs = validation.estimatedDurationMs,
                            metadataDurationMs = validation.metadataDurationMs,
                            errorCode = "truncated_content_length",
                            message = validation.reason,
                        )
                    }
                    StreamDurationValidationResult.Valid -> Unit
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
                    bitrateKbps = dto.bitrateKbps,
                    contentLengthBytes = dto.contentLengthBytes,
                    durationMs = dtoDurationMs,
                    resolverName = RESOLVER_BACKEND,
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
                        metadataDurationMs = metadataDurationMs,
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
            PlaybackResolutionStatusDto.UNAVAILABLE -> {
                if (dto.errorCode == "preview_only" || dto.errorCode == "truncated_content_length") {
                    MediaResolutionState.PreviewOnly(
                        trackId = request.trackId,
                        reportedDurationMs = dto.durationSeconds?.toLong()?.times(1_000L),
                        metadataDurationMs = metadataDurationMs,
                        errorCode = dto.errorCode,
                        message = dto.errorMessage ?: "Source only provided a short preview instead of the full audio item.",
                    )
                } else {
                    MediaResolutionState.Unavailable(
                        trackId = request.trackId,
                        errorCode = dto.errorCode ?: "unavailable",
                        message = dto.errorMessage ?: "Track unavailable from this source.",
                    )
                }
            }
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
        trackId.startsWith("yt:") -> SourceType.YOUTUBE_MUSIC to trackId.removePrefix("yt:")
        trackId.startsWith("licensed:") -> SourceType.LICENSED_CATALOG to trackId.removePrefix("licensed:")
        trackId.startsWith("local:") -> SourceType.LOCAL to trackId.removePrefix("local:")
        ":" in trackId -> SourceType.LICENSED_CATALOG to trackId.substringAfter(':')
        else -> SourceType.LICENSED_CATALOG to trackId
    }

    /**
     * Builds the backend Range-proxy media URI for a yt-dlp track. The base URL is the
     * user-configured Cadence backend (normalized, may be LAN/Tailscale http in dev), so
     * no public-host validation is applied here — metadata resolution through the same
     * base already succeeded before this is called.
     */
    internal fun buildInnerTubeProxyUri(
        baseUrl: String,
        videoId: String,
        kind: String,
        quality: String,
        acceptCodecs: String?,
    ): String? {
        return runCatching {
            val base = BackendClientFactory.normalizeBaseUrl(baseUrl.trim()).trimEnd('/')
            Uri.parse("$base/v1/innertube/stream/$videoId")
                .buildUpon()
                .appendQueryParameter("kind", kind)
                .appendQueryParameter("quality", quality)
                .apply { if (!acceptCodecs.isNullOrBlank()) appendQueryParameter("accept_codecs", acceptCodecs) }
                .build()
                .toString()
        }.getOrNull()
    }

    internal fun buildYtdlpProxyUri(
        baseUrl: String,
        videoId: String,
        kind: String,
        quality: String,
        acceptCodecs: String?,
    ): String? {
        return runCatching {
            val base = BackendClientFactory.normalizeBaseUrl(baseUrl.trim()).trimEnd('/')
            Uri.parse("$base/v1/stream/$videoId")
                .buildUpon()
                .appendQueryParameter("kind", kind)
                .appendQueryParameter("quality", quality)
                .apply { if (!acceptCodecs.isNullOrBlank()) appendQueryParameter("accept_codecs", acceptCodecs) }
                .build()
                .toString()
        }.getOrNull()
    }

    internal fun parseIso8601ToEpochMs(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return runCatching { java.time.Instant.parse(value.trim()).toEpochMilli() }
            .getOrElse {
                runCatching { java.time.OffsetDateTime.parse(value.trim()).toInstant().toEpochMilli() }.getOrNull()
            }
    }

    companion object {
        const val CADENCE_SCHEME = "cadence"
        const val CADENCE_AUTHORITY = "stream"
        const val RESOLVER_DIRECT_REGISTRY = "direct_authorized_registry"
        const val RESOLVER_BACKEND = "backend_playback_resolve"
        const val RESOLVER_INNERTUBE = "backend_innertube_stream"
        const val RESOLVER_YTDLP = "backend_ytdlp_stream"
        private const val STAGED_LOCAL_DIR = "staged_local_audio"
        private const val MAX_CACHE_ENTRIES = 256
        private const val MAX_STAGED_LOCAL_FILES = 16
        private const val DIRECT_STREAM_CACHE_TTL_MS = 30 * 60 * 1000L
        private val AUDIUS_STREAM_HOSTS = setOf("api.audius.co")
    }
}
