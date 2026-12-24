package com.example.data.local.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        TrackEntity::class,
        SavedAlbumEntity::class,
        QueueItemEntity::class,
        PlaybackSessionEntity::class,
        SearchHistoryEntity::class,
        PlaybackHistoryEntity::class,
        DownloadedTrackEntity::class,
        LocalTrackEntity::class,
        PlaylistEntity::class,
        PlaylistTrackEntity::class,
        PodcastShowEntity::class,
        PodcastEpisodeEntity::class,
        LyricsCacheEntity::class,
    ],
    version = CadenceDatabase.SCHEMA_VERSION,
    exportSchema = true,
)
abstract class CadenceDatabase : RoomDatabase() {
    abstract fun trackDao(): TrackDao
    abstract fun savedAlbumDao(): SavedAlbumDao
    abstract fun queueDao(): QueueDao
    abstract fun searchHistoryDao(): SearchHistoryDao
    abstract fun playbackHistoryDao(): PlaybackHistoryDao
    abstract fun downloadedTrackDao(): DownloadedTrackDao
    abstract fun localTrackDao(): LocalTrackDao
    abstract fun playlistDao(): PlaylistDao
    abstract fun podcastDao(): PodcastDao
    abstract fun lyricsCacheDao(): LyricsCacheDao

    companion object {
        const val DATABASE_NAME = "cadence_library.db"
        const val SCHEMA_VERSION = 6

        /**
         * Explicit non-destructive migration from v1 (initial library/queue schema)
         * to v2 (adds timestamped playback_history log with index).
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `playback_history` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `track_id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `artist_name` TEXT NOT NULL,
                        `played_at_ms` INTEGER NOT NULL,
                        `listened_seconds` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playback_history_played_at_ms` ON `playback_history` (`played_at_ms`)",
                )
            }
        }

        /**
         * Explicit non-destructive migration from v2 to v3 (adds offline downloaded_tracks
         * and MediaStore scanned local_tracks with folder index).
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `downloaded_tracks` (
                        `track_id` TEXT NOT NULL PRIMARY KEY,
                        `title` TEXT NOT NULL,
                        `artist_name` TEXT NOT NULL,
                        `album_title` TEXT NOT NULL,
                        `local_file_path` TEXT NOT NULL,
                        `mime_type` TEXT NOT NULL DEFAULT 'audio/mp4',
                        `quality_label` TEXT NOT NULL DEFAULT 'Offline',
                        `file_size_bytes` INTEGER NOT NULL DEFAULT 0,
                        `status` TEXT NOT NULL DEFAULT 'QUEUED',
                        `progress_percent` INTEGER NOT NULL DEFAULT 0,
                        `error_message` TEXT,
                        `downloaded_at_ms` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `local_tracks` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `media_store_id` INTEGER NOT NULL,
                        `content_uri` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `artist_id` TEXT NOT NULL,
                        `artist_name` TEXT NOT NULL,
                        `album_id` TEXT NOT NULL,
                        `album_title` TEXT NOT NULL,
                        `duration_seconds` INTEGER NOT NULL,
                        `track_number` INTEGER NOT NULL DEFAULT 1,
                        `year` INTEGER NOT NULL DEFAULT 2024,
                        `mime_type` TEXT NOT NULL DEFAULT 'audio/mpeg',
                        `sample_rate_hz` INTEGER NOT NULL DEFAULT 44100,
                        `bits_per_sample` INTEGER NOT NULL DEFAULT 0,
                        `bitrate_kbps` INTEGER NOT NULL DEFAULT 0,
                        `folder_path` TEXT NOT NULL DEFAULT 'Music',
                        `folder_name` TEXT NOT NULL DEFAULT 'Music',
                        `size_bytes` INTEGER NOT NULL DEFAULT 0,
                        `artwork_uri` TEXT,
                        `quality_label` TEXT NOT NULL DEFAULT 'Local',
                        `date_added_sec` INTEGER NOT NULL DEFAULT 0,
                        `scanned_at_ms` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_local_tracks_folder_name` ON `local_tracks` (`folder_name`)",
                )
            }
        }

        /**
         * Explicit non-destructive migration from v3 to v4 (adds user playlists and ordered playlist_tracks).
         */
        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `playlists` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `title` TEXT NOT NULL,
                        `subtitle` TEXT NOT NULL DEFAULT '',
                        `source` TEXT NOT NULL DEFAULT 'local',
                        `source_url` TEXT,
                        `artwork_res` INTEGER NOT NULL DEFAULT 0,
                        `created_at_ms` INTEGER NOT NULL DEFAULT 0,
                        `updated_at_ms` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `playlist_tracks` (
                        `rowId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `playlist_id` TEXT NOT NULL,
                        `position_index` INTEGER NOT NULL,
                        `track_id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `artist_id` TEXT NOT NULL,
                        `artist_name` TEXT NOT NULL,
                        `album_id` TEXT NOT NULL,
                        `album_title` TEXT NOT NULL,
                        `duration_seconds` INTEGER NOT NULL,
                        `artwork_res` INTEGER NOT NULL,
                        `artwork_url` TEXT,
                        `year` INTEGER NOT NULL DEFAULT 2024,
                        `quality_label` TEXT NOT NULL DEFAULT 'Audio',
                        `is_explicit` INTEGER NOT NULL DEFAULT 0,
                        `added_at_ms` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playlist_tracks_playlist_id_position_index` ON `playlist_tracks` (`playlist_id`, `position_index`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playlist_tracks_playlist_id_track_id` ON `playlist_tracks` (`playlist_id`, `track_id`)",
                )
            }
        }

        /**
         * Explicit non-destructive migration from v4 to v5 (adds podcast_shows, podcast_episodes,
         * and lyrics_cache tables).
         */
        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `podcast_shows` (
                        `show_id` TEXT NOT NULL PRIMARY KEY,
                        `title` TEXT NOT NULL,
                        `host` TEXT NOT NULL,
                        `description` TEXT,
                        `artwork_res` INTEGER NOT NULL DEFAULT 0,
                        `artwork_url` TEXT,
                        `preferred_speed` REAL NOT NULL DEFAULT 1.0,
                        `auto_download_enabled` INTEGER NOT NULL DEFAULT 0,
                        `is_subscribed` INTEGER NOT NULL DEFAULT 0,
                        `updated_at_ms` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `podcast_episodes` (
                        `episode_id` TEXT NOT NULL PRIMARY KEY,
                        `show_id` TEXT NOT NULL,
                        `show_title` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `description` TEXT,
                        `published_label` TEXT,
                        `duration_seconds` INTEGER NOT NULL DEFAULT 0,
                        `artwork_res` INTEGER NOT NULL DEFAULT 0,
                        `artwork_url` TEXT,
                        `resume_position_ms` INTEGER NOT NULL DEFAULT 0,
                        `is_played` INTEGER NOT NULL DEFAULT 0,
                        `updated_at_ms` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_podcast_episodes_show_id` ON `podcast_episodes` (`show_id`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `lyrics_cache` (
                        `track_id` TEXT NOT NULL PRIMARY KEY,
                        `title` TEXT NOT NULL,
                        `artist_name` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `synced_lrc` TEXT,
                        `plain_lyrics` TEXT,
                        `fetched_at_ms` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * Explicit non-destructive migration from v5 to v6 (persists RSS enclosure URL,
         * MIME type, and feed URL on podcast_episodes so saved episodes remain playable).
         */
        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `podcast_episodes` ADD COLUMN `enclosure_url` TEXT")
                db.execSQL("ALTER TABLE `podcast_episodes` ADD COLUMN `enclosure_mime_type` TEXT")
                db.execSQL("ALTER TABLE `podcast_episodes` ADD COLUMN `feed_url` TEXT")
            }
        }

        @Volatile
        private var instance: CadenceDatabase? = null

        fun getInstance(context: Context): CadenceDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    CadenceDatabase::class.java,
                    DATABASE_NAME,
                )
                    .addMigrations(
                        MIGRATION_1_2,
                        MIGRATION_2_3,
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                    )
                    .build()
                    .also { instance = it }
            }
        }
    }
}
