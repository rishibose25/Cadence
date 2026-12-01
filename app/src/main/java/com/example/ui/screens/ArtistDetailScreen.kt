package com.example.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.components.ArtworkView
import com.example.ui.components.SideTabItem
import com.example.ui.components.TrackRowItem
import com.example.ui.components.VerticalSideTabRail
import com.example.ui.model.ArtistDetailTab
import com.example.ui.model.UiArtist
import com.example.ui.model.UiTrack

@Composable
fun ArtistDetailScreen(
    artist: UiArtist,
    relatedArtists: List<UiArtist>,
    currentTrackId: String?,
    onBack: () -> Unit,
    onPlayTrack: (UiTrack) -> Unit,
    onOpenAlbum: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenTrackDetail: (String) -> Unit,
    onShareArtist: () -> Unit = {},
    onPlayNext: (UiTrack) -> Unit = {},
    onAddToQueue: (UiTrack) -> Unit = {},
    onStartRadio: (UiTrack) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var selectedTab by remember { mutableStateOf(ArtistDetailTab.TOP_SONGS) }

    val sideItems = listOf(
        SideTabItem(
            id = ArtistDetailTab.TOP_SONGS,
            label = stringResource(R.string.tab_top_songs),
            icon = Icons.Rounded.MusicNote,
            testTag = "artist_tab_top_songs",
        ),
        SideTabItem(
            id = ArtistDetailTab.ALBUMS,
            label = stringResource(R.string.tab_albums),
            icon = Icons.Rounded.Album,
            testTag = "artist_tab_albums",
        ),
        SideTabItem(
            id = ArtistDetailTab.RELATED,
            label = stringResource(R.string.tab_related),
            icon = Icons.Rounded.Explore,
            testTag = "artist_tab_related",
        ),
    )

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
                    .testTag("artist_back_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.cd_back),
                )
            }

            Text(
                text = artist.name,
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 4.dp),
            )
            IconButton(
                onClick = onShareArtist,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("artist_share_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Share,
                    contentDescription = stringResource(R.string.cd_share),
                )
            }
        }

        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            VerticalSideTabRail(
                items = sideItems,
                selectedId = selectedTab,
                onSelect = { selectedTab = it },
            )

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize(),
                contentPadding = PaddingValues(end = 16.dp, bottom = 92.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        modifier = Modifier.padding(vertical = 8.dp),
                    ) {
                        ArtworkView(
                            artworkRes = artist.artworkRes,
                            artworkUrl = artist.artworkUrl,
                            contentDescription = stringResource(R.string.cd_artist_artwork, artist.name),
                            modifier = Modifier.size(84.dp),
                            shape = CircleShape,
                        )
                        Column {
                            Text(
                                text = artist.name,
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Text(
                                text = artist.monthlyListenersLabel,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                when (selectedTab) {
                    ArtistDetailTab.TOP_SONGS -> {
                        items(artist.topTracks, key = { it.id }) { track ->
                            TrackRowItem(
                                track = track,
                                isCurrent = track.id == currentTrackId,
                                onClick = { onPlayTrack(track) },
                                onPlayNext = { onPlayNext(track) },
                                onAddToQueue = { onAddToQueue(track) },
                                onStartRadio = if (!track.isPodcastEpisode) ({ onStartRadio(track) }) else null,
                                onMoreClick = { onOpenTrackDetail(track.id) },
                            )
                        }
                        item {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.tab_albums),
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                items(artist.albums, key = { it.id }) { album ->
                                    AlbumGridCard(
                                        album = album,
                                        onClick = { onOpenAlbum(album.id) },
                                        modifier = Modifier.width(142.dp),
                                    )
                                }
                            }
                        }
                    }

                    ArtistDetailTab.ALBUMS -> {
                        items(artist.albums, key = { it.id }) { album ->
                            AlbumGridCard(
                                album = album,
                                onClick = { onOpenAlbum(album.id) },
                                modifier = Modifier.width(180.dp),
                            )
                        }
                    }

                    ArtistDetailTab.RELATED -> {
                        items(relatedArtists, key = { it.id }) { rel ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onOpenArtist(rel.id) }
                                    .padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                ArtworkView(
                                    artworkRes = rel.artworkRes,
                                    artworkUrl = rel.artworkUrl,
                                    contentDescription = stringResource(R.string.cd_artist_artwork, rel.name),
                                    modifier = Modifier.size(56.dp),
                                    shape = CircleShape,
                                )
                                Column {
                                    Text(text = rel.name, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        text = rel.monthlyListenersLabel,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
