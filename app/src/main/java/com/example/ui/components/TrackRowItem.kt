package com.example.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.QueuePlayNext
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.model.UiTrack

@Composable
fun TrackRowItem(
    track: UiTrack,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trackNumber: Int? = null,
    showArtwork: Boolean = true,
    showDuration: Boolean = true,
    isCurrent: Boolean = false,
    isDownloaded: Boolean = false,
    downloadProgressPercent: Int? = null,
    isLocalTrack: Boolean = track.id.startsWith("local:"),
    onDownloadClick: (() -> Unit)? = null,
    onPlayNext: (() -> Unit)? = null,
    onAddToQueue: (() -> Unit)? = null,
    onStartRadio: (() -> Unit)? = null,
    onMoreClick: (() -> Unit)? = null,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val effectivePlayNext = if (track.isMetadataOnly) null else onPlayNext
    val effectiveAddToQueue = if (track.isMetadataOnly) null else onAddToQueue
    val effectiveStartRadio = if (track.isMetadataOnly) null else onStartRadio
    val hasOverflowActions = effectivePlayNext != null || effectiveAddToQueue != null || effectiveStartRadio != null

    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 60.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (trackNumber != null) {
            Text(
                text = trackNumber.toString(),
                style = MaterialTheme.typography.bodyMedium,
                color = if (isCurrent) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                textAlign = TextAlign.Center,
                modifier = Modifier.width(24.dp),
            )
        }

        if (showArtwork) {
            ArtworkView(
                artworkRes = track.artworkRes,
                artworkUrl = track.artworkUrl,
                contentDescription = stringResource(R.string.cd_album_artwork, track.title),
                modifier = Modifier.size(50.dp),
                shape = RoundedCornerShape(8.dp),
            )
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                    ),
                    color = if (isCurrent) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onBackground
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (track.isMetadataOnly) {
                    StatusBadgePill(label = stringResource(R.string.metadata_only_badge))
                } else if (isDownloaded) {
                    StatusBadgePill(label = stringResource(R.string.badge_offline))
                } else if (isLocalTrack) {
                    StatusBadgePill(label = stringResource(R.string.badge_local))
                }
                if (!track.isMetadataOnly && track.qualityLabel.equals("Video", ignoreCase = true)) {
                    StatusBadgePill(label = track.qualityLabel)
                }
            }
            Text(
                text = track.artistName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (downloadProgressPercent != null) {
            CircularProgressIndicator(
                progress = { (downloadProgressPercent.coerceIn(0, 100)) / 100f },
                modifier = Modifier.size(22.dp),
                strokeWidth = 2.5.dp,
            )
        } else if (onDownloadClick != null && !isLocalTrack && !track.isMetadataOnly) {
            IconButton(
                onClick = onDownloadClick,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("track_download_${track.id}"),
            ) {
                Icon(
                    imageVector = if (isDownloaded) {
                        Icons.Rounded.DownloadDone
                    } else {
                        Icons.Rounded.DownloadForOffline
                    },
                    contentDescription = stringResource(
                        if (isDownloaded) R.string.cd_downloaded_track else R.string.cd_download_track,
                    ),
                    tint = if (isDownloaded) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }

        if (showDuration) {
            Text(
                text = track.formattedDuration,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (onMoreClick != null || hasOverflowActions) {
            Box {
                IconButton(
                    onClick = {
                        if (hasOverflowActions) {
                            menuExpanded = true
                        } else {
                            onMoreClick?.invoke()
                        }
                    },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("track_more_${track.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.cd_more_options),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (hasOverflowActions) {
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        if (effectivePlayNext != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_play_next)) },
                                leadingIcon = {
                                    Icon(Icons.Rounded.QueuePlayNext, contentDescription = null)
                                },
                                onClick = {
                                    menuExpanded = false
                                    effectivePlayNext()
                                },
                                modifier = Modifier.testTag("track_menu_play_next_${track.id}"),
                            )
                        }
                        if (effectiveAddToQueue != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_add_to_queue)) },
                                leadingIcon = {
                                    Icon(Icons.AutoMirrored.Rounded.QueueMusic, contentDescription = null)
                                },
                                onClick = {
                                    menuExpanded = false
                                    effectiveAddToQueue()
                                },
                                modifier = Modifier.testTag("track_menu_add_queue_${track.id}"),
                            )
                        }
                        if (effectiveStartRadio != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_start_radio)) },
                                leadingIcon = {
                                    Icon(Icons.Rounded.Radio, contentDescription = null)
                                },
                                onClick = {
                                    menuExpanded = false
                                    effectiveStartRadio()
                                },
                                modifier = Modifier.testTag("track_menu_radio_${track.id}"),
                            )
                        }
                        if (onMoreClick != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_track_details)) },
                                leadingIcon = {
                                    Icon(Icons.Rounded.Info, contentDescription = null)
                                },
                                onClick = {
                                    menuExpanded = false
                                    onMoreClick()
                                },
                                modifier = Modifier.testTag("track_menu_details_${track.id}"),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadgePill(label: String) {
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
