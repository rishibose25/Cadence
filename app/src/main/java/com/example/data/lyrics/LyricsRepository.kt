package com.example.data.lyrics

import android.content.Context
import android.net.Uri
import com.example.data.local.LibraryPersistenceRepository
import com.example.data.local.db.CadenceDatabase
import com.example.data.local.db.LyricsCacheEntity
import com.example.data.remote.BackendClientFactory
import com.example.playback.PlaybackPreferencesStore
import com.example.ui.model.LyricsDocument
import com.example.ui.model.LyricsSource
import com.example.ui.model.UiTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.File

@Serializable
private data class LrcLibRecordDto(
    val id: Long? = null,
    val trackName: String? = null,
    val artistName: String? = null,
    val plainLyrics: String? = null,
    val syncedLyrics: String? = null,
    val instrumental: Boolean = false,
)

/**
 * Tiered lyrics resolution:
 * 1) Room `lyrics_cache` (fast offline hit)
 * 2) Local `.lrc` sidecar file alongside local/offline audio files
 * 3) Embedded ID3v2 (USLT/SYLT), FLAC Vorbis Comment (LYRICS/UNSYNCEDLYRICS), or MP4 (©lyr) tags
 * 4) Remote LRCLIB (`https://lrclib.net/api/get` then `/api/search`) when online
 */
class LyricsRepository(
    context: Context,
    private val db: CadenceDatabase = CadenceDatabase.getInstance(context),
    private val libraryRepo: LibraryPersistenceRepository = LibraryPersistenceRepository(db),
) {
    private val appContext = context.applicationContext
    private val lyricsDao = db.lyricsCacheDao()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun getLyrics(
        track: UiTrack,
        forceRefresh: Boolean = false,
    ): LyricsDocument? = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            val cached = lyricsDao.getByTrackId(track.id)
            if (cached != null) {
                val src = LyricsSource.entries.firstOrNull { it.name == cached.source } ?: LyricsSource.LRCLIB
                if (!cached.syncedLrc.isNullOrBlank()) {
                    return@withContext LyricsParser.parseLrc(
                        rawLrc = cached.syncedLrc,
                        trackId = track.id,
                        title = track.title,
                        artistName = track.artistName,
                        source = src,
                    )
                }
                if (!cached.plainLyrics.isNullOrBlank()) {
                    return@withContext LyricsParser.parsePlainText(
                        plain = cached.plainLyrics,
                        trackId = track.id,
                        title = track.title,
                        artistName = track.artistName,
                        source = src,
                    )
                }
            }
        }

        // Tier 2 & 3: Local downloaded file or MediaStore contentUri (.lrc sidecar + embedded tags)
        val offlineFilePath = libraryRepo.getDownloadedFilePath(track.id)
        if (!offlineFilePath.isNullOrBlank()) {
            val file = File(offlineFilePath)
            if (file.exists()) {
                EmbeddedLyricsExtractor.findSidecarLrc(file)?.let { sidecar ->
                    val doc = LyricsParser.parseLrc(
                        rawLrc = sidecar,
                        trackId = track.id,
                        title = track.title,
                        artistName = track.artistName,
                        source = LyricsSource.LOCAL_LRC,
                    )
                    cacheDocument(doc, sidecar, null)
                    return@withContext doc
                }
                val embedded = runCatching {
                    file.inputStream().use { EmbeddedLyricsExtractor.extractFromStream(it) }
                }.getOrNull()
                if (embedded != null) {
                    return@withContext persistEmbeddedAndBuild(track, embedded)
                }
            }
        }

        val localUriStr = libraryRepo.getLocalContentUri(track.id)
        if (!localUriStr.isNullOrBlank()) {
            val uri = Uri.parse(localUriStr)
            if (uri.scheme == "file" && uri.path != null) {
                EmbeddedLyricsExtractor.findSidecarLrc(File(uri.path!!))?.let { sidecar ->
                    val doc = LyricsParser.parseLrc(
                        rawLrc = sidecar,
                        trackId = track.id,
                        title = track.title,
                        artistName = track.artistName,
                        source = LyricsSource.LOCAL_LRC,
                    )
                    cacheDocument(doc, sidecar, null)
                    return@withContext doc
                }
            }
            val embedded = runCatching {
                appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    EmbeddedLyricsExtractor.extractFromStream(stream)
                }
            }.getOrNull()
            if (embedded != null) {
                return@withContext persistEmbeddedAndBuild(track, embedded)
            }
        }

        // Tier 4: Remote LRCLIB lookup if network is allowed
        if (PlaybackPreferencesStore.state.value.offlineModeEnabled) {
            return@withContext null
        }

        val remote = fetchFromLrcLib(track) ?: return@withContext null
        val doc = when {
            !remote.syncedLyrics.isNullOrBlank() -> LyricsParser.parseLrc(
                rawLrc = remote.syncedLyrics,
                trackId = track.id,
                title = track.title,
                artistName = track.artistName,
                source = LyricsSource.LRCLIB,
            )
            !remote.plainLyrics.isNullOrBlank() -> LyricsParser.parsePlainText(
                plain = remote.plainLyrics,
                trackId = track.id,
                title = track.title,
                artistName = track.artistName,
                source = LyricsSource.LRCLIB,
            )
            else -> null
        }
        if (doc != null) {
            cacheDocument(doc, remote.syncedLyrics, remote.plainLyrics)
        }
        doc
    }

    private suspend fun persistEmbeddedAndBuild(
        track: UiTrack,
        embedded: ExtractedLyricsPayload,
    ): LyricsDocument? {
        val doc = when {
            !embedded.syncedLrc.isNullOrBlank() -> LyricsParser.parseLrc(
                rawLrc = embedded.syncedLrc,
                trackId = track.id,
                title = track.title,
                artistName = track.artistName,
                source = LyricsSource.EMBEDDED_TAG,
            )
            !embedded.plainLyrics.isNullOrBlank() -> LyricsParser.parsePlainText(
                plain = embedded.plainLyrics,
                trackId = track.id,
                title = track.title,
                artistName = track.artistName,
                source = LyricsSource.EMBEDDED_TAG,
            )
            else -> null
        }
        if (doc != null) {
            cacheDocument(doc, embedded.syncedLrc, embedded.plainLyrics)
        }
        return doc
    }

    private suspend fun cacheDocument(
        doc: LyricsDocument,
        syncedLrc: String?,
        plainLyrics: String?,
    ) {
        lyricsDao.upsert(
            LyricsCacheEntity(
                trackId = doc.trackId,
                title = doc.title,
                artistName = doc.artistName,
                source = doc.source.name,
                syncedLrc = syncedLrc,
                plainLyrics = plainLyrics ?: doc.plainText,
                fetchedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    private fun fetchFromLrcLib(track: UiTrack): LrcLibRecordDto? {
        val cleanArtist = track.artistName.substringBefore(',').substringBefore('&').trim()
        val getUrl = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", track.title)
            .addQueryParameter("artist_name", cleanArtist.ifBlank { track.artistName })
            .apply {
                if (track.albumTitle.isNotBlank() && track.albumTitle != "Single") {
                    addQueryParameter("album_name", track.albumTitle)
                }
                if (track.durationSeconds > 0) {
                    addQueryParameter("duration", track.durationSeconds.toString())
                }
            }
            .build()

        val exactMatch = runCatching {
            val req = Request.Builder().url(getUrl).header("User-Agent", "CadenceAndroid/0.1.0").build()
            BackendClientFactory.sharedOkHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    resp.body?.string()?.let { json.decodeFromString<LrcLibRecordDto>(it) }
                } else {
                    null
                }
            }
        }.getOrNull()
        if (exactMatch != null && (!exactMatch.syncedLyrics.isNullOrBlank() || !exactMatch.plainLyrics.isNullOrBlank())) {
            return exactMatch
        }

        val searchUrl = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", track.title)
            .addQueryParameter("artist_name", cleanArtist.ifBlank { track.artistName })
            .build()
        return runCatching {
            val req = Request.Builder().url(searchUrl).header("User-Agent", "CadenceAndroid/0.1.0").build()
            BackendClientFactory.sharedOkHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string() ?: return@use null
                val list = json.decodeFromString<List<LrcLibRecordDto>>(raw)
                list.firstOrNull { !it.syncedLyrics.isNullOrBlank() }
                    ?: list.firstOrNull { !it.plainLyrics.isNullOrBlank() }
            }
        }.getOrNull()
    }
}
