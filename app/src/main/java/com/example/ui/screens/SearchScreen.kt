package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.repository.CatalogSyncStatus
import com.example.ui.components.ArtworkView
import com.example.ui.components.SideTabItem
import com.example.ui.components.TrackRowItem
import com.example.ui.components.VerticalSideTabRail
import com.example.ui.model.SearchCategory
import com.example.ui.model.UiTrack
import com.example.ui.model.UiYtdlpSearchItem
import com.example.ui.model.YtdlpItemKind
import com.example.ui.model.YtdlpResultType
import com.example.ui.viewmodel.CadenceShellUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    uiState: CadenceShellUiState,
    onBack: () -> Unit,
    onQueryChange: (String) -> Unit,
    onSubmitQuery: (String) -> Unit,
    onSelectCategory: (SearchCategory) -> Unit,
    onToggleHistoryPaused: () -> Unit,
    onClearHistory: () -> Unit,
    onVoiceSearch: () -> Unit,
    onPlayTrack: (UiTrack) -> Unit,
    onPlayNext: (UiTrack) -> Unit = {},
    onAddToQueue: (UiTrack) -> Unit = {},
    onStartRadio: (UiTrack) -> Unit = {},
    onOpenAlbum: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenTrackDetail: (String) -> Unit,
    onPlayPlaylist: (com.example.ui.model.UiPlaylist) -> Unit = {},
    onRetrySearch: () -> Unit = {},
    onPlayYtdlpTrack: (UiYtdlpSearchItem) -> Unit = {},
    onOpenYtdlpPlaylist: (String) -> Unit = {},
    onToggleYtdlpDownload: (UiYtdlpSearchItem) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // Unified Music tab (all InnerTube results) followed by Songs, Albums, Artists, Playlists.
    val categoryTabs = listOf(
        SideTabItem(
            id = SearchCategory.YTDLP,
            label = stringResource(R.string.tab_ytdlp),
            icon = Icons.Rounded.MusicNote,
            testTag = "search_tab_ytdlp",
        ),
        SideTabItem(
            id = SearchCategory.SONGS,
            label = stringResource(R.string.tab_songs),
            icon = Icons.Rounded.MusicNote,
            testTag = "search_tab_songs",
        ),
        SideTabItem(
            id = SearchCategory.ALBUMS,
            label = stringResource(R.string.tab_albums),
            icon = Icons.Rounded.Album,
            testTag = "search_tab_albums",
        ),
        SideTabItem(
            id = SearchCategory.ARTISTS,
            label = stringResource(R.string.tab_artists),
            icon = Icons.Rounded.Person,
            testTag = "search_tab_artists",
        ),
        SideTabItem(
            id = SearchCategory.PLAYLISTS,
            label = stringResource(R.string.tab_playlists),
            icon = Icons.Rounded.PlaylistPlay,
            testTag = "search_tab_playlists",
        ),
    )

    val q = uiState.searchQuery.trim()
    val filteredTracks = uiState.searchTracks
    val filteredAlbums = uiState.searchAlbums
    val filteredArtists = uiState.searchArtists
    val filteredPlaylists = uiState.searchPlaylists
    val ytdlpItems = uiState.searchYtdlpItems
    val ytdlpStatus = uiState.searchYtdlpStatus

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
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("search_back_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.cd_back),
                )
            }

            BasicTextField(
                value = uiState.searchQuery,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.headlineSmall.copy(
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.End,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSubmitQuery(uiState.searchQuery) }),
                decorationBox = { innerTextField ->
                    if (uiState.searchQuery.isEmpty()) {
                        Text(
                            text = stringResource(R.string.search_hint),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.End,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    innerTextField()
                },
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp)
                    .testTag("search_input"),
            )

            if (uiState.searchQuery.isNotEmpty()) {
                IconButton(
                    onClick = { onQueryChange("") },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("search_clear_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.cd_clear_search),
                    )
                }
            } else {
                IconButton(
                    onClick = onVoiceSearch,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("search_voice_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Mic,
                        contentDescription = stringResource(R.string.cd_voice_search),
                    )
                }
            }
        }

        val activeSearchStatus = if (uiState.searchCategory == SearchCategory.YTDLP) {
            uiState.searchYtdlpStatus
        } else {
            uiState.searchStatus
        }

        if (activeSearchStatus is CatalogSyncStatus.Loading) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
            )
        }

        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            VerticalSideTabRail(
                items = categoryTabs,
                selectedId = uiState.searchCategory,
                onSelect = onSelectCategory,
            )

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize(),
                contentPadding = PaddingValues(end = 16.dp, bottom = 92.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (q.isNotEmpty() && activeSearchStatus !is CatalogSyncStatus.Idle) {
                    item {
                        when (val status = activeSearchStatus) {
                            CatalogSyncStatus.Loading -> {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                        .testTag("search_status_banner"),
                                ) {
                                    Text(
                                        text = stringResource(R.string.search_status_loading),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            }
                            is CatalogSyncStatus.LiveBackend -> {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                        .testTag("search_status_banner"),
                                ) {
                                    Text(
                                        text = stringResource(R.string.search_status_live),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            }
                            is CatalogSyncStatus.OfflineFallback -> {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                        .testTag("search_status_banner"),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.search_status_offline),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = status.reason.takeIf {
                                                uiState.searchCategory == SearchCategory.YTDLP && it.isNotBlank()
                                            } ?: stringResource(R.string.search_status_offline_detail),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            TextButton(
                                                onClick = onRetrySearch,
                                                modifier = Modifier.testTag("search_retry_button"),
                                            ) {
                                                Text(stringResource(R.string.action_retry))
                                            }
                                        }
                                    }
                                }
                            }
                            CatalogSyncStatus.Idle -> Unit
                        }
                    }
                }

                if (q.isNotEmpty() && uiState.searchSuggestions.isNotEmpty()) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.search_suggestions_heading),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                uiState.searchSuggestions.forEach { suggestion ->
                                    AssistChip(
                                        onClick = { onSubmitQuery(suggestion) },
                                        label = { Text(suggestion, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        modifier = Modifier.testTag("search_suggestion_chip"),
                                    )
                                }
                            }
                        }
                    }
                }

                if (q.isEmpty()) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = stringResource(R.string.search_recent_heading),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Row {
                                    TextButton(
                                        onClick = onToggleHistoryPaused,
                                        modifier = Modifier.testTag("search_pause_history_button"),
                                    ) {
                                        Text(
                                            text = stringResource(
                                                if (uiState.isSearchHistoryPaused) {
                                                    R.string.action_resume_history
                                                } else {
                                                    R.string.action_pause_history
                                                },
                                            ),
                                        )
                                    }
                                    TextButton(
                                        onClick = onClearHistory,
                                        modifier = Modifier.testTag("search_clear_history_button"),
                                    ) {
                                        Text(text = stringResource(R.string.action_clear_history))
                                    }
                                }
                            }

                            if (uiState.isSearchHistoryPaused) {
                                Text(
                                    text = stringResource(R.string.search_history_paused),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                uiState.searchHistory.forEach { term ->
                                    AssistChip(
                                        onClick = { onSubmitQuery(term) },
                                        label = { Text(term) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Rounded.History,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        },
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                    }
                }

                when (uiState.searchCategory) {
                    SearchCategory.SONGS -> {
                        if (filteredTracks.isEmpty() && activeSearchStatus !is CatalogSyncStatus.Loading) {
                            item {
                                EmptySearchState(
                                    showTryMusicAction = true,
                                    onTryMusic = { onSelectCategory(SearchCategory.YTDLP) },
                                    onRetry = onRetrySearch,
                                )
                            }
                        } else {
                            items(filteredTracks, key = { it.id }) { track ->
                                TrackRowItem(
                                    track = track,
                                    isCurrent = track.id == uiState.currentTrack?.id,
                                    onClick = {
                                        onSubmitQuery(uiState.searchQuery)
                                        onPlayTrack(track)
                                    },
                                    onPlayNext = { onPlayNext(track) },
                                    onAddToQueue = { onAddToQueue(track) },
                                    onStartRadio = if (!track.isPodcastEpisode) ({ onStartRadio(track) }) else null,
                                    onMoreClick = { onOpenTrackDetail(track.id) },
                                )
                            }
                        }
                    }

                    SearchCategory.ALBUMS -> {
                        if (filteredAlbums.isEmpty() && activeSearchStatus !is CatalogSyncStatus.Loading) {
                            item {
                                EmptySearchState(
                                    showTryMusicAction = true,
                                    onTryMusic = { onSelectCategory(SearchCategory.YTDLP) },
                                    onRetry = onRetrySearch,
                                )
                            }
                        } else {
                            items(filteredAlbums, key = { it.id }) { album ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { onOpenAlbum(album.id) }
                                        .padding(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    ArtworkView(
                                        artworkRes = album.artworkRes,
                                        artworkUrl = album.artworkUrl,
                                        contentDescription = stringResource(R.string.cd_album_artwork, album.title),
                                        modifier = Modifier.size(54.dp),
                                        shape = RoundedCornerShape(8.dp),
                                    )
                                    Column {
                                        Text(text = album.title, style = MaterialTheme.typography.titleMedium)
                                        Text(
                                            text = "${album.artistName} · ${album.year}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SearchCategory.ARTISTS -> {
                        if (filteredArtists.isEmpty() && activeSearchStatus !is CatalogSyncStatus.Loading) {
                            item {
                                EmptySearchState(
                                    showTryMusicAction = true,
                                    onTryMusic = { onSelectCategory(SearchCategory.YTDLP) },
                                    onRetry = onRetrySearch,
                                )
                            }
                        } else {
                            items(filteredArtists, key = { it.id }) { artist ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { onOpenArtist(artist.id) }
                                        .padding(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    ArtworkView(
                                        artworkRes = artist.artworkRes,
                                        artworkUrl = artist.artworkUrl,
                                        contentDescription = stringResource(R.string.cd_artist_artwork, artist.name),
                                        modifier = Modifier.size(54.dp),
                                        shape = CircleShape,
                                    )
                                    Column {
                                        Text(text = artist.name, style = MaterialTheme.typography.titleMedium)
                                        Text(
                                            text = artist.monthlyListenersLabel,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SearchCategory.PLAYLISTS -> {
                        if (filteredPlaylists.isEmpty() && activeSearchStatus !is CatalogSyncStatus.Loading) {
                            item {
                                EmptySearchState(
                                    showTryMusicAction = true,
                                    onTryMusic = { onSelectCategory(SearchCategory.YTDLP) },
                                    onRetry = onRetrySearch,
                                )
                            }
                        } else {
                            items(filteredPlaylists, key = { it.id }) { playlist ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable {
                                            onPlayPlaylist(playlist)
                                        }
                                        .padding(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    ArtworkView(
                                        artworkRes = playlist.artworkRes,
                                        artworkUrl = playlist.artworkUrl ?: playlist.tracks.firstOrNull()?.artworkUrl,
                                        contentDescription = playlist.title,
                                        modifier = Modifier.size(54.dp),
                                        shape = RoundedCornerShape(8.dp),
                                    )
                                    Column {
                                        Text(text = playlist.title, style = MaterialTheme.typography.titleMedium)
                                        Text(
                                            text = if (playlist.tracks.isNotEmpty()) {
                                                stringResource(R.string.track_count_label, playlist.tracks.size)
                                            } else {
                                                playlist.subtitle
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SearchCategory.YTDLP -> {
                        if (ytdlpItems.isEmpty() && ytdlpStatus !is CatalogSyncStatus.Loading) {
                            item {
                                EmptySearchState(
                                    showTryMusicAction = false,
                                    onTryMusic = {},
                                    onRetry = onRetrySearch,
                                )
                            }
                        } else {
                            items(ytdlpItems, key = { it.id }) { ytdlpItem ->
                                when (ytdlpItem.resultType) {
                                    YtdlpResultType.PLAYLIST -> {
                                        YtdlpSearchResultItem(
                                            item = ytdlpItem,
                                            isCurrent = false,
                                            onClick = { onOpenYtdlpPlaylist(ytdlpItem.id.removePrefix("yt:playlist:")) },
                                        )
                                    }
                                    else -> {
                                        YtdlpSearchResultItem(
                                            item = ytdlpItem,
                                            isCurrent = ytdlpItem.id.removePrefix("yt:").removePrefix("ytm:") ==
                                                uiState.currentTrack?.id?.removePrefix("yt:")?.removePrefix("ytm:"),
                                            isDownloaded = ytdlpItem.id in uiState.downloadedTrackIds,
                                            downloadProgressPercent = uiState.downloadProgressByTrackId[ytdlpItem.id],
                                            onClick = { onPlayYtdlpTrack(ytdlpItem) },
                                            onDownloadClick = { onToggleYtdlpDownload(ytdlpItem) },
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
}

@Composable
private fun YtdlpSearchResultItem(
    item: UiYtdlpSearchItem,
    isCurrent: Boolean = false,
    isDownloaded: Boolean = false,
    downloadProgressPercent: Int? = null,
    onClick: () -> Unit,
    onDownloadClick: (() -> Unit)? = null,
) {
    val kindIcon = when (item.kind) {
        YtdlpItemKind.MUSIC -> Icons.Rounded.MusicNote
        YtdlpItemKind.PODCAST -> Icons.Rounded.Mic
    }
    val kindLabel = when (item.kind) {
        YtdlpItemKind.MUSIC -> "Music"
        YtdlpItemKind.PODCAST -> "Podcast"
    }
    val resultTypeLabel = when (item.resultType) {
        YtdlpResultType.SONG -> "Song"
        YtdlpResultType.PLAYLIST -> "Playlist"
        YtdlpResultType.PODCAST_EPISODE -> "Episode"
        YtdlpResultType.VIDEO -> "Video"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (isCurrent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
            )
            .clickable { onClick() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ArtworkView(
            artworkRes = item.artworkRes,
            artworkUrl = item.artworkUrl,
            contentDescription = item.title,
            modifier = Modifier.size(54.dp),
            shape = RoundedCornerShape(8.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.artistName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (item.durationSeconds != null) {
                    Text(
                        text = item.formattedDuration,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (item.publishedLabel != null) {
                    Text(
                        text = item.publishedLabel!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "$kindLabel · $resultTypeLabel",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        if (onDownloadClick != null) {
            if (downloadProgressPercent != null) {
                CircularProgressIndicator(
                    progress = { (downloadProgressPercent.coerceIn(0, 100)) / 100f },
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.5.dp,
                )
            } else {
                IconButton(
                    onClick = onDownloadClick,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("ytdlp_download_${item.id}"),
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
        }
        Icon(
            imageVector = kindIcon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
    }
}

@Composable
private fun EmptySearchState(
    showTryMusicAction: Boolean = false,
    onTryMusic: () -> Unit = {},
    onRetry: () -> Unit = {},
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .padding(8.dp),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.empty_search_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.search_empty_detail),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showTryMusicAction) {
                    TextButton(
                        onClick = onTryMusic,
                        modifier = Modifier.testTag("search_empty_try_music"),
                    ) {
                        Text(stringResource(R.string.search_empty_try_music))
                    }
                }
                TextButton(
                    onClick = onRetry,
                    modifier = Modifier.testTag("search_empty_retry"),
                ) {
                    Text(stringResource(R.string.action_retry))
                }
            }
        }
    }
}
