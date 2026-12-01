package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.example.ui.components.CreateOrRenamePlaylistDialog
import com.example.ui.components.TrackRowItem
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiTrack
import com.example.ui.theme.FabContainerSurface

@Composable
fun PlaylistDetailScreen(
    playlist: UiPlaylist,
    currentTrackId: String?,
    downloadedTrackIds: Set<String>,
    downloadProgressByTrackId: Map<String, Int>,
    onBack: () -> Unit,
    onPlayTrack: (UiTrack) -> Unit,
    onShufflePlaylist: () -> Unit,
    onEnqueuePlaylist: () -> Unit,
    onDownloadPlaylist: () -> Unit,
    onToggleTrackDownload: (UiTrack) -> Unit,
    onRenamePlaylist: (String) -> Unit,
    onDeletePlaylist: () -> Unit,
    onExportM3u: () -> Unit,
    onExportJson: () -> Unit,
    onSharePlaylist: () -> Unit,
    onMoveTrack: (fromIndex: Int, toIndex: Int) -> Unit,
    onRemoveTrack: (index: Int) -> Unit,
    onOpenTrackDetail: (String) -> Unit,
    onPlayNext: (UiTrack) -> Unit = {},
    onAddToQueue: (UiTrack) -> Unit = {},
    onStartRadio: (UiTrack) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var showRenameDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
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
                        .testTag("playlist_detail_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.cd_back),
                    )
                }

                Text(
                    text = playlist.title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp),
                )

                Box {
                    IconButton(
                        onClick = { showMoreMenu = true },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("playlist_detail_more_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = stringResource(R.string.cd_more_options),
                        )
                    }
                    DropdownMenu(
                        expanded = showMoreMenu,
                        onDismissRequest = { showMoreMenu = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_rename_playlist)) },
                            leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                            onClick = {
                                showMoreMenu = false
                                showRenameDialog = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_export_m3u)) },
                            leadingIcon = { Icon(Icons.Rounded.FileUpload, contentDescription = null) },
                            onClick = {
                                showMoreMenu = false
                                onExportM3u()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_export_json)) },
                            leadingIcon = { Icon(Icons.Rounded.FileUpload, contentDescription = null) },
                            onClick = {
                                showMoreMenu = false
                                onExportJson()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_delete_playlist)) },
                            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null) },
                            onClick = {
                                showMoreMenu = false
                                showDeleteConfirm = true
                            },
                        )
                    }
                }
            }

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                val isWide = maxWidth >= 600.dp
                val allDownloaded = playlist.tracks.isNotEmpty() &&
                    playlist.tracks.all { it.id in downloadedTrackIds || it.id.startsWith("local:") }

                if (isWide) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        PlaylistHeaderPanel(
                            playlist = playlist,
                            allDownloaded = allDownloaded,
                            onPlayAll = { playlist.tracks.firstOrNull()?.let(onPlayTrack) },
                            onEnqueuePlaylist = onEnqueuePlaylist,
                            onDownloadPlaylist = onDownloadPlaylist,
                            onSharePlaylist = onSharePlaylist,
                            modifier = Modifier.weight(0.85f),
                        )
                        PlaylistTracksColumn(
                            playlist = playlist,
                            currentTrackId = currentTrackId,
                            downloadedTrackIds = downloadedTrackIds,
                            downloadProgressByTrackId = downloadProgressByTrackId,
                            onPlayTrack = onPlayTrack,
                            onToggleTrackDownload = onToggleTrackDownload,
                            onMoveTrack = onMoveTrack,
                            onRemoveTrack = onRemoveTrack,
                            onOpenTrackDetail = onOpenTrackDetail,
                            onPlayNext = onPlayNext,
                            onAddToQueue = onAddToQueue,
                            onStartRadio = onStartRadio,
                            modifier = Modifier.weight(1.15f),
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 96.dp),
                    ) {
                        item {
                            PlaylistHeaderPanel(
                                playlist = playlist,
                                allDownloaded = allDownloaded,
                                onPlayAll = { playlist.tracks.firstOrNull()?.let(onPlayTrack) },
                                onEnqueuePlaylist = onEnqueuePlaylist,
                                onDownloadPlaylist = onDownloadPlaylist,
                                onSharePlaylist = onSharePlaylist,
                            )
                            Spacer(modifier = Modifier.height(14.dp))
                        }

                        if (playlist.tracks.isEmpty()) {
                            item {
                                Text(
                                    text = stringResource(R.string.playlist_empty_message),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 24.dp),
                                )
                            }
                        } else {
                            itemsIndexed(
                                playlist.tracks,
                                key = { idx, t -> "${t.id}_$idx" },
                            ) { index, track ->
                                PlaylistEditableTrackRow(
                                    track = track,
                                    index = index,
                                    totalCount = playlist.tracks.size,
                                    isCurrent = track.id == currentTrackId,
                                    isDownloaded = track.id in downloadedTrackIds,
                                    downloadProgressPercent = downloadProgressByTrackId[track.id],
                                    onClick = { onPlayTrack(track) },
                                    onDownloadClick = { onToggleTrackDownload(track) },
                                    onMoveUp = { onMoveTrack(index, index - 1) },
                                    onMoveDown = { onMoveTrack(index, index + 1) },
                                    onRemove = { onRemoveTrack(index) },
                                    onOpenTrackDetail = { onOpenTrackDetail(track.id) },
                                    onPlayNext = { onPlayNext(track) },
                                    onAddToQueue = { onAddToQueue(track) },
                                    onStartRadio = if (!track.isPodcastEpisode) ({ onStartRadio(track) }) else null,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (playlist.tracks.isNotEmpty()) {
            FloatingActionButton(
                onClick = onShufflePlaylist,
                shape = RoundedCornerShape(16.dp),
                containerColor = FabContainerSurface,
                contentColor = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 16.dp)
                    .testTag("playlist_shuffle_fab"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Shuffle,
                    contentDescription = stringResource(R.string.cd_shuffle),
                )
            }
        }
    }

    if (showRenameDialog) {
        CreateOrRenamePlaylistDialog(
            title = stringResource(R.string.dialog_rename_playlist_title),
            initialName = playlist.title,
            confirmLabel = stringResource(R.string.action_save),
            onDismiss = { showRenameDialog = false },
            onConfirm = { newName ->
                showRenameDialog = false
                onRenamePlaylist(newName)
            },
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.action_delete_playlist)) },
            text = { Text(stringResource(R.string.dialog_delete_playlist_confirm, playlist.title)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        onDeletePlaylist()
                    },
                    modifier = Modifier.testTag("confirm_delete_playlist_button"),
                ) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaylistHeaderPanel(
    playlist: UiPlaylist,
    allDownloaded: Boolean,
    onPlayAll: () -> Unit,
    onEnqueuePlaylist: () -> Unit,
    onDownloadPlaylist: () -> Unit,
    onSharePlaylist: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ArtworkView(
            artworkRes = playlist.artworkRes,
            artworkUrl = playlist.tracks.firstOrNull()?.artworkUrl,
            contentDescription = playlist.title,
            modifier = Modifier
                .fillMaxWidth(0.68f)
                .widthIn(max = 220.dp)
                .aspectRatio(1f),
            shape = RoundedCornerShape(14.dp),
        )
        Text(
            text = "${playlist.subtitle} · ${stringResource(R.string.track_count_label, playlist.tracks.size)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onPlayAll,
                enabled = playlist.tracks.isNotEmpty(),
                modifier = Modifier.testTag("playlist_play_all_button"),
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.size(4.dp))
                Text(stringResource(R.string.action_play_all))
            }
            FilledTonalButton(
                onClick = onEnqueuePlaylist,
                enabled = playlist.tracks.isNotEmpty(),
                modifier = Modifier.testTag("playlist_enqueue_button"),
            ) {
                Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.size(4.dp))
                Text(stringResource(R.string.action_enqueue))
            }
            OutlinedButton(
                onClick = onDownloadPlaylist,
                enabled = playlist.tracks.isNotEmpty(),
                modifier = Modifier.testTag("playlist_download_button"),
            ) {
                Icon(
                    imageVector = if (allDownloaded) Icons.Rounded.DownloadDone else Icons.Rounded.DownloadForOffline,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
            OutlinedButton(
                onClick = onSharePlaylist,
                modifier = Modifier.testTag("playlist_share_button"),
            ) {
                Icon(Icons.Rounded.Share, contentDescription = stringResource(R.string.cd_share), modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun PlaylistTracksColumn(
    playlist: UiPlaylist,
    currentTrackId: String?,
    downloadedTrackIds: Set<String>,
    downloadProgressByTrackId: Map<String, Int>,
    onPlayTrack: (UiTrack) -> Unit,
    onToggleTrackDownload: (UiTrack) -> Unit,
    onMoveTrack: (Int, Int) -> Unit,
    onRemoveTrack: (Int) -> Unit,
    onOpenTrackDetail: (String) -> Unit,
    onPlayNext: (UiTrack) -> Unit = {},
    onAddToQueue: (UiTrack) -> Unit = {},
    onStartRadio: (UiTrack) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxHeight(),
        contentPadding = PaddingValues(bottom = 96.dp),
    ) {
        if (playlist.tracks.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.playlist_empty_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
        } else {
            itemsIndexed(playlist.tracks, key = { idx, t -> "${t.id}_$idx" }) { index, track ->
                PlaylistEditableTrackRow(
                    track = track,
                    index = index,
                    totalCount = playlist.tracks.size,
                    isCurrent = track.id == currentTrackId,
                    isDownloaded = track.id in downloadedTrackIds,
                    downloadProgressPercent = downloadProgressByTrackId[track.id],
                    onClick = { onPlayTrack(track) },
                    onDownloadClick = { onToggleTrackDownload(track) },
                    onMoveUp = { onMoveTrack(index, index - 1) },
                    onMoveDown = { onMoveTrack(index, index + 1) },
                    onRemove = { onRemoveTrack(index) },
                    onOpenTrackDetail = { onOpenTrackDetail(track.id) },
                    onPlayNext = { onPlayNext(track) },
                    onAddToQueue = { onAddToQueue(track) },
                    onStartRadio = if (!track.isPodcastEpisode) ({ onStartRadio(track) }) else null,
                )
            }
        }
    }
}

@Composable
private fun PlaylistEditableTrackRow(
    track: UiTrack,
    index: Int,
    totalCount: Int,
    isCurrent: Boolean,
    isDownloaded: Boolean,
    downloadProgressPercent: Int?,
    onClick: () -> Unit,
    onDownloadClick: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
    onOpenTrackDetail: () -> Unit,
    onPlayNext: (() -> Unit)? = null,
    onAddToQueue: (() -> Unit)? = null,
    onStartRadio: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.weight(1f)) {
            TrackRowItem(
                track = track,
                trackNumber = index + 1,
                isCurrent = isCurrent,
                isDownloaded = isDownloaded,
                downloadProgressPercent = downloadProgressPercent,
                onClick = onClick,
                onDownloadClick = onDownloadClick,
                onMoreClick = onOpenTrackDetail,
                onPlayNext = onPlayNext,
                onAddToQueue = onAddToQueue,
                onStartRadio = onStartRadio,
            )
        }
        IconButton(
            onClick = onMoveUp,
            enabled = index > 0,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.ArrowUpward,
                contentDescription = stringResource(R.string.cd_move_track_up),
                modifier = Modifier.size(18.dp),
            )
        }
        IconButton(
            onClick = onMoveDown,
            enabled = index < totalCount - 1,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.ArrowDownward,
                contentDescription = stringResource(R.string.cd_move_track_down),
                modifier = Modifier.size(18.dp),
            )
        }
        IconButton(
            onClick = onRemove,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.DeleteOutline,
                contentDescription = stringResource(R.string.cd_remove_from_playlist),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
