package com.example.data.local

import androidx.room.withTransaction
import com.example.BuildConfig
import com.example.data.local.db.CadenceDatabase
import com.example.data.local.db.DownloadedTrackEntity
import com.example.data.local.db.LocalTrackEntity
import com.example.data.local.db.LyricsCacheEntity
import com.example.data.local.db.PlaybackHistoryEntity
import com.example.data.local.db.PlaybackSessionEntity
import com.example.data.local.db.PlaylistEntity
import com.example.data.local.db.PlaylistTrackEntity
import com.example.data.local.db.PodcastEpisodeEntity
import com.example.data.local.db.PodcastShowEntity
import com.example.data.local.db.QueueItemEntity
import com.example.data.local.db.SavedAlbumEntity
import com.example.data.local.db.SearchHistoryEntity
import com.example.data.local.db.TrackEntity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class CadenceBackupBundle(
    val format: String = BACKUP_FORMAT_TAG,
    @SerialName("schema_version")
    val schemaVersion: Int = CadenceDatabase.SCHEMA_VERSION,
    @SerialName("app_version")
    val appVersion: String = BuildConfig.VERSION_NAME,
    @SerialName("exported_at_ms")
    val exportedAtEpochMs: Long = System.currentTimeMillis(),
    val tracks: List<TrackEntity> = emptyList(),
    @SerialName("saved_albums")
    val savedAlbums: List<SavedAlbumEntity> = emptyList(),
    val queue: List<QueueItemEntity> = emptyList(),
    val session: PlaybackSessionEntity? = null,
    @SerialName("search_history")
    val searchHistory: List<SearchHistoryEntity> = emptyList(),
    @SerialName("playback_history")
    val playbackHistory: List<PlaybackHistoryEntity> = emptyList(),
    @SerialName("downloaded_tracks")
    val downloadedTracks: List<DownloadedTrackEntity> = emptyList(),
    @SerialName("local_tracks")
    val localTracks: List<LocalTrackEntity> = emptyList(),
    val playlists: List<PlaylistEntity> = emptyList(),
    @SerialName("playlist_tracks")
    val playlistTracks: List<PlaylistTrackEntity> = emptyList(),
    @SerialName("podcast_shows")
    val podcastShows: List<PodcastShowEntity> = emptyList(),
    @SerialName("podcast_episodes")
    val podcastEpisodes: List<PodcastEpisodeEntity> = emptyList(),
    @SerialName("lyrics_cache")
    val lyricsCache: List<LyricsCacheEntity> = emptyList(),
    val preferences: PersistedPreferencesSnapshot? = null,
) {
    companion object {
        const val BACKUP_FORMAT_TAG = "cadence_db_backup"
    }
}

data class BackupRestoreSummary(
    val sourceSchemaVersion: Int,
    val tracksRestored: Int,
    val albumsRestored: Int,
    val queueRestored: Int,
)

class BackupValidationException(message: String) : IllegalArgumentException(message)

/**
 * Pure validation + transactional Room/DataStore backup export and restore.
 * Validates backup format and schema version strictly before mutating any database tables.
 */
object DatabaseBackupManager {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun validateAndParseBackup(rawJson: String): Result<CadenceBackupBundle> = runCatching {
        if (rawJson.isBlank()) {
            throw BackupValidationException("Backup file is empty.")
        }
        val parsed = try {
            json.decodeFromString<CadenceBackupBundle>(rawJson)
        } catch (err: Throwable) {
            throw BackupValidationException("Corrupt or unreadable backup JSON: ${err.message}")
        }

        if (parsed.format != CadenceBackupBundle.BACKUP_FORMAT_TAG) {
            throw BackupValidationException(
                "Invalid backup format '${parsed.format}'. Expected '${CadenceBackupBundle.BACKUP_FORMAT_TAG}'.",
            )
        }
        if (parsed.schemaVersion <= 0) {
            throw BackupValidationException("Invalid backup schema version (${parsed.schemaVersion}).")
        }
        if (parsed.schemaVersion > CadenceDatabase.SCHEMA_VERSION) {
            throw BackupValidationException(
                "Backup schema v${parsed.schemaVersion} is newer than app schema v${CadenceDatabase.SCHEMA_VERSION}. Update Cadence before restoring.",
            )
        }

        // Normalize v1 / v2 / v3 / v4 backups cleanly to current v5 structure before restore
        when (parsed.schemaVersion) {
            1 -> parsed.copy(
                schemaVersion = CadenceDatabase.SCHEMA_VERSION,
                playbackHistory = emptyList(),
                downloadedTracks = emptyList(),
                localTracks = emptyList(),
                playlists = emptyList(),
                playlistTracks = emptyList(),
                podcastShows = emptyList(),
                podcastEpisodes = emptyList(),
                lyricsCache = emptyList(),
            )
            2 -> parsed.copy(
                schemaVersion = CadenceDatabase.SCHEMA_VERSION,
                downloadedTracks = emptyList(),
                localTracks = emptyList(),
                playlists = emptyList(),
                playlistTracks = emptyList(),
                podcastShows = emptyList(),
                podcastEpisodes = emptyList(),
                lyricsCache = emptyList(),
            )
            3 -> parsed.copy(
                schemaVersion = CadenceDatabase.SCHEMA_VERSION,
                playlists = emptyList(),
                playlistTracks = emptyList(),
                podcastShows = emptyList(),
                podcastEpisodes = emptyList(),
                lyricsCache = emptyList(),
            )
            4 -> parsed.copy(
                schemaVersion = CadenceDatabase.SCHEMA_VERSION,
                podcastShows = emptyList(),
                podcastEpisodes = emptyList(),
                lyricsCache = emptyList(),
            )
            else -> parsed
        }
    }

    fun serializeBundle(bundle: CadenceBackupBundle): String = json.encodeToString(bundle)

    suspend fun exportToJson(
        db: CadenceDatabase,
        preferences: PersistedPreferencesSnapshot,
    ): String {
        val bundle = CadenceBackupBundle(
            format = CadenceBackupBundle.BACKUP_FORMAT_TAG,
            schemaVersion = CadenceDatabase.SCHEMA_VERSION,
            appVersion = BuildConfig.VERSION_NAME,
            exportedAtEpochMs = System.currentTimeMillis(),
            tracks = db.trackDao().getAllTracksOnce(),
            savedAlbums = db.savedAlbumDao().getAllOnce(),
            queue = db.queueDao().getQueueOnce(),
            session = db.queueDao().getSessionStateOnce(),
            searchHistory = db.searchHistoryDao().getAllOnce(),
            playbackHistory = db.playbackHistoryDao().getAllOnce(),
            downloadedTracks = db.downloadedTrackDao().getAllOnce(),
            localTracks = db.localTrackDao().getAllOnce(),
            playlists = db.playlistDao().getAllPlaylistsOnce(),
            playlistTracks = db.playlistDao().getAllPlaylistTracksOnce(),
            podcastShows = db.podcastDao().getAllShowsOnce(),
            podcastEpisodes = db.podcastDao().getAllEpisodesOnce(),
            lyricsCache = db.lyricsCacheDao().getAllOnce(),
            preferences = preferences,
        )
        return serializeBundle(bundle)
    }

    suspend fun restoreFromJson(
        rawJson: String,
        db: CadenceDatabase,
        preferencesRepo: PreferencesRepository,
    ): Result<BackupRestoreSummary> = runCatching {
        val bundle = validateAndParseBackup(rawJson).getOrThrow()

        db.withTransaction {
            db.trackDao().deleteAll()
            if (bundle.tracks.isNotEmpty()) {
                db.trackDao().upsertAll(bundle.tracks)
            }

            db.savedAlbumDao().deleteAll()
            if (bundle.savedAlbums.isNotEmpty()) {
                db.savedAlbumDao().upsertAll(bundle.savedAlbums)
            }

            db.queueDao().replaceQueue(bundle.queue)
            if (bundle.session != null) {
                db.queueDao().upsertSessionState(bundle.session)
            } else {
                db.queueDao().clearSessionState()
            }

            db.searchHistoryDao().clearAll()
            if (bundle.searchHistory.isNotEmpty()) {
                db.searchHistoryDao().upsertAll(bundle.searchHistory)
            }

            db.playbackHistoryDao().clearAll()
            if (bundle.playbackHistory.isNotEmpty()) {
                db.playbackHistoryDao().insertAll(bundle.playbackHistory)
            }

            db.downloadedTrackDao().clearAll()
            if (bundle.downloadedTracks.isNotEmpty()) {
                db.downloadedTrackDao().upsertAll(bundle.downloadedTracks)
            }

            db.localTrackDao().replaceAll(bundle.localTracks)

            db.playlistDao().replaceAllPlaylistsAndTracks(
                playlists = bundle.playlists,
                tracks = bundle.playlistTracks,
            )

            db.podcastDao().clearAllEpisodes()
            db.podcastDao().clearAllShows()
            if (bundle.podcastShows.isNotEmpty()) {
                db.podcastDao().upsertShows(bundle.podcastShows)
            }
            if (bundle.podcastEpisodes.isNotEmpty()) {
                db.podcastDao().upsertEpisodes(bundle.podcastEpisodes)
            }

            db.lyricsCacheDao().clearAll()
            if (bundle.lyricsCache.isNotEmpty()) {
                db.lyricsCacheDao().upsertAll(bundle.lyricsCache)
            }
        }

        bundle.preferences?.let { prefsSnapshot ->
            preferencesRepo.restoreFromSnapshot(prefsSnapshot)
        }

        BackupRestoreSummary(
            sourceSchemaVersion = bundle.schemaVersion,
            tracksRestored = bundle.tracks.size,
            albumsRestored = bundle.savedAlbums.size,
            queueRestored = bundle.queue.size,
        )
    }
}
