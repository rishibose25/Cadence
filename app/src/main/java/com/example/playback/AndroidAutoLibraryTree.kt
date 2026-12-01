package com.example.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.example.R
import com.example.data.fake.FakeCatalogRepository
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiArtist
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiTrack

data class AndroidAutoCatalogData(
    val tracks: List<UiTrack> = FakeCatalogRepository.tracks,
    val albums: List<UiAlbum> = FakeCatalogRepository.albums,
    val artists: List<UiArtist> = FakeCatalogRepository.artists,
    val playlists: List<UiPlaylist> = FakeCatalogRepository.playlists,
)

/**
 * Pure, testable Android Auto MediaLibraryService browse-tree and search builder.
 * Exposes Quick picks, Songs, Playlists, Albums, Artists, and Featured music categories
 * while strictly isolating podcast episodes out of music playback browse roots.
 */
object AndroidAutoLibraryTree {
    const val ROOT_ID = "cadence_root"
    const val NODE_QUICK_PICKS = "cadence_quick_picks"
    const val NODE_SONGS = "cadence_songs"
    const val NODE_PLAYLISTS = "cadence_playlists"
    const val NODE_ALBUMS = "cadence_albums"
    const val NODE_ARTISTS = "cadence_artists"
    const val NODE_FEATURED = "cadence_featured"

    const val PREFIX_PLAYLIST = "auto_playlist:"
    const val PREFIX_ALBUM = "auto_album:"
    const val PREFIX_ARTIST = "auto_artist:"

    fun buildRootItem(context: Context): MediaItem = MediaItem.Builder()
        .setMediaId(ROOT_ID)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(context.getString(R.string.app_name))
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                .build(),
        )
        .build()

    fun getChildren(
        context: Context,
        parentId: String,
        page: Int,
        pageSize: Int,
        catalog: AndroidAutoCatalogData,
        virtualUriBuilder: (String) -> Uri,
        includeLockScreenCover: Boolean = true,
    ): List<MediaItem> {
        val safeMusicTracks = catalog.tracks.filterNot { it.isPodcastEpisode || it.id.startsWith("sample_pod:") }

        val fullList: List<MediaItem> = when {
            parentId == ROOT_ID -> listOf(
                browsableFolder(NODE_QUICK_PICKS, context.getString(R.string.tab_quick_picks), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                browsableFolder(NODE_SONGS, context.getString(R.string.tab_songs), MediaMetadata.MEDIA_TYPE_MUSIC),
                browsableFolder(NODE_PLAYLISTS, context.getString(R.string.tab_playlists), MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                browsableFolder(NODE_ALBUMS, context.getString(R.string.tab_albums), MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS),
                browsableFolder(NODE_ARTISTS, context.getString(R.string.tab_artists), MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS),
                browsableFolder(NODE_FEATURED, context.getString(R.string.tab_featured), MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
            )

            parentId == NODE_QUICK_PICKS -> safeMusicTracks.take(16).map { track ->
                MediaItemMapper.toMediaItem(track, virtualUriBuilder(track.id), includeLockScreenCover)
            }

            parentId == NODE_SONGS -> safeMusicTracks.map { track ->
                MediaItemMapper.toMediaItem(track, virtualUriBuilder(track.id), includeLockScreenCover)
            }

            parentId == NODE_PLAYLISTS -> catalog.playlists.map { pl ->
                MediaItem.Builder()
                    .setMediaId(PREFIX_PLAYLIST + pl.id)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(pl.title)
                            .setSubtitle(pl.subtitle)
                            .setTotalTrackCount(pl.tracks.size)
                            .setArtworkUri(pl.artworkUrl?.takeIf { includeLockScreenCover }?.let(Uri::parse))
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)
                            .build(),
                    )
                    .build()
            }

            parentId == NODE_ALBUMS -> catalog.albums.map { album ->
                MediaItem.Builder()
                    .setMediaId(PREFIX_ALBUM + album.id)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(album.title)
                            .setArtist(album.artistName)
                            .setReleaseYear(album.year)
                            .setTotalTrackCount(album.tracks.size)
                            .setArtworkUri(album.artworkUrl?.takeIf { includeLockScreenCover }?.let(Uri::parse))
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_ALBUM)
                            .build(),
                    )
                    .build()
            }

            parentId == NODE_ARTISTS -> catalog.artists.map { artist ->
                MediaItem.Builder()
                    .setMediaId(PREFIX_ARTIST + artist.id)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(artist.name)
                            .setSubtitle(artist.monthlyListenersLabel)
                            .setArtworkUri(artist.artworkUrl?.takeIf { includeLockScreenCover }?.let(Uri::parse))
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_ARTIST)
                            .build(),
                    )
                    .build()
            }

            parentId == NODE_FEATURED -> {
                val featuredTracks = catalog.playlists.flatMap { it.tracks }
                    .filterNot { it.isPodcastEpisode || it.id.startsWith("sample_pod:") }
                    .distinctBy { it.id }
                    .ifEmpty { safeMusicTracks }
                featuredTracks.take(20).map { track ->
                    MediaItemMapper.toMediaItem(track, virtualUriBuilder(track.id), includeLockScreenCover)
                }
            }

            parentId.startsWith(PREFIX_PLAYLIST) -> {
                val playlistId = parentId.removePrefix(PREFIX_PLAYLIST)
                val playlist = catalog.playlists.firstOrNull { it.id == playlistId }
                playlist?.tracks
                    ?.filterNot { it.isPodcastEpisode }
                    ?.map { track ->
                        MediaItemMapper.toMediaItem(track, virtualUriBuilder(track.id), includeLockScreenCover)
                    }.orEmpty()
            }

            parentId.startsWith(PREFIX_ALBUM) -> {
                val albumId = parentId.removePrefix(PREFIX_ALBUM)
                val album = catalog.albums.firstOrNull { it.id == albumId }
                album?.tracks
                    ?.filterNot { it.isPodcastEpisode }
                    ?.map { track ->
                        MediaItemMapper.toMediaItem(track, virtualUriBuilder(track.id), includeLockScreenCover)
                    }.orEmpty()
            }

            parentId.startsWith(PREFIX_ARTIST) -> {
                val artistId = parentId.removePrefix(PREFIX_ARTIST)
                val artist = catalog.artists.firstOrNull { it.id == artistId }
                artist?.topTracks
                    ?.filterNot { it.isPodcastEpisode }
                    ?.map { track ->
                        MediaItemMapper.toMediaItem(track, virtualUriBuilder(track.id), includeLockScreenCover)
                    }.orEmpty()
            }

            else -> emptyList()
        }

        return paginate(fullList, page, pageSize)
    }

    fun getItem(
        context: Context,
        mediaId: String,
        catalog: AndroidAutoCatalogData,
        virtualUriBuilder: (String) -> Uri,
        includeLockScreenCover: Boolean = true,
    ): MediaItem? {
        if (mediaId == ROOT_ID) return buildRootItem(context)
        val folderTitle = when (mediaId) {
            NODE_QUICK_PICKS -> context.getString(R.string.tab_quick_picks)
            NODE_SONGS -> context.getString(R.string.tab_songs)
            NODE_PLAYLISTS -> context.getString(R.string.tab_playlists)
            NODE_ALBUMS -> context.getString(R.string.tab_albums)
            NODE_ARTISTS -> context.getString(R.string.tab_artists)
            NODE_FEATURED -> context.getString(R.string.tab_featured)
            else -> null
        }
        if (folderTitle != null) {
            return browsableFolder(mediaId, folderTitle, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
        }
        val track = catalog.tracks.firstOrNull { it.id == mediaId && !it.isPodcastEpisode }
            ?: catalog.playlists.asSequence().flatMap { it.tracks.asSequence() }
                .firstOrNull { it.id == mediaId && !it.isPodcastEpisode }
            ?: catalog.albums.asSequence().flatMap { it.tracks.asSequence() }
                .firstOrNull { it.id == mediaId && !it.isPodcastEpisode }
        return track?.let {
            MediaItemMapper.toMediaItem(it, virtualUriBuilder(it.id), includeLockScreenCover)
        }
    }

    fun search(
        query: String,
        page: Int,
        pageSize: Int,
        catalog: AndroidAutoCatalogData,
        virtualUriBuilder: (String) -> Uri,
        includeLockScreenCover: Boolean = true,
    ): List<MediaItem> {
        val q = query.trim().lowercase()
        val tracks = catalog.tracks.filterNot { it.isPodcastEpisode || it.id.startsWith("sample_pod:") }
        val matches = if (q.isEmpty()) {
            tracks
        } else {
            tracks.filter { track ->
                track.title.lowercase().contains(q) ||
                    track.artistName.lowercase().contains(q) ||
                    track.albumTitle.lowercase().contains(q)
            }
        }
        val items = matches.map { track ->
            MediaItemMapper.toMediaItem(track, virtualUriBuilder(track.id), includeLockScreenCover)
        }
        return paginate(items, page, pageSize)
    }

    fun resolvePlayableMediaItems(
        requestedItems: List<MediaItem>,
        catalog: AndroidAutoCatalogData,
        virtualUriBuilder: (String) -> Uri,
        includeLockScreenCover: Boolean = true,
    ): List<MediaItem> {
        val result = mutableListOf<MediaItem>()
        for (item in requestedItems) {
            when {
                item.mediaId.startsWith(PREFIX_PLAYLIST) -> {
                    val plId = item.mediaId.removePrefix(PREFIX_PLAYLIST)
                    catalog.playlists.firstOrNull { it.id == plId }?.tracks
                        ?.filterNot { it.isPodcastEpisode }
                        ?.forEach { track ->
                            result.add(MediaItemMapper.toMediaItem(track, virtualUriBuilder(track.id), includeLockScreenCover))
                        }
                }
                item.mediaId.startsWith(PREFIX_ALBUM) -> {
                    val albId = item.mediaId.removePrefix(PREFIX_ALBUM)
                    catalog.albums.firstOrNull { it.id == albId }?.tracks
                        ?.filterNot { it.isPodcastEpisode }
                        ?.forEach { track ->
                            result.add(MediaItemMapper.toMediaItem(track, virtualUriBuilder(track.id), includeLockScreenCover))
                        }
                }
                item.mediaId.startsWith(PREFIX_ARTIST) -> {
                    val artId = item.mediaId.removePrefix(PREFIX_ARTIST)
                    catalog.artists.firstOrNull { it.id == artId }?.topTracks
                        ?.filterNot { it.isPodcastEpisode }
                        ?.forEach { track ->
                            result.add(MediaItemMapper.toMediaItem(track, virtualUriBuilder(track.id), includeLockScreenCover))
                        }
                }
                else -> {
                    val base = if (item.localConfiguration != null) {
                        item
                    } else {
                        val known = catalog.tracks.firstOrNull { it.id == item.mediaId }
                        if (known != null) {
                            MediaItemMapper.toMediaItem(known, virtualUriBuilder(known.id), includeLockScreenCover)
                        } else {
                            item.buildUpon().setUri(virtualUriBuilder(item.mediaId)).build()
                        }
                    }
                    result.add(MediaItemMapper.withLockScreenCoverApplied(base, includeLockScreenCover))
                }
            }
        }
        return result
    }

    private fun browsableFolder(mediaId: String, title: String, mediaType: Int): MediaItem =
        MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(mediaType)
                    .build(),
            )
            .build()

    private fun paginate(items: List<MediaItem>, page: Int, pageSize: Int): List<MediaItem> {
        if (items.isEmpty()) return emptyList()
        if (page < 0 || pageSize <= 0 || pageSize == Int.MAX_VALUE) return items
        val from = (page * pageSize).coerceAtLeast(0)
        if (from >= items.size) return emptyList()
        val to = (from + pageSize).coerceAtMost(items.size)
        return items.subList(from, to)
    }
}
