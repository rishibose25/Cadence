package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.components.ArtworkView
import com.example.ui.components.SideTabItem
import com.example.ui.components.TrackRowItem
import com.example.ui.components.VerticalSideTabRail
import com.example.ui.model.AlbumDetailTab
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiTrack
import com.example.ui.theme.FabContainerSurface

@Composable
fun AlbumDetailScreen(
    album: UiAlbum,
    currentTrackId: String?,
    isSaved: Boolean,
    downloadedTrackIds: Set<String> = emptySet(),
    downloadProgressByTrackId: Map<String, Int> = emptyMap(),
    onBack: () -> Unit,
    onPlayTrack: (UiTrack) -> Unit,
    onShuffleAlbum: () -> Unit,
    onEnqueueAlbum: () -> Unit,
    onDownloadAlbum: () -> Unit = {},
    onToggleTrackDownload: (UiTrack) -> Unit = {},
    onToggleSave: () -> Unit,
    onShareAlbum: () -> Unit,
    onOpenTrackDetail: (String) -> Unit,
    onPlayNext: (UiTrack) -> Unit = {},
    onAddToQueue: (UiTrack) -> Unit = {},
    onStartRadio: (UiTrack) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var selectedTab by remember { mutableStateOf(AlbumDetailTab.SONGS) }

    val sideItems = listOf(
        SideTabItem(
            id = AlbumDetailTab.SONGS,
            label = stringResource(R.string.tab_songs),
            icon = Icons.Rounded.MusicNote,
            testTag = "album_tab_songs",
        ),
        SideTabItem(
            id = AlbumDetailTab.OTHER_VERSIONS,
            label = stringResource(R.string.tab_other_versions),
            icon = Icons.Rounded.Album,
            testTag = "album_tab_other_versions",
        ),
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar: Back arrow left, right-aligned album title
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("album_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.cd_back),
                    )
                }

                Text(
                    text = album.title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                )
            }

            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                VerticalSideTabRail(
                    items = sideItems,
                    selectedId = selectedTab,
                    onSelect = { selectedTab = it },
                )

                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(end = 16.dp),
                ) {
                    val isWide = maxWidth >= 560.dp
                    if (isWide) {
                        val allDownloaded = album.tracks.isNotEmpty() &&
                            album.tracks.all { it.id in downloadedTrackIds }
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(24.dp),
                        ) {
                            AlbumHeaderBlock(
                                album = album,
                                isSaved = isSaved,
                                allDownloaded = allDownloaded,
                                onEnqueueAlbum = onEnqueueAlbum,
                                onDownloadAlbum = onDownloadAlbum,
                                onToggleSave = onToggleSave,
                                onShareAlbum = onShareAlbum,
                                modifier = Modifier.weight(0.9f),
                            )

                            AlbumBodyList(
                                album = album,
                                selectedTab = selectedTab,
                                currentTrackId = currentTrackId,
                                downloadedTrackIds = downloadedTrackIds,
                                downloadProgressByTrackId = downloadProgressByTrackId,
                                onPlayTrack = onPlayTrack,
                                onToggleTrackDownload = onToggleTrackDownload,
                                onPlayNext = onPlayNext,
                                onAddToQueue = onAddToQueue,
                                onStartRadio = onStartRadio,
                                onOpenTrackDetail = onOpenTrackDetail,
                                modifier = Modifier.weight(1.1f),
                            )
                        }
                    } else {
                        val allDownloaded = album.tracks.isNotEmpty() &&
                            album.tracks.all { it.id in downloadedTrackIds }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 92.dp),
                        ) {
                            item {
                                AlbumHeaderBlock(
                                    album = album,
                                    isSaved = isSaved,
                                    allDownloaded = allDownloaded,
                                    onEnqueueAlbum = onEnqueueAlbum,
                                    onDownloadAlbum = onDownloadAlbum,
                                    onToggleSave = onToggleSave,
                                    onShareAlbum = onShareAlbum,
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                            }

                            if (selectedTab == AlbumDetailTab.SONGS) {
                                items(album.tracks, key = { it.id }) { track ->
                                    TrackRowItem(
                                        track = track,
                                        trackNumber = track.trackNumber,
                                        showArtwork = false,
                                        isCurrent = track.id == currentTrackId,
                                        isDownloaded = track.id in downloadedTrackIds,
                                        downloadProgressPercent = downloadProgressByTrackId[track.id],
                                        onClick = { onPlayTrack(track) },
                                        onDownloadClick = { onToggleTrackDownload(track) },
                                        onPlayNext = { onPlayNext(track) },
                                        onAddToQueue = { onAddToQueue(track) },
                                        onStartRadio = if (!track.isPodcastEpisode) ({ onStartRadio(track) }) else null,
                                        onMoreClick = { onOpenTrackDetail(track.id) },
                                    )
                                }
                            } else {
                                items(album.otherVersionTitles) { versionTitle ->
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = versionTitle,
                                            style = MaterialTheme.typography.titleMedium,
                                            modifier = Modifier.padding(16.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = onShuffleAlbum,
            shape = RoundedCornerShape(16.dp),
            containerColor = FabContainerSurface,
            contentColor = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 16.dp)
                .testTag("album_shuffle_fab"),
        ) {
            Icon(
                imageVector = Icons.Rounded.Shuffle,
                contentDescription = stringResource(R.string.cd_shuffle),
            )
        }
    }
}

@Composable
private fun AlbumHeaderBlock(
    album: UiAlbum,
    isSaved: Boolean,
    allDownloaded: Boolean,
    onEnqueueAlbum: () -> Unit,
    onDownloadAlbum: () -> Unit,
    onToggleSave: () -> Unit,
    onShareAlbum: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            FilledTonalButton(
                onClick = onEnqueueAlbum,
                shape = RoundedCornerShape(50),
                modifier = Modifier.testTag("album_enqueue_button"),
            ) {
                Text(text = stringResource(R.string.action_enqueue))
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onDownloadAlbum,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("album_download_button"),
                ) {
                    Icon(
                        imageVector = if (allDownloaded) {
                            Icons.Rounded.DownloadDone
                        } else {
                            Icons.Rounded.DownloadForOffline
                        },
                        contentDescription = stringResource(R.string.action_download_album),
                        tint = if (allDownloaded) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onBackground
                        },
                    )
                }
                IconButton(
                    onClick = onToggleSave,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("album_save_button"),
                ) {
                    Icon(
                        imageVector = if (isSaved) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                        contentDescription = stringResource(R.string.cd_save_album),
                        tint = if (isSaved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground,
                    )
                }
                IconButton(
                    onClick = onShareAlbum,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("album_share_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = stringResource(R.string.cd_share),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        ArtworkView(
            artworkRes = album.artworkRes,
            artworkUrl = album.artworkUrl,
            contentDescription = stringResource(R.string.cd_album_artwork, album.title),
            modifier = Modifier
                .fillMaxWidth(0.84f)
                .widthIn(max = 260.dp)
                .aspectRatio(1f),
            shape = RoundedCornerShape(12.dp),
        )
    }
}

@Composable
private fun AlbumBodyList(
    album: UiAlbum,
    selectedTab: AlbumDetailTab,
    currentTrackId: String?,
    downloadedTrackIds: Set<String>,
    downloadProgressByTrackId: Map<String, Int>,
    onPlayTrack: (UiTrack) -> Unit,
    onToggleTrackDownload: (UiTrack) -> Unit,
    onPlayNext: (UiTrack) -> Unit,
    onAddToQueue: (UiTrack) -> Unit,
    onStartRadio: (UiTrack) -> Unit,
    onOpenTrackDetail: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxHeight(),
        contentPadding = PaddingValues(bottom = 92.dp),
    ) {
        if (selectedTab == AlbumDetailTab.SONGS) {
            items(album.tracks, key = { it.id }) { track ->
                TrackRowItem(
                    track = track,
                    trackNumber = track.trackNumber,
                    showArtwork = false,
                    isCurrent = track.id == currentTrackId,
                    isDownloaded = track.id in downloadedTrackIds,
                    downloadProgressPercent = downloadProgressByTrackId[track.id],
                    onClick = { onPlayTrack(track) },
                    onDownloadClick = { onToggleTrackDownload(track) },
                    onPlayNext = { onPlayNext(track) },
                    onAddToQueue = { onAddToQueue(track) },
                    onStartRadio = if (!track.isPodcastEpisode) ({ onStartRadio(track) }) else null,
                    onMoreClick = { onOpenTrackDetail(track.id) },
                )
            }
        } else {
            items(album.otherVersionTitles) { versionTitle ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                ) {
                    Text(
                        text = versionTitle,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }
}
