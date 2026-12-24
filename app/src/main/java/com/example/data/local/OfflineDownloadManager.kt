package com.example.data.local

import android.content.Context
import com.example.data.local.db.CadenceDatabase
import com.example.data.local.db.DownloadedTrackEntity
import com.example.data.remote.BackendClientFactory
import com.example.playback.SampleAudioAssetGenerator
import com.example.playback.StreamResolver
import com.example.ui.model.UiTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

data class OfflineStorageStats(
    val downloadedCount: Int = 0,
    val totalBytes: Long = 0L,
) {
    val totalMb: Float get() = totalBytes / (1024f * 1024f)
}

/**
 * Manages user-initiated offline audio downloads stored in app-private storage
 * (`filesDir/offline_tracks`), never exportable as a generic ripper.
 */
class OfflineDownloadManager(
    context: Context,
    private val db: CadenceDatabase = CadenceDatabase.getInstance(context),
    private val streamResolver: StreamResolver = StreamResolver(context),
) {
    private val appContext = context.applicationContext
    private val dao = db.downloadedTrackDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val downloadRoot: File
        get() = File(appContext.filesDir, OFFLINE_TRACKS_DIR).apply { mkdirs() }

    fun enqueueDownload(track: UiTrack) {
        if (isDownloadBlocked(track.id)) return
        if (activeJobs[track.id]?.isActive == true) return
        val job = scope.launch {
            runDownload(track)
        }
        activeJobs[track.id] = job
        job.invokeOnCompletion { activeJobs.remove(track.id) }
    }

    fun enqueueBatch(tracks: List<UiTrack>) {
        tracks.forEach { track ->
            if (!track.id.startsWith("local:") && !isDownloadBlocked(track.id)) {
                enqueueDownload(track)
            }
        }
    }

    fun cancelDownload(trackId: String) {
        activeJobs.remove(trackId)?.cancel()
        scope.launch {
            dao.deleteByTrackId(trackId)
            deleteTrackFiles(trackId)
        }
    }

    suspend fun removeDownload(trackId: String) {
        activeJobs.remove(trackId)?.cancel()
        dao.deleteByTrackId(trackId)
        deleteTrackFiles(trackId)
    }

    suspend fun clearAllDownloads() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        dao.clearAll()
        downloadRoot.deleteRecursively()
        downloadRoot.mkdirs()
    }

    suspend fun inspectStorageStats(): OfflineStorageStats {
        val completed = dao.getAllOnce()
            .filter { it.status == DownloadedTrackEntity.STATUS_COMPLETED && File(it.localFilePath).exists() }
        val total = completed.sumOf { entity ->
            File(entity.localFilePath).length().takeIf { it > 0L } ?: entity.fileSizeBytes
        }
        return OfflineStorageStats(
            downloadedCount = completed.size,
            totalBytes = total,
        )
    }

    private suspend fun runDownload(track: UiTrack) {
        executeDownloadForTrack(track)
    }

    internal suspend fun executeDownloadForTrack(track: UiTrack): Result<DownloadedTrackEntity> {
        if (isDownloadBlocked(track.id)) {
            return Result.failure(
                IllegalStateException("Offline download is not permitted for ${track.id}."),
            )
        }
        val existing = dao.getByTrackId(track.id)
        if (existing?.status == DownloadedTrackEntity.STATUS_COMPLETED && File(existing.localFilePath).exists()) {
            return Result.success(existing)
        }

        val initialEntity = DownloadedTrackEntity(
            trackId = track.id,
            title = track.title,
            artistName = track.artistName,
            albumTitle = track.albumTitle,
            localFilePath = "",
            qualityLabel = "Downloading…",
            status = DownloadedTrackEntity.STATUS_DOWNLOADING,
            progressPercent = 0,
            downloadedAtMs = System.currentTimeMillis(),
        )
        dao.upsert(initialEntity)

        return runCatching {
            if (track.id.startsWith("sample:") || track.id.startsWith("sample_pod:")) {
                val sampleAssetId = if (track.id.startsWith("sample_pod:")) "sample:t4" else track.id
                val sampleUri = SampleAudioAssetGenerator.ensureSampleAudioUri(appContext, sampleAssetId)
                val sourceFile = File(requireNotNull(sampleUri.path) { "Missing sample audio file path" })
                val destFile = File(downloadRoot, "${sanitizeFileName(track.id)}.wav")
                val tmpFile = File(downloadRoot, "${sanitizeFileName(track.id)}.wav.part")
                sourceFile.copyTo(tmpFile, overwrite = true)
                if (destFile.exists()) destFile.delete()
                check(tmpFile.renameTo(destFile)) { "Failed to finalize offline sample file" }
                val completed = initialEntity.copy(
                    localFilePath = destFile.absolutePath,
                    mimeType = "audio/wav",
                    qualityLabel = "Offline WAV",
                    fileSizeBytes = destFile.length(),
                    status = DownloadedTrackEntity.STATUS_COMPLETED,
                    progressPercent = 100,
                    errorMessage = null,
                    downloadedAtMs = System.currentTimeMillis(),
                )
                dao.upsert(completed)
                return@runCatching completed
            }

            val resolved = streamResolver.resolve(track.id, forceRefresh = false)
            if (!resolved.offlinePermitted) {
                error("Offline downloads are not permitted by the source provider for ${track.id}")
            }

            if (resolved.localFilePath != null && File(resolved.localFilePath).exists()) {
                val src = File(resolved.localFilePath)
                val ext = src.extension.ifBlank { "audio" }
                val dest = File(downloadRoot, "${sanitizeFileName(track.id)}.$ext")
                src.copyTo(dest, overwrite = true)
                val completed = initialEntity.copy(
                    localFilePath = dest.absolutePath,
                    mimeType = resolved.mimeType ?: "audio/$ext",
                    qualityLabel = "Offline · ${resolved.qualityLabel}",
                    fileSizeBytes = dest.length(),
                    status = DownloadedTrackEntity.STATUS_COMPLETED,
                    progressPercent = 100,
                    errorMessage = null,
                    downloadedAtMs = System.currentTimeMillis(),
                )
                dao.upsert(completed)
                return@runCatching completed
            }

            // Remote download (licensed catalog and yt-dlp backend proxy share this path).
            // Supports resume across retries via HTTP Range on the `.part` file, and verifies
            // the final size against the resolved metadata when known.
            val resolvedUriString = resolved.uri.toString()
            val expectedTotal = resolved.contentLengthBytes?.takeIf { it > 0L }
            val preliminaryExt = extensionForMime(resolved.mimeType ?: "audio/webm")
            val tmpFile = File(downloadRoot, "${sanitizeFileName(track.id)}.$preliminaryExt.part")
            val existingBytes = if (tmpFile.exists()) tmpFile.length() else 0L

            val requestBuilder = Request.Builder().url(resolvedUriString).get()
            resolved.userAgent?.takeIf { it.isNotBlank() }?.let { streamUa ->
                requestBuilder.header("User-Agent", streamUa)
            }
            if (existingBytes > 0L) {
                requestBuilder.header("Range", "bytes=$existingBytes-")
            }
            val request = requestBuilder.build()
            BackendClientFactory.sharedOkHttpClient.newCall(request).execute().use { response ->
                if (response.code == 416 && existingBytes > 0L && (expectedTotal == null || existingBytes >= expectedTotal)) {
                    // Partial file already covers the whole resource; finalize below.
                    val finalFile = File(downloadRoot, "${sanitizeFileName(track.id)}.$preliminaryExt")
                    if (finalFile.exists()) finalFile.delete()
                    check(tmpFile.renameTo(finalFile)) { "Failed to commit resumed audio file" }
                    val completed = initialEntity.copy(
                        localFilePath = finalFile.absolutePath,
                        mimeType = resolved.mimeType ?: "audio/webm",
                        qualityLabel = "Offline · ${resolved.qualityLabel}",
                        fileSizeBytes = finalFile.length(),
                        status = DownloadedTrackEntity.STATUS_COMPLETED,
                        progressPercent = 100,
                        errorMessage = null,
                        downloadedAtMs = System.currentTimeMillis(),
                    )
                    dao.upsert(completed)
                    return@runCatching completed
                }
                if (response.code != 200 && response.code != 206) {
                    error("HTTP ${response.code} while downloading offline media for ${track.id}")
                }
                val body = response.body ?: error("Empty download response body")
                val contentType = response.header("Content-Type") ?: resolved.mimeType ?: "audio/webm"
                // Keep the partial/final names derived from the resolved mime (preliminaryExt):
                // the Range offset above was computed from that same .part file, so resuming
                // into a differently-named file would silently restart/corrupt the download.
                val partialFile = tmpFile
                val finalFile = File(downloadRoot, "${sanitizeFileName(track.id)}.$preliminaryExt")
                // Resume only on a true 206; a 200 means the server ignored Range -> restart.
                val append = response.code == 206 && existingBytes > 0L && partialFile.exists()
                var downloadedBytes = if (append) existingBytes else 0L
                val totalBytes = parseContentRangeTotal(response.header("Content-Range"))
                    ?: expectedTotal
                    ?: if (response.code == 206) {
                        body.contentLength().takeIf { it > 0L }?.plus(downloadedBytes)
                    } else {
                        body.contentLength().takeIf { it > 0L }
                    }
                    ?: 0L

                var lastReportedPct = 0
                body.byteStream().use { input ->
                    FileOutputStream(partialFile, append).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloadedBytes += read
                            if (totalBytes > 0L) {
                                val pct = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                if (pct - lastReportedPct >= 10) {
                                    lastReportedPct = pct
                                    dao.upsert(initialEntity.copy(progressPercent = pct))
                                }
                            }
                        }
                    }
                }

                val finalSize = partialFile.length()
                if (finalSize <= 0L) {
                    partialFile.delete()
                    error("Download produced an empty file for ${track.id}")
                }
                if (totalBytes > 0L && finalSize != totalBytes) {
                    partialFile.delete()
                    error("Downloaded size $finalSize does not match expected $totalBytes for ${track.id}")
                }
                if (finalFile.exists()) finalFile.delete()
                check(partialFile.renameTo(finalFile)) { "Failed to commit downloaded audio file" }

                val completed = initialEntity.copy(
                    localFilePath = finalFile.absolutePath,
                    mimeType = contentType,
                    qualityLabel = "Offline · ${resolved.qualityLabel}",
                    fileSizeBytes = finalFile.length(),
                    status = DownloadedTrackEntity.STATUS_COMPLETED,
                    progressPercent = 100,
                    errorMessage = null,
                    downloadedAtMs = System.currentTimeMillis(),
                )
                dao.upsert(completed)
                completed
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            val safeError = com.example.diagnostics.CadenceDiagnosticsLog.redactSensitive(
                err.message ?: "Download failed",
            )
            dao.upsert(
                initialEntity.copy(
                    status = DownloadedTrackEntity.STATUS_FAILED,
                    progressPercent = 0,
                    errorMessage = safeError,
                ),
            )
        }
    }

    private fun deleteTrackFiles(trackId: String) {
        val prefix = sanitizeFileName(trackId)
        downloadRoot.listFiles()?.forEach { file ->
            if (file.name.startsWith(prefix)) {
                file.delete()
            }
        }
    }

    companion object {
        const val OFFLINE_TRACKS_DIR = "offline_tracks"

        /**
         * yt:/ytm: tracks are downloadable through the self-hosted yt-dlp backend proxy
         * (StreamResolver.RESOLVER_YTDLP marks resolved entries offlinePermitted). The
         * per-download guard in executeDownloadForTrack re-checks offlinePermitted on the
         * resolved entry, so downloads without a backend resolver still fail closed.
         */
        fun isDownloadBlocked(trackId: String): Boolean {
            return trackId.isBlank()
        }

        @Deprecated("Use isDownloadBlocked; yt-dlp proxy downloads are now permitted")
        fun isDisallowedYouTubeDownload(trackId: String): Boolean = isDownloadBlocked(trackId)

        fun isYtdlpDownloadable(trackId: String): Boolean {
            val lowered = trackId.trim().lowercase()
            return lowered.startsWith("ytm:") || lowered.startsWith("yt:")
        }

        /** Parses total length from `Content-Range: bytes <start>-<end>/<total>` (null for `*`). */
        fun parseContentRangeTotal(contentRange: String?): Long? {
            val value = contentRange?.trim().orEmpty()
            val totalPart = value.substringAfterLast('/', "").trim()
            return totalPart.toLongOrNull()?.takeIf { it > 0L }
        }

        fun sanitizeFileName(trackId: String): String =
            trackId.replace(Regex("[^A-Za-z0-9._-]"), "_")

        fun extensionForMime(mimeType: String): String = when {
            "mp4" in mimeType || "aac" in mimeType -> "m4a"
            "ogg" in mimeType -> "ogg"
            "flac" in mimeType -> "flac"
            "wav" in mimeType -> "wav"
            "mpeg" in mimeType -> "mp3"
            else -> "webm"
        }
    }
}
