package com.example.data.local

import com.example.data.fake.FakeCatalogRepository
import com.example.data.local.db.CadenceDatabase
import com.example.data.local.db.DownloadedTrackEntity
import com.example.data.local.db.LocalTrackEntity
import com.example.data.local.db.PlaybackHistoryEntity
import com.example.data.local.db.PlaybackSessionEntity
import com.example.data.local.db.PlaylistEntity
import com.example.data.local.db.SearchHistoryEntity
import com.example.data.local.db.toEntity
import com.example.data.local.db.toPlaylistTrackEntity
import com.example.data.local.db.toQueueItemEntity
import com.example.data.local.db.toRepeatModeOrDefault
import com.example.data.local.db.toSavedAlbumEntity
import com.example.data.local.db.toStoredName
import com.example.data.local.db.toTrackEntity
import com.example.data.local.db.toUiPlaylist
import com.example.data.local.db.toUiPodcastEpisode
import com.example.data.local.db.toUiPodcastShow
import com.example.data.local.db.toUiTrack
import com.example.ui.model.ArtistStatItem
import com.example.ui.model.ListeningStatsSnapshot
import com.example.ui.model.PlayHistoryItem
import com.example.ui.model.RepeatMode
import com.example.ui.model.TrackStatItem
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import com.example.ui.model.UiTrack
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import java.util.UUID

data class RestoredQueueState(
    val queue: List<UiTrack>,
    val currentIndex: Int,
    val positionMs: Long,
    val repeatMode: RepeatMode,
    val wasPlaying: Boolean,
)

data class DatabaseStatsSnapshot(
    val schemaVersion: Int = CadenceDatabase.SCHEMA_VERSION,
    val trackCount: Int = 0,
    val likedTrackCount: Int = 0,
    val savedAlbumCount: Int = 0,
    val queueCount: Int = 0,
    val searchHistoryCount: Int = 0,
    val playHistoryCount: Int = 0,
    val downloadedCount: Int = 0,
    val localScannedCount: Int = 0,
)

class LibraryPersistenceRepository(private val db: CadenceDatabase) {
    private val trackDao = db.trackDao()
    private val savedAlbumDao = db.savedAlbumDao()
    private val queueDao = db.queueDao()
    private val searchHistoryDao = db.searchHistoryDao()
    private val playbackHistoryDao = db.playbackHistoryDao()
    private val downloadedTrackDao = db.downloadedTrackDao()
    private val localTrackDao = db.localTrackDao()
    private val playlistDao = db.playlistDao()
    private val podcastDao = db.podcastDao()

    val tracksFlow: Flow<List<UiTrack>> = trackDao.observeAllTracks().map { entities ->
        entities.map { it.toUiTrack() }
    }

    val likedTrackIdsFlow: Flow<Set<String>> = trackDao.observeLikedTrackIds().map { it.toSet() }

    val savedAlbumIdsFlow: Flow<Set<String>> = savedAlbumDao.observeSavedAlbumIds().map { it.toSet() }

    val searchHistoryFlow: Flow<List<String>> = searchHistoryDao.observeRecentQueries()

    val playHistoryCountFlow: Flow<Int> = playbackHistoryDao.observeHistoryCount()

    val listeningStatsFlow: Flow<ListeningStatsSnapshot> = combine(
        playbackHistoryDao.observeRecentHistory(),
        trackDao.observeAllTracks(),
    ) { history, tracks ->
        computeListeningStats(history, tracks.associateBy { it.id })
    }

    val podcastShowsFlow: Flow<List<UiPodcastShow>> = combine(
        podcastDao.observeShows(),
        podcastDao.observeAllEpisodes(),
    ) { shows, episodes ->
        val byShow = episodes.groupBy { it.showId }
        shows.map { show -> show.toUiPodcastShow(byShow[show.showId].orEmpty()) }
    }

    val podcastEpisodesFlow: Flow<List<UiPodcastEpisode>> =
        podcastDao.observeAllEpisodes().map { list -> list.map { it.toUiPodcastEpisode() } }

    val downloadedTracksFlow = downloadedTrackDao.observeAll()

    val downloadedTrackIdsFlow: Flow<Set<String>> = downloadedTrackDao.observeCompletedTrackIds().map { it.toSet() }

    val localTrackEntitiesFlow = localTrackDao.observeAll()

    val localTracksFlow: Flow<List<UiTrack>> = localTrackDao.observeAll().map { entities ->
        entities.map { it.toUiTrack() }
    }

    val playlistsFlow: Flow<List<UiPlaylist>> = combine(
        playlistDao.observeAllPlaylists(),
        playlistDao.observeAllPlaylistTracks(),
    ) { playlists, playlistTracks ->
        val grouped = playlistTracks.groupBy { it.playlistId }
        playlists.map { pl ->
            pl.toUiPlaylist(grouped[pl.id].orEmpty())
        }
    }

    suspend fun seedInitialDataIfEmpty() {
        val now = System.currentTimeMillis()
        if (trackDao.countTracks() == 0) {
            val sampleTracks = FakeCatalogRepository.tracks.mapIndexed { idx, track ->
                track.toTrackEntity(isLiked = idx == 0, addedAtMs = now + idx)
            }
            trackDao.insertIfAbsent(sampleTracks)

            FakeCatalogRepository.albums.firstOrNull()?.let { firstAlbum ->
                savedAlbumDao.saveAlbum(firstAlbum.toSavedAlbumEntity(now))
            }

            listOf("Midnight Echo", "Nadia Thorne", "Abyssal").forEachIndexed { idx, query ->
                searchHistoryDao.upsert(
                    SearchHistoryEntity(query = query, searchedAtMs = now - idx * 1_000L),
                )
            }

            val initialQueue = FakeCatalogRepository.tracks.take(4)
            persistQueue(initialQueue, currentIndex = 0, positionMs = 0L, repeatMode = RepeatMode.OFF, wasPlaying = false)
        }
        if (playlistDao.countPlaylists() == 0) {
            FakeCatalogRepository.playlists.forEachIndexed { pIdx, pl ->
                val ts = now - pIdx * 1_000L
                playlistDao.upsertPlaylist(
                    PlaylistEntity(
                        id = pl.id,
                        title = pl.title,
                        subtitle = pl.subtitle,
                        source = "sample",
                        artworkRes = pl.artworkRes,
                        createdAtMs = ts,
                        updatedAtMs = ts,
                    ),
                )
                playlistDao.insertPlaylistTracks(
                    pl.tracks.mapIndexed { tIdx, t ->
                        t.toPlaylistTrackEntity(playlistId = pl.id, positionIndex = tIdx, addedAtMs = ts + tIdx)
                    },
                )
            }
        }
        if (podcastDao.countShows() == 0) {
            podcastDao.upsertShows(
                FakeCatalogRepository.podcastShows.mapIndexed { idx, show ->
                    show.copy(isSubscribed = idx == 0).toEntity(updatedAtMs = now - idx * 1_000L)
                },
            )
            podcastDao.upsertEpisodes(
                FakeCatalogRepository.podcastEpisodes.mapIndexed { idx, ep ->
                    ep.toEntity(updatedAtMs = now - idx * 1_000L)
                },
            )
        }
    }

    suspend fun cacheCatalogTracks(tracks: List<UiTrack>) {
        if (tracks.isEmpty()) return
        val now = System.currentTimeMillis()
        trackDao.insertIfAbsent(
            tracks.mapIndexed { idx, track ->
                track.toTrackEntity(isLiked = false, addedAtMs = now + idx)
            },
        )
    }

    suspend fun toggleLike(track: UiTrack, currentlyLiked: Boolean) {
        val targetLiked = !currentlyLiked
        trackDao.insertIfAbsent(listOf(track.toTrackEntity(isLiked = targetLiked)))
        trackDao.setLiked(track.id, targetLiked)
    }

    suspend fun toggleSaveAlbum(album: UiAlbum, currentlySaved: Boolean) {
        if (currentlySaved) {
            savedAlbumDao.removeSavedAlbum(album.id)
        } else {
            savedAlbumDao.saveAlbum(album.toSavedAlbumEntity())
        }
    }

    suspend fun recordSearchQuery(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        searchHistoryDao.upsert(
            SearchHistoryEntity(query = trimmed, searchedAtMs = System.currentTimeMillis()),
        )
    }

    suspend fun clearSearchHistory() {
        searchHistoryDao.clearAll()
    }

    suspend fun recordTrackPlayed(track: UiTrack) {
        val now = System.currentTimeMillis()
        trackDao.insertIfAbsent(listOf(track.toTrackEntity(isLiked = false, addedAtMs = now)))
        trackDao.recordPlay(track.id, now)
        playbackHistoryDao.insert(
            PlaybackHistoryEntity(
                trackId = track.id,
                title = track.title,
                artistName = track.artistName,
                playedAtMs = now,
                listenedSeconds = track.durationSeconds,
            ),
        )
    }

    suspend fun clearPlaybackHistory() {
        playbackHistoryDao.clearAll()
    }

    suspend fun persistQueue(
        tracks: List<UiTrack>,
        currentIndex: Int,
        positionMs: Long,
        repeatMode: RepeatMode,
        wasPlaying: Boolean,
    ) {
        val now = System.currentTimeMillis()
        val entities = tracks.mapIndexed { idx, track -> track.toQueueItemEntity(idx, now) }
        queueDao.replaceQueue(entities)
        val safeIdx = if (tracks.isEmpty()) 0 else currentIndex.coerceIn(0, tracks.lastIndex)
        queueDao.upsertSessionState(
            PlaybackSessionEntity(
                currentIndex = safeIdx,
                positionMs = positionMs.coerceAtLeast(0L),
                repeatMode = repeatMode.toStoredName(),
                wasPlaying = wasPlaying,
                updatedAtMs = now,
            ),
        )
    }

    suspend fun persistSessionPosition(
        currentIndex: Int,
        positionMs: Long,
        repeatMode: RepeatMode,
        wasPlaying: Boolean,
    ) {
        queueDao.upsertSessionState(
            PlaybackSessionEntity(
                currentIndex = currentIndex.coerceAtLeast(0),
                positionMs = positionMs.coerceAtLeast(0L),
                repeatMode = repeatMode.toStoredName(),
                wasPlaying = wasPlaying,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun loadRestoredQueue(): RestoredQueueState? {
        val queueItems = queueDao.getQueueOnce()
        if (queueItems.isEmpty()) return null
        val session = queueDao.getSessionStateOnce()
        val tracks = queueItems.map { it.toUiTrack() }
        val idx = (session?.currentIndex ?: 0).coerceIn(0, tracks.lastIndex)
        return RestoredQueueState(
            queue = tracks,
            currentIndex = idx,
            positionMs = session?.positionMs?.coerceAtLeast(0L) ?: 0L,
            repeatMode = session?.repeatMode?.toRepeatModeOrDefault() ?: RepeatMode.OFF,
            wasPlaying = session?.wasPlaying ?: false,
        )
    }

    suspend fun replaceScannedLocalTracks(items: List<LocalTrackEntity>) {
        localTrackDao.replaceAll(items)
    }

    suspend fun createPlaylist(
        title: String,
        subtitle: String = "",
        source: String = "local",
        sourceUrl: String? = null,
        initialTracks: List<UiTrack> = emptyList(),
    ): UiPlaylist {
        val cleanTitle = title.trim().ifBlank { "Untitled Playlist" }
        val now = System.currentTimeMillis()
        val id = "pl_${UUID.randomUUID().toString().take(8)}"
        val deduped = initialTracks.distinctBy { it.id }
        val entity = PlaylistEntity(
            id = id,
            title = cleanTitle,
            subtitle = subtitle.ifBlank { "${deduped.size} tracks" },
            source = source,
            sourceUrl = sourceUrl,
            artworkRes = deduped.firstOrNull()?.artworkRes ?: 0,
            createdAtMs = now,
            updatedAtMs = now,
        )
        playlistDao.upsertPlaylist(entity)
        val trackEntities = deduped.mapIndexed { idx, track ->
            track.toPlaylistTrackEntity(playlistId = id, positionIndex = idx, addedAtMs = now + idx)
        }
        if (trackEntities.isNotEmpty()) {
            playlistDao.insertPlaylistTracks(trackEntities)
        }
        return entity.toUiPlaylist(trackEntities)
    }

    suspend fun renamePlaylist(playlistId: String, newTitle: String) {
        val cleaned = newTitle.trim()
        if (cleaned.isEmpty()) return
        playlistDao.renamePlaylist(playlistId, cleaned, System.currentTimeMillis())
    }

    suspend fun deletePlaylist(playlistId: String) {
        playlistDao.deletePlaylistWithTracks(playlistId)
    }

    /**
     * Appends [tracks] to [playlistId], skipping tracks whose IDs are already present.
     * Returns `(addedCount, duplicateCount)`.
     */
    suspend fun addTracksToPlaylist(
        playlistId: String,
        tracks: List<UiTrack>,
    ): Pair<Int, Int> {
        val existing = playlistDao.getTracksForPlaylistOnce(playlistId)
        val existingIds = existing.map { it.trackId }.toMutableSet()
        val now = System.currentTimeMillis()
        var duplicateCount = 0
        val additions = mutableListOf<UiTrack>()
        for (track in tracks) {
            if (track.id in existingIds) {
                duplicateCount++
            } else {
                existingIds += track.id
                additions += track
            }
        }
        if (additions.isNotEmpty()) {
            val baseIndex = existing.size
            val toInsert = additions.mapIndexed { offset, track ->
                track.toPlaylistTrackEntity(
                    playlistId = playlistId,
                    positionIndex = baseIndex + offset,
                    addedAtMs = now + offset,
                )
            }
            playlistDao.insertPlaylistTracks(toInsert)
            playlistDao.touchPlaylist(playlistId, now)
        }
        return additions.size to duplicateCount
    }

    suspend fun movePlaylistTrack(playlistId: String, fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        val existing = playlistDao.getTracksForPlaylistOnce(playlistId).toMutableList()
        if (fromIndex !in existing.indices || toIndex !in existing.indices) return
        val moved = existing.removeAt(fromIndex)
        existing.add(toIndex, moved)
        val reindexed = existing.mapIndexed { idx, item ->
            item.copy(rowId = 0L, positionIndex = idx)
        }
        playlistDao.replacePlaylistTracks(playlistId, reindexed)
        playlistDao.touchPlaylist(playlistId, System.currentTimeMillis())
    }

    suspend fun removePlaylistTrack(playlistId: String, index: Int) {
        val existing = playlistDao.getTracksForPlaylistOnce(playlistId).toMutableList()
        if (index !in existing.indices) return
        existing.removeAt(index)
        val reindexed = existing.mapIndexed { idx, item ->
            item.copy(rowId = 0L, positionIndex = idx)
        }
        playlistDao.replacePlaylistTracks(playlistId, reindexed)
        playlistDao.touchPlaylist(playlistId, System.currentTimeMillis())
    }

    suspend fun getDatabaseStats(): DatabaseStatsSnapshot {
        val allTracks = trackDao.getAllTracksOnce()
        val likedCount = allTracks.count { it.isLiked }
        val completedDownloads = downloadedTrackDao.getAllOnce()
            .count { it.status == DownloadedTrackEntity.STATUS_COMPLETED }
        val localCount = localTrackDao.getAllOnce().size
        return DatabaseStatsSnapshot(
            schemaVersion = CadenceDatabase.SCHEMA_VERSION,
            trackCount = allTracks.size,
            likedTrackCount = likedCount,
            savedAlbumCount = savedAlbumDao.getAllOnce().size,
            queueCount = queueDao.getQueueOnce().size,
            searchHistoryCount = searchHistoryDao.getAllOnce().size,
            playHistoryCount = playbackHistoryDao.getAllOnce().size,
            downloadedCount = completedDownloads,
            localScannedCount = localCount,
        )
    }

    suspend fun getDownloadedFilePath(trackId: String): String? {
        val entry = downloadedTrackDao.getByTrackId(trackId) ?: return null
        return if (entry.status == DownloadedTrackEntity.STATUS_COMPLETED && entry.localFilePath.isNotBlank()) {
            entry.localFilePath
        } else {
            null
        }
    }

    suspend fun getLocalContentUri(trackId: String): String? =
        localTrackDao.getById(trackId)?.contentUri

    suspend fun upsertPodcastShowAndEpisodes(
        show: UiPodcastShow,
        episodes: List<UiPodcastEpisode>,
    ) {
        val now = System.currentTimeMillis()
        val existingShow = podcastDao.getShowById(show.id)
        val mergedShow = show.copy(
            preferredSpeed = existingShow?.preferredSpeed ?: show.preferredSpeed,
            autoDownloadEnabled = existingShow?.autoDownloadEnabled ?: show.autoDownloadEnabled,
            isSubscribed = existingShow?.isSubscribed ?: show.isSubscribed,
            episodeCount = episodes.size.coerceAtLeast(show.episodeCount),
            latestEpisodeTitle = episodes.firstOrNull()?.title ?: show.latestEpisodeTitle,
        ).toEntity(updatedAtMs = now)
        podcastDao.upsertShow(mergedShow)

        if (episodes.isNotEmpty()) {
            val existingById = podcastDao.getAllEpisodesOnce().associateBy { it.episodeId }
            val mergedEpisodes = episodes.mapIndexed { idx, ep ->
                val prev = existingById[ep.id]
                ep.copy(
                    resumePositionMs = prev?.resumePositionMs ?: ep.resumePositionMs,
                    isPlayed = prev?.isPlayed ?: ep.isPlayed,
                ).toEntity(updatedAtMs = now - idx)
            }
            podcastDao.upsertEpisodes(mergedEpisodes)
        }
    }

    suspend fun updatePodcastEpisodeProgress(
        episodeId: String,
        positionMs: Long,
        durationMs: Long,
    ) {
        val existing = podcastDao.getEpisodeById(episodeId) ?: return
        val safePos = positionMs.coerceAtLeast(0L)
        val totalMs = durationMs.takeIf { it > 0L } ?: (existing.durationSeconds * 1_000L)
        val autoPlayed = existing.isPlayed || (totalMs > 0L && safePos.toFloat() / totalMs.toFloat() >= 0.95f)
        podcastDao.updateEpisodeProgress(
            episodeId = episodeId,
            positionMs = if (autoPlayed && totalMs > 0L && safePos.toFloat() / totalMs.toFloat() >= 0.95f) 0L else safePos,
            isPlayed = autoPlayed,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    suspend fun setPodcastEpisodePlayed(episodeId: String, isPlayed: Boolean) {
        podcastDao.setEpisodePlayed(
            episodeId = episodeId,
            isPlayed = isPlayed,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    suspend fun setPodcastShowSpeed(showId: String, speed: Float) {
        podcastDao.setShowPreferredSpeed(
            showId = showId,
            speed = speed.coerceIn(0.5f, 2.0f),
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    suspend fun setPodcastShowAutoDownload(showId: String, enabled: Boolean) {
        podcastDao.setShowAutoDownload(
            showId = showId,
            enabled = enabled,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    suspend fun setPodcastShowSubscribed(showId: String, subscribed: Boolean) {
        podcastDao.setShowSubscribed(
            showId = showId,
            subscribed = subscribed,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    companion object {
        fun computeListeningStats(
            history: List<PlaybackHistoryEntity>,
            tracksById: Map<String, com.example.data.local.db.TrackEntity>,
        ): ListeningStatsSnapshot {
            val totalTrackPlays = tracksById.values.sumOf { it.playCount }
            val totalPlays = maxOf(history.size, totalTrackPlays)
            val historySeconds = history.sumOf { it.listenedSeconds }
            val trackSeconds = tracksById.values.sumOf { it.playCount * it.durationSeconds }
            val totalSeconds = maxOf(historySeconds, trackSeconds)

            val trackStatsMap = linkedMapOf<String, TrackStatItem>()
            tracksById.values
                .filter { it.playCount > 0 }
                .forEach { entity ->
                    trackStatsMap[entity.id] = TrackStatItem(
                        trackId = entity.id,
                        title = entity.title,
                        artistName = entity.artistName,
                        playCount = entity.playCount,
                        totalSeconds = entity.playCount * entity.durationSeconds,
                    )
                }
            history.groupBy { it.trackId }.forEach { (trackId, entries) ->
                if (trackId !in trackStatsMap && entries.isNotEmpty()) {
                    val sample = entries.first()
                    trackStatsMap[trackId] = TrackStatItem(
                        trackId = trackId,
                        title = sample.title,
                        artistName = sample.artistName,
                        playCount = entries.size,
                        totalSeconds = entries.sumOf { it.listenedSeconds },
                    )
                }
            }

            val topTracks = trackStatsMap.values
                .sortedWith(compareByDescending<TrackStatItem> { it.playCount }.thenByDescending { it.totalSeconds })
                .take(8)

            val artistStatsMap = linkedMapOf<String, ArtistStatItem>()
            trackStatsMap.values.forEach { item ->
                val current = artistStatsMap[item.artistName]
                artistStatsMap[item.artistName] = if (current == null) {
                    ArtistStatItem(
                        artistName = item.artistName,
                        playCount = item.playCount,
                        totalSeconds = item.totalSeconds,
                    )
                } else {
                    current.copy(
                        playCount = current.playCount + item.playCount,
                        totalSeconds = current.totalSeconds + item.totalSeconds,
                    )
                }
            }
            val topArtists = artistStatsMap.values
                .sortedWith(compareByDescending<ArtistStatItem> { it.playCount }.thenByDescending { it.totalSeconds })
                .take(8)

            val recentItems = history.take(30).map { entry ->
                PlayHistoryItem(
                    id = entry.id,
                    trackId = entry.trackId,
                    title = entry.title,
                    artistName = entry.artistName,
                    playedAtMs = entry.playedAtMs,
                    listenedSeconds = entry.listenedSeconds,
                )
            }

            return ListeningStatsSnapshot(
                totalPlays = totalPlays,
                totalListenedSeconds = totalSeconds,
                topTracks = topTracks,
                topArtists = topArtists,
                recentHistory = recentItems,
            )
        }
    }
}
