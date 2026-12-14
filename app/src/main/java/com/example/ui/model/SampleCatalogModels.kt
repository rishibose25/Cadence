package com.example.ui.model

import androidx.annotation.DrawableRes
import com.example.data.contract.TrackDto

enum class LibraryTab {
    QUICK_PICKS,
    SONGS,
    PLAYLISTS,
    ARTISTS,
    ALBUMS,
    FEATURED,
    PODCASTS,
}

enum class SearchCategory {
    SONGS,
    ALBUMS,
    ARTISTS,
    PLAYLISTS,
    YTDLP,
}

enum class AlbumDetailTab {
    SONGS,
    OTHER_VERSIONS,
}

enum class ArtistDetailTab {
    TOP_SONGS,
    ALBUMS,
    RELATED,
}

enum class SettingsTab {
    APPEARANCE,
    PLAYER,
    CACHE,
    DATABASE,
    OTHER,
    ABOUT,
}

enum class RepeatMode {
    OFF,
    ALL,
    ONE,
}

enum class AnimatedClipMode {
    OFF,
    WIFI_ONLY,
    ALWAYS,
}

enum class FeaturedSectionKind {
    PLAYLISTS,
    ALBUMS,
    TRACKS,
}

data class UiFeaturedSection(
    val id: String,
    val title: String,
    val kind: FeaturedSectionKind,
    val playlists: List<UiPlaylist> = emptyList(),
    val albums: List<UiAlbum> = emptyList(),
    val tracks: List<UiTrack> = emptyList(),
)

data class ClipResolutionInfo(
    val trackId: String,
    val clipUrl: String,
    val maxHeight: Int,
    val loopStartMs: Long = 0L,
    val loopEndMs: Long = 8000L,
)

data class UiTrack(
    val id: String,
    val title: String,
    val artistId: String,
    val artistName: String,
    val albumId: String,
    val albumTitle: String,
    val durationSeconds: Int,
    @DrawableRes val artworkRes: Int,
    val artworkUrl: String? = null,
    val trackNumber: Int = 1,
    val year: Int = 2024,
    val qualityLabel: String = "Preview",
    val credits: String = "",
    val isExplicit: Boolean = false,
    val isPodcastEpisode: Boolean = false,
    val podcastShowId: String? = null,
) {
    val formattedDuration: String
        get() = formatSeconds(durationSeconds)

    val isMetadataOnly: Boolean
        get() = id.startsWith("ytm:") || id.startsWith("yt:")

    fun youtubeWatchUrl(): String? {
        val rawId = when {
            id.startsWith("ytm:") -> id.removePrefix("ytm:")
            id.startsWith("yt:") -> id.removePrefix("yt:")
            else -> return null
        }.trim()
        return if (rawId.isNotEmpty()) "https://www.youtube.com/watch?v=$rawId" else null
    }
}

data class UiAlbum(
    val id: String,
    val title: String,
    val artistId: String,
    val artistName: String,
    val year: Int,
    @DrawableRes val artworkRes: Int,
    val artworkUrl: String? = null,
    val description: String? = null,
    val tracks: List<UiTrack>,
    val otherVersionTitles: List<String> = emptyList(),
)

data class UiArtist(
    val id: String,
    val name: String,
    val monthlyListenersLabel: String,
    @DrawableRes val artworkRes: Int,
    val artworkUrl: String? = null,
    val description: String? = null,
    val topTracks: List<UiTrack>,
    val albums: List<UiAlbum>,
    val relatedArtistIds: List<String>,
)

data class UiPlaylist(
    val id: String,
    val title: String,
    val subtitle: String,
    @DrawableRes val artworkRes: Int,
    val artworkUrl: String? = null,
    val tracks: List<UiTrack>,
)

data class UiPodcastShow(
    val id: String,
    val title: String,
    val host: String,
    @DrawableRes val artworkRes: Int,
    val artworkUrl: String? = null,
    val description: String? = null,
    val episodeCount: Int = 0,
    val latestEpisodeTitle: String = "",
    val preferredSpeed: Float = 1.0f,
    val autoDownloadEnabled: Boolean = false,
    val isSubscribed: Boolean = false,
)

data class UiPodcastEpisode(
    val id: String,
    val showId: String,
    val showTitle: String,
    val title: String,
    val description: String? = null,
    val publishedLabel: String? = null,
    val durationSeconds: Int,
    @DrawableRes val artworkRes: Int,
    val artworkUrl: String? = null,
    val resumePositionMs: Long = 0L,
    val isPlayed: Boolean = false,
    val audioFeedUrl: String? = null,
) {
    val formattedDuration: String
        get() = formatSeconds(durationSeconds)

    val isMetadataOnly: Boolean
        get() = audioFeedUrl.isNullOrBlank() && (id.startsWith("ytm:") || id.startsWith("yt:"))

    val progressFraction: Float
        get() {
            val totalMs = durationSeconds * 1_000L
            return if (totalMs <= 0L) 0f else (resumePositionMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
        }

    fun toUiTrack(): UiTrack = UiTrack(
        id = id,
        title = title,
        artistId = showId,
        artistName = showTitle,
        albumId = showId,
        albumTitle = showTitle,
        durationSeconds = durationSeconds,
        artworkRes = artworkRes,
        artworkUrl = artworkUrl,
        qualityLabel = "Podcast",
        credits = description.orEmpty(),
        isPodcastEpisode = true,
        podcastShowId = showId,
    )
}

/** yt-dlp search result item mapped for UI display */
data class UiYtdlpSearchItem(
    val id: String,                      // "yt:<video_id>" or "yt:playlist:<playlist_id>"
    val title: String,
    val artistName: String,              // channel/author
    val durationSeconds: Int? = null,
    @DrawableRes val artworkRes: Int,
    val artworkUrl: String? = null,
    val kind: YtdlpItemKind = YtdlpItemKind.MUSIC,
    val resultType: YtdlpResultType = YtdlpResultType.SONG,
    val publishedLabel: String? = null,
) {
    val formattedDuration: String
        get() = durationSeconds?.let { formatSeconds(it) } ?: "Live"

    val isMetadataOnly: Boolean = true
}

enum class YtdlpItemKind {
    MUSIC,
    PODCAST,
}

enum class YtdlpResultType {
    SONG,
    PLAYLIST,
    PODCAST_EPISODE,
    VIDEO,
}

enum class LyricsSource(val label: String) {
    LOCAL_LRC("Local .lrc"),
    EMBEDDED_TAG("Embedded Tag"),
    LRCLIB("LRCLIB"),
    NONE("Unavailable"),
}

data class TimedLyricWord(
    val timestampMs: Long,
    val text: String,
)

data class LyricsLine(
    val timestampMs: Long? = null,
    val text: String,
    val words: List<TimedLyricWord> = emptyList(),
) {
    val hasWordTimestamps: Boolean
        get() = words.isNotEmpty()
}

data class LyricsDocument(
    val trackId: String,
    val title: String,
    val artistName: String,
    val source: LyricsSource,
    val isSynced: Boolean,
    val lines: List<LyricsLine>,
    val plainText: String,
)

enum class SleepTimerMode {
    OFF,
    COUNTDOWN,
    END_OF_TRACK,
}

data class SleepTimerState(
    val mode: SleepTimerMode = SleepTimerMode.OFF,
    val remainingSeconds: Int = 0,
    val totalMinutes: Int = 0,
) {
    val isActive: Boolean
        get() = mode != SleepTimerMode.OFF
}

data class PlayHistoryItem(
    val id: Long,
    val trackId: String,
    val title: String,
    val artistName: String,
    val playedAtMs: Long,
    val listenedSeconds: Int,
)

data class TrackStatItem(
    val trackId: String,
    val title: String,
    val artistName: String,
    val playCount: Int,
    val totalSeconds: Int,
)

data class ArtistStatItem(
    val artistName: String,
    val playCount: Int,
    val totalSeconds: Int,
)

data class ListeningStatsSnapshot(
    val totalPlays: Int = 0,
    val totalListenedSeconds: Int = 0,
    val topTracks: List<TrackStatItem> = emptyList(),
    val topArtists: List<ArtistStatItem> = emptyList(),
    val recentHistory: List<PlayHistoryItem> = emptyList(),
) {
    val totalListenedMinutes: Int
        get() = (totalListenedSeconds / 60).coerceAtLeast(0)
}

fun TrackDto.toUiTrack(
    @DrawableRes fallbackArtworkRes: Int,
    artistIdFallback: String = "artist_unknown",
    albumIdFallback: String = "album_unknown",
): UiTrack = UiTrack(
    id = id,
    title = title,
    artistId = artists.firstOrNull()?.id ?: artistIdFallback,
    artistName = artists.joinToString(", ") { it.name }.ifBlank { "Unknown Artist" },
    albumId = album?.id ?: albumIdFallback,
    albumTitle = album?.title ?: "Single",
    durationSeconds = durationSeconds ?: 0,
    artworkRes = fallbackArtworkRes,
    artworkUrl = artworkUrl,
    year = album?.year ?: 2024,
    qualityLabel = badgeLabel ?: "Catalog",
    isExplicit = isExplicit,
)

fun formatSeconds(totalSeconds: Int): String {
    val clamped = totalSeconds.coerceAtLeast(0)
    val hours = clamped / 3600
    val minutes = (clamped % 3600) / 60
    val seconds = clamped % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}
