package com.example.ui.navigation

import kotlinx.serialization.Serializable

@Serializable
data class MainLibraryRoute(
    val initialTab: String = "QUICK_PICKS",
)

@Serializable
data class AlbumDetailRoute(
    val albumId: String,
)

@Serializable
data class ArtistDetailRoute(
    val artistId: String,
)

@Serializable
data class TrackDetailRoute(
    val trackId: String,
)

@Serializable
data object SearchRoute

@Serializable
data class SettingsRoute(
    val initialTab: String = "APPEARANCE",
)

@Serializable
data class PlaylistDetailRoute(
    val playlistId: String,
)

@Serializable
data class PodcastShowDetailRoute(
    val showId: String,
)

@Serializable
data object DiagnosticsRoute

@Serializable
data object LicensesRoute


