package com.example

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.example.data.local.LocalAudioMetadataFormatter
import com.example.data.local.LocalAudioScanner
import com.example.data.playlist.ShareUtils
import com.example.playback.BatteryOptimizationHelper
import com.example.ui.components.AddToPlaylistDialog
import com.example.ui.components.AudioOutputPickerSheet
import com.example.ui.components.CreateOrRenamePlaylistDialog
import com.example.ui.components.FullPlayerOverlay
import com.example.ui.components.MiniPlayerBar
import com.example.ui.components.PlaylistImportDialog
import com.example.ui.model.SettingsTab
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiTrack
import com.example.ui.navigation.AlbumDetailRoute
import com.example.ui.navigation.ArtistDetailRoute
import com.example.ui.navigation.DeepLinkAction
import com.example.ui.navigation.DeepLinkRouter
import com.example.ui.navigation.DiagnosticsRoute
import com.example.ui.navigation.LicensesRoute
import com.example.ui.navigation.MainLibraryRoute
import com.example.ui.navigation.PlaylistDetailRoute
import com.example.ui.navigation.SearchRoute
import com.example.ui.navigation.SettingsRoute
import com.example.ui.navigation.TrackDetailRoute
import com.example.ui.screens.AlbumDetailScreen
import com.example.ui.screens.ArtistDetailScreen
import com.example.ui.screens.DiagnosticsScreen
import com.example.ui.screens.LicensesScreen
import com.example.ui.screens.MainLibraryScreen
import com.example.ui.screens.PlaylistDetailScreen
import com.example.ui.screens.SearchScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.TrackDetailScreen
import com.example.ui.theme.CadenceTheme
import com.example.ui.viewmodel.CadenceShellViewModel
import com.example.updater.ReleaseUpdater
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var incomingDeepLink by mutableStateOf<DeepLinkAction?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
        )
        handleIncomingIntent(intent)
        setContent {
            val viewModel: CadenceShellViewModel = viewModel()
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()

            CadenceTheme(dynamicColor = uiState.dynamicColorEnabled) {
                CadenceAppShell(
                    viewModel = viewModel,
                    incomingDeepLink = incomingDeepLink,
                    onConsumeIncomingDeepLink = { incomingDeepLink = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val parsed = DeepLinkRouter.parseIntent(intent)
        if (parsed != null) {
            incomingDeepLink = parsed
        }
    }
}

@Composable
fun CadenceAppShell(
    viewModel: CadenceShellViewModel,
    incomingDeepLink: DeepLinkAction? = null,
    onConsumeIncomingDeepLink: () -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var showCreatePlaylistDialog by remember { mutableStateOf(false) }
    var addToPlaylistTargetTrack by remember { mutableStateOf<UiTrack?>(null) }
    var pendingExportPlaylist by remember { mutableStateOf<UiPlaylist?>(null) }

    fun showMessage(text: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(text)
        }
    }

    LaunchedEffect(incomingDeepLink) {
        val action = incomingDeepLink ?: return@LaunchedEffect
        viewModel.collapseFullPlayer()
        when (action) {
            is DeepLinkAction.OpenTrack -> {
                viewModel.hydrateTrackDetail(action.trackId)
                navController.navigate(TrackDetailRoute(action.trackId))
            }
            is DeepLinkAction.OpenAlbum -> {
                viewModel.hydrateAlbumDetail(action.albumId)
                navController.navigate(AlbumDetailRoute(action.albumId))
            }
            is DeepLinkAction.OpenArtist -> {
                viewModel.hydrateArtistDetail(action.artistId)
                navController.navigate(ArtistDetailRoute(action.artistId))
            }
            is DeepLinkAction.OpenPlaylist -> {
                if (viewModel.findPlaylist(action.playlistId) != null) {
                    navController.navigate(PlaylistDetailRoute(action.playlistId))
                } else {
                    val listId = action.playlistId.removePrefix("ytm:")
                    viewModel.openImportSheet("https://music.youtube.com/playlist?list=$listId")
                }
            }
            is DeepLinkAction.ImportLink -> {
                viewModel.openImportSheet(action.url)
            }
            is DeepLinkAction.OpenSearch -> {
                action.query?.takeIf { it.isNotBlank() }?.let { query ->
                    viewModel.submitSearch(query)
                }
                navController.navigate(SearchRoute)
            }
            is DeepLinkAction.AuthCallback -> {
                viewModel.handleBrowserAuthCallback(action)
                navController.navigate(SettingsRoute(initialTab = SettingsTab.ACCOUNT.name)) {
                    launchSingleTop = true
                }
            }
        }
        onConsumeIncomingDeepLink()
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Playback continues cleanly even if notification permission is denied.
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.refreshAudioPermissionState()
        if (granted) {
            viewModel.scanLocalAudio()
        } else {
            showMessage(context.getString(R.string.local_scan_permission_needed))
        }
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    viewModel.connectPlayback()
                    viewModel.refreshAudioPermissionState()
                    viewModel.refreshBatteryOptimizationStatus()
                }
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.refreshBatteryOptimizationStatus()
                    viewModel.onAppResumedFromBrowserAuth()
                }
                Lifecycle.Event.ON_STOP -> viewModel.disconnectPlayback()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val exportBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportBackupToUri(uri, context.contentResolver)
        }
    }

    val restoreBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.restoreBackupFromUri(uri, context.contentResolver)
        }
    }

    val importPlaylistFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            val fileName = resolveDocumentDisplayName(context.contentResolver, uri)
            viewModel.startImportFromFileUri(uri, fileName, context.contentResolver)
        }
    }

    val exportM3uLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("audio/x-mpegurl"),
    ) { uri ->
        val playlist = pendingExportPlaylist
        pendingExportPlaylist = null
        if (uri != null && playlist != null) {
            viewModel.exportPlaylistToUri(playlist, formatM3u = true, uri = uri, contentResolver = context.contentResolver) { result ->
                result.onSuccess {
                    showMessage(context.getString(R.string.playlist_export_success_fmt, "${playlist.title}.m3u8"))
                }.onFailure { err ->
                    showMessage(context.getString(R.string.playlist_export_failed_fmt, err.message ?: "Error"))
                }
            }
        }
    }

    val exportJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val playlist = pendingExportPlaylist
        pendingExportPlaylist = null
        if (uri != null && playlist != null) {
            viewModel.exportPlaylistToUri(playlist, formatM3u = false, uri = uri, contentResolver = context.contentResolver) { result ->
                result.onSuccess {
                    showMessage(context.getString(R.string.playlist_export_success_fmt, "${playlist.title}.json"))
                }.onFailure { err ->
                    showMessage(context.getString(R.string.playlist_export_failed_fmt, err.message ?: "Error"))
                }
            }
        }
    }

    val voiceSearchLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (spoken.isNotEmpty()) {
                viewModel.submitSearch(spoken)
            }
        }
    }

    val exportDiagnosticsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportDiagnosticsToUri(uri, context.contentResolver) { result ->
                result.onSuccess {
                    showMessage(context.getString(R.string.diagnostics_export_success))
                }.onFailure { err ->
                    showMessage(
                        context.getString(
                            R.string.diagnostics_export_failed,
                            err.message ?: "Error",
                        ),
                    )
                }
            }
        }
    }

    val reducedMotion = remember(context) {
        runCatching {
            android.provider.Settings.Global.getFloat(
                context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                1.0f,
            ) == 0f
        }.getOrDefault(false)
    }

    LaunchedEffect(uiState.playbackError) {
        val err = uiState.playbackError ?: return@LaunchedEffect
        if (!uiState.isFullPlayerExpanded) {
            showMessage(err.userMessage)
        }
    }

    LaunchedEffect(uiState.userNoticeMessage) {
        val notice = uiState.userNoticeMessage ?: return@LaunchedEffect
        showMessage(notice)
        viewModel.clearUserNotice()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                uiState.currentTrack?.let { current ->
                    MiniPlayerBar(
                        track = current,
                        isPlaying = uiState.isPlaying,
                        progressSeconds = uiState.progressSeconds,
                        isLiked = current.id in uiState.likedTrackIds,
                        onExpand = { viewModel.expandFullPlayer() },
                        onTogglePlayPause = { viewModel.togglePlayPause() },
                        onNext = { viewModel.skipNext() },
                        onPrevious = { viewModel.skipPrevious() },
                        onToggleLike = { viewModel.toggleLike(current.id) },
                        accentColor = uiState.playerAccentColor,
                        reducedMotion = reducedMotion,
                    )
                }
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = innerPadding.calculateBottomPadding()),
            ) {
                NavHost(
                    navController = navController,
                    startDestination = MainLibraryRoute(),
                    modifier = Modifier.fillMaxWidth().weight(1f),
                ) {
                    composable<MainLibraryRoute> {
                        MainLibraryScreen(
                            uiState = uiState,
                            onSelectTab = viewModel::selectLibraryTab,
                            onOpenSettings = { navController.navigate(SettingsRoute()) },
                            onOpenSearch = { navController.navigate(SearchRoute) },
                            onPlayTrack = { track, ctx -> viewModel.playTrack(track, ctx) },
                            onShuffleAll = { viewModel.shuffleAll() },
                            onOpenAlbum = { albumId ->
                                navController.navigate(AlbumDetailRoute(albumId))
                            },
                            onOpenArtist = { artistId ->
                                navController.navigate(ArtistDetailRoute(artistId))
                            },
                            onOpenPlaylist = { playlistId ->
                                navController.navigate(PlaylistDetailRoute(playlistId))
                            },
                            onOpenTrackDetail = { trackId ->
                                navController.navigate(TrackDetailRoute(trackId))
                            },
                            onCreatePlaylist = { showCreatePlaylistDialog = true },
                            onOpenImportLink = { viewModel.openImportSheet() },
                            onImportPlaylistFile = {
                                importPlaylistFileLauncher.launch(
                                    arrayOf(
                                        "audio/x-mpegurl",
                                        "audio/mpegurl",
                                        "application/vnd.apple.mpegurl",
                                        "application/json",
                                        "text/plain",
                                        "*/*",
                                    ),
                                )
                            },
                            onSelectLibraryFilter = viewModel::setLibraryFilter,
                            onSelectLibrarySort = viewModel::setLibrarySort,
                            onToggleLibraryViewMode = viewModel::toggleLibraryViewMode,
                            onToggleShowFolders = viewModel::setShowFoldersInSongsTab,
                            onSelectFolder = viewModel::selectLocalFolder,
                            onToggleOfflineMode = viewModel::setOfflineModeEnabled,
                            onRequestLocalScan = {
                                if (LocalAudioScanner.hasAudioReadPermission(context)) {
                                    viewModel.scanLocalAudio()
                                } else {
                                    audioPermissionLauncher.launch(
                                        LocalAudioMetadataFormatter.requiredAudioPermission(),
                                    )
                                }
                            },
                            onToggleTrackDownload = { track ->
                                val wasDownloaded = track.id in uiState.downloadedTrackIds
                                viewModel.toggleTrackDownload(track)
                                showMessage(
                                    context.getString(
                                        if (wasDownloaded) {
                                            R.string.download_removed_msg
                                        } else {
                                            R.string.download_started_msg
                                        },
                                        track.title,
                                    ),
                                )
                            },
                            onPlayNext = { track ->
                                viewModel.playNext(track)
                                showMessage(context.getString(R.string.added_play_next_msg, track.title))
                            },
                            onAddToQueue = { track ->
                                viewModel.addToQueue(track)
                                showMessage(context.getString(R.string.added_to_queue_msg, track.title))
                            },
                            onStartRadio = { track ->
                                viewModel.startRadio(track)
                                showMessage(context.getString(R.string.radio_started_msg, track.title))
                            },
                            onRefreshQuickPicks = viewModel::refreshQuickPicks,
                            onPlayLikedTracks = { shuffle -> viewModel.playLikedTracks(shuffle) },
                            onToggleStatsSheet = viewModel::setStatsSheetOpen,
                            onPodcastSearchQueryChange = viewModel::updatePodcastSearchQuery,
                            onSubmitPodcastSearch = viewModel::submitPodcastSearch,
                            onOpenPodcastShow = viewModel::openPodcastShow,
                            onClosePodcastShow = viewModel::closePodcastShow,
                            onPlayPodcastEpisode = viewModel::playPodcastEpisode,
                            onTogglePodcastEpisodePlayed = viewModel::togglePodcastEpisodePlayed,
                            onSetPodcastShowSpeed = viewModel::setPodcastShowSpeed,
                            onTogglePodcastAutoDownload = viewModel::togglePodcastAutoDownload,
                            onTogglePodcastSubscription = viewModel::togglePodcastSubscription,
                            onDownloadPodcastEpisode = { ep ->
                                val wasDownloaded = ep.id in uiState.downloadedTrackIds
                                viewModel.downloadPodcastEpisode(ep)
                                showMessage(
                                    context.getString(
                                        if (wasDownloaded) {
                                            R.string.download_removed_msg
                                        } else {
                                            R.string.download_started_msg
                                        },
                                        ep.title,
                                    ),
                                )
                            },
                            onSharePodcastShow = { show ->
                                ShareUtils.sharePodcastShow(context, show)
                            },
                            onRefreshFeatured = viewModel::refreshFeatured,
                            onSelectMoodChip = viewModel::selectMoodChip,
                            onRefreshUploads = viewModel::refreshUploads,
                            onOpenAccountSettings = {
                                viewModel.selectSettingsTab(com.example.ui.model.SettingsTab.ACCOUNT)
                                navController.navigate(SettingsRoute(initialTab = "ACCOUNT"))
                            },
                            onOpenFeaturedPlaylist = { pl ->
                                if (viewModel.findPlaylist(pl.id) != null) {
                                    navController.navigate(PlaylistDetailRoute(pl.id))
                                } else {
                                    val listId = pl.id.removePrefix("ytm:")
                                    viewModel.openImportSheet("https://music.youtube.com/playlist?list=$listId")
                                }
                            },
                        )
                    }

                    composable<AlbumDetailRoute> { backStackEntry ->
                        val route = backStackEntry.toRoute<AlbumDetailRoute>()
                        LaunchedEffect(route.albumId) {
                            viewModel.hydrateAlbumDetail(route.albumId)
                        }
                        val album = viewModel.findAlbum(route.albumId) ?: uiState.albums.first()
                        AlbumDetailScreen(
                            album = album,
                            currentTrackId = uiState.currentTrack?.id,
                            isSaved = album.id in uiState.savedAlbumIds,
                            downloadedTrackIds = uiState.downloadedTrackIds,
                            downloadProgressByTrackId = uiState.downloadProgressByTrackId,
                            onBack = { navController.popBackStack() },
                            onPlayTrack = { track -> viewModel.playTrack(track, album.tracks) },
                            onShuffleAlbum = { viewModel.shuffleAll(album.tracks) },
                            onEnqueueAlbum = {
                                viewModel.enqueueAlbum(album)
                                showMessage(
                                    context.getString(
                                        R.string.enqueued_album_message,
                                        album.tracks.size,
                                    ),
                                )
                            },
                            onDownloadAlbum = {
                                viewModel.downloadAlbum(album)
                                showMessage(
                                    context.getString(
                                        R.string.download_batch_started_msg,
                                        album.tracks.size,
                                    ),
                                )
                            },
                            onToggleTrackDownload = { track ->
                                val wasDownloaded = track.id in uiState.downloadedTrackIds
                                viewModel.toggleTrackDownload(track)
                                showMessage(
                                    context.getString(
                                        if (wasDownloaded) {
                                            R.string.download_removed_msg
                                        } else {
                                            R.string.download_started_msg
                                        },
                                        track.title,
                                    ),
                                )
                            },
                            onToggleSave = {
                                val wasSaved = album.id in uiState.savedAlbumIds
                                viewModel.toggleSaveAlbum(album.id)
                                showMessage(
                                    context.getString(
                                        if (wasSaved) {
                                            R.string.saved_album_removed
                                        } else {
                                            R.string.saved_album_added
                                        },
                                    ),
                                )
                            },
                            onShareAlbum = {
                                ShareUtils.shareAlbum(context, album)
                            },
                            onOpenTrackDetail = { trackId ->
                                navController.navigate(TrackDetailRoute(trackId))
                            },
                            onPlayNext = { track ->
                                viewModel.playNext(track)
                                showMessage(context.getString(R.string.added_play_next_msg, track.title))
                            },
                            onAddToQueue = { track ->
                                viewModel.addToQueue(track)
                                showMessage(context.getString(R.string.added_to_queue_msg, track.title))
                            },
                            onStartRadio = { track ->
                                viewModel.startRadio(track)
                                showMessage(context.getString(R.string.radio_started_msg, track.title))
                            },
                        )
                    }

                    composable<PlaylistDetailRoute> { backStackEntry ->
                        val route = backStackEntry.toRoute<PlaylistDetailRoute>()
                        val playlist = viewModel.findPlaylist(route.playlistId)
                        if (playlist == null) {
                            LaunchedEffect(route.playlistId) {
                                navController.popBackStack()
                            }
                            return@composable
                        }
                        PlaylistDetailScreen(
                            playlist = playlist,
                            currentTrackId = uiState.currentTrack?.id,
                            downloadedTrackIds = uiState.downloadedTrackIds,
                            downloadProgressByTrackId = uiState.downloadProgressByTrackId,
                            onBack = { navController.popBackStack() },
                            onPlayTrack = { track -> viewModel.playTrack(track, playlist.tracks) },
                            onShufflePlaylist = { viewModel.shuffleAll(playlist.tracks) },
                            onEnqueuePlaylist = {
                                viewModel.enqueuePlaylist(playlist)
                                showMessage(
                                    context.getString(
                                        R.string.enqueued_album_message,
                                        playlist.tracks.size,
                                    ),
                                )
                            },
                            onDownloadPlaylist = {
                                viewModel.downloadPlaylist(playlist)
                                showMessage(
                                    context.getString(
                                        R.string.download_batch_started_msg,
                                        playlist.tracks.size,
                                    ),
                                )
                            },
                            onToggleTrackDownload = { track ->
                                val wasDownloaded = track.id in uiState.downloadedTrackIds
                                viewModel.toggleTrackDownload(track)
                                showMessage(
                                    context.getString(
                                        if (wasDownloaded) {
                                            R.string.download_removed_msg
                                        } else {
                                            R.string.download_started_msg
                                        },
                                        track.title,
                                    ),
                                )
                            },
                            onRenamePlaylist = { newTitle ->
                                viewModel.renamePlaylist(playlist.id, newTitle)
                            },
                            onDeletePlaylist = {
                                viewModel.deletePlaylist(playlist.id)
                                navController.popBackStack()
                            },
                            onExportM3u = {
                                pendingExportPlaylist = playlist
                                val safeName = playlist.title.replace(Regex("[^A-Za-z0-9_\\- ]"), "").trim().ifBlank { "playlist" }
                                exportM3uLauncher.launch("$safeName.m3u8")
                            },
                            onExportJson = {
                                pendingExportPlaylist = playlist
                                val safeName = playlist.title.replace(Regex("[^A-Za-z0-9_\\- ]"), "").trim().ifBlank { "playlist" }
                                exportJsonLauncher.launch("$safeName.json")
                            },
                            onSharePlaylist = {
                                ShareUtils.sharePlaylist(context, playlist)
                            },
                            onMoveTrack = { from, to ->
                                viewModel.movePlaylistTrack(playlist.id, from, to)
                            },
                            onRemoveTrack = { idx ->
                                viewModel.removePlaylistTrack(playlist.id, idx)
                            },
                            onOpenTrackDetail = { trackId ->
                                navController.navigate(TrackDetailRoute(trackId))
                            },
                            onPlayNext = { track ->
                                viewModel.playNext(track)
                                showMessage(context.getString(R.string.added_play_next_msg, track.title))
                            },
                            onAddToQueue = { track ->
                                viewModel.addToQueue(track)
                                showMessage(context.getString(R.string.added_to_queue_msg, track.title))
                            },
                            onStartRadio = { track ->
                                viewModel.startRadio(track)
                                showMessage(context.getString(R.string.radio_started_msg, track.title))
                            },
                        )
                    }

                    composable<ArtistDetailRoute> { backStackEntry ->
                        val route = backStackEntry.toRoute<ArtistDetailRoute>()
                        LaunchedEffect(route.artistId) {
                            viewModel.hydrateArtistDetail(route.artistId)
                        }
                        val artist = viewModel.findArtist(route.artistId) ?: uiState.artists.first()
                        val related = artist.relatedArtistIds.mapNotNull { viewModel.findArtist(it) }
                        ArtistDetailScreen(
                            artist = artist,
                            relatedArtists = related,
                            currentTrackId = uiState.currentTrack?.id,
                            onBack = { navController.popBackStack() },
                            onPlayTrack = { track -> viewModel.playTrack(track, artist.topTracks) },
                            onOpenAlbum = { albumId ->
                                navController.navigate(AlbumDetailRoute(albumId))
                            },
                            onOpenArtist = { artistId ->
                                navController.navigate(ArtistDetailRoute(artistId))
                            },
                            onOpenTrackDetail = { trackId ->
                                navController.navigate(TrackDetailRoute(trackId))
                            },
                            onShareArtist = {
                                ShareUtils.shareArtist(context, artist)
                            },
                            onPlayNext = { track ->
                                viewModel.playNext(track)
                                showMessage(context.getString(R.string.added_play_next_msg, track.title))
                            },
                            onAddToQueue = { track ->
                                viewModel.addToQueue(track)
                                showMessage(context.getString(R.string.added_to_queue_msg, track.title))
                            },
                            onStartRadio = { track ->
                                viewModel.startRadio(track)
                                showMessage(context.getString(R.string.radio_started_msg, track.title))
                            },
                        )
                    }

                    composable<TrackDetailRoute> { backStackEntry ->
                        val route = backStackEntry.toRoute<TrackDetailRoute>()
                        val track = viewModel.findTrack(route.trackId) ?: uiState.tracks.first()
                        LaunchedEffect(route.trackId) {
                            viewModel.hydrateTrackDetail(route.trackId)
                        }
                        LaunchedEffect(track.id) {
                            viewModel.loadLyricsForTrack(track)
                        }
                        val album = viewModel.findAlbum(track.albumId)
                        TrackDetailScreen(
                            track = track,
                            otherVersions = album?.otherVersionTitles ?: emptyList(),
                            lyricsState = uiState.lyricsState,
                            isDownloaded = track.id in uiState.downloadedTrackIds,
                            downloadProgressPercent = uiState.downloadProgressByTrackId[track.id],
                            onBack = { navController.popBackStack() },
                            onPlayTrack = { selected -> viewModel.playTrack(selected) },
                            onPlayNext = { selected ->
                                viewModel.playNext(selected)
                                showMessage(context.getString(R.string.added_play_next_msg, selected.title))
                            },
                            onAddToQueue = { selected ->
                                viewModel.addToQueue(selected)
                                showMessage(context.getString(R.string.added_to_queue_msg, selected.title))
                            },
                            onStartRadio = { selected ->
                                viewModel.startRadio(selected)
                                showMessage(context.getString(R.string.radio_started_msg, selected.title))
                            },
                            onOpenSyncedLyrics = {
                                if (uiState.currentTrack?.id != track.id) {
                                    viewModel.playTrack(track)
                                }
                                viewModel.expandFullPlayer()
                                viewModel.setLyricsSheetOpen(true)
                            },
                            onToggleDownload = {
                                val wasDownloaded = track.id in uiState.downloadedTrackIds
                                viewModel.toggleTrackDownload(track)
                                showMessage(
                                    context.getString(
                                        if (wasDownloaded) {
                                            R.string.download_removed_msg
                                        } else {
                                            R.string.download_started_msg
                                        },
                                        track.title,
                                    ),
                                )
                            },
                            onAddToPlaylist = {
                                addToPlaylistTargetTrack = track
                            },
                            onOpenArtist = { artistId ->
                                navController.navigate(ArtistDetailRoute(artistId))
                            },
                            onOpenAlbum = { albumId ->
                                navController.navigate(AlbumDetailRoute(albumId))
                            },
                            onShare = {
                                ShareUtils.shareTrack(context, track)
                            },
                        )
                    }

                    composable<SearchRoute> {
                        SearchScreen(
                            uiState = uiState,
                            onBack = { navController.popBackStack() },
                            onQueryChange = viewModel::updateSearchQuery,
                            onSubmitQuery = viewModel::submitSearch,
                            onSelectCategory = viewModel::selectSearchCategory,
                            onToggleHistoryPaused = viewModel::toggleSearchHistoryPaused,
                            onClearHistory = viewModel::clearSearchHistory,
                            onVoiceSearch = {
                                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                    putExtra(
                                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                                    )
                                    putExtra(
                                        RecognizerIntent.EXTRA_PROMPT,
                                        context.getString(R.string.voice_search_prompt),
                                    )
                                }
                                try {
                                    voiceSearchLauncher.launch(intent)
                                } catch (_: ActivityNotFoundException) {
                                    showMessage(context.getString(R.string.voice_search_unavailable))
                                }
                            },
                            onPlayTrack = { track -> viewModel.playTrack(track, uiState.searchTracks) },
                            onPlayNext = { track ->
                                viewModel.playNext(track)
                                showMessage(context.getString(R.string.added_play_next_msg, track.title))
                            },
                            onAddToQueue = { track ->
                                viewModel.addToQueue(track)
                                showMessage(context.getString(R.string.added_to_queue_msg, track.title))
                            },
                            onStartRadio = { track ->
                                viewModel.startRadio(track)
                                showMessage(context.getString(R.string.radio_started_msg, track.title))
                            },
                            onOpenAlbum = { albumId ->
                                navController.navigate(AlbumDetailRoute(albumId))
                            },
                            onOpenArtist = { artistId ->
                                navController.navigate(ArtistDetailRoute(artistId))
                            },
                            onOpenTrackDetail = { trackId ->
                                navController.navigate(TrackDetailRoute(trackId))
                            },
                            onPlayPlaylist = viewModel::playSearchPlaylist,
                            onRetrySearch = {
                                viewModel.submitSearch(uiState.searchQuery)
                            },
                            onPlayYtdlpTrack = { item ->
                                viewModel.playYtdlpSearchItem(item)
                            },
                            onOpenYtdlpPlaylist = { playlistId ->
                                viewModel.openYtdlpPodcastShow(playlistId)
                            },
                            onToggleYtdlpDownload = { item ->
                                viewModel.downloadYtdlpSearchItem(item)
                            },
                        )
                    }

                    composable<SettingsRoute> { backStackEntry ->
                        val route = backStackEntry.toRoute<SettingsRoute>()
                        LaunchedEffect(route.initialTab) {
                            runCatching {
                                com.example.ui.model.SettingsTab.valueOf(route.initialTab)
                            }.getOrNull()?.let(viewModel::selectSettingsTab)
                        }
                        SettingsScreen(
                            uiState = uiState,
                            onBack = { navController.popBackStack() },
                            onSelectSettingsTab = viewModel::selectSettingsTab,
                            onTogglePodcastsTab = viewModel::setPodcastsTabEnabled,
                            onToggleDynamicColor = viewModel::setDynamicColorEnabled,
                            onToggleIncludeMusicVideos = viewModel::setIncludeMusicVideosInSearch,
                            onToggleOfflineMode = viewModel::setOfflineModeEnabled,
                            onSelectWifiQuality = viewModel::setWifiQuality,
                            onSelectMobileQuality = viewModel::setMobileQuality,
                            onToggleEq = viewModel::setEqEnabled,
                            onSelectEqPreset = viewModel::selectEqPreset,
                            onEqBandGainChange = viewModel::setEqBandGain,
                            onBassBoostChange = viewModel::setBassBoostDb,
                            onPreampChange = viewModel::setPreampDb,
                            onToggleGapless = viewModel::setGaplessEnabled,
                            onCrossfadeChange = viewModel::setCrossfadeSeconds,
                            onToggleLoudnessNorm = viewModel::setLoudnessNormalization,
                            onToggleBitPerfectUsb = viewModel::setBitPerfectUsbRequested,
                            onSetSongCacheMaxMb = viewModel::setSongCacheMaxMb,
                            onSetImageCacheMaxMb = viewModel::setImageCacheMaxMb,
                            onClearSongCache = {
                                viewModel.clearSongCache()
                                showMessage(context.getString(R.string.cache_song_cleared))
                            },
                            onClearImageCache = {
                                viewModel.clearImageCache()
                                showMessage(context.getString(R.string.cache_image_cleared))
                            },
                            onClearAllDownloads = {
                                viewModel.clearAllDownloads()
                                showMessage(context.getString(R.string.downloads_cleared_msg))
                            },
                            onExportBackup = {
                                exportBackupLauncher.launch("cadence_backup.json")
                            },
                            onRestoreBackup = {
                                restoreBackupLauncher.launch(arrayOf("application/json", "text/plain"))
                            },
                            onClearPlaybackHistory = {
                                viewModel.clearPlaybackHistory()
                                showMessage(context.getString(R.string.play_history_cleared))
                            },
                            onClearSearchHistory = {
                                viewModel.clearSearchHistory()
                                showMessage(context.getString(R.string.search_history_cleared))
                            },
                            onSpeedChange = viewModel::setPlaybackSpeed,
                            onPitchChange = viewModel::setPlaybackPitch,
                            onResetSpeedPitch = viewModel::resetSpeedAndPitch,
                            onToggleAutoplay = viewModel::setAutoplayEnabled,
                            onSelectAnimatedClipMode = viewModel::setAnimatedClipMode,
                            onToggleAnimatedClipAudioSync = viewModel::setAnimatedClipAudioSync,
                            onToggleLockScreenCover = viewModel::setLockScreenCoverEnabled,
                            onToggleResumeOnDeviceConnect = viewModel::setResumeOnDeviceConnect,
                            onToggleStartPlayingOnLaunch = viewModel::setStartPlayingOnLaunch,
                            onToggleKeepPlayingOnTaskRemoved = viewModel::setKeepPlayingOnTaskRemoved,
                            onOpenOutputPicker = { viewModel.setOutputPickerSheetOpen(true) },
                            onClearClipCache = {
                                viewModel.clearClipCache()
                                showMessage(context.getString(R.string.cache_clip_cleared))
                            },
                            onRequestBatteryOptimizationExemption = {
                                val opened = runCatching {
                                    context.startActivity(BatteryOptimizationHelper.buildRequestIgnoreIntent(context))
                                    true
                                }.getOrDefault(false)
                                if (!opened) {
                                    runCatching {
                                        context.startActivity(BatteryOptimizationHelper.buildSystemBatterySettingsIntent(context))
                                    }
                                }
                            },
                            onOpenAppBatterySettings = {
                                runCatching {
                                    context.startActivity(BatteryOptimizationHelper.buildSystemBatterySettingsIntent(context))
                                }
                            },
                            onCheckAppUpdates = viewModel::checkForAppUpdates,
                            onDownloadAndVerifyUpdate = viewModel::downloadAndVerifyUpdate,
                            onInstallVerifiedUpdate = { apkFile ->
                                runCatching {
                                    context.startActivity(ReleaseUpdater.buildInstallIntent(context, apkFile))
                                }.onFailure { err ->
                                    showMessage(err.message ?: "Unable to launch installer")
                                }
                            },
                            onRefreshExtractorRules = viewModel::refreshExtractorRules,
                            onResetExtractorRules = viewModel::resetExtractorRules,
                            onOpenDiagnostics = {
                                viewModel.refreshDiagnosticsSnapshot()
                                navController.navigate(DiagnosticsRoute)
                            },
                            onOpenLicenses = {
                                navController.navigate(LicensesRoute)
                            },
                            onToggleAllowServerTranscoding = viewModel::setAllowServerTranscoding,
                            onToggleRustEngineForAllFormats = viewModel::setRustEngineForAllFormats,
                            onSelectResolutionStrategy = viewModel::setResolutionStrategy,
                            onSaveProviderToken = viewModel::saveProviderToken,
                            onClearProviderToken = viewModel::clearProviderToken,
                            onToggleSpatial8d = viewModel::setSpatial8dEnabled,
                            onSpatial8dIntensityChange = viewModel::setSpatial8dIntensity,
                            onSpatial8dSpeedChange = viewModel::setSpatial8dSpeedHz,
                            onResetSpatial8d = viewModel::resetSpatial8d,
                            onToggleDjMode = viewModel::setDjModeEnabled,
                            onDjDurationChange = viewModel::setDjTransitionDurationSeconds,
                            onToggleDjBpmAware = viewModel::setDjBpmAwareEnabled,
                            onResetDjMode = viewModel::resetDjMode,
                            onTogglePreferDirectInnerTube = viewModel::setPreferDirectInnerTube,
                            onSaveBackendBaseUrl = viewModel::saveBackendBaseUrl,
                            onResetBackendBaseUrl = viewModel::resetBackendBaseUrl,
                            onTestBackendConnection = viewModel::testBackendConnection,
                            onSaveYtmSession = viewModel::saveYtmSession,
                            onVerifyYtmSession = viewModel::verifyYtmSession,
                            onSignOutYtmAccount = viewModel::signOutYtmAccount,
                            onLaunchBrowserSignIn = { viewModel.launchBrowserSignIn(context) },
                        )
                    }

                    composable<DiagnosticsRoute> {
                        LaunchedEffect(Unit) {
                            viewModel.refreshDiagnosticsSnapshot()
                        }
                        DiagnosticsScreen(
                            snapshot = uiState.diagnosticsSnapshot,
                            onBack = { navController.popBackStack() },
                            onRefresh = viewModel::refreshDiagnosticsSnapshot,
                            onClearLogs = viewModel::clearDiagnosticsLogs,
                            onExportBundle = {
                                exportDiagnosticsLauncher.launch(
                                    "cadence_diagnostics_v${BuildConfig.VERSION_NAME}.json",
                                )
                            },
                        )
                    }

                    composable<LicensesRoute> {
                        LicensesScreen(
                            onBack = { navController.popBackStack() },
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = uiState.isFullPlayerExpanded && uiState.currentTrack != null,
            enter = if (reducedMotion) EnterTransition.None else slideInVertically { it },
            exit = if (reducedMotion) ExitTransition.None else slideOutVertically { it },
        ) {
            uiState.currentTrack?.let { track ->
                FullPlayerOverlay(
                    track = track,
                    queue = uiState.queue,
                    currentTrackIndex = uiState.currentTrackIndex,
                    isPlaying = uiState.isPlaying,
                    progressSeconds = uiState.progressSeconds,
                    progressMs = uiState.progressMs,
                    isLiked = track.id in uiState.likedTrackIds,
                    repeatMode = uiState.repeatMode,
                    autoplayEnabled = uiState.autoplayEnabled,
                    sleepTimer = uiState.sleepTimer,
                    lyricsState = uiState.lyricsState,
                    accentColor = uiState.playerAccentColor,
                    isQueueSheetOpen = uiState.isQueueSheetOpen,
                    isDspSheetOpen = uiState.isDspSheetOpen,
                    isLyricsSheetOpen = uiState.isLyricsSheetOpen,
                    isSleepTimerSheetOpen = uiState.isSleepTimerSheetOpen,
                    activeQualityLabel = uiState.activeQualityLabel,
                    activeTransportLabel = uiState.activeTransportLabel,
                    activeEngineRoute = uiState.activeEngineRoute,
                    dspSettings = uiState.dspSettings,
                    audioCapabilities = uiState.audioCapabilities,
                    playbackError = uiState.playbackError,
                    retryAttempt = uiState.retryAttempt,
                    onCollapse = viewModel::collapseFullPlayer,
                    onTogglePlayPause = viewModel::togglePlayPause,
                    onPrevious = viewModel::skipPrevious,
                    onNext = viewModel::skipNext,
                    onSeek = viewModel::seekTo,
                    onSeekToMs = viewModel::seekToMs,
                    onToggleLike = { viewModel.toggleLike(track.id) },
                    onCycleRepeat = viewModel::cycleRepeatMode,
                    onToggleQueueSheet = viewModel::setQueueSheetOpen,
                    onToggleDspSheet = viewModel::setDspSheetOpen,
                    onToggleLyricsSheet = viewModel::setLyricsSheetOpen,
                    onRefreshLyrics = { viewModel.loadLyricsForTrack(track, forceRefresh = true) },
                    onToggleSleepTimerSheet = viewModel::setSleepTimerSheetOpen,
                    onSetSleepTimer = { mins, eot ->
                        viewModel.setSleepTimer(mins, eot)
                        showMessage(
                            if (eot) {
                                context.getString(R.string.sleep_timer_eot_started)
                            } else {
                                context.getString(R.string.sleep_timer_started_fmt, mins)
                            },
                        )
                    },
                    onCancelSleepTimer = viewModel::cancelSleepTimer,
                    onStartRadio = {
                        viewModel.startRadio(track)
                        showMessage(context.getString(R.string.radio_started_msg, track.title))
                    },
                    onToggleAutoplay = viewModel::setAutoplayEnabled,
                    onSelectQueueTrack = { selected -> viewModel.playTrack(selected) },
                    onMoveQueueItem = viewModel::moveQueueItem,
                    onRemoveQueueItem = viewModel::removeQueueItem,
                    onClearQueue = viewModel::clearQueue,
                    onOpenTrackDetail = { trackId ->
                        viewModel.collapseFullPlayer()
                        navController.navigate(TrackDetailRoute(trackId))
                    },
                    onOpenArtist = { artistId ->
                        viewModel.collapseFullPlayer()
                        navController.navigate(ArtistDetailRoute(artistId))
                    },
                    onRetryPlayback = viewModel::retryPlayback,
                    onClearCacheAndRetryPlayback = viewModel::clearCacheAndRetryPlayback,
                    onDismissError = viewModel::dismissPlaybackError,
                    onToggleEq = viewModel::setEqEnabled,
                    onSelectEqPreset = viewModel::selectEqPreset,
                    onEqBandGainChange = viewModel::setEqBandGain,
                    onBassBoostChange = viewModel::setBassBoostDb,
                    onPreampChange = viewModel::setPreampDb,
                    onToggleGapless = viewModel::setGaplessEnabled,
                    onCrossfadeChange = viewModel::setCrossfadeSeconds,
                    onToggleLoudnessNorm = viewModel::setLoudnessNormalization,
                    onToggleBitPerfectUsb = viewModel::setBitPerfectUsbRequested,
                    onSpeedChange = viewModel::setPlaybackSpeed,
                    onPitchChange = viewModel::setPlaybackPitch,
                    onResetSpeedPitch = viewModel::resetSpeedAndPitch,
                    onToggleSpatial8d = viewModel::setSpatial8dEnabled,
                    onSpatial8dIntensityChange = viewModel::setSpatial8dIntensity,
                    onSpatial8dSpeedChange = viewModel::setSpatial8dSpeedHz,
                    onResetSpatial8d = viewModel::resetSpatial8d,
                    onToggleDjMode = viewModel::setDjModeEnabled,
                    onDjDurationChange = viewModel::setDjTransitionDurationSeconds,
                    onToggleDjBpmAware = viewModel::setDjBpmAwareEnabled,
                    onResetDjMode = viewModel::resetDjMode,
                    reducedMotion = reducedMotion,
                    animatedClipMode = uiState.animatedClipMode,
                    animatedClipAudioSync = uiState.animatedClipAudioSync,
                    offlineModeEnabled = uiState.offlineModeEnabled,
                    clipProvider = viewModel.clipProvider,
                    activeOutputDeviceLabel = uiState.availableOutputDevices
                        .firstOrNull { it.id == uiState.selectedOutputDeviceId }
                        ?.name,
                    hasSelectedOutputDevice = uiState.selectedOutputDeviceId != null,
                    onOpenOutputPicker = { viewModel.setOutputPickerSheetOpen(true) },
                    eqStatusSummary = uiState.eqStatusSummary,
                    effectsProfiles = uiState.effectsProfiles,
                    effectsCallbacks = remember(viewModel) {
                        com.example.ui.components.EffectsSheetCallbacks(
                            onToggleMasterEffects = viewModel::setEffectsEnabled,
                            onResetAllEffects = viewModel::resetAllAudioEffects,
                            onToggleEq = viewModel::setEqEnabled,
                            onSelectPreset = viewModel::selectEqPreset,
                            onApplyCustomPreset = viewModel::applyCustomEqPreset,
                            onSaveCustomPreset = viewModel::saveCustomEqPreset,
                            onDeleteCustomPreset = viewModel::deleteCustomEqPreset,
                            onImportPresets = viewModel::importCustomEqPresets,
                            onBandGainChange = viewModel::setEqBandGain,
                            onBassBoostChange = viewModel::setBassBoostDb,
                            onPreampChange = viewModel::setPreampDb,
                            onToggleAutoHeadroom = viewModel::setAutoHeadroomEnabled,
                            onToggleLimiter = viewModel::setLimiterEnabled,
                            onLimiterCeilingChange = viewModel::setLimiterCeilingDb,
                            onToggleUseSystemEq = viewModel::setUseSystemEqualizer,
                            onStereoWidthChange = viewModel::setStereoWidth,
                            onBalanceChange = viewModel::setBalance,
                            onToggleSpatial8d = viewModel::setSpatial8dEnabled,
                            onSpatial8dIntensityChange = viewModel::setSpatial8dIntensity,
                            onSpatial8dPeriodChange = viewModel::setSpatial8dPeriodSec,
                            onSpatial8dDirectionChange = viewModel::setSpatial8dDirection,
                            onResetSpatial8d = viewModel::resetSpatial8d,
                            onToggleSystemSpatializer = viewModel::setSystemSpatializerEnabled,
                            onReverbModeChange = viewModel::setReverbMode,
                            onReverbParamsChange = viewModel::setReverbParams,
                            onToggleDelay = viewModel::setDelayEnabled,
                            onDelayParamsChange = viewModel::setDelayParams,
                            onToggleVoiceClarity = viewModel::setVoiceClarityEnabled,
                            onVoiceClarityAmountChange = viewModel::setVoiceClarityAmount,
                            onToggleCrossfeed = viewModel::setCrossfeedEnabled,
                            onCrossfeedAmountChange = viewModel::setCrossfeedAmount,
                            onToggleLoudnessEnhancer = viewModel::setLoudnessEnhancerEnabled,
                            onLoudnessEnhancerDbChange = viewModel::setLoudnessEnhancerDb,
                            onToggleGapless = viewModel::setGaplessEnabled,
                            onCrossfadeChange = viewModel::setCrossfadeSeconds,
                            onToggleLoudnessNorm = viewModel::setLoudnessNormalization,
                            onToggleBitPerfect = viewModel::setBitPerfectUsbRequested,
                            onToggleAutoplay = viewModel::setAutoplayEnabled,
                            onSpeedChange = viewModel::setPlaybackSpeed,
                            onPitchChange = viewModel::setPlaybackPitch,
                            onResetSpeedPitch = viewModel::resetSpeedAndPitch,
                            onToggleDjMode = viewModel::setDjModeEnabled,
                            onDjDurationChange = viewModel::setDjTransitionDurationSeconds,
                            onToggleDjBpmAware = viewModel::setDjBpmAwareEnabled,
                            onResetDjMode = viewModel::resetDjMode,
                            onToggleAutoSwitchContent = viewModel::setAutoSwitchContentProfile,
                            onToggleAutoSwitchDevice = viewModel::setAutoSwitchDeviceProfile,
                            onSaveContentProfile = viewModel::saveCurrentAsContentProfile,
                            onSaveDeviceProfile = viewModel::saveCurrentAsDeviceProfile,
                            onSaveShowOverride = viewModel::saveCurrentAsPodcastShowOverride,
                            onClearShowOverride = viewModel::clearPodcastShowOverride,
                            onOpenOutputPicker = { viewModel.setOutputPickerSheetOpen(true) },
                        )
                    },
                )
            }
        }

        if (showCreatePlaylistDialog) {
            CreateOrRenamePlaylistDialog(
                title = stringResource(R.string.dialog_new_playlist_title),
                confirmLabel = stringResource(R.string.action_create),
                onDismiss = { showCreatePlaylistDialog = false },
                onConfirm = { name ->
                    showCreatePlaylistDialog = false
                    viewModel.createPlaylist(name) { created ->
                        navController.navigate(PlaylistDetailRoute(created.id))
                    }
                },
            )
        }

        addToPlaylistTargetTrack?.let { targetTrack ->
            AddToPlaylistDialog(
                playlists = uiState.playlists,
                onDismiss = { addToPlaylistTargetTrack = null },
                onSelectPlaylist = { pl ->
                    addToPlaylistTargetTrack = null
                    viewModel.addTrackToPlaylist(pl.id, targetTrack) { added, _ ->
                        val msg = if (added > 0) {
                            context.getString(R.string.added_to_named_playlist_msg, targetTrack.title, pl.title)
                        } else {
                            context.getString(R.string.duplicate_track_skipped_msg, targetTrack.title, pl.title)
                        }
                        showMessage(msg)
                    }
                },
                onCreateNewPlaylist = { newName ->
                    addToPlaylistTargetTrack = null
                    viewModel.createPlaylist(newName) { created ->
                        viewModel.addTrackToPlaylist(created.id, targetTrack) { _, _ ->
                            showMessage(
                                context.getString(R.string.added_to_named_playlist_msg, targetTrack.title, created.title),
                            )
                        }
                    }
                },
            )
        }

        if (uiState.isImportSheetOpen) {
            PlaylistImportDialog(
                importState = uiState.playlistImportState,
                linkInput = uiState.pendingImportLink,
                onLinkInputChange = viewModel::updatePendingImportLink,
                onResolveLink = { viewModel.startImportFromLink() },
                onPickFile = {
                    importPlaylistFileLauncher.launch(
                        arrayOf(
                            "audio/x-mpegurl",
                            "audio/mpegurl",
                            "application/vnd.apple.mpegurl",
                            "application/json",
                            "text/plain",
                            "*/*",
                        ),
                    )
                },
                onSelectCandidate = viewModel::selectImportCandidate,
                onConfirmItem = viewModel::confirmReviewItem,
                onRejectItem = viewModel::rejectImportItem,
                onSavePlaylist = { customTitle ->
                    viewModel.commitImportReport(customTitle) { saved ->
                        showMessage(
                            context.getString(
                                R.string.import_saved_playlist_fmt,
                                saved.title,
                                saved.tracks.size,
                            ),
                        )
                        navController.navigate(PlaylistDetailRoute(saved.id))
                    }
                },
                onDismiss = viewModel::closeImportSheet,
            )
        }

        if (uiState.isOutputPickerSheetOpen) {
            AudioOutputPickerSheet(
                devices = uiState.availableOutputDevices,
                selectedDeviceId = uiState.selectedOutputDeviceId,
                onSelectDevice = viewModel::selectAudioOutputDevice,
                onRefreshDevices = viewModel::refreshAudioOutputDevices,
                onOpenSystemBluetoothSettings = {
                    viewModel.setOutputPickerSheetOpen(false)
                    runCatching {
                        context.startActivity(
                            Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            },
                        )
                    }
                },
                onDismiss = { viewModel.setOutputPickerSheetOpen(false) },
            )
        }
    }
}

private fun resolveDocumentDisplayName(contentResolver: ContentResolver, uri: Uri): String {
    runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "playlist.m3u"
}
