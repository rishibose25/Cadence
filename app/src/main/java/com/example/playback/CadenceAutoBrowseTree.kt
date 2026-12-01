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

/**
 * Pure Android Auto / MediaLibraryService browse tree builder.
 * Supports root categories, Playlists, Albums, Artists, Songs, Liked, Featured, and voice/text search.
 */
object CadenceAutoBrowseTree {
    const val ROOT_ID = "cadence_root"
    const val NODE_QUICK_PICKS = "cadence_quick_picks"
    const val NODE_SONGS = "cadence_songs"
    const val NODE_LIKED = "cadence_liked"
    const val NODE_PLAYLISTS = "cadence_playlists"
    const val NODE_ALBUMS = "cadence_albums"
    const val NODE_ARTISTS = "cadence_artists"
    const val NODE_FEATURED = "cadence_featured"

    const val PREFIX_PLAYLIST = "playlist:"
    const val PREFIX_ALBUM = "album:"
    const val PREFIX_ARTIST = "artist:"

    fun buildRoot(context: Context): MediaItem =
        browsableFolder(ROOT_ID, context.getString(R.string.app_name))

    fun getChildren(
        context: Context,
        parentId: String,
        tracks: List<UiTrack> = FakeCatalogRepository.tracks,
        likedIds: Set<String> = emptySet(),
        playlists: List<UiPlaylist> = FakeCatalogRepository.playlists,
        albums: List<UiAlbum> = FakeCatalogRepository.albums,
        artists: List<UiArtist> = FakeCatalogRepository.artists,
        streamUriProvider: (String) -> Uri,
        includeCoverArt: Boolean = PlaybackPreferencesStore.state.value.lockScreenCoverEnabled,
    ): List<MediaItem> {
        return when {
            parentId == ROOT_ID -> listOf(
                browsableFolder(NODE_QUICK_PICKS, context.getString(R.string.tab_quick_picks)),
                browsableFolder(NODE_SONGS, context.getString(R.string.tab_songs)),
                browsableFolder(NODE_LIKED, context.getString(R.string.auto_node_liked)),
                browsableFolder(NODE_PLAYLISTS, context.getString(R.string.tab_playlists)),
                browsableFolder(NODE_ALBUMS, context.getString(R.string.tab_albums)),
                browsableFolder(NODE_ARTISTS, context.getString(R.string.tab_artists)),
                browsableFolder(NODE_FEATURED, context.getString(R.string.tab_featured)),
            )

            parentId == NODE_QUICK_PICKS -> tracks.take(10).map { track ->
                MediaItemMapper.toMediaItem(track, streamUriProvider(track.id), includeCoverArt)
            }

            parentId == NODE_SONGS -> tracks.map { track ->
                MediaItemMapper.toMediaItem(track, streamUriProvider(track.id), includeCoverArt)
            }

            parentId == NODE_LIKED -> {
                val liked = tracks.filter { it.id in likedIds }
                (liked.ifEmpty { tracks.take(3) }).map { track ->
                    MediaItemMapper.toMediaItem(track, streamUriProvider(track.id), includeCoverArt)
                }
            }

            parentId == NODE_FEATURED -> tracks.reversed().take(8).map { track ->
                MediaItemMapper.toMediaItem(track, streamUriProvider(track.id), includeCoverArt)
            }

            parentId == NODE_PLAYLISTS -> playlists.map { pl ->
                browsableFolder("$PREFIX_PLAYLIST${pl.id}", pl.title, pl.subtitle)
            }

            parentId == NODE_ALBUMS -> albums.map { alb ->
                browsableFolder("$PREFIX_ALBUM${alb.id}", alb.title, alb.artistName)
            }

            parentId == NODE_ARTISTS -> artists.map { art ->
                browsableFolder("$PREFIX_ARTIST${art.id}", art.name, art.monthlyListenersLabel)
            }

            parentId.startsWith(PREFIX_PLAYLIST) -> {
                val id = parentId.removePrefix(PREFIX_PLAYLIST)
                val pl = playlists.firstOrNull { it.id == id }
                pl?.tracks.orEmpty().map { track ->
                    MediaItemMapper.toMediaItem(track, streamUriProvider(track.id), includeCoverArt)
                }
            }

            parentId.startsWith(PREFIX_ALBUM) -> {
                val id = parentId.removePrefix(PREFIX_ALBUM)
                val alb = albums.firstOrNull { it.id == id }
                alb?.tracks.orEmpty().map { track ->
                    MediaItemMapper.toMediaItem(track, streamUriProvider(track.id), includeCoverArt)
                }
            }

            parentId.startsWith(PREFIX_ARTIST) -> {
                val id = parentId.removePrefix(PREFIX_ARTIST)
                val art = artists.firstOrNull { it.id == id }
                art?.topTracks.orEmpty().map { track ->
                    MediaItemMapper.toMediaItem(track, streamUriProvider(track.id), includeCoverArt)
                }
            }

            else -> emptyList()
        }
    }

    fun getItem(
        context: Context,
        mediaId: String,
        tracks: List<UiTrack> = FakeCatalogRepository.tracks,
        playlists: List<UiPlaylist> = FakeCatalogRepository.playlists,
        albums: List<UiAlbum> = FakeCatalogRepository.albums,
        artists: List<UiArtist> = FakeCatalogRepository.artists,
        streamUriProvider: (String) -> Uri,
        includeCoverArt: Boolean = PlaybackPreferencesStore.state.value.lockScreenCoverEnabled,
    ): MediaItem? {
        return when {
            mediaId == ROOT_ID -> buildRoot(context)
            mediaId == NODE_QUICK_PICKS -> browsableFolder(NODE_QUICK_PICKS, context.getString(R.string.tab_quick_picks))
            mediaId == NODE_SONGS -> browsableFolder(NODE_SONGS, context.getString(R.string.tab_songs))
            mediaId == NODE_LIKED -> browsableFolder(NODE_LIKED, context.getString(R.string.auto_node_liked))
            mediaId == NODE_PLAYLISTS -> browsableFolder(NODE_PLAYLISTS, context.getString(R.string.tab_playlists))
            mediaId == NODE_ALBUMS -> browsableFolder(NODE_ALBUMS, context.getString(R.string.tab_albums))
            mediaId == NODE_ARTISTS -> browsableFolder(NODE_ARTISTS, context.getString(R.string.tab_artists))
            mediaId == NODE_FEATURED -> browsableFolder(NODE_FEATURED, context.getString(R.string.tab_featured))
            mediaId.startsWith(PREFIX_PLAYLIST) -> {
                val id = mediaId.removePrefix(PREFIX_PLAYLIST)
                playlists.firstOrNull { it.id == id }?.let { browsableFolder(mediaId, it.title, it.subtitle) }
            }
            mediaId.startsWith(PREFIX_ALBUM) -> {
                val id = mediaId.removePrefix(PREFIX_ALBUM)
                albums.firstOrNull { it.id == id }?.let { browsableFolder(mediaId, it.title, it.artistName) }
            }
            mediaId.startsWith(PREFIX_ARTIST) -> {
                val id = mediaId.removePrefix(PREFIX_ARTIST)
                artists.firstOrNull { it.id == id }?.let { browsableFolder(mediaId, it.name, it.monthlyListenersLabel) }
            }
            else -> tracks.firstOrNull { it.id == mediaId }?.let { track ->
                MediaItemMapper.toMediaItem(track, streamUriProvider(track.id), includeCoverArt)
            }
        }
    }

    fun searchTracks(
        query: String,
        tracks: List<UiTrack> = FakeCatalogRepository.tracks,
        streamUriProvider: (String) -> Uri,
        includeCoverArt: Boolean = PlaybackPreferencesStore.state.value.lockScreenCoverEnabled,
    ): List<MediaItem> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return tracks.filter { track ->
            track.title.lowercase().contains(q) ||
                track.artistName.lowercase().contains(q) ||
                track.albumTitle.lowercase().contains(q)
        }.map { track ->
            MediaItemMapper.toMediaItem(track, streamUriProvider(track.id), includeCoverArt)
        }
    }

    private fun browsableFolder(mediaId: String, title: String, subtitle: String? = null): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .apply {
                if (!subtitle.isNullOrBlank()) {
                    setSubtitle(subtitle)
                }
            }
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .build()
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(meta)
            .build()
    }
}
