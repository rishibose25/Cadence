package com.example.data.local.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface TrackDao {
    @Query("SELECT * FROM tracks ORDER BY added_at_ms ASC, track_number ASC")
    fun observeAllTracks(): Flow<List<TrackEntity>>

    @Query("SELECT id FROM tracks WHERE is_liked = 1")
    fun observeLikedTrackIds(): Flow<List<String>>

    @Query("SELECT * FROM tracks")
    suspend fun getAllTracksOnce(): List<TrackEntity>

    @Query("SELECT COUNT(*) FROM tracks")
    suspend fun countTracks(): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(tracks: List<TrackEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(tracks: List<TrackEntity>)

    @Query("UPDATE tracks SET is_liked = :liked WHERE id = :trackId")
    suspend fun setLiked(trackId: String, liked: Boolean)

    @Query("UPDATE tracks SET play_count = play_count + 1, last_played_at_ms = :playedAtMs WHERE id = :trackId")
    suspend fun recordPlay(trackId: String, playedAtMs: Long)

    @Query("DELETE FROM tracks")
    suspend fun deleteAll()
}

@Dao
interface SavedAlbumDao {
    @Query("SELECT album_id FROM saved_albums ORDER BY saved_at_ms DESC")
    fun observeSavedAlbumIds(): Flow<List<String>>

    @Query("SELECT * FROM saved_albums ORDER BY saved_at_ms DESC")
    suspend fun getAllOnce(): List<SavedAlbumEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveAlbum(album: SavedAlbumEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(albums: List<SavedAlbumEntity>)

    @Query("DELETE FROM saved_albums WHERE album_id = :albumId")
    suspend fun removeSavedAlbum(albumId: String)

    @Query("DELETE FROM saved_albums")
    suspend fun deleteAll()
}

@Dao
interface QueueDao {
    @Query("SELECT * FROM playback_queue ORDER BY position_index ASC")
    fun observeQueue(): Flow<List<QueueItemEntity>>

    @Query("SELECT * FROM playback_queue ORDER BY position_index ASC")
    suspend fun getQueueOnce(): List<QueueItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertQueueItems(items: List<QueueItemEntity>)

    @Query("DELETE FROM playback_queue")
    suspend fun clearQueue()

    @Transaction
    suspend fun replaceQueue(items: List<QueueItemEntity>) {
        clearQueue()
        if (items.isNotEmpty()) {
            insertQueueItems(items)
        }
    }

    @Query("SELECT * FROM playback_session WHERE id = 0 LIMIT 1")
    fun observeSessionState(): Flow<PlaybackSessionEntity?>

    @Query("SELECT * FROM playback_session WHERE id = 0 LIMIT 1")
    suspend fun getSessionStateOnce(): PlaybackSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSessionState(session: PlaybackSessionEntity)

    @Query("DELETE FROM playback_session")
    suspend fun clearSessionState()
}

@Dao
interface SearchHistoryDao {
    @Query("SELECT query FROM search_history ORDER BY searched_at_ms DESC LIMIT 12")
    fun observeRecentQueries(): Flow<List<String>>

    @Query("SELECT * FROM search_history ORDER BY searched_at_ms DESC")
    suspend fun getAllOnce(): List<SearchHistoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: SearchHistoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<SearchHistoryEntity>)

    @Query("DELETE FROM search_history WHERE query = :query")
    suspend fun deleteQuery(query: String)

    @Query("DELETE FROM search_history")
    suspend fun clearAll()
}

@Dao
interface PlaybackHistoryDao {
    @Query("SELECT * FROM playback_history ORDER BY played_at_ms DESC LIMIT 50")
    fun observeRecentHistory(): Flow<List<PlaybackHistoryEntity>>

    @Query("SELECT COUNT(*) FROM playback_history")
    fun observeHistoryCount(): Flow<Int>

    @Query("SELECT * FROM playback_history ORDER BY played_at_ms DESC")
    suspend fun getAllOnce(): List<PlaybackHistoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: PlaybackHistoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entries: List<PlaybackHistoryEntity>)

    @Query("DELETE FROM playback_history")
    suspend fun clearAll()
}

@Dao
interface DownloadedTrackDao {
    @Query("SELECT * FROM downloaded_tracks ORDER BY downloaded_at_ms DESC")
    fun observeAll(): Flow<List<DownloadedTrackEntity>>

    @Query("SELECT track_id FROM downloaded_tracks WHERE status = 'COMPLETED'")
    fun observeCompletedTrackIds(): Flow<List<String>>

    @Query("SELECT * FROM downloaded_tracks WHERE track_id = :trackId LIMIT 1")
    suspend fun getByTrackId(trackId: String): DownloadedTrackEntity?

    @Query("SELECT * FROM downloaded_tracks")
    suspend fun getAllOnce(): List<DownloadedTrackEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: DownloadedTrackEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<DownloadedTrackEntity>)

    @Query("DELETE FROM downloaded_tracks WHERE track_id = :trackId")
    suspend fun deleteByTrackId(trackId: String)

    @Query("DELETE FROM downloaded_tracks")
    suspend fun clearAll()
}

@Dao
interface LocalTrackDao {
    @Query("SELECT * FROM local_tracks ORDER BY date_added_sec DESC, title ASC")
    fun observeAll(): Flow<List<LocalTrackEntity>>

    @Query("SELECT * FROM local_tracks")
    suspend fun getAllOnce(): List<LocalTrackEntity>

    @Query("SELECT * FROM local_tracks WHERE id = :trackId LIMIT 1")
    suspend fun getById(trackId: String): LocalTrackEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<LocalTrackEntity>)

    @Query("DELETE FROM local_tracks")
    suspend fun clearAll()

    @Transaction
    suspend fun replaceAll(items: List<LocalTrackEntity>) {
        clearAll()
        if (items.isNotEmpty()) {
            upsertAll(items)
        }
    }
}

@Dao
interface PlaylistDao {
    @Query("SELECT * FROM playlists ORDER BY updated_at_ms DESC, title ASC")
    fun observeAllPlaylists(): Flow<List<PlaylistEntity>>

    @Query("SELECT * FROM playlist_tracks ORDER BY playlist_id ASC, position_index ASC")
    fun observeAllPlaylistTracks(): Flow<List<PlaylistTrackEntity>>

    @Query("SELECT * FROM playlist_tracks WHERE playlist_id = :playlistId ORDER BY position_index ASC")
    suspend fun getTracksForPlaylistOnce(playlistId: String): List<PlaylistTrackEntity>

    @Query("SELECT * FROM playlists ORDER BY updated_at_ms DESC")
    suspend fun getAllPlaylistsOnce(): List<PlaylistEntity>

    @Query("SELECT * FROM playlist_tracks ORDER BY playlist_id ASC, position_index ASC")
    suspend fun getAllPlaylistTracksOnce(): List<PlaylistTrackEntity>

    @Query("SELECT * FROM playlists WHERE id = :playlistId LIMIT 1")
    suspend fun getPlaylistById(playlistId: String): PlaylistEntity?

    @Query("SELECT COUNT(*) FROM playlists")
    suspend fun countPlaylists(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPlaylist(playlist: PlaylistEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPlaylists(playlists: List<PlaylistEntity>)

    @Query("UPDATE playlists SET title = :title, updated_at_ms = :updatedAtMs WHERE id = :playlistId")
    suspend fun renamePlaylist(playlistId: String, title: String, updatedAtMs: Long)

    @Query("UPDATE playlists SET updated_at_ms = :updatedAtMs WHERE id = :playlistId")
    suspend fun touchPlaylist(playlistId: String, updatedAtMs: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPlaylistTracks(items: List<PlaylistTrackEntity>)

    @Query("DELETE FROM playlist_tracks WHERE playlist_id = :playlistId")
    suspend fun deleteTracksForPlaylist(playlistId: String)

    @Query("DELETE FROM playlists WHERE id = :playlistId")
    suspend fun deletePlaylistById(playlistId: String)

    @Query("DELETE FROM playlist_tracks")
    suspend fun clearAllPlaylistTracks()

    @Query("DELETE FROM playlists")
    suspend fun clearAllPlaylists()

    @Transaction
    suspend fun replacePlaylistTracks(playlistId: String, items: List<PlaylistTrackEntity>) {
        deleteTracksForPlaylist(playlistId)
        if (items.isNotEmpty()) {
            insertPlaylistTracks(items)
        }
    }

    @Transaction
    suspend fun deletePlaylistWithTracks(playlistId: String) {
        deleteTracksForPlaylist(playlistId)
        deletePlaylistById(playlistId)
    }

    @Transaction
    suspend fun replaceAllPlaylistsAndTracks(
        playlists: List<PlaylistEntity>,
        tracks: List<PlaylistTrackEntity>,
    ) {
        clearAllPlaylistTracks()
        clearAllPlaylists()
        if (playlists.isNotEmpty()) {
            upsertPlaylists(playlists)
        }
        if (tracks.isNotEmpty()) {
            insertPlaylistTracks(tracks)
        }
    }
}

@Dao
interface PodcastDao {
    @Query("SELECT * FROM podcast_shows ORDER BY is_subscribed DESC, updated_at_ms DESC, title ASC")
    fun observeShows(): Flow<List<PodcastShowEntity>>

    @Query("SELECT * FROM podcast_episodes ORDER BY show_id ASC, updated_at_ms DESC")
    fun observeAllEpisodes(): Flow<List<PodcastEpisodeEntity>>

    @Query("SELECT * FROM podcast_shows")
    suspend fun getAllShowsOnce(): List<PodcastShowEntity>

    @Query("SELECT * FROM podcast_episodes")
    suspend fun getAllEpisodesOnce(): List<PodcastEpisodeEntity>

    @Query("SELECT * FROM podcast_shows WHERE show_id = :showId LIMIT 1")
    suspend fun getShowById(showId: String): PodcastShowEntity?

    @Query("SELECT * FROM podcast_episodes WHERE episode_id = :episodeId LIMIT 1")
    suspend fun getEpisodeById(episodeId: String): PodcastEpisodeEntity?

    @Query("SELECT COUNT(*) FROM podcast_shows")
    suspend fun countShows(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertShow(show: PodcastShowEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertShows(shows: List<PodcastShowEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEpisodes(episodes: List<PodcastEpisodeEntity>)

    @Query("UPDATE podcast_episodes SET resume_position_ms = :positionMs, is_played = :isPlayed, updated_at_ms = :updatedAtMs WHERE episode_id = :episodeId")
    suspend fun updateEpisodeProgress(
        episodeId: String,
        positionMs: Long,
        isPlayed: Boolean,
        updatedAtMs: Long,
    )

    @Query("UPDATE podcast_episodes SET is_played = :isPlayed, resume_position_ms = CASE WHEN :isPlayed THEN 0 ELSE resume_position_ms END, updated_at_ms = :updatedAtMs WHERE episode_id = :episodeId")
    suspend fun setEpisodePlayed(episodeId: String, isPlayed: Boolean, updatedAtMs: Long)

    @Query("UPDATE podcast_shows SET preferred_speed = :speed, updated_at_ms = :updatedAtMs WHERE show_id = :showId")
    suspend fun setShowPreferredSpeed(showId: String, speed: Float, updatedAtMs: Long)

    @Query("UPDATE podcast_shows SET auto_download_enabled = :enabled, updated_at_ms = :updatedAtMs WHERE show_id = :showId")
    suspend fun setShowAutoDownload(showId: String, enabled: Boolean, updatedAtMs: Long)

    @Query("UPDATE podcast_shows SET is_subscribed = :subscribed, updated_at_ms = :updatedAtMs WHERE show_id = :showId")
    suspend fun setShowSubscribed(showId: String, subscribed: Boolean, updatedAtMs: Long)

    @Query("DELETE FROM podcast_episodes")
    suspend fun clearAllEpisodes()

    @Query("DELETE FROM podcast_shows")
    suspend fun clearAllShows()
}

@Dao
interface LyricsCacheDao {
    @Query("SELECT * FROM lyrics_cache WHERE track_id = :trackId LIMIT 1")
    suspend fun getByTrackId(trackId: String): LyricsCacheEntity?

    @Query("SELECT * FROM lyrics_cache")
    suspend fun getAllOnce(): List<LyricsCacheEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: LyricsCacheEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<LyricsCacheEntity>)

    @Query("DELETE FROM lyrics_cache")
    suspend fun clearAll()
}

