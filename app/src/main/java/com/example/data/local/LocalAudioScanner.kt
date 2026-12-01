package com.example.data.local

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.example.data.local.db.LocalTrackEntity
import java.io.File

data class LocalScanResult(
    val tracks: List<LocalTrackEntity>,
    val permissionGranted: Boolean,
    val errorMessage: String? = null,
)

object LocalAudioMetadataFormatter {
    fun requiredAudioPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    fun extractFolderPathAndName(
        relativePath: String?,
        legacyFilePath: String?,
    ): Pair<String, String> {
        val rawRelative = relativePath?.trim()?.trim('/')
        if (!rawRelative.isNullOrBlank()) {
            val folderName = rawRelative.substringAfterLast('/', rawRelative).ifBlank { "Music" }
            return rawRelative to folderName
        }
        val legacy = legacyFilePath?.trim()
        if (!legacy.isNullOrBlank()) {
            val parent = legacy.substringBeforeLast('/', "").trim('/')
            if (parent.isNotBlank()) {
                val folderName = parent.substringAfterLast('/', parent)
                return parent to folderName
            }
        }
        return "Music" to "Music"
    }

    fun formatLocalQualityBadge(
        mimeType: String?,
        bitsPerSample: Int,
        sampleRateHz: Int,
        bitrateKbps: Int,
    ): String {
        val mime = mimeType.orEmpty().lowercase()
        val codec = when {
            "flac" in mime -> "FLAC"
            "alac" in mime -> "ALAC"
            "wav" in mime || "x-wav" in mime -> "WAV"
            "ogg" in mime || "vorbis" in mime -> "OGG"
            "opus" in mime -> "Opus"
            "mp4" in mime || "aac" in mime || "m4a" in mime -> "AAC"
            "mpeg" in mime || "mp3" in mime -> "MP3"
            else -> "Local"
        }
        val isLossless = codec in setOf("FLAC", "ALAC", "WAV")
        if (isLossless) {
            if (bitsPerSample > 0 && sampleRateHz > 0) {
                val khz = formatKhz(sampleRateHz)
                return "$codec $bitsPerSample/$khz"
            }
            if (sampleRateHz > 0) {
                return "$codec ${formatKhz(sampleRateHz)}k"
            }
            return "Local $codec"
        }
        return if (bitrateKbps > 0) {
            "$codec ${bitrateKbps}k"
        } else {
            "Local $codec"
        }
    }

    private fun formatKhz(sampleRateHz: Int): String {
        return if (sampleRateHz % 1000 == 0) {
            (sampleRateHz / 1000).toString()
        } else {
            val tenths = ((sampleRateHz / 100.0) + 0.5).toInt() / 10.0
            tenths.toString()
        }
    }
}

/**
 * Scans device audio via MediaStore (`READ_MEDIA_AUDIO` on Android 13+, `READ_EXTERNAL_STORAGE`
 * on Android 9–12), extracting embedded cover art and ID3/Vorbis/MP4 audio metadata.
 */
object LocalAudioScanner {
    private const val ARTWORK_CACHE_DIR = "local_artwork"
    private const val MIN_MUSIC_DURATION_MS = 10_000L

    fun hasAudioReadPermission(context: Context): Boolean {
        val permission = LocalAudioMetadataFormatter.requiredAudioPermission()
        return ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun scanMediaStore(context: Context): LocalScanResult {
        if (!hasAudioReadPermission(context)) {
            return LocalScanResult(
                tracks = emptyList(),
                permissionGranted = false,
            )
        }

        val appContext = context.applicationContext
        val artDir = File(appContext.cacheDir, ARTWORK_CACHE_DIR).apply { mkdirs() }
        val scanned = mutableListOf<LocalTrackEntity>()
        val nowMs = System.currentTimeMillis()

        val projection = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.TITLE)
            add(MediaStore.Audio.Media.ARTIST)
            add(MediaStore.Audio.Media.ALBUM)
            add(MediaStore.Audio.Media.ALBUM_ID)
            add(MediaStore.Audio.Media.DURATION)
            add(MediaStore.Audio.Media.TRACK)
            add(MediaStore.Audio.Media.YEAR)
            add(MediaStore.Audio.Media.MIME_TYPE)
            add(MediaStore.Audio.Media.SIZE)
            add(MediaStore.Audio.Media.DATE_ADDED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.RELATIVE_PATH)
            } else {
                @Suppress("DEPRECATION")
                add(MediaStore.Audio.Media.DATA)
            }
        }.toTypedArray()

        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        return runCatching {
            appContext.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                sortOrder,
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val albumIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val trackCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
                val yearCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.YEAR)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val dateAddedCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                } else {
                    -1
                }
                @Suppress("DEPRECATION")
                val dataCol = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                } else {
                    -1
                }

                while (cursor.moveToNext()) {
                    val mediaId = cursor.getLong(idCol)
                    val durationMs = cursor.getLong(durationCol)
                    val mimeType = cursor.getString(mimeCol).orEmpty().ifBlank { "audio/mpeg" }
                    val isLosslessMime = mimeType.contains("flac", true) ||
                        mimeType.contains("alac", true) ||
                        mimeType.contains("wav", true)
                    if (durationMs < MIN_MUSIC_DURATION_MS && !isLosslessMime) {
                        continue
                    }

                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        mediaId,
                    )
                    val albumId = cursor.getLong(albumIdCol)
                    val rawRelative = if (relPathCol >= 0) cursor.getString(relPathCol) else null
                    val rawData = if (dataCol >= 0) cursor.getString(dataCol) else null
                    val (folderPath, folderName) = LocalAudioMetadataFormatter.extractFolderPathAndName(
                        relativePath = rawRelative,
                        legacyFilePath = rawData,
                    )

                    val extracted = extractEmbeddedDetails(
                        context = appContext,
                        contentUri = contentUri,
                        mediaId = mediaId,
                        albumId = albumId,
                        artCacheDir = artDir,
                    )

                    val title = cursor.getString(titleCol)?.takeIf { it.isNotBlank() && it != "<unknown>" }
                        ?: extracted.title
                        ?: "Track $mediaId"
                    val artist = cursor.getString(artistCol)?.takeIf { it.isNotBlank() && it != "<unknown>" }
                        ?: extracted.artist
                        ?: "Unknown Artist"
                    val album = cursor.getString(albumCol)?.takeIf { it.isNotBlank() && it != "<unknown>" }
                        ?: extracted.album
                        ?: folderName
                    val rawTrackNum = cursor.getInt(trackCol)
                    val trackNum = if (rawTrackNum > 1000) rawTrackNum % 1000 else rawTrackNum.coerceAtLeast(1)
                    val year = cursor.getInt(yearCol).takeIf { it in 1900..2100 } ?: 2024
                    val qualityLabel = LocalAudioMetadataFormatter.formatLocalQualityBadge(
                        mimeType = mimeType,
                        bitsPerSample = extracted.bitsPerSample,
                        sampleRateHz = extracted.sampleRateHz,
                        bitrateKbps = extracted.bitrateKbps,
                    )

                    scanned += LocalTrackEntity(
                        id = "local:ms_$mediaId",
                        mediaStoreId = mediaId,
                        contentUri = contentUri.toString(),
                        title = title,
                        artistId = "local_artist_${artist.lowercase().hashCode()}",
                        artistName = artist,
                        albumId = "local_album_$albumId",
                        albumTitle = album,
                        durationSeconds = (durationMs / 1_000L).toInt().coerceAtLeast(1),
                        trackNumber = trackNum,
                        year = year,
                        mimeType = mimeType,
                        sampleRateHz = extracted.sampleRateHz,
                        bitsPerSample = extracted.bitsPerSample,
                        bitrateKbps = extracted.bitrateKbps,
                        folderPath = folderPath,
                        folderName = folderName,
                        sizeBytes = cursor.getLong(sizeCol).coerceAtLeast(0L),
                        artworkUri = extracted.artworkUri,
                        qualityLabel = qualityLabel,
                        dateAddedSec = cursor.getLong(dateAddedCol).coerceAtLeast(0L),
                        scannedAtMs = nowMs,
                    )
                }
            }
            LocalScanResult(tracks = scanned, permissionGranted = true)
        }.getOrElse { err ->
            LocalScanResult(
                tracks = emptyList(),
                permissionGranted = true,
                errorMessage = err.message ?: "MediaStore scan failed",
            )
        }
    }

    private data class EmbeddedTagDetails(
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val sampleRateHz: Int = 44_100,
        val bitsPerSample: Int = 0,
        val bitrateKbps: Int = 0,
        val artworkUri: String? = null,
    )

    private fun extractEmbeddedDetails(
        context: Context,
        contentUri: Uri,
        mediaId: Long,
        albumId: Long,
        artCacheDir: File,
    ): EmbeddedTagDetails {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, contentUri)
            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            val album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            val sampleRate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)
                ?.toIntOrNull()
                ?.takeIf { it > 0 }
                ?: 44_100
            val bitsPerSample = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)
                    ?.toIntOrNull()
                    ?.takeIf { it > 0 }
                    ?: 0
            } else {
                0
            }
            val bitrateKbps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toIntOrNull()
                ?.let { it / 1_000 }
                ?.coerceAtLeast(0)
                ?: 0

            val artFile = File(artCacheDir, "ms_${mediaId}.jpg")
            val artworkUri = if (artFile.exists() && artFile.length() > 0L) {
                Uri.fromFile(artFile).toString()
            } else {
                val embeddedBytes = retriever.embeddedPicture
                if (embeddedBytes != null && embeddedBytes.isNotEmpty()) {
                    runCatching {
                        artFile.writeBytes(embeddedBytes)
                        Uri.fromFile(artFile).toString()
                    }.getOrNull()
                } else if (albumId > 0L) {
                    Uri.parse("content://media/external/audio/albumart/$albumId").toString()
                } else {
                    null
                }
            }

            EmbeddedTagDetails(
                title = title,
                artist = artist,
                album = album,
                sampleRateHz = sampleRate,
                bitsPerSample = bitsPerSample,
                bitrateKbps = bitrateKbps,
                artworkUri = artworkUri,
            )
        } catch (_: Throwable) {
            val fallbackArt = if (albumId > 0L) {
                Uri.parse("content://media/external/audio/albumart/$albumId").toString()
            } else {
                null
            }
            EmbeddedTagDetails(artworkUri = fallbackArt)
        } finally {
            runCatching { retriever.release() }
        }
    }
}
