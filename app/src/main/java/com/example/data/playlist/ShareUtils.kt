package com.example.data.playlist

import android.content.Context
import android.content.Intent
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiArtist
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiPodcastShow
import com.example.ui.model.UiTrack

object ShareUtils {
    fun canonicalTrackUri(track: UiTrack): String = when {
        track.id.startsWith("ytm:") -> "https://music.youtube.com/watch?v=${track.id.removePrefix("ytm:")}"
        track.id.startsWith("yt:") -> "https://music.youtube.com/watch?v=${track.id.removePrefix("yt:")}"
        else -> "cadence://track/${track.id}"
    }

    fun canonicalAlbumUri(album: UiAlbum): String = when {
        album.id.startsWith("ytm:") -> "https://music.youtube.com/browse/${album.id.removePrefix("ytm:")}"
        else -> "cadence://album/${album.id}"
    }

    fun canonicalArtistUri(artist: UiArtist): String = when {
        artist.id.startsWith("ytm:") -> "https://music.youtube.com/channel/${artist.id.removePrefix("ytm:")}"
        else -> "cadence://artist/${artist.id}"
    }

    fun canonicalPlaylistUri(playlist: UiPlaylist): String = when {
        playlist.id.startsWith("ytm:") -> "https://music.youtube.com/playlist?list=${playlist.id.removePrefix("ytm:")}"
        else -> "cadence://playlist/${playlist.id}"
    }

    fun canonicalPodcastShowUri(show: UiPodcastShow): String = when {
        show.id.startsWith("ytm:") -> "https://music.youtube.com/playlist?list=${show.id.removePrefix("ytm:")}"
        else -> "cadence://podcast/${show.id}"
    }

    fun shareText(context: Context, subject: String, body: String) {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
        }
        val chooser = Intent.createChooser(sendIntent, subject)
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }

    fun shareTrack(context: Context, track: UiTrack) {
        val url = canonicalTrackUri(track)
        shareText(
            context = context,
            subject = "${track.title} — ${track.artistName}",
            body = "${track.title} by ${track.artistName}\n$url",
        )
    }

    fun shareAlbum(context: Context, album: UiAlbum) {
        val url = canonicalAlbumUri(album)
        shareText(
            context = context,
            subject = "${album.title} — ${album.artistName}",
            body = "${album.title} (${album.year}) by ${album.artistName}\n$url",
        )
    }

    fun shareArtist(context: Context, artist: UiArtist) {
        val url = canonicalArtistUri(artist)
        shareText(
            context = context,
            subject = artist.name,
            body = "${artist.name} (${artist.monthlyListenersLabel})\n$url",
        )
    }

    fun sharePlaylist(context: Context, playlist: UiPlaylist) {
        val trackSummary = playlist.tracks.take(5).joinToString("\n") { "• ${it.title} — ${it.artistName}" }
        val url = canonicalPlaylistUri(playlist)
        val body = buildString {
            append(playlist.title).append(" (").append(playlist.tracks.size).append(" tracks)")
            if (trackSummary.isNotBlank()) {
                append("\n\n").append(trackSummary)
                if (playlist.tracks.size > 5) {
                    append("\n…and ${playlist.tracks.size - 5} more")
                }
            }
            append("\n\n").append(url)
        }
        shareText(
            context = context,
            subject = playlist.title,
            body = body,
        )
    }

    fun sharePodcastShow(context: Context, show: UiPodcastShow) {
        val url = canonicalPodcastShowUri(show)
        shareText(
            context = context,
            subject = "${show.title} — ${show.host}",
            body = "${show.title} hosted by ${show.host}\n$url",
        )
    }
}
