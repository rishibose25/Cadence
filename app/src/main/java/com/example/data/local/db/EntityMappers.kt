package com.example.data.local.db

import com.example.R
import com.example.playback.AuthorizedPlaybackUriRegistry
import com.example.playback.AuthorizedStreamDescriptor
import com.example.playback.PlaybackUriValidator
import com.example.ui.model.ArtworkResResolver
import com.example.ui.model.RepeatMode
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import com.example.ui.model.UiTrack

fun TrackEntity.toUiTrack(): UiTrack = UiTrack(
    id = id,
    title = title,
    artistId = artistId,
    artistName = artistName,
    albumId = albumId,
    albumTitle = albumTitle,
    durationSeconds = durationSeconds,
    artworkRes = ArtworkResResolver.resolveTrackArtwork(
        trackId = id,
        albumId = albumId,
        artistId = artistId,
        persistedRes = artworkRes,
    ),
    artworkUrl = artworkUrl,
    trackNumber = trackNumber,
    year = year,
    qualityLabel = qualityLabel,
    credits = credits,
    isExplicit = isExplicit,
)

fun UiTrack.toTrackEntity(
    isLiked: Boolean = false,
    addedAtMs: Long = System.currentTimeMillis(),
): TrackEntity {
    val sourceName = when {
        id.startsWith("local:") || qualityLabel.startsWith("Local") || qualityLabel.contains("FLAC") -> "local"
        else -> "youtube_music"
    }
    return TrackEntity(
        id = id,
        source = sourceName,
        sourceId = id.substringAfter(':'),
        resultType = if (qualityLabel.equals("Video", ignoreCase = true)) "video" else "song",
        title = title,
        artistId = artistId,
        artistName = artistName,
        albumId = albumId,
        albumTitle = albumTitle,
        durationSeconds = durationSeconds,
        artworkRes = artworkRes,
        artworkUrl = artworkUrl,
        trackNumber = trackNumber,
        year = year,
        qualityLabel = qualityLabel,
        credits = credits,
        isExplicit = isExplicit,
        isLiked = isLiked,
        addedAtMs = addedAtMs,
    )
}

fun UiTrack.toQueueItemEntity(
    positionIndex: Int,
    addedAtMs: Long = System.currentTimeMillis(),
): QueueItemEntity = QueueItemEntity(
    positionIndex = positionIndex,
    trackId = id,
    title = title,
    artistId = artistId,
    artistName = artistName,
    albumId = albumId,
    albumTitle = albumTitle,
    durationSeconds = durationSeconds,
    artworkRes = artworkRes,
    artworkUrl = artworkUrl,
    year = year,
    qualityLabel = qualityLabel,
    isExplicit = isExplicit,
    addedAtMs = addedAtMs,
)

fun QueueItemEntity.toUiTrack(): UiTrack = UiTrack(
    id = trackId,
    title = title,
    artistId = artistId,
    artistName = artistName,
    albumId = albumId,
    albumTitle = albumTitle,
    durationSeconds = durationSeconds,
    artworkRes = ArtworkResResolver.resolveTrackArtwork(
        trackId = trackId,
        albumId = albumId,
        artistId = artistId,
        persistedRes = artworkRes,
    ),
    artworkUrl = artworkUrl,
    trackNumber = positionIndex + 1,
    year = year,
    qualityLabel = qualityLabel,
    credits = "",
    isExplicit = isExplicit,
)

fun UiAlbum.toSavedAlbumEntity(nowMs: Long = System.currentTimeMillis()): SavedAlbumEntity =
    SavedAlbumEntity(
        albumId = id,
        title = title,
        artistId = artistId,
        artistName = artistName,
        year = year,
        artworkRes = artworkRes,
        artworkUrl = artworkUrl ?: tracks.firstOrNull()?.artworkUrl,
        savedAtMs = nowMs,
    )

fun RepeatMode.toStoredName(): String = name

fun String.toRepeatModeOrDefault(): RepeatMode =
    RepeatMode.entries.firstOrNull { it.name.equals(this, ignoreCase = true) } ?: RepeatMode.OFF

fun LocalTrackEntity.toUiTrack(): UiTrack = UiTrack(
    id = id,
    title = title,
    artistId = artistId,
    artistName = artistName,
    albumId = albumId,
    albumTitle = albumTitle,
    durationSeconds = durationSeconds,
    artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
    artworkUrl = artworkUri,
    trackNumber = trackNumber,
    year = year,
    qualityLabel = qualityLabel,
    credits = buildString {
        append("Folder: ").append(folderPath)
        if (sampleRateHz > 0) {
            append(" · ").append(sampleRateHz / 1000).append(" kHz")
        }
        if (bitsPerSample > 0) {
            append(" / ").append(bitsPerSample).append("-bit")
        }
    },
    isExplicit = false,
)

fun UiTrack.toPlaylistTrackEntity(
    playlistId: String,
    positionIndex: Int,
    addedAtMs: Long = System.currentTimeMillis(),
): PlaylistTrackEntity = PlaylistTrackEntity(
    playlistId = playlistId,
    positionIndex = positionIndex,
    trackId = id,
    title = title,
    artistId = artistId,
    artistName = artistName,
    albumId = albumId,
    albumTitle = albumTitle,
    durationSeconds = durationSeconds,
    artworkRes = artworkRes,
    artworkUrl = artworkUrl,
    year = year,
    qualityLabel = qualityLabel,
    isExplicit = isExplicit,
    addedAtMs = addedAtMs,
)

fun PlaylistTrackEntity.toUiTrack(): UiTrack = UiTrack(
    id = trackId,
    title = title,
    artistId = artistId,
    artistName = artistName,
    albumId = albumId,
    albumTitle = albumTitle,
    durationSeconds = durationSeconds,
    artworkRes = ArtworkResResolver.resolveTrackArtwork(
        trackId = trackId,
        albumId = albumId,
        artistId = artistId,
        persistedRes = artworkRes,
        fallbackRes = ArtworkResResolver.ART_ABYSSAL,
    ),
    artworkUrl = artworkUrl,
    trackNumber = positionIndex + 1,
    year = year,
    qualityLabel = qualityLabel,
    credits = "",
    isExplicit = isExplicit,
)

fun PlaylistEntity.toUiPlaylist(tracks: List<PlaylistTrackEntity>): UiPlaylist {
    val uiTracks = tracks.sortedBy { it.positionIndex }.map { it.toUiTrack() }
    val resolvedArtwork = ArtworkResResolver.resolvePlaylistArtwork(
        playlistId = id,
        persistedRes = artworkRes,
        firstTrackArtworkRes = uiTracks.firstOrNull()?.artworkRes,
    )
    return UiPlaylist(
        id = id,
        title = title,
        subtitle = subtitle.ifBlank { "${uiTracks.size} tracks" },
        artworkRes = resolvedArtwork,
        artworkUrl = uiTracks.firstOrNull()?.artworkUrl,
        tracks = uiTracks,
    )
}

fun PodcastShowEntity.toUiPodcastShow(episodes: List<PodcastEpisodeEntity> = emptyList()): UiPodcastShow =
    UiPodcastShow(
        id = showId,
        title = title,
        host = host,
        artworkRes = ArtworkResResolver.resolvePodcastShowArtwork(
            showId = showId,
            persistedRes = artworkRes,
        ),
        artworkUrl = artworkUrl,
        description = description,
        episodeCount = episodes.size,
        latestEpisodeTitle = episodes.firstOrNull()?.title.orEmpty(),
        preferredSpeed = preferredSpeed.coerceIn(0.5f, 2.0f),
        autoDownloadEnabled = autoDownloadEnabled,
        isSubscribed = isSubscribed,
    )

fun UiPodcastShow.toEntity(updatedAtMs: Long = System.currentTimeMillis()): PodcastShowEntity =
    PodcastShowEntity(
        showId = id,
        title = title,
        host = host,
        description = description,
        artworkRes = artworkRes,
        artworkUrl = artworkUrl,
        preferredSpeed = preferredSpeed.coerceIn(0.5f, 2.0f),
        autoDownloadEnabled = autoDownloadEnabled,
        isSubscribed = isSubscribed,
        updatedAtMs = updatedAtMs,
    )

fun PodcastEpisodeEntity.toUiPodcastEpisode(): UiPodcastEpisode {
    enclosureUrl?.trim()?.takeIf { it.startsWith("https://") }?.let { rawUrl ->
        runCatching { PlaybackUriValidator.validatePublicHttpsAudioUri(rawUrl) }
            .getOrNull()
            ?.let { validUrl ->
                val codec = when {
                    enclosureMimeType?.contains("mp4", ignoreCase = true) == true ||
                        validUrl.contains(".m4a", ignoreCase = true) -> "aac"
                    enclosureMimeType?.contains("opus", ignoreCase = true) == true ||
                        validUrl.contains(".opus", ignoreCase = true) -> "opus"
                    else -> "mp3"
                }
                AuthorizedPlaybackUriRegistry.register(
                    AuthorizedStreamDescriptor(
                        trackId = episodeId,
                        playbackUri = validUrl,
                        qualityLabel = "Podcast · RSS Audio",
                        codec = codec,
                        mimeType = enclosureMimeType ?: if (codec == "aac") "audio/mp4" else "audio/mpeg",
                        durationSeconds = durationSeconds.takeIf { it > 0 },
                        offlinePermitted = true,
                    ),
                )
            }
    }
    return UiPodcastEpisode(
        id = episodeId,
        showId = showId,
        showTitle = showTitle,
        title = title,
        description = description,
        publishedLabel = publishedLabel,
        durationSeconds = durationSeconds,
        artworkRes = ArtworkResResolver.resolvePodcastEpisodeArtwork(
            episodeId = episodeId,
            showId = showId,
            persistedRes = artworkRes,
        ),
        artworkUrl = artworkUrl,
        resumePositionMs = resumePositionMs,
        isPlayed = isPlayed,
        enclosureUrl = enclosureUrl,
        enclosureMimeType = enclosureMimeType,
        feedUrl = feedUrl,
    )
}

fun UiPodcastEpisode.toEntity(updatedAtMs: Long = System.currentTimeMillis()): PodcastEpisodeEntity =
    PodcastEpisodeEntity(
        episodeId = id,
        showId = showId,
        showTitle = showTitle,
        title = title,
        description = description,
        publishedLabel = publishedLabel,
        durationSeconds = durationSeconds,
        artworkRes = artworkRes,
        artworkUrl = artworkUrl,
        resumePositionMs = resumePositionMs,
        isPlayed = isPlayed,
        enclosureUrl = enclosureUrl,
        enclosureMimeType = enclosureMimeType,
        feedUrl = feedUrl,
        updatedAtMs = updatedAtMs,
    )

