package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
import com.example.ui.model.FeaturedSectionKind
import com.example.ui.model.LibraryFilter
import com.example.ui.model.LibrarySort
import com.example.ui.model.LibraryTab
import com.example.ui.model.LibraryViewMode
import com.example.ui.model.ListeningStatsSnapshot
import com.example.ui.model.LocalFolderGroup
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiArtist
import com.example.ui.model.UiFeaturedSection
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import com.example.ui.model.UiTrack
import com.example.ui.model.formatSeconds
import com.example.ui.theme.FabContainerSurface
import com.example.ui.viewmodel.CadenceShellUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainLibraryScreen(
    uiState: CadenceShellUiState,
    onSelectTab: (LibraryTab) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSearch: () -> Unit,
    onPlayTrack: (UiTrack, List<UiTrack>?) -> Unit,
    onShuffleAll: () -> Unit,
    onOpenAlbum: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenPlaylist: (String) -> Unit,
    onOpenTrackDetail: (String) -> Unit,
    onCreatePlaylist: () -> Unit,
    onOpenImportLink: () -> Unit,
    onImportPlaylistFile: () -> Unit,
    onSelectLibraryFilter: (LibraryFilter) -> Unit,
    onSelectLibrarySort: (LibrarySort) -> Unit,
    onToggleLibraryViewMode: () -> Unit,
    onToggleShowFolders: (Boolean) -> Unit,
    onSelectFolder: (String?) -> Unit,
    onToggleOfflineMode: (Boolean) -> Unit,
    onRequestLocalScan: () -> Unit,
    onToggleTrackDownload: (UiTrack) -> Unit,
    onPlayNext: (UiTrack) -> Unit = {},
    onAddToQueue: (UiTrack) -> Unit = {},
    onStartRadio: (UiTrack) -> Unit = {},
    onRefreshQuickPicks: () -> Unit = {},
    onPlayLikedTracks: (shuffle: Boolean) -> Unit = {},
    onToggleStatsSheet: (Boolean) -> Unit = {},
    onPodcastSearchQueryChange: (String) -> Unit = {},
    onSubmitPodcastSearch: (String) -> Unit = {},
    onOpenPodcastShow: (String) -> Unit = {},
    onClosePodcastShow: () -> Unit = {},
    onPlayPodcastEpisode: (UiPodcastEpisode) -> Unit = {},
    onTogglePodcastEpisodePlayed: (UiPodcastEpisode) -> Unit = {},
    onSetPodcastShowSpeed: (String, Float) -> Unit = { _, _ -> },
    onTogglePodcastAutoDownload: (UiPodcastShow) -> Unit = {},
    onTogglePodcastSubscription: (UiPodcastShow) -> Unit = {},
    onDownloadPodcastEpisode: (UiPodcastEpisode) -> Unit = {},
    onSharePodcastShow: (UiPodcastShow) -> Unit = {},
    onOpenYtdlpPodcastShow: (String) -> Unit = {},
    onCloseYtdlpPodcastShow: () -> Unit = {},
    onPlayYtdlpPodcastEpisode: (UiPodcastEpisode) -> Unit = {},
    onRefreshFeatured: () -> Unit = {},
    onOpenFeaturedPlaylist: (UiPlaylist) -> Unit = {},
    onSelectMoodChip: (String?) -> Unit = {},
    onRefreshUploads: () -> Unit = {},
    onOpenAccountSettings: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val tabItems = uiState.visibleLibraryTabs.map { tab ->
        SideTabItem(
            id = tab,
            label = libraryTabLabel(tab),
            icon = libraryTabIcon(tab),
            testTag = "library_tab_${tab.name.lowercase()}",
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar: Settings/Tuner icon left, large right-aligned screen title right
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("main_settings_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Tune,
                        contentDescription = stringResource(R.string.cd_settings),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }

                Text(
                    text = libraryTabLabel(uiState.activeLibraryTab),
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
                    items = tabItems,
                    selectedId = uiState.activeLibraryTab,
                    onSelect = onSelectTab,
                )

                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                ) {
                    val isWide = maxWidth >= 560.dp
                    val currentTrackId = uiState.currentTrack?.id

                    when (uiState.activeLibraryTab) {
                        LibraryTab.QUICK_PICKS -> QuickPicksContent(
                            tracks = uiState.tracks,
                            albums = uiState.albums,
                            currentTrackId = currentTrackId,
                            likedCount = uiState.likedTrackIds.size,
                            listeningStats = uiState.listeningStats,
                            quickPicksStatus = uiState.quickPicksStatus,
                            downloadedTrackIds = uiState.downloadedTrackIds,
                            downloadProgressByTrackId = uiState.downloadProgressByTrackId,
                            isWide = isWide,
                            onPlayTrack = { track -> onPlayTrack(track, uiState.tracks) },
                            onToggleDownload = onToggleTrackDownload,
                            onPlayNext = onPlayNext,
                            onAddToQueue = onAddToQueue,
                            onStartRadio = onStartRadio,
                            onOpenTrackDetail = onOpenTrackDetail,
                            onOpenAlbum = onOpenAlbum,
                            onRefreshQuickPicks = onRefreshQuickPicks,
                            onPlayLikedTracks = onPlayLikedTracks,
                            onOpenStatsSheet = { onToggleStatsSheet(true) },
                        )

                        LibraryTab.SONGS -> SongsContent(
                            uiState = uiState,
                            isWide = isWide,
                            currentTrackId = currentTrackId,
                            onPlayTrack = onPlayTrack,
                            onOpenTrackDetail = onOpenTrackDetail,
                            onSelectLibraryFilter = onSelectLibraryFilter,
                            onSelectLibrarySort = onSelectLibrarySort,
                            onToggleViewMode = onToggleLibraryViewMode,
                            onToggleShowFolders = onToggleShowFolders,
                            onSelectFolder = onSelectFolder,
                            onToggleOfflineMode = onToggleOfflineMode,
                            onRequestLocalScan = onRequestLocalScan,
                            onToggleTrackDownload = onToggleTrackDownload,
                            onPlayNext = onPlayNext,
                            onAddToQueue = onAddToQueue,
                            onStartRadio = onStartRadio,
                        )

                        LibraryTab.PLAYLISTS -> PlaylistsContent(
                            playlists = uiState.playlists,
                            isWide = isWide,
                            onOpenPlaylist = onOpenPlaylist,
                            onCreatePlaylist = onCreatePlaylist,
                            onImportFile = onImportPlaylistFile,
                            onOpenImportLink = onOpenImportLink,
                        )

                        LibraryTab.ARTISTS -> ArtistsContent(
                            artists = uiState.artists,
                            isWide = isWide,
                            onOpenArtist = onOpenArtist,
                        )

                        LibraryTab.ALBUMS -> AlbumsContent(
                            albums = uiState.albums,
                            isWide = isWide,
                            onOpenAlbum = onOpenAlbum,
                        )

                        LibraryTab.FEATURED -> FeaturedContent(
                            sections = uiState.featuredSections,
                            featuredStatus = uiState.featuredStatus,
                            moodChips = uiState.moodFilterChips,
                            selectedMoodChipId = uiState.selectedMoodChipId,
                            uploadTracks = uiState.uploadTracks,
                            uploadsStatus = uiState.uploadsStatus,
                            uploadsSignInRequired = uiState.uploadsSignInRequired,
                            fallbackAlbums = uiState.albums,
                            fallbackPlaylists = uiState.playlists,
                            fallbackTracks = uiState.tracks.take(4),
                            currentTrackId = currentTrackId,
                            downloadedTrackIds = uiState.downloadedTrackIds,
                            downloadProgressByTrackId = uiState.downloadProgressByTrackId,
                            onRefresh = onRefreshFeatured,
                            onSelectMoodChip = onSelectMoodChip,
                            onRefreshUploads = onRefreshUploads,
                            onOpenAccountSettings = onOpenAccountSettings,
                            onOpenAlbum = onOpenAlbum,
                            onOpenPlaylist = { pl ->
                                if (pl.tracks.isNotEmpty()) {
                                    onPlayTrack(pl.tracks.first(), pl.tracks)
                                } else {
                                    onOpenFeaturedPlaylist(pl)
                                }
                            },
                            onPlayTrack = { track, contextList -> onPlayTrack(track, contextList) },
                            onToggleDownload = onToggleTrackDownload,
                            onPlayNext = onPlayNext,
                            onAddToQueue = onAddToQueue,
                            onStartRadio = onStartRadio,
                            onOpenTrackDetail = onOpenTrackDetail,
                        )

                        LibraryTab.PODCASTS -> PodcastsContent(
                            shows = uiState.podcastShows + uiState.ytdlpPodcastShows,
                            episodes = uiState.podcastEpisodes + uiState.ytdlpPodcastEpisodes,
                            searchQuery = uiState.podcastSearchQuery,
                            searchStatus = uiState.podcastSearchStatus,
                            downloadedTrackIds = uiState.downloadedTrackIds,
                            downloadProgressByTrackId = uiState.downloadProgressByTrackId,
                            onSearchQueryChange = onPodcastSearchQueryChange,
                            onSubmitSearch = onSubmitPodcastSearch,
                            onOpenShow = { showId ->
                                if (showId.startsWith("yt:playlist:")) {
                                    onOpenYtdlpPodcastShow(showId.removePrefix("yt:playlist:"))
                                } else {
                                    onOpenPodcastShow(showId)
                                }
                            },
                            onPlayEpisode = { episode ->
                                if (episode.id.startsWith("yt:")) {
                                    onPlayYtdlpPodcastEpisode(episode)
                                } else {
                                    onPlayPodcastEpisode(episode)
                                }
                            },
                            onTogglePlayed = onTogglePodcastEpisodePlayed,
                            onDownloadEpisode = onDownloadPodcastEpisode,
                        )
                    }
                }
            }
        }

        val isSearchFab = uiState.activeLibraryTab == LibraryTab.QUICK_PICKS
        FloatingActionButton(
            onClick = if (isSearchFab) onOpenSearch else onShuffleAll,
            shape = RoundedCornerShape(16.dp),
            containerColor = FabContainerSurface,
            contentColor = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 16.dp)
                .testTag(if (isSearchFab) "quick_picks_search_fab" else "library_shuffle_fab"),
        ) {
            Icon(
                imageVector = if (isSearchFab) Icons.Rounded.Search else Icons.Rounded.Shuffle,
                contentDescription = stringResource(
                    if (isSearchFab) R.string.cd_search else R.string.cd_shuffle,
                ),
            )
        }
    }

    if (uiState.isStatsSheetOpen) {
        BackHandler { onToggleStatsSheet(false) }
        ModalBottomSheet(
            onDismissRequest = { onToggleStatsSheet(false) },
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            ListeningStatsSheetContent(
                stats = uiState.listeningStats,
                onPlayRecentTrack = { trackId ->
                    uiState.tracks.firstOrNull { it.id == trackId }?.let {
                        onToggleStatsSheet(false)
                        onPlayTrack(it, uiState.tracks)
                    }
                },
            )
        }
    }

    val activeShowId = uiState.activePodcastShowId
    if (activeShowId != null) {
        val activeShow = uiState.podcastShows.firstOrNull { it.id == activeShowId }
        if (activeShow != null) {
            BackHandler { onClosePodcastShow() }
            val showEpisodes = uiState.podcastEpisodes.filter { it.showId == activeShow.id }
            ModalBottomSheet(
                onDismissRequest = onClosePodcastShow,
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                PodcastShowDetailSheetContent(
                    show = activeShow,
                    episodes = showEpisodes,
                    isLoading = uiState.isPodcastShowLoading,
                    downloadedTrackIds = uiState.downloadedTrackIds,
                    downloadProgressByTrackId = uiState.downloadProgressByTrackId,
                    onToggleSubscribe = { onTogglePodcastSubscription(activeShow) },
                    onToggleAutoDownload = { onTogglePodcastAutoDownload(activeShow) },
                    onSelectSpeed = { speed -> onSetPodcastShowSpeed(activeShow.id, speed) },
                    onShareShow = { onSharePodcastShow(activeShow) },
                    onPlayEpisode = { episode ->
                        onClosePodcastShow()
                        if (episode.id.startsWith("yt:")) {
                            onPlayYtdlpPodcastEpisode(episode)
                        } else {
                            onPlayPodcastEpisode(episode)
                        }
                    },
                    onTogglePlayed = onTogglePodcastEpisodePlayed,
                    onDownloadEpisode = onDownloadPodcastEpisode,
                )
            }
        }
    }

    // yt-dlp podcast show modal
    val activeYtdlpShowId = uiState.activeYtdlpPodcastShowId
    if (activeYtdlpShowId != null) {
        val activeYtdlpShow = uiState.ytdlpPodcastShows.firstOrNull { it.id == activeYtdlpShowId }
        if (activeYtdlpShow != null) {
            BackHandler { onCloseYtdlpPodcastShow() }
            val showEpisodes = uiState.ytdlpPodcastEpisodes.filter { it.showId == activeYtdlpShow.id }
            ModalBottomSheet(
                onDismissRequest = onCloseYtdlpPodcastShow,
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                PodcastShowDetailSheetContent(
                    show = activeYtdlpShow,
                    episodes = showEpisodes,
                    isLoading = uiState.isYtdlpPodcastShowLoading,
                    downloadedTrackIds = uiState.downloadedTrackIds,
                    downloadProgressByTrackId = uiState.downloadProgressByTrackId,
                    onToggleSubscribe = { /* no-op for yt-dlp */ },
                    onToggleAutoDownload = { /* no-op for yt-dlp */ },
                    onSelectSpeed = { speed -> onSetPodcastShowSpeed(activeYtdlpShow.id, speed) },
                    onShareShow = { /* no-op for yt-dlp */ },
                    onPlayEpisode = { episode ->
                        onCloseYtdlpPodcastShow()
                        onPlayYtdlpPodcastEpisode(episode)
                    },
                    onTogglePlayed = { /* no-op for yt-dlp */ },
                    onDownloadEpisode = onDownloadPodcastEpisode,
                )
            }
        }
    }
}

@Composable
private fun QuickPicksContent(
    tracks: List<UiTrack>,
    albums: List<UiAlbum>,
    currentTrackId: String?,
    likedCount: Int,
    listeningStats: ListeningStatsSnapshot,
    quickPicksStatus: CatalogSyncStatus,
    downloadedTrackIds: Set<String>,
    downloadProgressByTrackId: Map<String, Int>,
    isWide: Boolean,
    onPlayTrack: (UiTrack) -> Unit,
    onToggleDownload: (UiTrack) -> Unit,
    onPlayNext: (UiTrack) -> Unit,
    onAddToQueue: (UiTrack) -> Unit,
    onStartRadio: (UiTrack) -> Unit,
    onOpenTrackDetail: (String) -> Unit,
    onOpenAlbum: (String) -> Unit,
    onRefreshQuickPicks: () -> Unit,
    onPlayLikedTracks: (shuffle: Boolean) -> Unit,
    onOpenStatsSheet: () -> Unit,
) {
    if (isWide) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(end = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            LazyColumn(
                modifier = Modifier.weight(1.1f),
                contentPadding = PaddingValues(bottom = 92.dp),
            ) {
                item {
                    QuickPicksHeaderRow(
                        quickPicksStatus = quickPicksStatus,
                        onRefresh = onRefreshQuickPicks,
                    )
                    QuickPicksHighlightsRow(
                        likedCount = likedCount,
                        listeningStats = listeningStats,
                        onPlayLiked = { onPlayLikedTracks(false) },
                        onShuffleLiked = { onPlayLikedTracks(true) },
                        onOpenStats = onOpenStatsSheet,
                    )
                }
                items(tracks, key = { it.id }) { track ->
                    TrackRowItem(
                        track = track,
                        isCurrent = track.id == currentTrackId,
                        isDownloaded = track.id in downloadedTrackIds,
                        downloadProgressPercent = downloadProgressByTrackId[track.id],
                        showDuration = false,
                        onClick = { onPlayTrack(track) },
                        onDownloadClick = { onToggleDownload(track) },
                        onPlayNext = { onPlayNext(track) },
                        onAddToQueue = { onAddToQueue(track) },
                        onStartRadio = if (!track.isPodcastEpisode) ({ onStartRadio(track) }) else null,
                        onMoreClick = { onOpenTrackDetail(track.id) },
                        modifier = Modifier.testTag("quick_pick_track_${track.id}"),
                    )
                }
            }

            Column(modifier = Modifier.weight(0.9f)) {
                Text(
                    text = stringResource(R.string.related_albums_heading),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 136.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    contentPadding = PaddingValues(bottom = 92.dp),
                ) {
                    items(albums, key = { it.id }) { album ->
                        AlbumGridCard(album = album, onClick = { onOpenAlbum(album.id) })
                    }
                }
            }
        }
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(end = 12.dp, bottom = 92.dp),
        ) {
            item {
                QuickPicksHeaderRow(
                    quickPicksStatus = quickPicksStatus,
                    onRefresh = onRefreshQuickPicks,
                )
                QuickPicksHighlightsRow(
                    likedCount = likedCount,
                    listeningStats = listeningStats,
                    onPlayLiked = { onPlayLikedTracks(false) },
                    onShuffleLiked = { onPlayLikedTracks(true) },
                    onOpenStats = onOpenStatsSheet,
                )
            }

            items(tracks.take(6), key = { it.id }) { track ->
                TrackRowItem(
                    track = track,
                    isCurrent = track.id == currentTrackId,
                    isDownloaded = track.id in downloadedTrackIds,
                    downloadProgressPercent = downloadProgressByTrackId[track.id],
                    showDuration = false,
                    onClick = { onPlayTrack(track) },
                    onDownloadClick = { onToggleDownload(track) },
                    onPlayNext = { onPlayNext(track) },
                    onAddToQueue = { onAddToQueue(track) },
                    onStartRadio = if (!track.isPodcastEpisode) ({ onStartRadio(track) }) else null,
                    onMoreClick = { onOpenTrackDetail(track.id) },
                    modifier = Modifier.testTag("quick_pick_track_${track.id}"),
                )
            }

            item {
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = stringResource(R.string.related_albums_heading),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                )
            }

            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    items(albums, key = { it.id }) { album ->
                        AlbumGridCard(
                            album = album,
                            onClick = { onOpenAlbum(album.id) },
                            modifier = Modifier.width(142.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickPicksHeaderRow(
    quickPicksStatus: CatalogSyncStatus,
    onRefresh: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        val statusText = when (quickPicksStatus) {
            is CatalogSyncStatus.LiveBackend -> stringResource(R.string.quick_picks_live_badge)
            CatalogSyncStatus.Loading -> stringResource(R.string.search_status_loading)
            else -> stringResource(R.string.quick_picks_offline_badge)
        }
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surfaceVariant,
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelSmall,
                color = if (quickPicksStatus is CatalogSyncStatus.LiveBackend) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .testTag("quick_picks_status_badge"),
            )
        }
        IconButton(
            onClick = onRefresh,
            modifier = Modifier
                .size(48.dp)
                .testTag("quick_picks_refresh_button"),
        ) {
            Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = stringResource(R.string.cd_refresh_quick_picks),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun QuickPicksHighlightsRow(
    likedCount: Int,
    listeningStats: ListeningStatsSnapshot,
    onPlayLiked: () -> Unit,
    onShuffleLiked: () -> Unit,
    onOpenStats: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Card(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .clickable(enabled = likedCount > 0, onClick = onPlayLiked)
                .testTag("quick_picks_favorites_card"),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Favorite,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    IconButton(
                        onClick = onShuffleLiked,
                        enabled = likedCount > 0,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("quick_picks_shuffle_liked_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shuffle,
                            contentDescription = stringResource(R.string.action_shuffle_favorites),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.favorites_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.favorites_count_fmt, likedCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Card(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onOpenStats)
                .testTag("quick_picks_stats_card"),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier.size(48.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.BarChart,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.stats_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(
                        R.string.stats_plays_minutes_fmt,
                        listeningStats.totalPlays,
                        listeningStats.totalListenedMinutes,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SongsContent(
    uiState: CadenceShellUiState,
    isWide: Boolean,
    currentTrackId: String?,
    onPlayTrack: (UiTrack, List<UiTrack>?) -> Unit,
    onOpenTrackDetail: (String) -> Unit,
    onSelectLibraryFilter: (LibraryFilter) -> Unit,
    onSelectLibrarySort: (LibrarySort) -> Unit,
    onToggleViewMode: () -> Unit,
    onToggleShowFolders: (Boolean) -> Unit,
    onSelectFolder: (String?) -> Unit,
    onToggleOfflineMode: (Boolean) -> Unit,
    onRequestLocalScan: () -> Unit,
    onToggleTrackDownload: (UiTrack) -> Unit,
    onPlayNext: (UiTrack) -> Unit,
    onAddToQueue: (UiTrack) -> Unit,
    onStartRadio: (UiTrack) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        // Filter chips + Offline mode + Folders toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LibraryFilter.entries.forEach { filter ->
                val label = when (filter) {
                    LibraryFilter.ALL -> stringResource(R.string.filter_all)
                    LibraryFilter.DOWNLOADED -> stringResource(R.string.filter_downloaded)
                    LibraryFilter.LOCAL -> stringResource(R.string.filter_local)
                    LibraryFilter.LIKED -> stringResource(R.string.filter_liked)
                }
                FilterChip(
                    selected = uiState.libraryFilter == filter && !uiState.showFoldersInSongsTab,
                    onClick = {
                        onToggleShowFolders(false)
                        onSelectLibraryFilter(filter)
                    },
                    label = { Text(label) },
                    modifier = Modifier.testTag("songs_filter_${filter.name.lowercase()}"),
                )
            }

            FilterChip(
                selected = uiState.showFoldersInSongsTab,
                onClick = { onToggleShowFolders(!uiState.showFoldersInSongsTab) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Folder,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                label = { Text(stringResource(R.string.view_mode_folders)) },
                modifier = Modifier.testTag("songs_folders_chip"),
            )

            FilterChip(
                selected = uiState.offlineModeEnabled,
                onClick = { onToggleOfflineMode(!uiState.offlineModeEnabled) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.CloudOff,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                label = { Text(stringResource(R.string.offline_mode_chip)) },
                modifier = Modifier.testTag("songs_offline_mode_chip"),
            )
        }

        // Sort chips + List/Grid toggle
        if (!uiState.showFoldersInSongsTab) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    LibrarySort.entries.forEach { sort ->
                        val label = when (sort) {
                            LibrarySort.RECENT -> stringResource(R.string.sort_recent)
                            LibrarySort.TITLE_AZ -> stringResource(R.string.sort_title_az)
                            LibrarySort.ARTIST_AZ -> stringResource(R.string.sort_artist_az)
                            LibrarySort.DATE_ADDED -> stringResource(R.string.sort_date_added)
                        }
                        FilterChip(
                            selected = uiState.librarySort == sort,
                            onClick = { onSelectLibrarySort(sort) },
                            label = { Text(label) },
                            modifier = Modifier.testTag("songs_sort_${sort.name.lowercase()}"),
                        )
                    }
                }

                IconButton(
                    onClick = onToggleViewMode,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("songs_view_mode_toggle"),
                ) {
                    Icon(
                        imageVector = if (uiState.libraryViewMode == LibraryViewMode.LIST) {
                            Icons.Rounded.GridView
                        } else {
                            Icons.AutoMirrored.Rounded.ViewList
                        },
                        contentDescription = stringResource(R.string.cd_toggle_view_mode),
                    )
                }
            }
        }

        if (uiState.showFoldersInSongsTab || uiState.libraryFilter == LibraryFilter.LOCAL) {
            LocalScanStatusCard(
                hasPermission = uiState.hasLocalAudioPermission,
                isScanning = uiState.isScanningLocalAudio,
                localCount = uiState.localTrackIds.size,
                folderCount = uiState.localFolders.size,
                errorMessage = uiState.lastLocalScanMessage,
                onScanClick = onRequestLocalScan,
            )
        }

        if (uiState.showFoldersInSongsTab) {
            FoldersContent(
                folders = uiState.localFolders,
                selectedFolderPath = uiState.selectedFolderPath,
                currentTrackId = currentTrackId,
                onSelectFolder = onSelectFolder,
                onPlayTrack = onPlayTrack,
                onOpenTrackDetail = onOpenTrackDetail,
            )
        } else {
            val songs = uiState.filteredSortedSongs
            if (songs.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.empty_filtered_songs),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.testTag("songs_empty_state"),
                    )
                }
            } else if (uiState.libraryViewMode == LibraryViewMode.GRID) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(if (isWide) 3 else 2),
                    contentPadding = PaddingValues(start = 8.dp, end = 16.dp, top = 6.dp, bottom = 92.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(songs, key = { it.id }) { track ->
                        SongGridCard(
                            track = track,
                            isCurrent = track.id == currentTrackId,
                            isDownloaded = track.id in uiState.downloadedTrackIds,
                            onClick = { onPlayTrack(track, songs) },
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(end = 12.dp, bottom = 92.dp),
                ) {
                    items(songs, key = { it.id }) { track ->
                        TrackRowItem(
                            track = track,
                            isCurrent = track.id == currentTrackId,
                            isDownloaded = track.id in uiState.downloadedTrackIds,
                            downloadProgressPercent = uiState.downloadProgressByTrackId[track.id],
                            onClick = { onPlayTrack(track, songs) },
                            onDownloadClick = { onToggleTrackDownload(track) },
                            onPlayNext = { onPlayNext(track) },
                            onAddToQueue = { onAddToQueue(track) },
                            onStartRadio = if (!track.isPodcastEpisode) ({ onStartRadio(track) }) else null,
                            onMoreClick = { onOpenTrackDetail(track.id) },
                            modifier = Modifier.testTag("songs_track_${track.id}"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalScanStatusCard(
    hasPermission: Boolean,
    isScanning: Boolean,
    localCount: Int,
    folderCount: Int,
    errorMessage: String?,
    onScanClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.local_scan_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = if (!hasPermission) {
                            stringResource(R.string.local_scan_permission_needed)
                        } else {
                            stringResource(R.string.local_scan_summary_fmt, localCount, folderCount)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (hasPermission) {
                    OutlinedButton(
                        onClick = onScanClick,
                        enabled = !isScanning,
                        modifier = Modifier.testTag("local_rescan_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp).padding(end = 4.dp),
                        )
                        Text(stringResource(R.string.action_rescan_local))
                    }
                } else {
                    Button(
                        onClick = onScanClick,
                        enabled = !isScanning,
                        modifier = Modifier.testTag("local_scan_permission_button"),
                    ) {
                        Text(stringResource(R.string.action_scan_local))
                    }
                }
            }

            if (isScanning) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    text = stringResource(R.string.local_scan_in_progress),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (!errorMessage.isNullOrBlank()) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun FoldersContent(
    folders: List<LocalFolderGroup>,
    selectedFolderPath: String?,
    currentTrackId: String?,
    onSelectFolder: (String?) -> Unit,
    onPlayTrack: (UiTrack, List<UiTrack>?) -> Unit,
    onOpenTrackDetail: (String) -> Unit,
) {
    val activeFolder = selectedFolderPath?.let { path ->
        folders.firstOrNull { it.folderPath == path }
    }

    if (activeFolder != null) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(end = 12.dp, bottom = 92.dp),
        ) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = { onSelectFolder(null) },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = activeFolder.folderName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = activeFolder.folderPath,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            items(activeFolder.tracks, key = { it.id }) { track ->
                TrackRowItem(
                    track = track,
                    isCurrent = track.id == currentTrackId,
                    onClick = { onPlayTrack(track, activeFolder.tracks) },
                    onMoreClick = { onOpenTrackDetail(track.id) },
                )
            }
        }
    } else if (folders.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.local_folders_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 8.dp, end = 16.dp, bottom = 92.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(folders, key = { it.folderPath }) { folder ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onSelectFolder(folder.folderPath) }
                        .testTag("folder_card_${folder.folderName}"),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Folder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(32.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = folder.folderName,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(
                                    R.string.folder_summary_fmt,
                                    folder.trackCount,
                                    formatSeconds(folder.totalDurationSeconds),
                                ),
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

@Composable
private fun SongGridCard(
    track: UiTrack,
    isCurrent: Boolean,
    isDownloaded: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .testTag("song_grid_card_${track.id}")
            .padding(4.dp),
    ) {
        ArtworkView(
            artworkRes = track.artworkRes,
            artworkUrl = track.artworkUrl,
            contentDescription = stringResource(R.string.cd_album_artwork, track.title),
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
            shape = RoundedCornerShape(10.dp),
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = track.title,
            style = MaterialTheme.typography.titleSmall,
            color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = if (track.isMetadataOnly) {
                "${track.artistName} · ${stringResource(R.string.metadata_only_badge)}"
            } else if (isDownloaded) {
                "${track.artistName} · Offline"
            } else {
                track.artistName
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (track.isMetadataOnly) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PlaylistsContent(
    playlists: List<UiPlaylist>,
    isWide: Boolean,
    onOpenPlaylist: (String) -> Unit,
    onCreatePlaylist: () -> Unit,
    onImportFile: () -> Unit,
    onOpenImportLink: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AssistChip(
                onClick = onCreatePlaylist,
                leadingIcon = { Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp)) },
                label = { Text(stringResource(R.string.action_new_playlist)) },
                modifier = Modifier.testTag("playlists_new_chip"),
            )
            AssistChip(
                onClick = onImportFile,
                leadingIcon = { Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp)) },
                label = { Text(stringResource(R.string.action_import_file)) },
                modifier = Modifier.testTag("playlists_import_file_chip"),
            )
            AssistChip(
                onClick = onOpenImportLink,
                leadingIcon = { Icon(Icons.Rounded.Link, contentDescription = null, modifier = Modifier.size(18.dp)) },
                label = { Text(stringResource(R.string.action_import_link)) },
                modifier = Modifier.testTag("playlists_import_link_chip"),
            )
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(if (isWide) 3 else 2),
            contentPadding = PaddingValues(start = 8.dp, end = 16.dp, bottom = 92.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(playlists, key = { it.id }) { playlist ->
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onOpenPlaylist(playlist.id) }
                        .testTag("playlist_card_${playlist.id}")
                        .padding(4.dp),
                ) {
                    ArtworkView(
                        artworkRes = playlist.artworkRes,
                        artworkUrl = playlist.tracks.firstOrNull()?.artworkUrl,
                        contentDescription = playlist.title,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1f),
                        shape = RoundedCornerShape(10.dp),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = playlist.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(R.string.track_count_label, playlist.tracks.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ArtistsContent(
    artists: List<UiArtist>,
    isWide: Boolean,
    onOpenArtist: (String) -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(if (isWide) 3 else 2),
        contentPadding = PaddingValues(start = 8.dp, end = 16.dp, bottom = 92.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(artists, key = { it.id }) { artist ->
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onOpenArtist(artist.id) }
                    .testTag("artist_card_${artist.id}")
                    .padding(4.dp),
            ) {
                ArtworkView(
                    artworkRes = artist.artworkRes,
                    artworkUrl = artist.artworkUrl,
                    contentDescription = stringResource(R.string.cd_artist_artwork, artist.name),
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f),
                    shape = CircleShape,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = artist.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = artist.monthlyListenersLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun AlbumsContent(
    albums: List<UiAlbum>,
    isWide: Boolean,
    onOpenAlbum: (String) -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(if (isWide) 3 else 2),
        contentPadding = PaddingValues(start = 8.dp, end = 16.dp, bottom = 92.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(albums, key = { it.id }) { album ->
            AlbumGridCard(album = album, onClick = { onOpenAlbum(album.id) })
        }
    }
}

private enum class FeaturedFilter {
    ALL,
    MIXES,
    PLAYLISTS,
    ALBUMS,
    TRACKS,
    UPLOADS,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeaturedContent(
    sections: List<UiFeaturedSection>,
    featuredStatus: CatalogSyncStatus,
    moodChips: List<com.example.data.remote.InnerTubeMoodChip>,
    selectedMoodChipId: String?,
    uploadTracks: List<UiTrack>,
    uploadsStatus: CatalogSyncStatus,
    uploadsSignInRequired: Boolean,
    fallbackAlbums: List<UiAlbum>,
    fallbackPlaylists: List<UiPlaylist>,
    fallbackTracks: List<UiTrack>,
    currentTrackId: String?,
    downloadedTrackIds: Set<String>,
    downloadProgressByTrackId: Map<String, Int>,
    onRefresh: () -> Unit,
    onSelectMoodChip: (String?) -> Unit,
    onRefreshUploads: () -> Unit,
    onOpenAccountSettings: () -> Unit,
    onOpenAlbum: (String) -> Unit,
    onOpenPlaylist: (UiPlaylist) -> Unit,
    onPlayTrack: (UiTrack, List<UiTrack>) -> Unit,
    onToggleDownload: (UiTrack) -> Unit,
    onPlayNext: (UiTrack) -> Unit,
    onAddToQueue: (UiTrack) -> Unit,
    onStartRadio: (UiTrack) -> Unit,
    onOpenTrackDetail: (String) -> Unit,
) {
    var selectedFilter by rememberSaveable { mutableStateOf(FeaturedFilter.ALL) }

    val effectiveSections = if (sections.isNotEmpty()) {
        sections
    } else {
        listOf(
            UiFeaturedSection(
                id = "featured_local_playlists",
                title = stringResource(R.string.tab_playlists),
                kind = FeaturedSectionKind.PLAYLISTS,
                playlists = fallbackPlaylists,
            ),
            UiFeaturedSection(
                id = "featured_local_albums",
                title = stringResource(R.string.tab_albums),
                kind = FeaturedSectionKind.ALBUMS,
                albums = fallbackAlbums,
            ),
            UiFeaturedSection(
                id = "featured_local_tracks",
                title = stringResource(R.string.tab_songs),
                kind = FeaturedSectionKind.TRACKS,
                tracks = fallbackTracks,
            ),
        )
    }

    val filteredSections = effectiveSections.filter { section ->
        when (selectedFilter) {
            FeaturedFilter.ALL -> true
            FeaturedFilter.MIXES -> section.isMixSection
            FeaturedFilter.PLAYLISTS -> section.kind == FeaturedSectionKind.PLAYLISTS
            FeaturedFilter.ALBUMS -> section.kind == FeaturedSectionKind.ALBUMS
            FeaturedFilter.TRACKS -> section.kind == FeaturedSectionKind.TRACKS
            FeaturedFilter.UPLOADS -> false
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("featured_list"),
        contentPadding = PaddingValues(start = 8.dp, end = 16.dp, bottom = 92.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        val statusText = when (featuredStatus) {
                            is CatalogSyncStatus.LiveBackend -> stringResource(R.string.featured_status_live)
                            CatalogSyncStatus.Loading -> stringResource(R.string.search_status_loading)
                            else -> stringResource(R.string.featured_status_offline)
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(horizontal = 12.dp, vertical = 5.dp)
                                .testTag("featured_status_badge"),
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Text(
                            text = stringResource(R.string.discovery_audio_first_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }

                IconButton(
                    onClick = {
                        if (selectedFilter == FeaturedFilter.UPLOADS) onRefreshUploads() else onRefresh()
                    },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("featured_refresh_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = stringResource(R.string.cd_refresh_featured),
                    )
                }
            }

            if (featuredStatus == CatalogSyncStatus.Loading || uploadsStatus == CatalogSyncStatus.Loading) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val filterChips = listOf(
                    FeaturedFilter.ALL to stringResource(R.string.featured_filter_all),
                    FeaturedFilter.MIXES to stringResource(R.string.featured_filter_mixes),
                    FeaturedFilter.PLAYLISTS to stringResource(R.string.featured_filter_playlists),
                    FeaturedFilter.ALBUMS to stringResource(R.string.featured_filter_albums),
                    FeaturedFilter.TRACKS to stringResource(R.string.featured_filter_tracks),
                    FeaturedFilter.UPLOADS to stringResource(R.string.featured_filter_uploads),
                )
                filterChips.forEach { (filter, label) ->
                    FilterChip(
                        selected = selectedFilter == filter,
                        onClick = {
                            selectedFilter = filter
                            if (filter == FeaturedFilter.UPLOADS) {
                                onRefreshUploads()
                            }
                        },
                        label = { Text(label) },
                        modifier = Modifier.testTag("featured_filter_${filter.name.lowercase()}"),
                    )
                }
            }

            if (selectedFilter != FeaturedFilter.UPLOADS && moodChips.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .testTag("discovery_mood_chips_row"),
                ) {
                    item(key = "mood_all") {
                        FilterChip(
                            selected = selectedMoodChipId == null,
                            onClick = { onSelectMoodChip(null) },
                            label = { Text(stringResource(R.string.discovery_mood_all)) },
                            modifier = Modifier.testTag("discovery_mood_chip_all"),
                        )
                    }
                    items(moodChips, key = { it.id }) { chip ->
                        FilterChip(
                            selected = selectedMoodChipId == chip.id,
                            onClick = { onSelectMoodChip(chip.id) },
                            label = { Text(chip.label) },
                            modifier = Modifier.testTag("discovery_mood_chip_${chip.id}"),
                        )
                    }
                }
            }
        }

        if (selectedFilter == FeaturedFilter.UPLOADS) {
            item(key = "uploads_header") {
                Text(
                    text = stringResource(R.string.discovery_uploads_heading),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            if (uploadsSignInRequired) {
                item(key = "uploads_sign_in") {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("uploads_sign_in_card"),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.discovery_uploads_sign_in_prompt),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(
                                onClick = onOpenAccountSettings,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("uploads_open_account_button"),
                            ) {
                                Text(stringResource(R.string.discovery_uploads_sign_in_cta))
                            }
                        }
                    }
                }
            } else if (uploadTracks.isEmpty() && uploadsStatus != CatalogSyncStatus.Loading) {
                item(key = "uploads_empty") {
                    Text(
                        text = stringResource(R.string.discovery_uploads_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                }
            } else {
                items(uploadTracks, key = { "upload_${it.id}" }) { track ->
                    TrackRowItem(
                        track = track,
                        isCurrent = track.id == currentTrackId,
                        isDownloaded = track.id in downloadedTrackIds,
                        downloadProgressPercent = downloadProgressByTrackId[track.id],
                        showDuration = true,
                        onClick = { onPlayTrack(track, uploadTracks) },
                        onDownloadClick = { onToggleDownload(track) },
                        onPlayNext = { onPlayNext(track) },
                        onAddToQueue = { onAddToQueue(track) },
                        onStartRadio = { onStartRadio(track) },
                        onMoreClick = { onOpenTrackDetail(track.id) },
                        modifier = Modifier.testTag("upload_track_${track.id}"),
                    )
                }
            }
        } else if (filteredSections.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.featured_empty_msg),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
        } else {
            filteredSections.forEach { section ->
                item(key = "header_${section.id}") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 4.dp),
                    ) {
                        Text(
                            text = section.title,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (section.isMixSection) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                            ) {
                                Text(
                                    text = stringResource(R.string.discovery_mix_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }

                when (section.kind) {
                    FeaturedSectionKind.PLAYLISTS -> {
                        item(key = "row_${section.id}") {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                items(section.playlists, key = { "${section.id}_${it.id}" }) { playlist ->
                                    Column(
                                        modifier = Modifier
                                            .width(154.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable { onOpenPlaylist(playlist) }
                                            .testTag("featured_playlist_${playlist.id}")
                                            .padding(4.dp),
                                    ) {
                                        ArtworkView(
                                            artworkRes = playlist.artworkRes,
                                            artworkUrl = playlist.artworkUrl ?: playlist.tracks.firstOrNull()?.artworkUrl,
                                            contentDescription = playlist.title,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .aspectRatio(1f),
                                            shape = RoundedCornerShape(10.dp),
                                        )
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = playlist.title,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = playlist.subtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    FeaturedSectionKind.ALBUMS -> {
                        item(key = "row_${section.id}") {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                items(section.albums, key = { "${section.id}_${it.id}" }) { album ->
                                    AlbumGridCard(
                                        album = album,
                                        onClick = { onOpenAlbum(album.id) },
                                        modifier = Modifier.width(148.dp),
                                    )
                                }
                            }
                        }
                    }

                    FeaturedSectionKind.TRACKS -> {
                        items(section.tracks, key = { "${section.id}_${it.id}" }) { track ->
                            TrackRowItem(
                                track = track,
                                isCurrent = track.id == currentTrackId,
                                isDownloaded = track.id in downloadedTrackIds,
                                downloadProgressPercent = downloadProgressByTrackId[track.id],
                                showDuration = false,
                                onClick = { onPlayTrack(track, section.tracks) },
                                onDownloadClick = { onToggleDownload(track) },
                                onPlayNext = { onPlayNext(track) },
                                onAddToQueue = { onAddToQueue(track) },
                                onStartRadio = if (!track.isPodcastEpisode) ({ onStartRadio(track) }) else null,
                                onMoreClick = { onOpenTrackDetail(track.id) },
                                modifier = Modifier.testTag("featured_track_${track.id}"),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PodcastsContent(
    shows: List<UiPodcastShow>,
    episodes: List<UiPodcastEpisode>,
    searchQuery: String,
    searchStatus: CatalogSyncStatus,
    downloadedTrackIds: Set<String>,
    downloadProgressByTrackId: Map<String, Int>,
    onSearchQueryChange: (String) -> Unit,
    onSubmitSearch: (String) -> Unit,
    onOpenShow: (String) -> Unit,
    onPlayEpisode: (UiPodcastEpisode) -> Unit,
    onTogglePlayed: (UiPodcastEpisode) -> Unit,
    onDownloadEpisode: (UiPodcastEpisode) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 8.dp, end = 16.dp, bottom = 92.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchQueryChange,
                singleLine = true,
                placeholder = { Text(stringResource(R.string.podcasts_search_hint)) },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { onSearchQueryChange("") }) {
                            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cd_clear_search))
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSubmitSearch(searchQuery) }),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("podcasts_search_input"),
            )
            Spacer(modifier = Modifier.height(6.dp))
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                val badge = when (searchStatus) {
                    is CatalogSyncStatus.LiveBackend -> stringResource(R.string.podcasts_status_live)
                    CatalogSyncStatus.Loading -> stringResource(R.string.search_status_loading)
                    else -> stringResource(R.string.podcasts_status_offline)
                }
                Text(
                    text = badge,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                )
            }
        }

        if (shows.isEmpty() && episodes.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.podcasts_empty_msg),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
        }

        if (shows.isNotEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.podcasts_shows_heading),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            items(shows, key = { it.id }) { show ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onOpenShow(show.id) }
                        .testTag("podcast_show_card_${show.id}"),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ArtworkView(
                            artworkRes = show.artworkRes,
                            artworkUrl = show.artworkUrl,
                            contentDescription = show.title,
                            modifier = Modifier.size(62.dp),
                            shape = RoundedCornerShape(10.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = show.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (show.isSubscribed) {
                                    Surface(
                                        shape = RoundedCornerShape(4.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.podcast_subscribed),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                            }
                            Text(
                                text = "${show.host} · ${stringResource(R.string.episode_count_label, show.episodeCount)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (show.latestEpisodeTitle.isNotBlank()) {
                                Text(
                                    text = show.latestEpisodeTitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (episodes.isNotEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.podcasts_episodes_heading),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            items(episodes, key = { it.id }) { ep ->
                PodcastEpisodeCardRow(
                    episode = ep,
                    isDownloaded = ep.id in downloadedTrackIds,
                    downloadProgressPercent = downloadProgressByTrackId[ep.id],
                    onPlay = { onPlayEpisode(ep) },
                    onTogglePlayed = { onTogglePlayed(ep) },
                    onDownload = { onDownloadEpisode(ep) },
                )
            }
        }
    }
}

@Composable
private fun PodcastEpisodeCardRow(
    episode: UiPodcastEpisode,
    isDownloaded: Boolean,
    downloadProgressPercent: Int?,
    onPlay: () -> Unit,
    onTogglePlayed: () -> Unit,
    onDownload: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onPlay)
            .testTag("podcast_episode_${episode.id}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ArtworkView(
                    artworkRes = episode.artworkRes,
                    artworkUrl = episode.artworkUrl,
                    contentDescription = episode.title,
                    modifier = Modifier.size(52.dp),
                    shape = RoundedCornerShape(8.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = episode.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = buildString {
                        append(episode.showTitle)
                        episode.publishedLabel?.takeIf { it.isNotBlank() }?.let {
                            append(" · ")
                            append(it)
                        }
                        append(" · ")
                        append(episode.formattedDuration)
                    }
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (episode.isMetadataOnly) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                        ) {
                            Text(
                                text = stringResource(R.string.metadata_only_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                    .testTag("podcast_metadata_only_badge_${episode.id}"),
                            )
                        }
                    }
                }
                IconButton(
                    onClick = onTogglePlayed,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("podcast_played_toggle_${episode.id}"),
                ) {
                    Icon(
                        imageVector = if (episode.isPlayed) {
                            Icons.Rounded.CheckCircle
                        } else {
                            Icons.Rounded.RadioButtonUnchecked
                        },
                        contentDescription = stringResource(
                            if (episode.isPlayed) R.string.podcast_mark_unplayed else R.string.podcast_mark_played,
                        ),
                        tint = if (episode.isPlayed) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                if (!episode.isMetadataOnly) {
                    IconButton(
                        onClick = onDownload,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("podcast_download_${episode.id}"),
                    ) {
                        Icon(
                            imageVector = if (isDownloaded) {
                                Icons.Rounded.DownloadDone
                            } else {
                                Icons.Rounded.DownloadForOffline
                            },
                            contentDescription = stringResource(R.string.action_download),
                            tint = if (isDownloaded) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
            if (downloadProgressPercent != null) {
                LinearProgressIndicator(
                    progress = { (downloadProgressPercent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (episode.resumePositionMs > 0L && !episode.isPlayed) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LinearProgressIndicator(
                        progress = { episode.progressFraction },
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = stringResource(
                            R.string.podcast_resume_label,
                            formatSeconds((episode.resumePositionMs / 1000L).toInt()),
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PodcastShowDetailSheetContent(
    show: UiPodcastShow,
    episodes: List<UiPodcastEpisode>,
    isLoading: Boolean,
    downloadedTrackIds: Set<String>,
    downloadProgressByTrackId: Map<String, Int>,
    onToggleSubscribe: () -> Unit,
    onToggleAutoDownload: () -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onShareShow: () -> Unit,
    onPlayEpisode: (UiPodcastEpisode) -> Unit,
    onTogglePlayed: (UiPodcastEpisode) -> Unit,
    onDownloadEpisode: (UiPodcastEpisode) -> Unit,
) {
    val speedOptions = listOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ArtworkView(
                    artworkRes = show.artworkRes,
                    artworkUrl = show.artworkUrl,
                    contentDescription = show.title,
                    modifier = Modifier.size(72.dp),
                    shape = RoundedCornerShape(12.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = show.title, style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = show.host,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = onShareShow,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("podcast_share_show_button"),
                ) {
                    Icon(Icons.Rounded.Share, contentDescription = stringResource(R.string.cd_share))
                }
            }
            if (!show.description.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = show.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = show.isSubscribed,
                    onClick = onToggleSubscribe,
                    label = {
                        Text(
                            stringResource(
                                if (show.isSubscribed) R.string.podcast_subscribed else R.string.podcast_subscribe,
                            ),
                        )
                    },
                    modifier = Modifier.testTag("podcast_subscribe_chip"),
                )
                FilterChip(
                    selected = show.autoDownloadEnabled,
                    onClick = onToggleAutoDownload,
                    label = { Text(stringResource(R.string.podcast_auto_download)) },
                    modifier = Modifier.testTag("podcast_auto_download_chip"),
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.podcast_speed_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                speedOptions.forEach { sp ->
                    FilterChip(
                        selected = kotlin.math.abs(show.preferredSpeed - sp) < 0.03f,
                        onClick = { onSelectSpeed(sp) },
                        label = { Text(stringResource(R.string.speed_pill_fmt, sp)) },
                        modifier = Modifier.testTag("podcast_speed_chip_${sp}"),
                    )
                }
            }
            if (isLoading) {
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
        items(episodes, key = { it.id }) { ep ->
            PodcastEpisodeCardRow(
                episode = ep,
                isDownloaded = ep.id in downloadedTrackIds,
                downloadProgressPercent = downloadProgressByTrackId[ep.id],
                onPlay = { onPlayEpisode(ep) },
                onTogglePlayed = { onTogglePlayed(ep) },
                onDownload = { onDownloadEpisode(ep) },
            )
        }
    }
}

@Composable
private fun ListeningStatsSheetContent(
    stats: ListeningStatsSnapshot,
    onPlayRecentTrack: (String) -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                text = stringResource(R.string.stats_sheet_title),
                style = MaterialTheme.typography.titleLarge,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(
                    R.string.stats_plays_minutes_fmt,
                    stats.totalPlays,
                    stats.totalListenedMinutes,
                ),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("stats_totals_text"),
            )
        }

        if (stats.totalPlays == 0 && stats.recentHistory.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.stats_empty_msg),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
        } else {
            if (stats.topTracks.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.stats_top_tracks),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                items(stats.topTracks.take(5), key = { "top_t_${it.trackId}" }) { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onPlayRecentTrack(item.trackId) }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = item.artistName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = "${item.playCount}x",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            if (stats.topArtists.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.stats_top_artists),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                items(stats.topArtists.take(5), key = { "top_a_${it.artistName}" }) { artist ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp, horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = artist.artistName,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "${artist.playCount}x · ${(artist.totalSeconds / 60).coerceAtLeast(1)}m",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            if (stats.recentHistory.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.stats_recent_history),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                items(stats.recentHistory.take(15), key = { "hist_${it.id}" }) { entry ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onPlayRecentTrack(entry.trackId) }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = entry.title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = entry.artistName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = formatSeconds(entry.listenedSeconds),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun AlbumGridCard(
    album: UiAlbum,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .testTag("album_card_${album.id}")
            .padding(4.dp),
    ) {
        ArtworkView(
            artworkRes = album.artworkRes,
            artworkUrl = album.artworkUrl,
            contentDescription = stringResource(R.string.cd_album_artwork, album.title),
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
            shape = RoundedCornerShape(10.dp),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = album.title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "${album.year}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun libraryTabLabel(tab: LibraryTab): String = when (tab) {
    LibraryTab.QUICK_PICKS -> stringResource(R.string.tab_quick_picks)
    LibraryTab.SONGS -> stringResource(R.string.tab_songs)
    LibraryTab.PLAYLISTS -> stringResource(R.string.tab_playlists)
    LibraryTab.ARTISTS -> stringResource(R.string.tab_artists)
    LibraryTab.ALBUMS -> stringResource(R.string.tab_albums)
    LibraryTab.FEATURED -> stringResource(R.string.tab_featured)
    LibraryTab.PODCASTS -> stringResource(R.string.tab_podcasts)
}

private fun libraryTabIcon(tab: LibraryTab) = when (tab) {
    LibraryTab.QUICK_PICKS -> Icons.Rounded.AutoAwesome
    LibraryTab.SONGS -> Icons.Rounded.MusicNote
    LibraryTab.PLAYLISTS -> Icons.Rounded.PlaylistPlay
    LibraryTab.ARTISTS -> Icons.Rounded.Person
    LibraryTab.ALBUMS -> Icons.Rounded.Album
    LibraryTab.FEATURED -> Icons.Rounded.Explore
    LibraryTab.PODCASTS -> Icons.Rounded.Podcasts
}
