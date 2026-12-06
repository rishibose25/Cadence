package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QueuePlayNext
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.components.ArtworkView
import com.example.ui.model.UiTrack
import com.example.ui.viewmodel.LyricsUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrackDetailScreen(
    track: UiTrack,
    otherVersions: List<String>,
    lyricsState: LyricsUiState = LyricsUiState.Idle,
    isDownloaded: Boolean = false,
    downloadProgressPercent: Int? = null,
    onBack: () -> Unit,
    onPlayTrack: (UiTrack) -> Unit,
    onPlayNext: (UiTrack) -> Unit = {},
    onAddToQueue: (UiTrack) -> Unit = {},
    onStartRadio: (UiTrack) -> Unit = {},
    onOpenSyncedLyrics: () -> Unit = {},
    onToggleDownload: () -> Unit = {},
    onAddToPlaylist: () -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenAlbum: (String) -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding(),
    ) {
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
                    .testTag("track_detail_back_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.cd_back),
                )
            }

            Text(
                text = track.title,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 96.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                ArtworkView(
                    artworkRes = track.artworkRes,
                    artworkUrl = track.artworkUrl,
                    contentDescription = stringResource(R.string.cd_album_artwork, track.title),
                    modifier = Modifier
                        .fillMaxWidth(0.65f)
                        .widthIn(max = 240.dp)
                        .aspectRatio(1f),
                    shape = RoundedCornerShape(14.dp),
                )

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = track.title,
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = "${track.artistName} · ${track.albumTitle} · ${track.formattedDuration}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                val isYouTubeItem = track.isMetadataOnly
                if (isYouTubeItem) {
                    val context = LocalContext.current
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            text = stringResource(R.string.metadata_only_badge),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                                .testTag("track_detail_metadata_only_badge"),
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            val watchUrl = track.youtubeWatchUrl() ?: return@OutlinedButton
                            runCatching {
                                val intent = Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse(watchUrl),
                                )
                                context.startActivity(intent)
                            }
                        },
                        modifier = Modifier.testTag("track_detail_open_youtube_button"),
                    ) {
                        Text(stringResource(R.string.metadata_only_open_youtube))
                    }
                    Text(
                        text = stringResource(R.string.metadata_only_detail_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = { onPlayTrack(track) },
                        enabled = !isYouTubeItem,
                        modifier = Modifier.testTag("track_detail_play_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(text = stringResource(R.string.cd_play))
                    }

                    FilledTonalButton(
                        onClick = { onPlayNext(track) },
                        enabled = !isYouTubeItem,
                        modifier = Modifier.testTag("track_detail_play_next_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.QueuePlayNext,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(text = stringResource(R.string.action_play_next))
                    }

                    FilledTonalButton(
                        onClick = { onAddToQueue(track) },
                        enabled = !isYouTubeItem,
                        modifier = Modifier.testTag("track_detail_add_queue_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.QueueMusic,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(text = stringResource(R.string.action_add_to_queue))
                    }

                    if (!track.isPodcastEpisode) {
                        FilledTonalButton(
                            onClick = { onStartRadio(track) },
                            enabled = !isYouTubeItem,
                            modifier = Modifier.testTag("track_detail_start_radio_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Radio,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.size(6.dp))
                            Text(text = stringResource(R.string.action_start_radio))
                        }
                    }

                    FilledTonalButton(
                        onClick = onOpenSyncedLyrics,
                        modifier = Modifier.testTag("track_detail_lyrics_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lyrics,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(text = stringResource(R.string.lyrics_open_button))
                    }

                    FilledTonalButton(
                        onClick = onAddToPlaylist,
                        modifier = Modifier.testTag("track_detail_add_playlist_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.PlaylistAdd,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(text = stringResource(R.string.action_add_to_playlist))
                    }

                    if (!track.id.startsWith("local:") && !isYouTubeItem) {
                        FilledTonalButton(
                            onClick = onToggleDownload,
                            modifier = Modifier.testTag("track_detail_download_button"),
                        ) {
                            Icon(
                                imageVector = if (isDownloaded) {
                                    Icons.Rounded.DownloadDone
                                } else {
                                    Icons.Rounded.DownloadForOffline
                                },
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.size(6.dp))
                            Text(
                                text = when {
                                    downloadProgressPercent != null -> "$downloadProgressPercent%"
                                    isDownloaded -> stringResource(R.string.action_downloaded)
                                    else -> stringResource(R.string.action_download)
                                },
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = { onOpenArtist(track.artistId) },
                        modifier = Modifier.testTag("track_detail_artist_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Person,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(text = stringResource(R.string.action_open_artist))
                    }

                    OutlinedButton(
                        onClick = { onOpenAlbum(track.albumId) },
                        modifier = Modifier.testTag("track_detail_album_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Album,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(text = stringResource(R.string.action_open_album))
                    }

                    OutlinedButton(
                        onClick = onShare,
                        modifier = Modifier.testTag("track_detail_share_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Share,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(text = stringResource(R.string.cd_share))
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.section_credits),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = track.credits,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (lyricsState is LyricsUiState.Available) {
                    val doc = lyricsState.document
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${stringResource(R.string.lyrics_title)} · ${doc.source.label}",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                TextButton(onClick = onOpenSyncedLyrics) {
                                    Text(stringResource(R.string.lyrics_open_button))
                                }
                            }
                            Text(
                                text = doc.lines.take(8).joinToString("\n") { it.text },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (otherVersions.isNotEmpty()) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.section_other_versions),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            otherVersions.forEach { version ->
                                Text(
                                    text = version,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}
