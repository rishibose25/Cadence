package com.example.playback

import android.content.Context
import android.net.Uri
import android.os.Build
import com.example.core.ffi.RustCoreBridge
import com.example.data.contract.SourceType
import com.example.data.contract.StreamQuality
import com.example.data.local.db.CadenceDatabase
import com.example.data.local.db.DownloadedTrackEntity
import com.example.data.repository.CatalogRepository
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

data class ResolvedStreamEntry(
    val uri: Uri,
    val localFilePath: String?,
    val qualityLabel: String,
    val transportLabel: String,
    val engineRoute: AudioEngineRoute,
    val expiresAtEpochMs: Long?,
    val qualityTier: StreamQuality,
)

/**
 * Resolves `cadence://stream/track/<trackId>` virtual URIs with strict priority:
 * 1) Completed offline downloads (`filesDir/offline_tracks`)
 * 2) Scanned MediaStore local audio files (`content://`)
 * 3) Bundled sample local WAV assets (`sample:*`)
 * 4) Offline Mode gate (blocks uncached network requests)
 * 5) Live HTTPS audio-only stream resolution via FastAPI
 */
class StreamResolver(
    private val context: Context,
    private val catalogRepository: CatalogRepository = CatalogRepository(),
) {
    private val cache = ConcurrentHashMap<String, ResolvedStreamEntry>()
    private val database by lazy { CadenceDatabase.getInstance(context.applicationContext) }

    fun invalidate(trackId: String) {
        cache.remove(trackId)
    }

    fun clearCache() {
        cache.clear()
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
        val dir = File(context.applicationContext.filesDir, com.example.data.local.OfflineDownloadManager.OFFLINE_TRACKS_DIR)
        if (!dir.exists()) return false
        val prefix = com.example.data.local.OfflineDownloadManager.sanitizeFileName(trackId)
        return dir.listFiles()?.any { it.name.startsWith(prefix) && !it.name.endsWith(".part") && it.length() > 0L } == true
    }

    suspend fun resolve(trackId: String, forceRefresh: Boolean = false): ResolvedStreamEntry {
        val transport = StreamQualityPolicy.currentTransport(context)
        val targetQuality = PlaybackPreferencesStore.activeQualityFor(transport)

        // 1. Offline downloaded file takes highest priority (zero network required)
        val downloaded = runCatching { database.downloadedTrackDao().getByTrackId(trackId) }.getOrNull()
        if (downloaded != null &&
            downloaded.status == DownloadedTrackEntity.STATUS_COMPLETED &&
            downloaded.localFilePath.isNotBlank()
        ) {
            val file = File(downloaded.localFilePath)
            if (file.exists() && file.length() > 0L) {
                val fileUri = Uri.fromFile(file)
                val isLossless = downloaded.localFilePath.endsWith(".flac", true) ||
                    downloaded.localFilePath.endsWith(".wav", true) ||
                    downloaded.localFilePath.endsWith(".alac", true)
                val route = if (isLossless && RustCoreBridge.isNativeLibraryLoaded()) {
                    AudioEngineRoute.RUST_SYMPHONIA_OBOE
                } else {
                    AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK
                }
                return ResolvedStreamEntry(
                    uri = fileUri,
                    localFilePath = file.absolutePath,
                    qualityLabel = downloaded.qualityLabel.ifBlank { "Offline" },
                    transportLabel = "Offline",
                    engineRoute = route,
                    expiresAtEpochMs = null,
                    qualityTier = targetQuality,
                )
            }
        }

        // 2. Scanned MediaStore local audio track (`content://`)
        val localTrack = runCatching { database.localTrackDao().getById(trackId) }.getOrNull()
        if (localTrack != null && localTrack.contentUri.isNotBlank()) {
            return ResolvedStreamEntry(
                uri = Uri.parse(localTrack.contentUri),
                localFilePath = null,
                qualityLabel = localTrack.qualityLabel.ifBlank { "Local" },
                transportLabel = "Device",
                engineRoute = AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK,
                expiresAtEpochMs = null,
                qualityTier = targetQuality,
            )
        }

        // 3. Built-in sample WAV preview/lossless demo tracks (or sample podcast episodes)
        if (trackId.startsWith("sample:") || trackId.startsWith("sample_pod:") || trackId.startsWith("local:")) {
            val sampleAssetId = if (trackId.startsWith("sample_pod:")) "sample:t4" else trackId
            val localUri = SampleAudioAssetGenerator.ensureSampleAudioUri(context, sampleAssetId)
            val localPath = localUri.path
            val rustLoaded = RustCoreBridge.isNativeLibraryLoaded()
            val route = AudioPathRouter.selectRoute(
                trackId = sampleAssetId,
                resolvedUriString = localUri.toString(),
                rustNativeLoaded = rustLoaded,
            )
            val caps = AudioOutputCapabilities.inspect(context)
            val label = when {
                trackId.startsWith("sample_pod:") -> "Podcast · Preview WAV"
                trackId == "sample:t5" || trackId == "sample:t8" || trackId.startsWith("local:") ->
                    QualityBadgeFormatter.formatLocalOrNative(
                        codec = "WAV",
                        bitsPerSample = 16,
                        sourceSampleRateHz = 44_100,
                        outputSampleRateHz = caps.hardwareSampleRateHz,
                        apiLevel = Build.VERSION.SDK_INT,
                        isBitPerfectUsbActive = false,
                        isLossless = true,
                        viaRustOboe = route == AudioEngineRoute.RUST_SYMPHONIA_OBOE,
                    )
                else -> "Preview WAV · ${caps.hardwareSampleRateHz / 1000}k"
            }

            return ResolvedStreamEntry(
                uri = localUri,
                localFilePath = localPath,
                qualityLabel = label,
                transportLabel = if (route == AudioEngineRoute.RUST_SYMPHONIA_OBOE && !trackId.startsWith("sample_pod:")) {
                    caps.outputPathSummary()
                } else {
                    "Local"
                },
                engineRoute = if (trackId.startsWith("sample_pod:")) AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK else route,
                expiresAtEpochMs = null,
                qualityTier = targetQuality,
            )
        }

        // 4. Offline mode or offline device blocks uncached remote resolution
        if (PlaybackPreferencesStore.state.value.offlineModeEnabled) {
            throw IOException("Offline mode is active for $trackId")
        }

        if (!forceRefresh) {
            val cached = cache[trackId]
            if (
                cached != null &&
                cached.qualityTier == targetQuality &&
                !UrlExpiryEvaluator.isExpiredOrExpiringSoon(cached.expiresAtEpochMs)
            ) {
                return cached
            }
        }

        if (transport == NetworkTransport.OFFLINE) {
            throw IOException("Network unavailable while resolving $trackId")
        }

        // 5. Online FastAPI audio-only resolution
        val baseUrl = PlaybackPreferencesStore.state.value.backendBaseUrl
        val resolution = catalogRepository.resolveStream(
            baseUrl = baseUrl,
            trackId = trackId,
            quality = targetQuality,
        )

        if (!resolution.audioOnly) {
            throw IOException("Refused non-audio stream for $trackId")
        }

        val url = resolution.streamUrl
        if (url.isNullOrBlank()) {
            throw IOException(
                "Stream resolution failed: backend returned requires_client_resolver=true for $trackId",
            )
        }

        val label = QualityBadgeFormatter.formatRemote(
            source = SourceType.YOUTUBE_MUSIC,
            codec = resolution.codec,
            bitrateKbps = resolution.bitrateKbps,
            fallbackLabel = "Audio ${targetQuality.name.lowercase()}",
        )

        val entry = ResolvedStreamEntry(
            uri = Uri.parse(url),
            localFilePath = null,
            qualityLabel = label,
            transportLabel = transport.label,
            engineRoute = AudioEngineRoute.EXOPLAYER_STREAM,
            expiresAtEpochMs = resolution.expiresAtEpochMs,
            qualityTier = targetQuality,
        )
        cache[trackId] = entry
        return entry
    }

    companion object {
        const val CADENCE_SCHEME = "cadence"
        const val CADENCE_AUTHORITY = "stream"
    }
}
