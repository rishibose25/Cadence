package com.example.data.local.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "tracks")
data class TrackEntity(
    @PrimaryKey val id: String,
    val source: String,
    @ColumnInfo(name = "source_id") val sourceId: String,
    @ColumnInfo(name = "result_type") val resultType: String,
    val title: String,
    @ColumnInfo(name = "artist_id") val artistId: String,
    @ColumnInfo(name = "artist_name") val artistName: String,
    @ColumnInfo(name = "album_id") val albumId: String,
    @ColumnInfo(name = "album_title") val albumTitle: String,
    @ColumnInfo(name = "duration_seconds") val durationSeconds: Int,
    @ColumnInfo(name = "artwork_res") val artworkRes: Int,
    @ColumnInfo(name = "artwork_url") val artworkUrl: String? = null,
    @ColumnInfo(name = "track_number") val trackNumber: Int = 1,
    val year: Int = 2024,
    @ColumnInfo(name = "quality_label") val qualityLabel: String = "Audio",
    val credits: String = "",
    @ColumnInfo(name = "is_explicit") val isExplicit: Boolean = false,
    @ColumnInfo(name = "is_liked") val isLiked: Boolean = false,
    @ColumnInfo(name = "play_count") val playCount: Int = 0,
    @ColumnInfo(name = "last_played_at_ms") val lastPlayedAtMs: Long = 0L,
    @ColumnInfo(name = "added_at_ms") val addedAtMs: Long = 0L,
)

@Serializable
@Entity(tableName = "saved_albums")
data class SavedAlbumEntity(
    @PrimaryKey @ColumnInfo(name = "album_id") val albumId: String,
    val title: String,
    @ColumnInfo(name = "artist_id") val artistId: String,
    @ColumnInfo(name = "artist_name") val artistName: String,
    val year: Int,
    @ColumnInfo(name = "artwork_res") val artworkRes: Int,
    @ColumnInfo(name = "artwork_url") val artworkUrl: String? = null,
    @ColumnInfo(name = "saved_at_ms") val savedAtMs: Long,
)

@Serializable
@Entity(tableName = "playback_queue")
data class QueueItemEntity(
    @PrimaryKey @ColumnInfo(name = "position_index") val positionIndex: Int,
    @ColumnInfo(name = "track_id") val trackId: String,
    val title: String,
    @ColumnInfo(name = "artist_id") val artistId: String,
    @ColumnInfo(name = "artist_name") val artistName: String,
    @ColumnInfo(name = "album_id") val albumId: String,
    @ColumnInfo(name = "album_title") val albumTitle: String,
    @ColumnInfo(name = "duration_seconds") val durationSeconds: Int,
    @ColumnInfo(name = "artwork_res") val artworkRes: Int,
    @ColumnInfo(name = "artwork_url") val artworkUrl: String? = null,
    val year: Int = 2024,
    @ColumnInfo(name = "quality_label") val qualityLabel: String = "Audio",
    @ColumnInfo(name = "is_explicit") val isExplicit: Boolean = false,
    @ColumnInfo(name = "added_at_ms") val addedAtMs: Long = 0L,
)

@Serializable
@Entity(tableName = "playback_session")
data class PlaybackSessionEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    @ColumnInfo(name = "current_index") val currentIndex: Int = 0,
    @ColumnInfo(name = "position_ms") val positionMs: Long = 0L,
    @ColumnInfo(name = "repeat_mode") val repeatMode: String = "OFF",
    @ColumnInfo(name = "was_playing") val wasPlaying: Boolean = false,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long = 0L,
) {
    companion object {
        const val SINGLETON_ID = 0
    }
}

@Serializable
@Entity(tableName = "search_history")
data class SearchHistoryEntity(
    @PrimaryKey val query: String,
    @ColumnInfo(name = "searched_at_ms") val searchedAtMs: Long,
)

@Serializable
@Entity(
    tableName = "playback_history",
    indices = [Index(value = ["played_at_ms"])],
)
data class PlaybackHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "track_id") val trackId: String,
    val title: String,
    @ColumnInfo(name = "artist_name") val artistName: String,
    @ColumnInfo(name = "played_at_ms") val playedAtMs: Long,
    @ColumnInfo(name = "listened_seconds") val listenedSeconds: Int = 0,
)

@Serializable
@Entity(tableName = "downloaded_tracks")
data class DownloadedTrackEntity(
    @PrimaryKey @ColumnInfo(name = "track_id") val trackId: String,
    val title: String,
    @ColumnInfo(name = "artist_name") val artistName: String,
    @ColumnInfo(name = "album_title") val albumTitle: String,
    @ColumnInfo(name = "local_file_path") val localFilePath: String,
    @ColumnInfo(name = "mime_type") val mimeType: String = "audio/mp4",
    @ColumnInfo(name = "quality_label") val qualityLabel: String = "Offline",
    @ColumnInfo(name = "file_size_bytes") val fileSizeBytes: Long = 0L,
    val status: String = STATUS_QUEUED,
    @ColumnInfo(name = "progress_percent") val progressPercent: Int = 0,
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
    @ColumnInfo(name = "downloaded_at_ms") val downloadedAtMs: Long = 0L,
) {
    companion object {
        const val STATUS_QUEUED = "QUEUED"
        const val STATUS_DOWNLOADING = "DOWNLOADING"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_FAILED = "FAILED"
    }
}

@Serializable
@Entity(
    tableName = "local_tracks",
    indices = [Index(value = ["folder_name"])],
)
data class LocalTrackEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "media_store_id") val mediaStoreId: Long,
    @ColumnInfo(name = "content_uri") val contentUri: String,
    val title: String,
    @ColumnInfo(name = "artist_id") val artistId: String,
    @ColumnInfo(name = "artist_name") val artistName: String,
    @ColumnInfo(name = "album_id") val albumId: String,
    @ColumnInfo(name = "album_title") val albumTitle: String,
    @ColumnInfo(name = "duration_seconds") val durationSeconds: Int,
    @ColumnInfo(name = "track_number") val trackNumber: Int = 1,
    val year: Int = 2024,
    @ColumnInfo(name = "mime_type") val mimeType: String = "audio/mpeg",
    @ColumnInfo(name = "sample_rate_hz") val sampleRateHz: Int = 44_100,
    @ColumnInfo(name = "bits_per_sample") val bitsPerSample: Int = 0,
    @ColumnInfo(name = "bitrate_kbps") val bitrateKbps: Int = 0,
    @ColumnInfo(name = "folder_path") val folderPath: String = "Music",
    @ColumnInfo(name = "folder_name") val folderName: String = "Music",
    @ColumnInfo(name = "size_bytes") val sizeBytes: Long = 0L,
    @ColumnInfo(name = "artwork_uri") val artworkUri: String? = null,
    @ColumnInfo(name = "quality_label") val qualityLabel: String = "Local",
    @ColumnInfo(name = "date_added_sec") val dateAddedSec: Long = 0L,
    @ColumnInfo(name = "scanned_at_ms") val scannedAtMs: Long = 0L,
)

@Serializable
@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey val id: String,
    val title: String,
    val subtitle: String = "",
    val source: String = "local",
    @ColumnInfo(name = "source_url") val sourceUrl: String? = null,
    @ColumnInfo(name = "artwork_res") val artworkRes: Int = 0,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long = 0L,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long = 0L,
)

@Serializable
@Entity(
    tableName = "playlist_tracks",
    indices = [
        Index(value = ["playlist_id", "position_index"]),
        Index(value = ["playlist_id", "track_id"]),
    ],
)
data class PlaylistTrackEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0L,
    @ColumnInfo(name = "playlist_id") val playlistId: String,
    @ColumnInfo(name = "position_index") val positionIndex: Int,
    @ColumnInfo(name = "track_id") val trackId: String,
    val title: String,
    @ColumnInfo(name = "artist_id") val artistId: String,
    @ColumnInfo(name = "artist_name") val artistName: String,
    @ColumnInfo(name = "album_id") val albumId: String,
    @ColumnInfo(name = "album_title") val albumTitle: String,
    @ColumnInfo(name = "duration_seconds") val durationSeconds: Int,
    @ColumnInfo(name = "artwork_res") val artworkRes: Int,
    @ColumnInfo(name = "artwork_url") val artworkUrl: String? = null,
    val year: Int = 2024,
    @ColumnInfo(name = "quality_label") val qualityLabel: String = "Audio",
    @ColumnInfo(name = "is_explicit") val isExplicit: Boolean = false,
    @ColumnInfo(name = "added_at_ms") val addedAtMs: Long = 0L,
)

@Serializable
@Entity(tableName = "podcast_shows")
data class PodcastShowEntity(
    @PrimaryKey @ColumnInfo(name = "show_id") val showId: String,
    val title: String,
    val host: String,
    val description: String? = null,
    @ColumnInfo(name = "artwork_res") val artworkRes: Int = 0,
    @ColumnInfo(name = "artwork_url") val artworkUrl: String? = null,
    @ColumnInfo(name = "preferred_speed") val preferredSpeed: Float = 1.0f,
    @ColumnInfo(name = "auto_download_enabled") val autoDownloadEnabled: Boolean = false,
    @ColumnInfo(name = "is_subscribed") val isSubscribed: Boolean = false,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long = 0L,
)

@Serializable
@Entity(
    tableName = "podcast_episodes",
    indices = [Index(value = ["show_id"])],
)
data class PodcastEpisodeEntity(
    @PrimaryKey @ColumnInfo(name = "episode_id") val episodeId: String,
    @ColumnInfo(name = "show_id") val showId: String,
    @ColumnInfo(name = "show_title") val showTitle: String,
    val title: String,
    val description: String? = null,
    @ColumnInfo(name = "published_label") val publishedLabel: String? = null,
    @ColumnInfo(name = "duration_seconds") val durationSeconds: Int = 0,
    @ColumnInfo(name = "artwork_res") val artworkRes: Int = 0,
    @ColumnInfo(name = "artwork_url") val artworkUrl: String? = null,
    @ColumnInfo(name = "resume_position_ms") val resumePositionMs: Long = 0L,
    @ColumnInfo(name = "is_played") val isPlayed: Boolean = false,
    @ColumnInfo(name = "enclosure_url") val enclosureUrl: String? = null,
    @ColumnInfo(name = "enclosure_mime_type") val enclosureMimeType: String? = null,
    @ColumnInfo(name = "feed_url") val feedUrl: String? = null,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long = 0L,
)

@Serializable
@Entity(tableName = "lyrics_cache")
data class LyricsCacheEntity(
    @PrimaryKey @ColumnInfo(name = "track_id") val trackId: String,
    val title: String,
    @ColumnInfo(name = "artist_name") val artistName: String,
    val source: String,
    @ColumnInfo(name = "synced_lrc") val syncedLrc: String? = null,
    @ColumnInfo(name = "plain_lyrics") val plainLyrics: String? = null,
    @ColumnInfo(name = "fetched_at_ms") val fetchedAtMs: Long = 0L,
)

