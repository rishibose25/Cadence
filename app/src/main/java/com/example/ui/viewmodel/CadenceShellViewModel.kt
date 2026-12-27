package com.example.ui.viewmodel

import android.app.Application
import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.palette.graphics.Palette
import com.example.BuildConfig
import com.example.R
import com.example.core.ffi.NativeBridgeResult
import com.example.core.ffi.RustCoreBridge
import com.example.data.contract.StreamQuality
import com.example.data.fake.FakeCatalogRepository
import com.example.data.local.BackupRestoreSummary
import com.example.data.local.CacheManager
import com.example.data.local.CacheStatsSnapshot
import com.example.data.local.DatabaseBackupManager
import com.example.data.local.DatabaseStatsSnapshot
import com.example.data.local.LibraryPersistenceRepository
import com.example.data.local.LocalAudioScanner
import com.example.data.local.OfflineDownloadManager
import com.example.data.local.OfflineStorageStats
import com.example.data.local.PreferencesRepository
import com.example.data.local.db.CadenceDatabase
import com.example.data.local.db.DownloadedTrackEntity
import com.example.data.local.db.LocalTrackEntity
import com.example.data.local.db.toUiTrack
import com.example.data.lyrics.LyricsRepository
import com.example.data.playlist.ImportMatchReport
import com.example.data.playlist.ImportMatcher
import com.example.data.playlist.MatchCandidate
import com.example.data.playlist.MatchTier
import com.example.data.playlist.ParsedPlaylistImport
import com.example.data.playlist.PlaylistPortability
import com.example.data.playlist.ShareLinkImporter
import com.example.data.playlist.ShareLinkParser
import com.example.data.remote.BackendClientFactory
import com.example.data.remote.DirectInnerTubeClient
import com.example.data.remote.InnerTubeBrowseParser
import com.example.data.remote.InnerTubeMoodChip
import com.example.data.remote.UploadsBrowseResult
import com.example.data.repository.CatalogRepository
import com.example.data.repository.CatalogSyncStatus
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.diagnostics.DiagnosticsReportBuilder
import com.example.diagnostics.DiagnosticsSnapshot
import com.example.playback.AudioEngineRoute
import com.example.playback.AudioOutputCapabilities
import com.example.playback.AudioOutputCapabilitiesSnapshot
import com.example.playback.AudioOutputDeviceItem
import com.example.playback.AuthorizedPlaybackUriRegistry
import com.example.playback.AuthorizedStreamDescriptor
import com.example.playback.BatteryOptimizationHelper
import com.example.playback.BatteryOptimizationStatus
import com.example.playback.ClipProvider
import com.example.playback.CodecCapabilityMatrix
import com.example.playback.DspSettings
import com.example.playback.EqPreset
import com.example.playback.PlaybackControllerConnection
import com.example.playback.PlaybackError
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.PlaybackStateBridge
import com.example.playback.RemoteClipProvider
import com.example.playback.ResolutionStrategy
import com.example.security.BrowserAuthLaunchResult
import com.example.security.KeystoreTokenVault
import com.example.security.YtmAccountSessionStore
import com.example.security.YtmAuthRelayManager
import com.example.security.YtmAuthSigner
import com.example.security.YtmAuthState
import com.example.security.YtmSessionCredentials
import com.example.ui.navigation.DeepLinkAction
import com.example.updater.ExtractorRulesManager
import com.example.updater.ExtractorRulesManifest
import com.example.updater.ReleaseUpdater
import com.example.updater.UpdaterCheckState
import com.example.updater.VerifiedUpdateCandidate
import com.example.ui.model.AnimatedClipMode
import com.example.ui.model.LibraryFilter
import com.example.ui.model.LibraryOrganizer
import com.example.ui.model.LibrarySort
import com.example.ui.model.LibraryTab
import com.example.ui.model.LibraryViewMode
import com.example.ui.model.ListeningStatsSnapshot
import com.example.ui.model.LocalFolderGroup
import com.example.ui.model.LyricsDocument
import com.example.ui.model.RepeatMode
import com.example.ui.model.SearchCategory
import com.example.ui.model.SettingsTab
import com.example.ui.model.SleepTimerState
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiArtist
import com.example.ui.model.UiFeaturedSection
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import com.example.ui.model.UiTrack
import com.example.ui.model.UiYtdlpSearchItem
import com.example.ui.model.YtdlpItemKind
import com.example.ui.model.YtdlpResultType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface BackupOperationStatus {
    data object Idle : BackupOperationStatus
    data object InProgress : BackupOperationStatus
    data object ExportSuccess : BackupOperationStatus
    data class RestoreSuccess(val summary: BackupRestoreSummary) : BackupOperationStatus
    data class Failed(val message: String) : BackupOperationStatus
}

sealed interface PlaylistImportState {
    data object Idle : PlaylistImportState
    data object ResolvingLink : PlaylistImportState
    data class Matching(val title: String, val completed: Int, val total: Int) : PlaylistImportState
    data class ReviewReady(val report: ImportMatchReport) : PlaylistImportState
    data class Error(val message: String) : PlaylistImportState
}

sealed interface LyricsUiState {
    data object Idle : LyricsUiState
    data object Loading : LyricsUiState
    data class Available(val document: LyricsDocument) : LyricsUiState
    data class Empty(val trackId: String) : LyricsUiState
}

private data class LocalShellState(
    val activeLibraryTab: LibraryTab = LibraryTab.QUICK_PICKS,
    val activeSettingsTab: SettingsTab = SettingsTab.APPEARANCE,
    val podcastsTabEnabled: Boolean = false,
    val dynamicColorEnabled: Boolean = true,
    val libraryFilter: LibraryFilter = LibraryFilter.ALL,
    val librarySort: LibrarySort = LibrarySort.RECENT,
    val libraryViewMode: LibraryViewMode = LibraryViewMode.LIST,
    val showFoldersInSongsTab: Boolean = false,
    val selectedFolderPath: String? = null,
    val tracks: List<UiTrack> = FakeCatalogRepository.tracks,
    val localTrackEntities: List<LocalTrackEntity> = emptyList(),
    val downloadedTrackIds: Set<String> = emptySet(),
    val downloadProgressByTrackId: Map<String, Int> = emptyMap(),
    val offlineStorageStats: OfflineStorageStats = OfflineStorageStats(),
    val cachedTrackIds: Set<String> = emptySet(),
    val hasLocalAudioPermission: Boolean = false,
    val isScanningLocalAudio: Boolean = false,
    val lastLocalScanMessage: String? = null,
    val albums: List<UiAlbum> = FakeCatalogRepository.albums,
    val artists: List<UiArtist> = FakeCatalogRepository.artists,
    val playlists: List<UiPlaylist> = FakeCatalogRepository.playlists,
    val podcastShows: List<UiPodcastShow> = FakeCatalogRepository.podcastShows,
    val podcastEpisodes: List<UiPodcastEpisode> = FakeCatalogRepository.podcastEpisodes,
    val podcastSearchQuery: String = "",
    val podcastSearchStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val remotePodcastShows: List<UiPodcastShow> = emptyList(),
    val remotePodcastEpisodes: List<UiPodcastEpisode> = emptyList(),
    val activePodcastShowId: String? = null,
    val isPodcastShowLoading: Boolean = false,
    val ytdlpPodcastShows: List<UiPodcastShow> = emptyList(),
    val ytdlpPodcastEpisodes: List<UiPodcastEpisode> = emptyList(),
    val activeYtdlpPodcastShowId: String? = null,
    val isYtdlpPodcastShowLoading: Boolean = false,
    val ytdlpPodcastStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val quickPicksStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val featuredSections: List<UiFeaturedSection> = emptyList(),
    val featuredStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val moodFilterChips: List<InnerTubeMoodChip> = emptyList(),
    val selectedMoodChipId: String? = null,
    val uploadTracks: List<UiTrack> = emptyList(),
    val uploadsStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val uploadsSignInRequired: Boolean = false,
    val fallbackQueue: List<UiTrack> = FakeCatalogRepository.tracks.take(4),
    val fallbackTrackIndex: Int = 0,
    val likedTrackIds: Set<String> = setOf(FakeCatalogRepository.tracks.first().id),
    val savedAlbumIds: Set<String> = setOf("alb_midnight"),
    val isFullPlayerExpanded: Boolean = false,
    val isQueueSheetOpen: Boolean = false,
    val isDspSheetOpen: Boolean = false,
    val isLyricsSheetOpen: Boolean = false,
    val isSleepTimerSheetOpen: Boolean = false,
    val isStatsSheetOpen: Boolean = false,
    val isOutputPickerSheetOpen: Boolean = false,
    val batteryOptimizationStatus: BatteryOptimizationStatus? = null,
    val lyricsState: LyricsUiState = LyricsUiState.Idle,
    val listeningStats: ListeningStatsSnapshot = ListeningStatsSnapshot(),
    val isRadioLoading: Boolean = false,
    val playerAccentColor: Color = Color(0xFF1A2638),
    val searchQuery: String = "",
    val searchCategory: SearchCategory = SearchCategory.YTDLP,
    val searchTracks: List<UiTrack> = FakeCatalogRepository.tracks,
    val searchAlbums: List<UiAlbum> = FakeCatalogRepository.albums,
    val searchArtists: List<UiArtist> = FakeCatalogRepository.artists,
    val searchPlaylists: List<UiPlaylist> = FakeCatalogRepository.playlists,
    val searchYtdlpItems: List<UiYtdlpSearchItem> = emptyList(),
    val searchYtdlpStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val searchStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val searchSuggestions: List<String> = emptyList(),
    val searchHistory: List<String> = listOf("Midnight Echo", "Nadia Thorne", "Abyssal"),
    val isSearchHistoryPaused: Boolean = false,
    val backendConnectionStatus: String? = null,
    val rustBridgeResult: NativeBridgeResult = RustCoreBridge.helloRustCore("Cadence Shell"),
    val cacheStats: CacheStatsSnapshot = CacheStatsSnapshot(),
    val databaseStats: DatabaseStatsSnapshot = DatabaseStatsSnapshot(),
    val backupStatus: BackupOperationStatus = BackupOperationStatus.Idle,
    val isImportSheetOpen: Boolean = false,
    val pendingImportLink: String = "",
    val playlistImportState: PlaylistImportState = PlaylistImportState.Idle,
    val updaterCheckState: UpdaterCheckState = UpdaterCheckState.Idle,
    val extractorManifest: ExtractorRulesManifest? = null,
    val extractorSyncMessage: String? = null,
    val providerTokenConfigured: Boolean = false,
    val providerAccountLabel: String? = null,
    val providerTokenMessage: String? = null,
    val ytmAuthState: YtmAuthState = YtmAuthState.UNAUTHENTICATED,
    val ytmAccountLabel: String? = null,
    val ytmAuthStatusMessage: String? = null,
    val ytmAuthChecking: Boolean = false,
    val userNoticeMessage: String? = null,
    val diagnosticsSnapshot: DiagnosticsSnapshot? = null,
)

data class CadenceShellUiState(
    val activeLibraryTab: LibraryTab = LibraryTab.QUICK_PICKS,
    val activeSettingsTab: SettingsTab = SettingsTab.APPEARANCE,
    val podcastsTabEnabled: Boolean = false,
    val dynamicColorEnabled: Boolean = true,
    val includeMusicVideosInSearch: Boolean = false,
    val offlineModeEnabled: Boolean = false,
    val autoplayEnabled: Boolean = false,
    val libraryFilter: LibraryFilter = LibraryFilter.ALL,
    val librarySort: LibrarySort = LibrarySort.RECENT,
    val libraryViewMode: LibraryViewMode = LibraryViewMode.LIST,
    val showFoldersInSongsTab: Boolean = false,
    val selectedFolderPath: String? = null,
    val wifiStreamQuality: StreamQuality = StreamQuality.HIGH,
    val mobileStreamQuality: StreamQuality = StreamQuality.NORMAL,
    val tracks: List<UiTrack> = FakeCatalogRepository.tracks,
    val filteredSortedSongs: List<UiTrack> = FakeCatalogRepository.tracks,
    val localFolders: List<LocalFolderGroup> = emptyList(),
    val localTrackIds: Set<String> = emptySet(),
    val downloadedTrackIds: Set<String> = emptySet(),
    val downloadProgressByTrackId: Map<String, Int> = emptyMap(),
    val offlineStorageStats: OfflineStorageStats = OfflineStorageStats(),
    val hasLocalAudioPermission: Boolean = false,
    val isScanningLocalAudio: Boolean = false,
    val lastLocalScanMessage: String? = null,
    val albums: List<UiAlbum> = FakeCatalogRepository.albums,
    val artists: List<UiArtist> = FakeCatalogRepository.artists,
    val playlists: List<UiPlaylist> = FakeCatalogRepository.playlists,
    val podcastShows: List<UiPodcastShow> = FakeCatalogRepository.podcastShows,
    val podcastEpisodes: List<UiPodcastEpisode> = FakeCatalogRepository.podcastEpisodes,
    val podcastSearchQuery: String = "",
    val podcastSearchStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val activePodcastShowId: String? = null,
    val isPodcastShowLoading: Boolean = false,
    val ytdlpPodcastShows: List<UiPodcastShow> = emptyList(),
    val ytdlpPodcastEpisodes: List<UiPodcastEpisode> = emptyList(),
    val activeYtdlpPodcastShowId: String? = null,
    val isYtdlpPodcastShowLoading: Boolean = false,
    val ytdlpPodcastStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val quickPicksStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val featuredSections: List<UiFeaturedSection> = emptyList(),
    val featuredStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val moodFilterChips: List<InnerTubeMoodChip> = emptyList(),
    val selectedMoodChipId: String? = null,
    val uploadTracks: List<UiTrack> = emptyList(),
    val uploadsStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val uploadsSignInRequired: Boolean = false,
    val animatedClipMode: AnimatedClipMode = AnimatedClipMode.WIFI_ONLY,
    val animatedClipAudioSync: Boolean = false,
    val lockScreenCoverEnabled: Boolean = true,
    val resumeOnDeviceConnect: Boolean = true,
    val startPlayingOnLaunch: Boolean = false,
    val keepPlayingOnTaskRemoved: Boolean = true,
    val availableOutputDevices: List<AudioOutputDeviceItem> = emptyList(),
    val selectedOutputDeviceId: Int? = null,
    val isOutputPickerSheetOpen: Boolean = false,
    val batteryOptimizationStatus: BatteryOptimizationStatus? = null,
    val queue: List<UiTrack> = FakeCatalogRepository.tracks.take(4),
    val currentTrackIndex: Int = 0,
    val isPlaying: Boolean = false,
    val progressSeconds: Int = 0,
    val progressMs: Long = 0L,
    val durationMs: Long = 0L,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val sleepTimer: SleepTimerState = SleepTimerState(),
    val activeQualityLabel: String = "Preview",
    val activeTransportLabel: String = "Local",
    val activeEngineRoute: AudioEngineRoute = AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK,
    val activeTransitionLabel: String = "Gapless",
    val isBluetoothOutputActive: Boolean = false,
    val allowServerTranscoding: Boolean = false,
    val rustEngineForAllFormats: Boolean = false,
    val preferDirectInnerTube: Boolean = true,
    val backendBaseUrl: String = com.example.BuildConfig.BACKEND_BASE_URL,
    val backendConnectionStatus: String? = null,
    val resolutionStrategy: ResolutionStrategy = ResolutionStrategy.SERVER_FIRST,
    val dspSettings: DspSettings = DspSettings(),
    val effectsProfiles: com.example.playback.AudioEffectsProfileState = com.example.playback.AudioEffectsProfileState(),
    val eqStatusSummary: String = "",
    val songCacheMaxMb: Int = 512,
    val imageCacheMaxMb: Int = 128,
    val cacheStats: CacheStatsSnapshot = CacheStatsSnapshot(),
    val databaseStats: DatabaseStatsSnapshot = DatabaseStatsSnapshot(),
    val listeningStats: ListeningStatsSnapshot = ListeningStatsSnapshot(),
    val backupStatus: BackupOperationStatus = BackupOperationStatus.Idle,
    val audioCapabilities: AudioOutputCapabilitiesSnapshot = AudioOutputCapabilitiesSnapshot(
        apiLevel = android.os.Build.VERSION.SDK_INT,
        hardwareSampleRateHz = 48_000,
        framesPerBuffer = 256,
        hasLowLatencyFeature = false,
        hasProAudioFeature = false,
        usbDacConnected = false,
        usbBitPerfectSupported = false,
        usbDeviceName = null,
        rustLibraryBundled = false,
    ),
    val playbackError: PlaybackError? = null,
    val retryAttempt: Int = 0,
    val likedTrackIds: Set<String> = setOf(FakeCatalogRepository.tracks.first().id),
    val savedAlbumIds: Set<String> = setOf("alb_midnight"),
    val isFullPlayerExpanded: Boolean = false,
    val isQueueSheetOpen: Boolean = false,
    val isDspSheetOpen: Boolean = false,
    val isLyricsSheetOpen: Boolean = false,
    val isSleepTimerSheetOpen: Boolean = false,
    val isStatsSheetOpen: Boolean = false,
    val lyricsState: LyricsUiState = LyricsUiState.Idle,
    val isRadioLoading: Boolean = false,
    val playerAccentColor: Color = Color(0xFF1A2638),
    val searchQuery: String = "",
    val searchCategory: SearchCategory = SearchCategory.YTDLP,
    val searchTracks: List<UiTrack> = FakeCatalogRepository.tracks,
    val searchAlbums: List<UiAlbum> = FakeCatalogRepository.albums,
    val searchArtists: List<UiArtist> = FakeCatalogRepository.artists,
    val searchPlaylists: List<UiPlaylist> = FakeCatalogRepository.playlists,
    val searchYtdlpItems: List<UiYtdlpSearchItem> = emptyList(),
    val searchYtdlpStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val searchStatus: CatalogSyncStatus = CatalogSyncStatus.Idle,
    val searchSuggestions: List<String> = emptyList(),
    val searchHistory: List<String> = listOf("Midnight Echo", "Nadia Thorne", "Abyssal"),
    val isSearchHistoryPaused: Boolean = false,
    val rustBridgeResult: NativeBridgeResult = RustCoreBridge.helloRustCore("Cadence Shell"),
    val isImportSheetOpen: Boolean = false,
    val pendingImportLink: String = "",
    val playlistImportState: PlaylistImportState = PlaylistImportState.Idle,
    val updaterRepoSlug: String = ReleaseUpdater.DEFAULT_GITHUB_REPO,
    val updaterCheckState: UpdaterCheckState = UpdaterCheckState.Idle,
    val extractorManifest: ExtractorRulesManifest? = null,
    val extractorSyncMessage: String? = null,
    val providerTokenConfigured: Boolean = false,
    val providerAccountLabel: String? = null,
    val providerTokenMessage: String? = null,
    val ytmAuthState: YtmAuthState = YtmAuthState.UNAUTHENTICATED,
    val ytmAccountLabel: String? = null,
    val ytmAuthStatusMessage: String? = null,
    val ytmAuthChecking: Boolean = false,
    val userNoticeMessage: String? = null,
    val diagnosticsSnapshot: DiagnosticsSnapshot? = null,
) {
    val currentTrack: UiTrack?
        get() = queue.getOrNull(currentTrackIndex) ?: tracks.firstOrNull()

    val visibleLibraryTabs: List<LibraryTab>
        get() = buildList {
            add(LibraryTab.QUICK_PICKS)
            add(LibraryTab.SONGS)
            add(LibraryTab.PLAYLISTS)
            add(LibraryTab.ARTISTS)
            add(LibraryTab.ALBUMS)
            add(LibraryTab.FEATURED)
            if (podcastsTabEnabled) {
                add(LibraryTab.PODCASTS)
            }
        }
}

class CadenceShellViewModel(
    application: Application,
) : AndroidViewModel(application) {

    private val tokenVault = KeystoreTokenVault(application)
    private val ytmAccountSessionStore = YtmAccountSessionStore(tokenVault)
    private val ytmAuthRelayManager = YtmAuthRelayManager(tokenVault)
    private val catalogRepository = CatalogRepository(
        directInnerTubeClient = DirectInnerTubeClient(
            sessionProvider = { ytmAccountSessionStore.loadSession() },
        ),
    )
    private val database = CadenceDatabase.getInstance(application)
    private val libraryRepo = LibraryPersistenceRepository(database)
    private val preferencesRepo = PreferencesRepository(application)
    private val downloadManager = OfflineDownloadManager(application, database)
    private val lyricsRepository = LyricsRepository(application, database, libraryRepo)
    private var activeLyricsTrackId: String? = null
    private val shareLinkImporter = ShareLinkImporter(catalogRepository)
    private val importMatcher = ImportMatcher(catalogRepository)
    private val extractorRulesManager = ExtractorRulesManager(application)
    val clipProvider: ClipProvider = RemoteClipProvider(catalogRepository) {
        PlaybackPreferencesStore.state.value.backendBaseUrl
    }
    private val localState = MutableStateFlow(
        LocalShellState(
            hasLocalAudioPermission = LocalAudioScanner.hasAudioReadPermission(application),
            batteryOptimizationStatus = BatteryOptimizationHelper.inspectStatus(application),
            extractorManifest = extractorRulesManager.currentManifest(),
            providerTokenConfigured = tokenVault.hasSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN),
            providerAccountLabel = tokenVault.getSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_LABEL),
            ytmAuthState = if (ytmAccountSessionStore.hasSession()) {
                YtmAuthState.SESSION_ACTIVE
            } else {
                YtmAuthState.UNAUTHENTICATED
            },
            ytmAccountLabel = ytmAccountSessionStore.loadAccountLabel(),
        ),
    )

    private val playbackConnection = PlaybackControllerConnection(
        context = application,
        fallbackTrackLookup = { id ->
            localState.value.tracks.firstOrNull { it.id == id }
                ?: localState.value.searchTracks.firstOrNull { it.id == id }
                ?: localState.value.podcastEpisodes.firstOrNull { it.id == id }?.toUiTrack()
                ?: localState.value.remotePodcastEpisodes.firstOrNull { it.id == id }?.toUiTrack()
                ?: localState.value.ytdlpPodcastEpisodes.firstOrNull { it.id == id }?.toUiTrack()
                ?: FakeCatalogRepository.tracks.firstOrNull { it.id == id }
        },
    )

    private val hardwareCapabilities = AudioOutputCapabilities.inspect(application)
    private var searchDebounceJob: Job? = null
    private var suggestionsDebounceJob: Job? = null
    private var podcastSearchJob: Job? = null
    private var lyricsJob: Job? = null
    private var lastPaletteArtworkRes: Int? = null
    private var lastAutoplaySeedTrackId: String? = null
    private var savedMusicSpeedBeforePodcast: Float? = null

    val uiState: StateFlow<CadenceShellUiState> = combine(
        localState,
        playbackConnection.snapshot,
        PlaybackStateBridge.meta,
        PlaybackPreferencesStore.state,
    ) { shell, controllerSnap, serviceMeta, prefs ->
        val effectiveQueue = if (controllerSnap.isConnected || controllerSnap.queue.isNotEmpty()) {
            controllerSnap.queue.mapIndexed { idx, item ->
                val activeMatches = serviceMeta.activeTrackId == item.id
                val effectiveQuality = if (activeMatches && serviceMeta.activeQualityLabel.isNotBlank()) {
                    serviceMeta.activeQualityLabel
                } else {
                    serviceMeta.resolvedQualityByTrackId[item.id] ?: item.qualityLabel
                }
                if (idx == controllerSnap.currentTrackIndex && controllerSnap.durationSeconds > 0) {
                    item.copy(
                        durationSeconds = controllerSnap.durationSeconds,
                        qualityLabel = effectiveQuality,
                    )
                } else {
                    item
                }
            }
        } else {
            shell.fallbackQueue
        }
        val activeIndex = if (effectiveQueue.isEmpty()) {
            0
        } else if (controllerSnap.isConnected || controllerSnap.queue.isNotEmpty()) {
            controllerSnap.currentTrackIndex.coerceIn(0, effectiveQueue.lastIndex)
        } else {
            shell.fallbackTrackIndex.coerceIn(0, effectiveQueue.lastIndex)
        }
        val currentTrack = effectiveQueue.getOrNull(activeIndex)
        if (currentTrack != null && currentTrack.artworkRes != lastPaletteArtworkRes) {
            lastPaletteArtworkRes = currentTrack.artworkRes
            updatePaletteAccent(currentTrack.artworkRes)
        }

        val localIds = shell.localTrackEntities.map { it.id }.toSet()
        val addedAtMap = shell.localTrackEntities.associate { it.id to it.dateAddedSec * 1_000L }
        val filteredTracks = LibraryOrganizer.filterTracks(
            tracks = shell.tracks,
            filter = shell.libraryFilter,
            likedTrackIds = shell.likedTrackIds,
            downloadedTrackIds = shell.downloadedTrackIds,
            localTrackIds = localIds,
            offlineModeOnly = prefs.offlineModeEnabled,
            cachedTrackIds = shell.cachedTrackIds,
        )
        val organizedSongs = LibraryOrganizer.sortTracks(
            tracks = filteredTracks,
            sort = shell.librarySort,
            addedAtMsByTrackId = addedAtMap,
        )
        val localFolders = LibraryOrganizer.groupByFolder(shell.localTrackEntities)

        val persistedShowsById = shell.podcastShows.associateBy { it.id }
        val mergedRemoteShows = shell.remotePodcastShows.map { remote ->
            persistedShowsById[remote.id]?.let { persisted ->
                persisted.copy(
                    artworkUrl = persisted.artworkUrl ?: remote.artworkUrl,
                    description = persisted.description ?: remote.description,
                )
            } ?: remote
        }
        val activePodcastShows = if (shell.podcastSearchQuery.isNotBlank() && mergedRemoteShows.isNotEmpty()) {
            (mergedRemoteShows + shell.podcastShows).distinctBy { it.id }
        } else if (shell.podcastSearchQuery.isNotBlank()) {
            val q = shell.podcastSearchQuery.trim()
            shell.podcastShows.filter {
                it.title.contains(q, ignoreCase = true) || it.host.contains(q, ignoreCase = true)
            }
        } else {
            shell.podcastShows
        }

        val persistedEpisodesById = shell.podcastEpisodes.associateBy { it.id }
        val mergedRemoteEpisodes = shell.remotePodcastEpisodes.map { remote ->
            persistedEpisodesById[remote.id]?.let { persisted ->
                persisted.copy(
                    enclosureUrl = persisted.enclosureUrl ?: remote.enclosureUrl,
                    enclosureMimeType = persisted.enclosureMimeType ?: remote.enclosureMimeType,
                    feedUrl = persisted.feedUrl ?: remote.feedUrl,
                    artworkUrl = persisted.artworkUrl ?: remote.artworkUrl,
                )
            } ?: remote
        }
        val activePodcastEpisodes = if (shell.podcastSearchQuery.isNotBlank() && mergedRemoteEpisodes.isNotEmpty()) {
            (mergedRemoteEpisodes + shell.podcastEpisodes).distinctBy { it.id }
        } else {
            shell.podcastEpisodes
        }

        val metaMatchesCurrent = currentTrack == null || serviceMeta.activeTrackId == currentTrack.id
        val isLocalCurrent = currentTrack?.id?.let {
            it.startsWith("sample:") || it.startsWith("sample_pod:") || it.startsWith("local:")
        } == true

        CadenceShellUiState(
            activeLibraryTab = shell.activeLibraryTab,
            activeSettingsTab = shell.activeSettingsTab,
            podcastsTabEnabled = shell.podcastsTabEnabled,
            dynamicColorEnabled = shell.dynamicColorEnabled,
            includeMusicVideosInSearch = prefs.includeMusicVideos,
            offlineModeEnabled = prefs.offlineModeEnabled,
            autoplayEnabled = prefs.autoplayEnabled,
            libraryFilter = shell.libraryFilter,
            librarySort = shell.librarySort,
            libraryViewMode = shell.libraryViewMode,
            showFoldersInSongsTab = shell.showFoldersInSongsTab,
            selectedFolderPath = shell.selectedFolderPath,
            wifiStreamQuality = prefs.wifiQuality,
            mobileStreamQuality = prefs.mobileQuality,
            tracks = shell.tracks,
            filteredSortedSongs = organizedSongs,
            localFolders = localFolders,
            localTrackIds = localIds,
            downloadedTrackIds = shell.downloadedTrackIds,
            downloadProgressByTrackId = shell.downloadProgressByTrackId,
            offlineStorageStats = shell.offlineStorageStats,
            hasLocalAudioPermission = shell.hasLocalAudioPermission,
            isScanningLocalAudio = shell.isScanningLocalAudio,
            lastLocalScanMessage = shell.lastLocalScanMessage,
            albums = shell.albums,
            artists = shell.artists,
            playlists = shell.playlists,
            podcastShows = activePodcastShows,
            podcastEpisodes = activePodcastEpisodes,
            podcastSearchQuery = shell.podcastSearchQuery,
            podcastSearchStatus = shell.podcastSearchStatus,
            activePodcastShowId = shell.activePodcastShowId,
            isPodcastShowLoading = shell.isPodcastShowLoading,
            ytdlpPodcastShows = shell.ytdlpPodcastShows,
            ytdlpPodcastEpisodes = shell.ytdlpPodcastEpisodes,
            activeYtdlpPodcastShowId = shell.activeYtdlpPodcastShowId,
            isYtdlpPodcastShowLoading = shell.isYtdlpPodcastShowLoading,
            ytdlpPodcastStatus = shell.ytdlpPodcastStatus,
            quickPicksStatus = shell.quickPicksStatus,
            featuredSections = shell.featuredSections,
            featuredStatus = shell.featuredStatus,
            moodFilterChips = shell.moodFilterChips,
            selectedMoodChipId = shell.selectedMoodChipId,
            uploadTracks = shell.uploadTracks,
            uploadsStatus = shell.uploadsStatus,
            uploadsSignInRequired = shell.uploadsSignInRequired,
            animatedClipMode = prefs.animatedClipMode,
            animatedClipAudioSync = prefs.animatedClipAudioSync,
            lockScreenCoverEnabled = prefs.lockScreenCoverEnabled,
            resumeOnDeviceConnect = prefs.resumeOnDeviceConnect,
            startPlayingOnLaunch = prefs.startPlayingOnLaunch,
            keepPlayingOnTaskRemoved = prefs.keepPlayingOnTaskRemoved,
            availableOutputDevices = serviceMeta.availableOutputDevices.ifEmpty {
                AudioOutputCapabilities.enumerateOutputDevices(
                    getApplication(),
                    prefs.preferredAudioOutputDeviceId,
                )
            },
            selectedOutputDeviceId = prefs.preferredAudioOutputDeviceId ?: serviceMeta.selectedOutputDeviceId,
            isOutputPickerSheetOpen = shell.isOutputPickerSheetOpen,
            batteryOptimizationStatus = shell.batteryOptimizationStatus,
            queue = effectiveQueue,
            currentTrackIndex = activeIndex,
            isPlaying = controllerSnap.isPlaying,
            progressSeconds = controllerSnap.progressSeconds,
            progressMs = controllerSnap.progressMs,
            durationMs = controllerSnap.durationMs,
            repeatMode = controllerSnap.repeatMode,
            sleepTimer = serviceMeta.sleepTimer,
            activeQualityLabel = if (metaMatchesCurrent) {
                serviceMeta.activeQualityLabel
            } else {
                serviceMeta.resolvedQualityByTrackId[currentTrack?.id]
                    ?: currentTrack?.qualityLabel
                    ?: "Audio"
            },
            activeTransportLabel = run {
                val errLabel = serviceMeta.playbackError?.let { err ->
                    val msg = err.userMessage
                    if (msg.contains("bot check", ignoreCase = true) || msg.contains("rate limit", ignoreCase = true)) {
                        "Blocked"
                    } else {
                        "Unavailable"
                    }
                }
                when {
                    errLabel != null && (!metaMatchesCurrent || serviceMeta.activeTransportLabel.startsWith("Resolving", ignoreCase = true)) -> errLabel
                    metaMatchesCurrent -> serviceMeta.activeTransportLabel
                    isLocalCurrent -> "Local"
                    else -> "Resolving…"
                }
            },
            activeEngineRoute = if (metaMatchesCurrent) {
                serviceMeta.activeEngineRoute
            } else if (isLocalCurrent) {
                AudioEngineRoute.EXOPLAYER_LOCAL_FALLBACK
            } else {
                AudioEngineRoute.EXOPLAYER_STREAM
            },
            activeTransitionLabel = serviceMeta.activeTransitionLabel,
            isBluetoothOutputActive = serviceMeta.isBluetoothOutputActive,
            allowServerTranscoding = prefs.allowServerTranscoding,
            rustEngineForAllFormats = prefs.rustEngineForAllFormats,
            preferDirectInnerTube = prefs.preferDirectInnerTube,
            backendBaseUrl = prefs.backendBaseUrl,
            backendConnectionStatus = shell.backendConnectionStatus,
            resolutionStrategy = prefs.resolutionStrategy,
            dspSettings = prefs.dsp,
            effectsProfiles = prefs.effectsProfiles,
            eqStatusSummary = serviceMeta.eqStatusSummary,
            songCacheMaxMb = prefs.songCacheMaxMb,
            imageCacheMaxMb = prefs.imageCacheMaxMb,
            cacheStats = shell.cacheStats,
            databaseStats = shell.databaseStats,
            listeningStats = shell.listeningStats,
            backupStatus = shell.backupStatus,
            audioCapabilities = hardwareCapabilities,
            playbackError = serviceMeta.playbackError,
            retryAttempt = serviceMeta.retryAttempt,
            likedTrackIds = shell.likedTrackIds,
            savedAlbumIds = shell.savedAlbumIds,
            isFullPlayerExpanded = shell.isFullPlayerExpanded,
            isQueueSheetOpen = shell.isQueueSheetOpen,
            isDspSheetOpen = shell.isDspSheetOpen,
            isLyricsSheetOpen = shell.isLyricsSheetOpen,
            isSleepTimerSheetOpen = shell.isSleepTimerSheetOpen,
            isStatsSheetOpen = shell.isStatsSheetOpen,
            lyricsState = shell.lyricsState,
            isRadioLoading = shell.isRadioLoading,
            playerAccentColor = shell.playerAccentColor,
            searchQuery = shell.searchQuery,
            searchCategory = shell.searchCategory,
            searchTracks = shell.searchTracks,
            searchAlbums = shell.searchAlbums,
            searchArtists = shell.searchArtists,
            searchPlaylists = shell.searchPlaylists,
            searchYtdlpItems = shell.searchYtdlpItems,
            searchYtdlpStatus = shell.searchYtdlpStatus,
            searchStatus = shell.searchStatus,
            searchSuggestions = shell.searchSuggestions,
            searchHistory = shell.searchHistory,
            isSearchHistoryPaused = shell.isSearchHistoryPaused,
            rustBridgeResult = shell.rustBridgeResult,
            isImportSheetOpen = shell.isImportSheetOpen,
            pendingImportLink = shell.pendingImportLink,
            playlistImportState = shell.playlistImportState,
            updaterRepoSlug = prefs.updaterRepoSlug,
            updaterCheckState = shell.updaterCheckState,
            extractorManifest = shell.extractorManifest,
            extractorSyncMessage = shell.extractorSyncMessage,
            providerTokenConfigured = shell.providerTokenConfigured,
            providerAccountLabel = shell.providerAccountLabel,
            providerTokenMessage = shell.providerTokenMessage,
            ytmAuthState = shell.ytmAuthState,
            ytmAccountLabel = shell.ytmAccountLabel,
            ytmAuthStatusMessage = shell.ytmAuthStatusMessage,
            ytmAuthChecking = shell.ytmAuthChecking,
            userNoticeMessage = shell.userNoticeMessage,
            diagnosticsSnapshot = shell.diagnosticsSnapshot,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = CadenceShellUiState(audioCapabilities = hardwareCapabilities),
    )

    init {
        CadenceDiagnosticsLog.init(application)
        // E11: scoped OkHttp interceptor adds the optional yt-dlp backend
        // bearer token to /v1/* requests only (no-op when unset).
        BackendClientFactory.installYtdlpTokenProvider(application)
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.seedInitialDataIfEmpty()
            val restoredQueue = libraryRepo.loadRestoredQueue()
            if (restoredQueue != null) {
                localState.update {
                    it.copy(
                        fallbackQueue = restoredQueue.queue,
                        fallbackTrackIndex = restoredQueue.currentIndex,
                    )
                }
            }
            refreshDatabaseStatsNow()
            refreshOfflineStorageStatsNow()
        }

        viewModelScope.launch {
            preferencesRepo.preferencesFlow.collect { snapshot ->
                preferencesRepo.applySnapshotToRuntimeStore(snapshot)
                PlaybackPreferencesStore.setCacheLimits(
                    songMaxMb = snapshot.songCacheMaxMb,
                    imageMaxMb = snapshot.imageCacheMaxMb,
                )
                withContext(Dispatchers.IO) {
                    CacheManager.configureImageCache(getApplication(), snapshot.imageCacheMaxMb)
                }
                val parsedFilter = LibraryFilter.entries.firstOrNull { it.name == snapshot.libraryFilter }
                    ?: LibraryFilter.ALL
                val parsedSort = LibrarySort.entries.firstOrNull { it.name == snapshot.librarySort }
                    ?: LibrarySort.RECENT
                val parsedViewMode = LibraryViewMode.entries.firstOrNull { it.name == snapshot.libraryViewMode }
                    ?: LibraryViewMode.LIST

                localState.update { state ->
                    val nextTab =
                        if (!snapshot.podcastsTabEnabled && state.activeLibraryTab == LibraryTab.PODCASTS) {
                            LibraryTab.QUICK_PICKS
                        } else {
                            state.activeLibraryTab
                        }
                    state.copy(
                        podcastsTabEnabled = snapshot.podcastsTabEnabled,
                        activeLibraryTab = nextTab,
                        dynamicColorEnabled = snapshot.dynamicColorEnabled,
                        libraryFilter = parsedFilter,
                        librarySort = parsedSort,
                        libraryViewMode = parsedViewMode,
                        isSearchHistoryPaused = snapshot.isSearchHistoryPaused,
                    )
                }
                refreshCacheStats()
            }
        }

        viewModelScope.launch {
            combine(
                libraryRepo.tracksFlow,
                libraryRepo.localTrackEntitiesFlow,
            ) { dbTracks, localEntities ->
                dbTracks to localEntities
            }.collect { (dbTracks, localEntities) ->
                val localUi = localEntities.map { it.toUiTrack() }
                localState.update { state ->
                    val merged = (localUi + dbTracks + FakeCatalogRepository.tracks).distinctBy { it.id }
                    state.copy(
                        tracks = merged,
                        localTrackEntities = localEntities,
                    )
                }
                refreshDatabaseStats()
            }
        }

        viewModelScope.launch {
            libraryRepo.downloadedTracksFlow.collect { entries ->
                val completed = entries
                    .filter { it.status == DownloadedTrackEntity.STATUS_COMPLETED }
                    .map { it.trackId }
                    .toSet()
                val progressMap = entries
                    .filter { it.status == DownloadedTrackEntity.STATUS_DOWNLOADING }
                    .associate { it.trackId to it.progressPercent }
                localState.update {
                    it.copy(
                        downloadedTrackIds = completed,
                        downloadProgressByTrackId = progressMap,
                    )
                }
                refreshOfflineStorageStatsNow()
                refreshDatabaseStats()
            }
        }

        viewModelScope.launch {
            libraryRepo.likedTrackIdsFlow.collect { liked ->
                localState.update { it.copy(likedTrackIds = liked) }
                refreshDatabaseStats()
            }
        }

        viewModelScope.launch {
            libraryRepo.savedAlbumIdsFlow.collect { saved ->
                localState.update { it.copy(savedAlbumIds = saved) }
                refreshDatabaseStats()
            }
        }

        viewModelScope.launch {
            libraryRepo.searchHistoryFlow.collect { queries ->
                localState.update { it.copy(searchHistory = queries) }
                refreshDatabaseStats()
            }
        }

        viewModelScope.launch {
            libraryRepo.playHistoryCountFlow.collect {
                refreshDatabaseStats()
            }
        }

        viewModelScope.launch {
            libraryRepo.playlistsFlow.collect { dbPlaylists ->
                localState.update { it.copy(playlists = dbPlaylists) }
            }
        }

        viewModelScope.launch {
            libraryRepo.listeningStatsFlow.collect { stats ->
                localState.update { it.copy(listeningStats = stats) }
            }
        }

        viewModelScope.launch {
            combine(
                libraryRepo.podcastShowsFlow,
                libraryRepo.podcastEpisodesFlow,
            ) { shows, episodes ->
                shows to episodes
            }.collect { (shows, episodes) ->
                if (shows.isNotEmpty() || episodes.isNotEmpty()) {
                    localState.update {
                        it.copy(
                            podcastShows = shows,
                            podcastEpisodes = episodes,
                        )
                    }
                }
            }
        }

        // Autoplay watcher, lyrics sync tracker, and podcast progress checkpoint loop
        viewModelScope.launch {
            playbackConnection.snapshot.collect { snap ->
                val track = snap.currentTrack
                if (track != null && !track.isPodcastEpisode && savedMusicSpeedBeforePodcast != null) {
                    val restoreSpeed = savedMusicSpeedBeforePodcast!!
                    savedMusicSpeedBeforePodcast = null
                    PlaybackPreferencesStore.setPlaybackSpeed(restoreSpeed)
                }

                if (track != null &&
                    !track.isPodcastEpisode &&
                    PlaybackPreferencesStore.state.value.autoplayEnabled &&
                    snap.queue.isNotEmpty() &&
                    snap.currentTrackIndex >= snap.queue.lastIndex &&
                    lastAutoplaySeedTrackId != track.id
                ) {
                    lastAutoplaySeedTrackId = track.id
                    appendAutoplayRadioTracks(track)
                }

                if (track != null && localState.value.isLyricsSheetOpen) {
                    val currentLoadedId = when (val st = localState.value.lyricsState) {
                        is LyricsUiState.Available -> st.document.trackId
                        is LyricsUiState.Empty -> st.trackId
                        else -> activeLyricsTrackId
                    }
                    if (currentLoadedId != track.id) {
                        loadLyricsForTrack(track)
                    }
                }
            }
        }

        viewModelScope.launch {
            while (true) {
                delay(3_000L)
                val snap = playbackConnection.snapshot.value
                val track = snap.currentTrack
                if (snap.isPlaying && track != null && track.isPodcastEpisode) {
                    withContext(Dispatchers.IO) {
                        libraryRepo.updatePodcastEpisodeProgress(
                            episodeId = track.id,
                            positionMs = snap.progressMs,
                            durationMs = snap.durationMs,
                        )
                    }
                }
            }
        }

        if (LocalAudioScanner.hasAudioReadPermission(application)) {
            scanLocalAudio()
        }

        refreshQuickPicks()
        refreshFeatured()
        refreshCacheStats()
        refreshAudioOutputDevices()
    }

    fun connectPlayback() {
        playbackConnection.connect()
    }

    fun disconnectPlayback() {
        playbackConnection.disconnect()
    }

    fun refreshQuickPicks() {
        if (PlaybackPreferencesStore.state.value.offlineModeEnabled) {
            return
        }
        val baseUrl = PlaybackPreferencesStore.state.value.backendBaseUrl
        val activeMood = localState.value.moodFilterChips.firstOrNull {
            it.id == localState.value.selectedMoodChipId
        }
        val includeVideos = PlaybackPreferencesStore.state.value.includeMusicVideos
        viewModelScope.launch {
            localState.update { it.copy(quickPicksStatus = CatalogSyncStatus.Loading) }
            val (homePayload, homeStatus) = catalogRepository.fetchHomeDiscovery(
                moodParams = activeMood?.params,
                includeVideos = includeVideos,
            )
            if (homePayload != null && homeStatus is CatalogSyncStatus.LiveBackend) {
                val quickTracks = homePayload.quickPicks.map { with(InnerTubeBrowseParser) { it.toUiTrack() } }
                if (quickTracks.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        libraryRepo.cacheCatalogTracks(quickTracks)
                    }
                }
                localState.update { state ->
                    val localUi = state.localTrackEntities.map { it.toUiTrack() }
                    val newSectionTracks = homePayload.sections.flatMap { it.tracks }
                    val newSectionAlbums = homePayload.sections.flatMap { it.albums }
                    state.copy(
                        tracks = (localUi + quickTracks + newSectionTracks + state.tracks + FakeCatalogRepository.tracks).distinctBy { it.id },
                        albums = (newSectionAlbums + state.albums).distinctBy { it.id },
                        featuredSections = homePayload.sections.ifEmpty { state.featuredSections },
                        moodFilterChips = homePayload.moodChips.ifEmpty { state.moodFilterChips },
                        quickPicksStatus = homeStatus,
                        featuredStatus = homeStatus,
                    )
                }
                return@launch
            }
            val acceptCodecs = CodecCapabilityMatrix.inspect(getApplication()).acceptCodecsParam()
            val (tracks, status) = catalogRepository.fetchQuickPicks(baseUrl, acceptCodecs = acceptCodecs)
            if (status is CatalogSyncStatus.LiveBackend && tracks.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    libraryRepo.cacheCatalogTracks(tracks)
                }
            }
            localState.update { state ->
                val localUi = state.localTrackEntities.map { it.toUiTrack() }
                val mergedTracks = if (status is CatalogSyncStatus.LiveBackend) {
                    (localUi + tracks + state.tracks + FakeCatalogRepository.tracks).distinctBy { it.id }
                } else {
                    (localUi + state.tracks + FakeCatalogRepository.tracks).distinctBy { it.id }
                }
                state.copy(
                    tracks = mergedTracks,
                    quickPicksStatus = status,
                )
            }
        }
    }

    fun selectMoodChip(chipId: String?) {
        val toggled = if (chipId != null && localState.value.selectedMoodChipId == chipId) null else chipId
        localState.update { it.copy(selectedMoodChipId = toggled) }
        refreshFeatured()
    }

    fun refreshFeatured() {
        val baseUrl = PlaybackPreferencesStore.state.value.backendBaseUrl
        val activeMood = localState.value.moodFilterChips.firstOrNull {
            it.id == localState.value.selectedMoodChipId
        }
        val includeVideos = PlaybackPreferencesStore.state.value.includeMusicVideos
        viewModelScope.launch {
            localState.update { it.copy(featuredStatus = CatalogSyncStatus.Loading) }
            if (!PlaybackPreferencesStore.state.value.offlineModeEnabled) {
                val (homePayload, homeStatus) = catalogRepository.fetchHomeDiscovery(
                    moodParams = activeMood?.params,
                    includeVideos = includeVideos,
                )
                if (homePayload != null && homeStatus is CatalogSyncStatus.LiveBackend) {
                    val quickTracks = homePayload.quickPicks.map { with(InnerTubeBrowseParser) { it.toUiTrack() } }
                    localState.update { state ->
                        val newTracks = homePayload.sections.flatMap { it.tracks }
                        val newAlbums = homePayload.sections.flatMap { it.albums }
                        state.copy(
                            featuredSections = homePayload.sections,
                            featuredStatus = homeStatus,
                            quickPicksStatus = homeStatus,
                            moodFilterChips = if (activeMood == null && homePayload.moodChips.isNotEmpty()) {
                                homePayload.moodChips
                            } else {
                                state.moodFilterChips
                            },
                            tracks = (quickTracks + newTracks + state.tracks).distinctBy { it.id },
                            albums = (newAlbums + state.albums).distinctBy { it.id },
                        )
                    }
                    return@launch
                }
            }
            val acceptCodecs = CodecCapabilityMatrix.inspect(getApplication()).acceptCodecsParam()
            val (sections, status) = if (PlaybackPreferencesStore.state.value.offlineModeEnabled) {
                catalogRepository.fetchFeaturedSections("http://127.0.0.1:1")
            } else {
                catalogRepository.fetchFeaturedSections(
                    baseUrl,
                    acceptCodecs = acceptCodecs,
                    moodParams = activeMood?.params,
                    includeVideos = includeVideos,
                )
            }
            localState.update { state ->
                val newTracks = sections.flatMap { it.tracks }
                val newAlbums = sections.flatMap { it.albums }
                state.copy(
                    featuredSections = sections,
                    featuredStatus = status,
                    tracks = (newTracks + state.tracks).distinctBy { it.id },
                    albums = (newAlbums + state.albums).distinctBy { it.id },
                )
            }
        }
    }

    fun refreshUploads() {
        if (PlaybackPreferencesStore.state.value.offlineModeEnabled) {
            localState.update {
                it.copy(
                    uploadsStatus = CatalogSyncStatus.OfflineFallback("Offline mode enabled."),
                    uploadsSignInRequired = false,
                )
            }
            return
        }
        viewModelScope.launch {
            localState.update {
                it.copy(
                    uploadsStatus = CatalogSyncStatus.Loading,
                    uploadsSignInRequired = false,
                )
            }
            when (val result = catalogRepository.fetchUploads(limit = 50)) {
                is UploadsBrowseResult.Ready -> {
                    val mapped = result.tracks.map { with(InnerTubeBrowseParser) { it.toUiTrack() } }
                    localState.update { state ->
                        state.copy(
                            uploadTracks = mapped,
                            tracks = (mapped + state.tracks).distinctBy { it.id },
                            uploadsStatus = CatalogSyncStatus.LiveBackend(DirectInnerTubeClient.RESOLVER_VERSION),
                            uploadsSignInRequired = false,
                        )
                    }
                }
                UploadsBrowseResult.SignInRequired -> {
                    localState.update {
                        it.copy(
                            uploadTracks = emptyList(),
                            uploadsStatus = CatalogSyncStatus.Idle,
                            uploadsSignInRequired = true,
                        )
                    }
                }
                is UploadsBrowseResult.Unavailable -> {
                    localState.update {
                        it.copy(
                            uploadsStatus = CatalogSyncStatus.OfflineFallback(result.reason),
                            uploadsSignInRequired = false,
                        )
                    }
                }
            }
        }
    }

    fun refreshAudioPermissionState() {
        val granted = LocalAudioScanner.hasAudioReadPermission(getApplication())
        localState.update { it.copy(hasLocalAudioPermission = granted) }
    }

    fun scanLocalAudio() {
        viewModelScope.launch {
            localState.update { it.copy(isScanningLocalAudio = true, lastLocalScanMessage = null) }
            val result = withContext(Dispatchers.IO) {
                LocalAudioScanner.scanMediaStore(getApplication())
            }
            if (result.permissionGranted && result.errorMessage == null) {
                withContext(Dispatchers.IO) {
                    libraryRepo.replaceScannedLocalTracks(result.tracks)
                }
                refreshDatabaseStats()
            }
            localState.update {
                it.copy(
                    hasLocalAudioPermission = result.permissionGranted,
                    isScanningLocalAudio = false,
                    lastLocalScanMessage = result.errorMessage,
                )
            }
        }
    }

    fun setLibraryFilter(filter: LibraryFilter) {
        localState.update {
            it.copy(
                libraryFilter = filter,
                showFoldersInSongsTab = if (filter != LibraryFilter.LOCAL) false else it.showFoldersInSongsTab,
            )
        }
        viewModelScope.launch { preferencesRepo.setLibraryFilter(filter) }
    }

    fun setLibrarySort(sort: LibrarySort) {
        localState.update { it.copy(librarySort = sort) }
        viewModelScope.launch { preferencesRepo.setLibrarySort(sort) }
    }

    fun toggleLibraryViewMode() {
        val next = if (localState.value.libraryViewMode == LibraryViewMode.LIST) {
            LibraryViewMode.GRID
        } else {
            LibraryViewMode.LIST
        }
        localState.update { it.copy(libraryViewMode = next) }
        viewModelScope.launch { preferencesRepo.setLibraryViewMode(next) }
    }

    fun setShowFoldersInSongsTab(show: Boolean) {
        localState.update { it.copy(showFoldersInSongsTab = show, selectedFolderPath = null) }
    }

    fun selectLocalFolder(folderPath: String?) {
        localState.update { it.copy(selectedFolderPath = folderPath) }
    }

    fun setOfflineModeEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setOfflineModeEnabled(enabled)
        viewModelScope.launch {
            preferencesRepo.setOfflineModeEnabled(enabled)
            refreshCacheStats()
        }
    }

    fun toggleTrackDownload(track: UiTrack) {
        if (track.id.startsWith("local:")) return
        if (OfflineDownloadManager.isDownloadBlocked(track.id)) {
            localState.update {
                it.copy(
                    userNoticeMessage = getApplication<Application>().getString(R.string.download_metadata_only_notice),
                )
            }
            return
        }
        val currentlyDownloaded = track.id in localState.value.downloadedTrackIds
        if (currentlyDownloaded) {
            viewModelScope.launch(Dispatchers.IO) {
                downloadManager.removeDownload(track.id)
                refreshOfflineStorageStatsNow()
            }
        } else {
            downloadManager.enqueueDownload(track)
        }
    }

    fun downloadAlbum(album: UiAlbum) {
        if (album.tracks.isEmpty()) return
        val downloadable = album.tracks.filter {
            !it.id.startsWith("local:") && !OfflineDownloadManager.isDownloadBlocked(it.id)
        }
        if (downloadable.isEmpty()) {
            if (album.tracks.any { OfflineDownloadManager.isDownloadBlocked(it.id) }) {
                localState.update {
                    it.copy(
                        userNoticeMessage = getApplication<Application>().getString(R.string.download_metadata_only_notice),
                    )
                }
            }
            return
        }
        downloadManager.enqueueBatch(downloadable)
    }

    fun clearUserNotice() {
        localState.update { it.copy(userNoticeMessage = null) }
    }

    fun clearAllDownloads() {
        viewModelScope.launch(Dispatchers.IO) {
            downloadManager.clearAllDownloads()
            refreshOfflineStorageStatsNow()
            refreshDatabaseStatsNow()
        }
    }

    private suspend fun refreshOfflineStorageStatsNow() {
        val stats = withContext(Dispatchers.IO) { downloadManager.inspectStorageStats() }
        localState.update { it.copy(offlineStorageStats = stats) }
    }

    fun selectLibraryTab(tab: LibraryTab) {
        localState.update { it.copy(activeLibraryTab = tab) }
    }

    fun selectSettingsTab(tab: SettingsTab) {
        localState.update { it.copy(activeSettingsTab = tab) }
        if (tab == SettingsTab.CACHE) {
            refreshCacheStats()
            viewModelScope.launch { refreshOfflineStorageStatsNow() }
        } else if (tab == SettingsTab.DATABASE) {
            refreshDatabaseStats()
        }
    }

    fun setPodcastsTabEnabled(enabled: Boolean) {
        localState.update { state ->
            val nextTab =
                if (!enabled && state.activeLibraryTab == LibraryTab.PODCASTS) {
                    LibraryTab.QUICK_PICKS
                } else {
                    state.activeLibraryTab
                }
            state.copy(
                podcastsTabEnabled = enabled,
                activeLibraryTab = nextTab,
            )
        }
        viewModelScope.launch { preferencesRepo.setPodcastsTabEnabled(enabled) }
    }

    fun setDynamicColorEnabled(enabled: Boolean) {
        localState.update { it.copy(dynamicColorEnabled = enabled) }
        viewModelScope.launch { preferencesRepo.setDynamicColorEnabled(enabled) }
    }

    fun setIncludeMusicVideosInSearch(enabled: Boolean) {
        PlaybackPreferencesStore.setIncludeMusicVideos(enabled)
        viewModelScope.launch { preferencesRepo.setIncludeMusicVideos(enabled) }
        if (localState.value.searchQuery.isNotBlank()) {
            if (localState.value.searchCategory == SearchCategory.YTDLP ||
                localState.value.searchCategory == SearchCategory.SONGS
            ) {
                triggerYtdlpSearch(immediate = true)
            } else {
                triggerSearch(immediate = true)
            }
        }
    }

    fun setWifiQuality(quality: StreamQuality) {
        PlaybackPreferencesStore.setWifiQuality(quality)
        viewModelScope.launch { preferencesRepo.setWifiQuality(quality) }
    }

    fun setMobileQuality(quality: StreamQuality) {
        PlaybackPreferencesStore.setMobileQuality(quality)
        viewModelScope.launch { preferencesRepo.setMobileQuality(quality) }
    }

    fun expandFullPlayer() {
        localState.update { it.copy(isFullPlayerExpanded = true) }
    }

    fun collapseFullPlayer() {
        localState.update {
            it.copy(
                isFullPlayerExpanded = false,
                isQueueSheetOpen = false,
                isDspSheetOpen = false,
                isLyricsSheetOpen = false,
                isSleepTimerSheetOpen = false,
            )
        }
    }

    fun setQueueSheetOpen(open: Boolean) {
        localState.update {
            it.copy(
                isQueueSheetOpen = open,
                isDspSheetOpen = if (open) false else it.isDspSheetOpen,
                isLyricsSheetOpen = if (open) false else it.isLyricsSheetOpen,
                isSleepTimerSheetOpen = if (open) false else it.isSleepTimerSheetOpen,
            )
        }
    }

    fun setDspSheetOpen(open: Boolean) {
        localState.update {
            it.copy(
                isDspSheetOpen = open,
                isQueueSheetOpen = if (open) false else it.isQueueSheetOpen,
                isLyricsSheetOpen = if (open) false else it.isLyricsSheetOpen,
                isSleepTimerSheetOpen = if (open) false else it.isSleepTimerSheetOpen,
            )
        }
    }

    fun setLyricsSheetOpen(open: Boolean) {
        localState.update {
            it.copy(
                isLyricsSheetOpen = open,
                isQueueSheetOpen = if (open) false else it.isQueueSheetOpen,
                isDspSheetOpen = if (open) false else it.isDspSheetOpen,
                isSleepTimerSheetOpen = if (open) false else it.isSleepTimerSheetOpen,
            )
        }
        if (open) {
            uiState.value.currentTrack?.let { loadLyricsForTrack(it) }
        }
    }

    fun setSleepTimerSheetOpen(open: Boolean) {
        localState.update {
            it.copy(
                isSleepTimerSheetOpen = open,
                isQueueSheetOpen = if (open) false else it.isQueueSheetOpen,
                isDspSheetOpen = if (open) false else it.isDspSheetOpen,
                isLyricsSheetOpen = if (open) false else it.isLyricsSheetOpen,
            )
        }
    }

    fun setStatsSheetOpen(open: Boolean) {
        localState.update { it.copy(isStatsSheetOpen = open) }
    }

    fun setOutputPickerSheetOpen(open: Boolean) {
        if (open) {
            refreshAudioOutputDevices()
        }
        localState.update { it.copy(isOutputPickerSheetOpen = open) }
    }

    fun refreshAudioOutputDevices() {
        val selectedId = PlaybackPreferencesStore.state.value.preferredAudioOutputDeviceId
        val devices = AudioOutputCapabilities.enumerateOutputDevices(getApplication(), selectedId)
        PlaybackStateBridge.reportAudioOutputDevices(devices, selectedId)
    }

    fun selectAudioOutputDevice(deviceId: Int?) {
        playbackConnection.setPreferredAudioOutputDevice(deviceId)
        viewModelScope.launch {
            preferencesRepo.setPreferredAudioOutputDeviceId(deviceId)
            refreshAudioOutputDevices()
        }
    }

    fun setAnimatedClipMode(mode: AnimatedClipMode) {
        PlaybackPreferencesStore.setAnimatedClipMode(mode)
        viewModelScope.launch { preferencesRepo.setAnimatedClipMode(mode) }
    }

    fun setAnimatedClipAudioSync(enabled: Boolean) {
        PlaybackPreferencesStore.setAnimatedClipAudioSync(enabled)
        viewModelScope.launch { preferencesRepo.setAnimatedClipAudioSync(enabled) }
    }

    fun setLockScreenCoverEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setLockScreenCoverEnabled(enabled)
        viewModelScope.launch { preferencesRepo.setLockScreenCoverEnabled(enabled) }
    }

    fun setResumeOnDeviceConnect(enabled: Boolean) {
        PlaybackPreferencesStore.setResumeOnDeviceConnect(enabled)
        viewModelScope.launch { preferencesRepo.setResumeOnDeviceConnect(enabled) }
    }

    fun setStartPlayingOnLaunch(enabled: Boolean) {
        PlaybackPreferencesStore.setStartPlayingOnLaunch(enabled)
        viewModelScope.launch { preferencesRepo.setStartPlayingOnLaunch(enabled) }
    }

    fun setKeepPlayingOnTaskRemoved(enabled: Boolean) {
        PlaybackPreferencesStore.setKeepPlayingOnTaskRemoved(enabled)
        viewModelScope.launch { preferencesRepo.setKeepPlayingOnTaskRemoved(enabled) }
    }

    fun refreshBatteryOptimizationStatus() {
        val status = BatteryOptimizationHelper.inspectStatus(getApplication())
        localState.update { it.copy(batteryOptimizationStatus = status) }
    }

    fun clearClipCache() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                CacheManager.clearClipCache(getApplication())
            }
            refreshCacheStats()
        }
    }

    fun setEqEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setEqEnabled(enabled)
        persistCurrentDsp()
    }

    fun selectEqPreset(preset: EqPreset) {
        PlaybackPreferencesStore.selectEqPreset(preset)
        persistCurrentDsp()
    }

    fun setEqBandGain(bandIndex: Int, gainDb: Float) {
        PlaybackPreferencesStore.setEqBandGain(bandIndex, gainDb)
        persistCurrentDsp()
    }

    fun setBassBoostDb(db: Float) {
        PlaybackPreferencesStore.setBassBoostDb(db)
        persistCurrentDsp()
    }

    fun setPreampDb(db: Float) {
        PlaybackPreferencesStore.setPreampDb(db)
        persistCurrentDsp()
    }

    fun setLoudnessNormalization(enabled: Boolean) {
        PlaybackPreferencesStore.setLoudnessNormalization(enabled)
        persistCurrentDsp()
    }

    fun setGaplessEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setGaplessEnabled(enabled)
        persistCurrentDsp()
    }

    fun setCrossfadeSeconds(seconds: Int) {
        PlaybackPreferencesStore.setCrossfadeSeconds(seconds)
        persistCurrentDsp()
    }

    fun setBitPerfectUsbRequested(enabled: Boolean) {
        PlaybackPreferencesStore.setBitPerfectUsbRequested(enabled)
        persistCurrentDsp()
    }

    fun setPlaybackSpeed(speed: Float) {
        PlaybackPreferencesStore.setPlaybackSpeed(speed)
        persistCurrentDsp()
    }

    fun setPlaybackPitch(pitch: Float) {
        PlaybackPreferencesStore.setPlaybackPitch(pitch)
        persistCurrentDsp()
    }

    fun resetSpeedAndPitch() {
        PlaybackPreferencesStore.setPlaybackSpeed(1.0f)
        PlaybackPreferencesStore.setPlaybackPitch(1.0f)
        persistCurrentDsp()
    }

    fun setSpatial8dEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setSpatial8dEnabled(enabled)
        persistCurrentDsp()
    }

    fun setSpatial8dIntensity(intensity: Float) {
        PlaybackPreferencesStore.setSpatial8dIntensity(intensity)
        persistCurrentDsp()
    }

    fun setSpatial8dSpeedHz(speedHz: Float) {
        PlaybackPreferencesStore.setSpatial8dSpeedHz(speedHz)
        persistCurrentDsp()
    }

    fun resetSpatial8d() {
        PlaybackPreferencesStore.resetSpatial8d()
        persistCurrentDsp()
    }

    fun setDjModeEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setDjModeEnabled(enabled)
        persistCurrentDsp()
    }

    fun setDjTransitionDurationSeconds(seconds: Int) {
        PlaybackPreferencesStore.setDjTransitionDurationSeconds(seconds)
        persistCurrentDsp()
    }

    fun setDjBpmAwareEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setDjBpmAwareEnabled(enabled)
        persistCurrentDsp()
    }

    fun resetDjMode() {
        PlaybackPreferencesStore.resetDjMode()
        persistCurrentDsp()
    }

    fun setAutoplayEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setAutoplayEnabled(enabled)
        viewModelScope.launch { preferencesRepo.setAutoplayEnabled(enabled) }
    }

    fun setAllowServerTranscoding(enabled: Boolean) {
        PlaybackPreferencesStore.setAllowServerTranscoding(enabled)
        viewModelScope.launch { preferencesRepo.setAllowServerTranscoding(enabled) }
    }

    fun setRustEngineForAllFormats(enabled: Boolean) {
        PlaybackPreferencesStore.setRustEngineForAllFormats(enabled)
        viewModelScope.launch { preferencesRepo.setRustEngineForAllFormats(enabled) }
    }

    fun setResolutionStrategy(strategy: ResolutionStrategy) {
        PlaybackPreferencesStore.setResolutionStrategy(strategy)
        viewModelScope.launch { preferencesRepo.setResolutionStrategy(strategy) }
    }

    fun setPreferDirectInnerTube(enabled: Boolean) {
        PlaybackPreferencesStore.setPreferDirectInnerTube(enabled)
        viewModelScope.launch { preferencesRepo.setPreferDirectInnerTube(enabled) }
    }

    fun saveBackendBaseUrl(rawUrl: String) {
        val trimmed = rawUrl.trim()
        if (com.example.data.remote.BackendClientFactory.isDisallowedDirectYouTubeApiUrl(trimmed)) {
            localState.update {
                it.copy(backendConnectionStatus = "Use a self-hosted backend URL (not youtube.com).")
            }
            return
        }
        val sanitized = com.example.data.remote.BackendClientFactory.sanitizeStoredBaseUrl(
            trimmed,
            com.example.BuildConfig.BACKEND_BASE_URL,
        )
        PlaybackPreferencesStore.setBackendBaseUrl(sanitized)
        viewModelScope.launch { preferencesRepo.setBackendBaseUrl(sanitized) }
        localState.update { it.copy(backendConnectionStatus = "Saved: $sanitized") }
    }

    fun resetBackendBaseUrl() {
        val defaultUrl = com.example.BuildConfig.BACKEND_BASE_URL
        PlaybackPreferencesStore.setBackendBaseUrl(defaultUrl)
        viewModelScope.launch { preferencesRepo.setBackendBaseUrl(defaultUrl) }
        localState.update { it.copy(backendConnectionStatus = "Reset to default: $defaultUrl") }
    }

    fun testBackendConnection() {
        val url = PlaybackPreferencesStore.state.value.backendBaseUrl
        localState.update { it.copy(backendConnectionStatus = "Testing $url…") }
        viewModelScope.launch {
            val result = catalogRepository.checkHealth(url)
            val statusMessage = result.fold(
                onSuccess = { health ->
                    val itInfo = health.innertube?.let {
                        if (it.enabled) "InnerTube ${it.version ?: "on"}" else "InnerTube off"
                    } ?: "InnerTube n/a"
                    "Connected (${health.status} · $itInfo)"
                },
                onFailure = { err ->
                    "Unreachable: ${err.message ?: "connection failed"}"
                },
            )
            localState.update { it.copy(backendConnectionStatus = statusMessage) }
        }
    }

    fun setEffectsEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setEffectsEnabled(enabled)
        persistCurrentDsp()
    }

    fun resetAllAudioEffects() {
        PlaybackPreferencesStore.resetAllAudioEffects()
        persistCurrentDsp()
        persistEffectsProfiles()
    }

    fun setAutoHeadroomEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setAutoHeadroomEnabled(enabled)
        persistCurrentDsp()
    }

    fun setLimiterEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setLimiterEnabled(enabled)
        persistCurrentDsp()
    }

    fun setLimiterCeilingDb(db: Float) {
        PlaybackPreferencesStore.setLimiterCeilingDb(db)
        persistCurrentDsp()
    }

    fun setUseSystemEqualizer(enabled: Boolean) {
        PlaybackPreferencesStore.setUseSystemEqualizer(enabled)
        persistCurrentDsp()
    }

    fun setSpatial8dPeriodSec(periodSec: Float) {
        PlaybackPreferencesStore.setSpatial8dPeriodSec(periodSec)
        persistCurrentDsp()
    }

    fun setSpatial8dDirection(direction: com.example.playback.Spatial8dDirection) {
        PlaybackPreferencesStore.setSpatial8dDirection(direction)
        persistCurrentDsp()
    }

    fun setSystemSpatializerEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setSystemSpatializerEnabled(enabled)
        persistCurrentDsp()
    }

    fun setStereoWidth(width: Float) {
        PlaybackPreferencesStore.setStereoWidth(width)
        persistCurrentDsp()
    }

    fun setBalance(balance: Float) {
        PlaybackPreferencesStore.setBalance(balance)
        persistCurrentDsp()
    }

    fun setReverbMode(mode: com.example.playback.ReverbMode) {
        PlaybackPreferencesStore.setReverbMode(mode)
        persistCurrentDsp()
    }

    fun setReverbParams(mix: Float, roomSize: Float, damping: Float) {
        PlaybackPreferencesStore.setReverbParams(mix, roomSize, damping)
        persistCurrentDsp()
    }

    fun setDelayEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setDelayEnabled(enabled)
        persistCurrentDsp()
    }

    fun setDelayParams(timeMs: Float, feedback: Float, mix: Float, pingPong: Boolean) {
        PlaybackPreferencesStore.setDelayParams(timeMs, feedback, mix, pingPong)
        persistCurrentDsp()
    }

    fun setVoiceClarityEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setVoiceClarityEnabled(enabled)
        persistCurrentDsp()
    }

    fun setVoiceClarityAmount(amount: Float) {
        PlaybackPreferencesStore.setVoiceClarityAmount(amount)
        persistCurrentDsp()
    }

    fun setCrossfeedEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setCrossfeedEnabled(enabled)
        persistCurrentDsp()
    }

    fun setCrossfeedAmount(amount: Float) {
        PlaybackPreferencesStore.setCrossfeedAmount(amount)
        persistCurrentDsp()
    }

    fun setLoudnessEnhancerEnabled(enabled: Boolean) {
        PlaybackPreferencesStore.setLoudnessEnhancerEnabled(enabled)
        persistCurrentDsp()
    }

    fun setLoudnessEnhancerDb(db: Float) {
        PlaybackPreferencesStore.setLoudnessEnhancerDb(db)
        persistCurrentDsp()
    }

    fun saveCustomEqPreset(name: String) {
        val dsp = PlaybackPreferencesStore.state.value.dsp.clamped()
        val preset = com.example.playback.CustomEqPreset(
            id = "custom_${System.currentTimeMillis()}",
            name = name,
            bandGainsDb = dsp.bandGainsDb,
            preampDb = dsp.preampDb,
            bassBoostDb = dsp.bassBoostDb,
            source = "custom",
        )
        PlaybackPreferencesStore.addOrUpdateCustomPresets(listOf(preset))
        PlaybackPreferencesStore.applyCustomPreset(preset)
        persistCurrentDsp()
        persistEffectsProfiles()
    }

    fun importCustomEqPresets(presets: List<com.example.playback.CustomEqPreset>) {
        PlaybackPreferencesStore.addOrUpdateCustomPresets(presets)
        persistEffectsProfiles()
    }

    fun applyCustomEqPreset(preset: com.example.playback.CustomEqPreset) {
        PlaybackPreferencesStore.applyCustomPreset(preset)
        persistCurrentDsp()
        persistEffectsProfiles()
    }

    fun deleteCustomEqPreset(presetId: String) {
        PlaybackPreferencesStore.deleteCustomPreset(presetId)
        persistEffectsProfiles()
    }

    fun setAutoSwitchContentProfile(enabled: Boolean) {
        PlaybackPreferencesStore.setAutoSwitchContentProfile(enabled)
        persistEffectsProfiles()
    }

    fun setAutoSwitchDeviceProfile(enabled: Boolean) {
        PlaybackPreferencesStore.setAutoSwitchDeviceProfile(enabled)
        persistEffectsProfiles()
    }

    fun saveCurrentAsContentProfile(kind: com.example.playback.AudioProfileContentKind) {
        PlaybackPreferencesStore.saveCurrentAsContentProfile(kind)
        persistEffectsProfiles()
    }

    fun saveCurrentAsDeviceProfile(route: com.example.playback.AudioOutputProfileRoute) {
        PlaybackPreferencesStore.saveCurrentAsDeviceProfile(route)
        persistEffectsProfiles()
    }

    fun saveCurrentAsPodcastShowOverride(showId: String, showTitle: String) {
        PlaybackPreferencesStore.saveCurrentAsPodcastShowOverride(showId, showTitle)
        persistEffectsProfiles()
    }

    fun clearPodcastShowOverride(showId: String) {
        PlaybackPreferencesStore.clearPodcastShowOverride(showId)
        persistEffectsProfiles()
    }

    private fun persistCurrentDsp() {
        val snapshot = PlaybackPreferencesStore.state.value.dsp
        viewModelScope.launch { preferencesRepo.saveDspSettings(snapshot) }
    }

    private fun persistEffectsProfiles() {
        val profiles = PlaybackPreferencesStore.state.value.effectsProfiles
        viewModelScope.launch { preferencesRepo.saveEffectsProfiles(profiles) }
    }

    fun refreshCacheStats() {
        val prefs = PlaybackPreferencesStore.state.value
        viewModelScope.launch {
            val (stats, cachedIds) = withContext(Dispatchers.IO) {
                val snap = CacheManager.inspectStats(
                    context = getApplication(),
                    songCacheMaxMb = prefs.songCacheMaxMb,
                    imageCacheMaxMb = prefs.imageCacheMaxMb,
                )
                val ids = CacheManager.getCachedTrackIds(getApplication())
                snap to ids
            }
            localState.update { it.copy(cacheStats = stats, cachedTrackIds = cachedIds) }
        }
    }

    fun setSongCacheMaxMb(maxMb: Int) {
        val currentImageMax = PlaybackPreferencesStore.state.value.imageCacheMaxMb
        PlaybackPreferencesStore.setCacheLimits(songMaxMb = maxMb, imageMaxMb = currentImageMax)
        viewModelScope.launch {
            preferencesRepo.setSongCacheMaxMb(maxMb)
            refreshCacheStats()
        }
    }

    fun setImageCacheMaxMb(maxMb: Int) {
        val currentSongMax = PlaybackPreferencesStore.state.value.songCacheMaxMb
        PlaybackPreferencesStore.setCacheLimits(songMaxMb = currentSongMax, imageMaxMb = maxMb)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                CacheManager.configureImageCache(getApplication(), maxMb)
            }
            preferencesRepo.setImageCacheMaxMb(maxMb)
            refreshCacheStats()
        }
    }

    fun clearSongCache() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                CacheManager.clearAudioCache(getApplication())
            }
            refreshCacheStats()
        }
    }

    fun clearImageCache() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                CacheManager.clearImageCache(getApplication())
            }
            refreshCacheStats()
        }
    }

    fun refreshDatabaseStats() {
        viewModelScope.launch(Dispatchers.IO) {
            refreshDatabaseStatsNow()
        }
    }

    private suspend fun refreshDatabaseStatsNow() {
        val stats = libraryRepo.getDatabaseStats()
        localState.update { it.copy(databaseStats = stats) }
    }

    fun clearPlaybackHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.clearPlaybackHistory()
            refreshDatabaseStatsNow()
        }
    }

    fun exportBackupToUri(uri: Uri, contentResolver: ContentResolver) {
        viewModelScope.launch {
            localState.update { it.copy(backupStatus = BackupOperationStatus.InProgress) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val prefs = preferencesRepo.preferencesFlow.first()
                    val payload = DatabaseBackupManager.exportToJson(database, prefs)
                    val stream = contentResolver.openOutputStream(uri)
                        ?: error("Unable to open destination document for writing")
                    stream.bufferedWriter(Charsets.UTF_8).use { writer ->
                        writer.write(payload)
                    }
                }
            }
            localState.update { state ->
                state.copy(
                    backupStatus = result.fold(
                        onSuccess = { BackupOperationStatus.ExportSuccess },
                        onFailure = { err ->
                            BackupOperationStatus.Failed(err.message ?: "Export failed")
                        },
                    ),
                )
            }
        }
    }

    fun restoreBackupFromUri(uri: Uri, contentResolver: ContentResolver) {
        viewModelScope.launch {
            localState.update { it.copy(backupStatus = BackupOperationStatus.InProgress) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val rawJson = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                        it.readText()
                    } ?: error("Unable to open backup document for reading")
                    DatabaseBackupManager.restoreFromJson(rawJson, database, preferencesRepo).getOrThrow()
                }
            }
            result.onSuccess { summary ->
                val restoredQueue = withContext(Dispatchers.IO) {
                    libraryRepo.loadRestoredQueue()
                }
                if (restoredQueue != null) {
                    localState.update {
                        it.copy(
                            fallbackQueue = restoredQueue.queue,
                            fallbackTrackIndex = restoredQueue.currentIndex,
                        )
                    }
                }
                refreshDatabaseStats()
                refreshCacheStats()
                localState.update {
                    it.copy(backupStatus = BackupOperationStatus.RestoreSuccess(summary))
                }
            }.onFailure { err ->
                localState.update {
                    it.copy(
                        backupStatus = BackupOperationStatus.Failed(err.message ?: "Restore failed"),
                    )
                }
            }
        }
    }

    private fun notifyMetadataOnlyBlocked() {
        localState.update {
            it.copy(
                userNoticeMessage = getApplication<Application>().getString(
                    R.string.metadata_only_playback_disabled_notice,
                ),
            )
        }
    }

    fun playTrack(track: UiTrack, queueContext: List<UiTrack>? = null) {
        if (track.isMetadataOnly) {
            notifyMetadataOnlyBlocked()
            return
        }
        val baseQueue = (queueContext?.takeIf { it.isNotEmpty() }
            ?: uiState.value.queue.takeIf { it.isNotEmpty() }
            ?: localState.value.tracks)
            .filterNot { it.isMetadataOnly }
        val updatedQueue = if (baseQueue.any { it.id == track.id }) {
            baseQueue
        } else {
            listOf(track) + baseQueue
        }
        val startIndex = updatedQueue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        localState.update {
            it.copy(fallbackQueue = updatedQueue, fallbackTrackIndex = startIndex)
        }
        playbackConnection.playTracks(updatedQueue, startIndex)
    }

    fun playSearchPlaylist(playlist: UiPlaylist) {
        val playableTracks = playlist.tracks.filterNot { it.isMetadataOnly }
        if (playableTracks.isNotEmpty()) {
            localState.update { it.copy(fallbackQueue = playableTracks, fallbackTrackIndex = 0) }
            playbackConnection.playTracks(playableTracks, 0)
            return
        }
        if (playlist.tracks.isNotEmpty()) {
            notifyMetadataOnlyBlocked()
            return
        }
        val prefs = PlaybackPreferencesStore.state.value
        if (prefs.offlineModeEnabled) return
        viewModelScope.launch {
            catalogRepository.fetchPlaylistDetail(prefs.backendBaseUrl, playlist.id)
                .onSuccess { hydrated ->
                    val hydratedTracks = hydrated.tracks.filterNot { it.isMetadataOnly }
                    if (hydratedTracks.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            libraryRepo.cacheCatalogTracks(hydratedTracks)
                        }
                        localState.update { state ->
                            state.copy(
                                fallbackQueue = hydratedTracks,
                                fallbackTrackIndex = 0,
                                searchPlaylists = state.searchPlaylists.map {
                                    if (it.id == hydrated.id) hydrated else it
                                },
                            )
                        }
                        playbackConnection.playTracks(hydratedTracks, 0)
                    } else {
                        localState.update {
                            it.copy(userNoticeMessage = "No playable tracks found in ${playlist.title}.")
                        }
                    }
                }
                .onFailure {
                    localState.update {
                        it.copy(userNoticeMessage = "Unable to load playlist ${playlist.title}.")
                    }
                }
        }
    }

    fun playYtdlpSearchItem(item: UiYtdlpSearchItem) {
        // Items are played in-app via StreamResolver which handles yt: prefixed track IDs.
        val uiTrack = item.toYtdlpUiTrack()
        val playableQueue = localState.value.searchYtdlpItems
            .filter { it.resultType != YtdlpResultType.PLAYLIST }
            .map { it.toYtdlpUiTrack() }
            .ifEmpty { listOf(uiTrack) }
        val startIndex = playableQueue.indexOfFirst { it.id == uiTrack.id }.coerceAtLeast(0)
        localState.update { it.copy(fallbackQueue = playableQueue, fallbackTrackIndex = startIndex) }
        playbackConnection.playTracks(playableQueue, startIndex)
    }

    fun downloadYtdlpSearchItem(item: UiYtdlpSearchItem) {
        // Playlists are opened as shows (episodes downloaded individually); single
        // tracks/episodes download through the backend yt-dlp Range proxy.
        if (item.resultType == YtdlpResultType.PLAYLIST || item.id.startsWith("yt:playlist:")) return
        toggleTrackDownload(item.toYtdlpUiTrack())
    }

    private fun UiYtdlpSearchItem.toYtdlpUiTrack(): UiTrack = UiTrack(
        id = id,
        title = title,
        artistId = "yt_channel",
        artistName = artistName,
        albumId = if (resultType == YtdlpResultType.PLAYLIST) id else "yt_album",
        albumTitle = if (resultType == YtdlpResultType.PLAYLIST) title else "YouTube Music",
        durationSeconds = durationSeconds ?: 0,
        artworkRes = artworkRes,
        artworkUrl = artworkUrl,
        qualityLabel = "YouTube",
        isPodcastEpisode = kind == YtdlpItemKind.PODCAST,
    )

    fun shuffleAll(tracks: List<UiTrack> = uiState.value.filteredSortedSongs.ifEmpty { uiState.value.tracks }) {
        if (tracks.isEmpty()) return
        val shuffled = tracks.shuffled()
        localState.update { it.copy(fallbackQueue = shuffled, fallbackTrackIndex = 0) }
        playbackConnection.playTracks(shuffled, 0)
    }

    fun playLikedTracks(shuffle: Boolean = false) {
        val likedIds = uiState.value.likedTrackIds
        val liked = uiState.value.tracks.filter { it.id in likedIds }
        if (liked.isEmpty()) return
        val queue = if (shuffle) liked.shuffled() else liked
        localState.update { it.copy(fallbackQueue = queue, fallbackTrackIndex = 0) }
        playbackConnection.playTracks(queue, 0)
    }

    fun playNext(track: UiTrack) {
        if (track.isMetadataOnly) {
            notifyMetadataOnlyBlocked()
            return
        }
        if (playbackConnection.snapshot.value.queue.isNotEmpty()) {
            playbackConnection.playNext(track)
        } else {
            val current = localState.value.fallbackQueue.toMutableList()
            if (current.isEmpty()) {
                localState.update { it.copy(fallbackQueue = listOf(track), fallbackTrackIndex = 0) }
                playbackConnection.playTracks(listOf(track), 0)
                return
            }
            val insertIdx = (localState.value.fallbackTrackIndex + 1).coerceIn(0, current.size)
            current.add(insertIdx, track)
            localState.update { it.copy(fallbackQueue = current) }
            viewModelScope.launch(Dispatchers.IO) {
                libraryRepo.persistQueue(
                    tracks = current,
                    currentIndex = localState.value.fallbackTrackIndex,
                    positionMs = 0L,
                    repeatMode = uiState.value.repeatMode,
                    wasPlaying = false,
                )
            }
        }
    }

    fun addToQueue(track: UiTrack) {
        if (track.isMetadataOnly) {
            notifyMetadataOnlyBlocked()
            return
        }
        if (playbackConnection.snapshot.value.queue.isNotEmpty()) {
            playbackConnection.enqueueTracks(listOf(track))
        } else {
            val current = localState.value.fallbackQueue
            if (current.any { it.id == track.id }) return
            val updated = current + track
            localState.update { it.copy(fallbackQueue = updated) }
            viewModelScope.launch(Dispatchers.IO) {
                libraryRepo.persistQueue(
                    tracks = updated,
                    currentIndex = localState.value.fallbackTrackIndex,
                    positionMs = 0L,
                    repeatMode = uiState.value.repeatMode,
                    wasPlaying = false,
                )
            }
        }
    }

    fun startRadio(seedTrack: UiTrack) {
        if (seedTrack.isMetadataOnly) {
            notifyMetadataOnlyBlocked()
            return
        }
        val prefs = PlaybackPreferencesStore.state.value
        viewModelScope.launch {
            localState.update { it.copy(isRadioLoading = true) }
            val fetched = if (!prefs.offlineModeEnabled) {
                catalogRepository.fetchRadioQueue(
                    baseUrl = prefs.backendBaseUrl,
                    trackId = seedTrack.id,
                    limit = 25,
                    seedArtistName = seedTrack.artistName,
                ).getOrNull()
            } else {
                null
            }
            val radioItems = fetched?.takeIf { it.isNotEmpty() }
                ?: buildLocalRadioQueue(seedTrack, uiState.value.tracks)
            if (!fetched.isNullOrEmpty()) {
                withContext(Dispatchers.IO) {
                    libraryRepo.cacheCatalogTracks(fetched)
                }
            }
            val combinedQueue = (listOf(seedTrack) + radioItems.filterNot { it.id == seedTrack.id })
                .distinctBy { it.id }
            lastAutoplaySeedTrackId = seedTrack.id
            localState.update {
                it.copy(
                    isRadioLoading = false,
                    fallbackQueue = combinedQueue,
                    fallbackTrackIndex = 0,
                )
            }
            playbackConnection.playTracks(combinedQueue, 0)
        }
    }

    private fun appendAutoplayRadioTracks(seedTrack: UiTrack) {
        val prefs = PlaybackPreferencesStore.state.value
        viewModelScope.launch {
            val fetched = if (!prefs.offlineModeEnabled) {
                catalogRepository.fetchRadioQueue(
                    baseUrl = prefs.backendBaseUrl,
                    trackId = seedTrack.id,
                    limit = 15,
                    seedArtistName = seedTrack.artistName,
                ).getOrNull()
            } else {
                null
            }
            val candidates = fetched?.takeIf { it.isNotEmpty() }
                ?: buildLocalRadioQueue(seedTrack, uiState.value.tracks)
            val currentQueueIds = playbackConnection.snapshot.value.queue.map { it.id }.toSet()
            val additions = candidates.filterNot { it.id in currentQueueIds }.take(10)
            if (additions.isNotEmpty()) {
                if (!fetched.isNullOrEmpty()) {
                    withContext(Dispatchers.IO) {
                        libraryRepo.cacheCatalogTracks(additions)
                    }
                }
                playbackConnection.enqueueTracks(additions)
            }
        }
    }

    fun enqueueAlbum(album: UiAlbum) {
        if (album.tracks.isEmpty()) return
        if (playbackConnection.snapshot.value.queue.isEmpty()) {
            val current = localState.value.fallbackQueue
            val existingIds = current.map { it.id }.toSet()
            val toAppend = album.tracks.filterNot { it.id in existingIds }
            val updated = current + toAppend
            localState.update { it.copy(fallbackQueue = updated) }
            viewModelScope.launch(Dispatchers.IO) {
                libraryRepo.persistQueue(
                    tracks = updated,
                    currentIndex = localState.value.fallbackTrackIndex,
                    positionMs = 0L,
                    repeatMode = uiState.value.repeatMode,
                    wasPlaying = false,
                )
            }
        } else {
            playbackConnection.enqueueTracks(album.tracks)
        }
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        if (playbackConnection.snapshot.value.queue.isNotEmpty()) {
            playbackConnection.moveQueueItem(fromIndex, toIndex)
        } else {
            val current = localState.value.fallbackQueue.toMutableList()
            if (fromIndex !in current.indices || toIndex !in current.indices) return
            val moved = current.removeAt(fromIndex)
            current.add(toIndex, moved)
            localState.update { it.copy(fallbackQueue = current) }
        }
    }

    fun removeQueueItem(index: Int) {
        if (playbackConnection.snapshot.value.queue.isNotEmpty()) {
            playbackConnection.removeQueueItem(index)
        } else {
            val current = localState.value.fallbackQueue.toMutableList()
            if (index !in current.indices) return
            current.removeAt(index)
            localState.update { it.copy(fallbackQueue = current) }
        }
    }

    fun clearQueue() {
        playbackConnection.clearQueue()
        localState.update {
            it.copy(
                fallbackQueue = emptyList(),
                fallbackTrackIndex = 0,
                isQueueSheetOpen = false,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.persistQueue(
                tracks = emptyList(),
                currentIndex = 0,
                positionMs = 0L,
                repeatMode = RepeatMode.OFF,
                wasPlaying = false,
            )
            refreshDatabaseStatsNow()
        }
    }

    fun togglePlayPause() {
        if (playbackConnection.snapshot.value.queue.isEmpty()) {
            val initialQueue = localState.value.fallbackQueue.ifEmpty { localState.value.tracks }
            val startIdx = localState.value.fallbackTrackIndex.coerceIn(0, (initialQueue.size - 1).coerceAtLeast(0))
            playbackConnection.playTracks(initialQueue, startIdx)
        } else {
            playbackConnection.togglePlayPause()
        }
    }

    fun skipNext() {
        if (playbackConnection.snapshot.value.queue.isEmpty()) {
            val initialQueue = localState.value.fallbackQueue.ifEmpty { localState.value.tracks }
            val nextIdx = if (initialQueue.size > 1) 1 else 0
            playbackConnection.playTracks(initialQueue, nextIdx)
        } else {
            playbackConnection.skipNext()
        }
    }

    fun skipPrevious() {
        if (playbackConnection.snapshot.value.queue.isEmpty()) {
            val initialQueue = localState.value.fallbackQueue.ifEmpty { localState.value.tracks }
            playbackConnection.playTracks(initialQueue, 0)
        } else {
            playbackConnection.skipPrevious()
        }
    }

    fun seekTo(seconds: Int) {
        playbackConnection.seekToSeconds(seconds)
    }

    fun seekToMs(positionMs: Long) {
        playbackConnection.seekToMs(positionMs)
    }

    fun setSleepTimer(minutes: Int, endOfTrack: Boolean = false) {
        playbackConnection.setSleepTimer(minutes = minutes, endOfTrack = endOfTrack)
        localState.update { it.copy(isSleepTimerSheetOpen = false) }
    }

    fun cancelSleepTimer() {
        playbackConnection.cancelSleepTimer()
    }

    fun loadLyricsForTrack(track: UiTrack, forceRefresh: Boolean = false) {
        val requestedTrackId = track.id
        activeLyricsTrackId = requestedTrackId
        lyricsJob?.cancel()
        lyricsJob = viewModelScope.launch {
            localState.update { it.copy(lyricsState = LyricsUiState.Loading) }
            val doc = lyricsRepository.getLyrics(track, forceRefresh = forceRefresh)
            if (activeLyricsTrackId != requestedTrackId) return@launch
            localState.update {
                it.copy(
                    lyricsState = if (doc != null && doc.lines.isNotEmpty()) {
                        LyricsUiState.Available(doc)
                    } else {
                        LyricsUiState.Empty(requestedTrackId)
                    },
                )
            }
        }
    }

    fun cycleRepeatMode() {
        playbackConnection.cycleRepeatMode()
    }

    fun retryPlayback() {
        playbackConnection.retryCurrentTrack()
    }

    fun clearCacheAndRetryPlayback() {
        playbackConnection.clearCacheAndRetryCurrentTrack()
    }

    fun dismissPlaybackError() {
        PlaybackStateBridge.clearError()
    }

    fun toggleLike(trackId: String) {
        val currentlyLiked = trackId in uiState.value.likedTrackIds
        val track = findTrack(trackId) ?: return
        localState.update { state ->
            val updated = if (currentlyLiked) state.likedTrackIds - trackId else state.likedTrackIds + trackId
            state.copy(likedTrackIds = updated)
        }
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.toggleLike(track, currentlyLiked)
            refreshDatabaseStatsNow()
        }
    }

    fun toggleSaveAlbum(albumId: String) {
        val currentlySaved = albumId in uiState.value.savedAlbumIds
        val album = findAlbum(albumId) ?: return
        localState.update { state ->
            val updated = if (currentlySaved) state.savedAlbumIds - albumId else state.savedAlbumIds + albumId
            state.copy(savedAlbumIds = updated)
        }
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.toggleSaveAlbum(album, currentlySaved)
            refreshDatabaseStatsNow()
        }
    }

    fun updateSearchQuery(query: String) {
        localState.update {
            it.copy(
                searchQuery = query,
                searchSuggestions = if (query.isBlank()) emptyList() else it.searchSuggestions,
            )
        }
        triggerSearchSuggestions(query)
        val category = localState.value.searchCategory
        if (category == SearchCategory.YTDLP) {
            triggerYtdlpSearch(immediate = query.isBlank())
        } else {
            triggerSearch(immediate = query.isBlank())
        }
    }

    private fun triggerSearchSuggestions(query: String) {
        suggestionsDebounceJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.length < 2 || PlaybackPreferencesStore.state.value.offlineModeEnabled) {
            localState.update { it.copy(searchSuggestions = emptyList()) }
            return
        }
        suggestionsDebounceJob = viewModelScope.launch {
            delay(220L)
            catalogRepository.fetchSearchSuggestions(trimmed, limit = 8)
                .onSuccess { suggestions ->
                    if (localState.value.searchQuery.trim() == trimmed) {
                        localState.update { it.copy(searchSuggestions = suggestions) }
                    }
                }
        }
    }

    fun selectSearchCategory(category: SearchCategory) {
        val normalized = if (category == SearchCategory.SONGS) SearchCategory.YTDLP else category
        localState.update { it.copy(searchCategory = normalized) }
        if (normalized == SearchCategory.YTDLP) {
            triggerYtdlpSearch(immediate = true)
        } else {
            triggerSearch(immediate = true)
        }
    }

    fun submitSearch(query: String) {
        val trimmed = query.trim()
        val paused = localState.value.isSearchHistoryPaused
        val currentCategory = localState.value.searchCategory
        localState.update { state ->
            val updatedHistory =
                if (trimmed.isNotEmpty() && !paused) {
                    (listOf(trimmed) + state.searchHistory.filterNot {
                        it.equals(trimmed, ignoreCase = true)
                    }).take(12)
                } else {
                    state.searchHistory
                }
            state.copy(
                searchQuery = query,
                searchHistory = updatedHistory,
                searchSuggestions = emptyList(),
            )
        }
        if (trimmed.isNotEmpty() && !paused) {
            viewModelScope.launch(Dispatchers.IO) {
                libraryRepo.recordSearchQuery(trimmed)
                refreshDatabaseStatsNow()
            }
        }
        if (currentCategory == SearchCategory.YTDLP) {
            triggerYtdlpSearch(immediate = true)
        } else {
            triggerSearch(immediate = true)
        }
    }

    fun toggleSearchHistoryPaused() {
        val nextPaused = !localState.value.isSearchHistoryPaused
        localState.update { it.copy(isSearchHistoryPaused = nextPaused) }
        viewModelScope.launch { preferencesRepo.setSearchHistoryPaused(nextPaused) }
    }

    fun clearSearchHistory() {
        localState.update { it.copy(searchHistory = emptyList()) }
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.clearSearchHistory()
            refreshDatabaseStatsNow()
        }
    }

    fun hydrateAlbumDetail(albumId: String) {
        val prefs = PlaybackPreferencesStore.state.value
        if (prefs.offlineModeEnabled || albumId.startsWith("alb_") || albumId.startsWith("local_")) return
        viewModelScope.launch {
            catalogRepository.fetchAlbumDetail(prefs.backendBaseUrl, albumId)
                .onSuccess { hydrated ->
                    if (hydrated.tracks.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            libraryRepo.cacheCatalogTracks(hydrated.tracks)
                        }
                    }
                    localState.update { state ->
                        val updatedAlbums = (listOf(hydrated) + state.albums).distinctBy { it.id }
                        val updatedSearchAlbums = state.searchAlbums.map {
                            if (it.id == hydrated.id) hydrated else it
                        }
                        state.copy(
                            albums = updatedAlbums,
                            searchAlbums = updatedSearchAlbums,
                        )
                    }
                }
        }
    }

    fun hydrateArtistDetail(artistId: String) {
        val prefs = PlaybackPreferencesStore.state.value
        if (prefs.offlineModeEnabled || artistId.startsWith("art_") || artistId.startsWith("local_")) return
        viewModelScope.launch {
            catalogRepository.fetchArtistDetail(prefs.backendBaseUrl, artistId)
                .onSuccess { hydration ->
                    if (hydration.artist.topTracks.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            libraryRepo.cacheCatalogTracks(hydration.artist.topTracks)
                        }
                    }
                    localState.update { state ->
                        val updatedArtists = (listOf(hydration.artist) + hydration.relatedArtists + state.artists)
                            .distinctBy { it.id }
                        val updatedAlbums = (hydration.artist.albums + state.albums).distinctBy { it.id }
                        val updatedSearchArtists = state.searchArtists.map {
                            if (it.id == hydration.artist.id) hydration.artist else it
                        }
                        state.copy(
                            artists = updatedArtists,
                            albums = updatedAlbums,
                            searchArtists = updatedSearchArtists,
                        )
                    }
                }
        }
    }

    fun hydrateTrackDetail(trackId: String) {
        val prefs = PlaybackPreferencesStore.state.value
        if (prefs.offlineModeEnabled || trackId.startsWith("sample:") || trackId.startsWith("local:")) return
        viewModelScope.launch {
            catalogRepository.fetchTrackMetadata(prefs.backendBaseUrl, trackId)
                .onSuccess { dto ->
                    val hydrated = catalogRepository.dtoToUiTrack(dto)
                    withContext(Dispatchers.IO) {
                        libraryRepo.cacheCatalogTracks(listOf(hydrated))
                    }
                    localState.update { state ->
                        val updatedTracks = (listOf(hydrated) + state.tracks).distinctBy { it.id }
                        state.copy(tracks = updatedTracks)
                    }
                }
        }
    }

    // --- Phase 8: Isolated Podcasts ---

    fun updatePodcastSearchQuery(query: String) {
        localState.update { it.copy(podcastSearchQuery = query) }
        podcastSearchJob?.cancel()
        podcastSearchJob = viewModelScope.launch {
            delay(350L)
            executePodcastSearch(query)
        }
    }

    fun submitPodcastSearch(query: String = localState.value.podcastSearchQuery) {
        podcastSearchJob?.cancel()
        podcastSearchJob = viewModelScope.launch {
            executePodcastSearch(query)
        }
    }

    private suspend fun executePodcastSearch(query: String) {
        val prefs = PlaybackPreferencesStore.state.value
        if (query.isBlank()) {
            localState.update {
                it.copy(
                    remotePodcastShows = emptyList(),
                    remotePodcastEpisodes = emptyList(),
                    podcastSearchStatus = CatalogSyncStatus.Idle,
                )
            }
            return
        }
        if (prefs.offlineModeEnabled) {
            localState.update {
                it.copy(
                    remotePodcastShows = emptyList(),
                    remotePodcastEpisodes = emptyList(),
                    podcastSearchStatus = CatalogSyncStatus.OfflineFallback("Offline mode enabled"),
                )
            }
            return
        }
        localState.update { it.copy(podcastSearchStatus = CatalogSyncStatus.Loading) }
        val result = catalogRepository.searchPodcasts(prefs.backendBaseUrl, query)
        localState.update {
            it.copy(
                remotePodcastShows = result.shows,
                remotePodcastEpisodes = result.episodes,
                podcastSearchStatus = result.status,
            )
        }
    }

    fun openPodcastShow(showId: String) {
        localState.update { it.copy(activePodcastShowId = showId) }
        val prefs = PlaybackPreferencesStore.state.value
        if (showId.startsWith("pod_") || prefs.offlineModeEnabled) return
        val matchingShow = uiState.value.podcastShows.firstOrNull { it.id == showId }
        val rssFeedUrl = matchingShow?.description
            ?.substringAfter("RSS: ", "")
            ?.lineSequence()
            ?.firstOrNull()
            ?.trim()
            ?.takeIf { it.startsWith("https://") }
            ?: uiState.value.podcastEpisodes.firstOrNull { it.showId == showId }
                ?.feedUrl
                ?.trim()
                ?.takeIf { it.startsWith("https://") }
        viewModelScope.launch {
            localState.update { it.copy(isPodcastShowLoading = true) }
            val result = if (showId.startsWith("rss_show:") && !rssFeedUrl.isNullOrBlank()) {
                catalogRepository.fetchPodcastFeed(prefs.backendBaseUrl, rssFeedUrl).map { (fetchedShow, episodes) ->
                    fetchedShow.copy(id = showId) to episodes.map { it.copy(showId = showId) }
                }
            } else {
                catalogRepository.fetchPodcastShow(prefs.backendBaseUrl, showId)
            }
            result.onSuccess { (show, episodes) ->
                withContext(Dispatchers.IO) {
                    libraryRepo.upsertPodcastShowAndEpisodes(show, episodes)
                }
            }
            localState.update { it.copy(isPodcastShowLoading = false) }
        }
    }

    fun closePodcastShow() {
        localState.update { it.copy(activePodcastShowId = null) }
    }

    fun openYtdlpPodcastShow(playlistId: String) {
        val showId = "yt:playlist:$playlistId"
        localState.update { it.copy(activeYtdlpPodcastShowId = showId) }
        val prefs = PlaybackPreferencesStore.state.value
        if (prefs.offlineModeEnabled) return
        viewModelScope.launch {
            localState.update { it.copy(isYtdlpPodcastShowLoading = true, ytdlpPodcastStatus = CatalogSyncStatus.Loading) }
            val ytdlpToken = tokenVault.getSecret(KeystoreTokenVault.KEY_YTDLP_API_TOKEN)
                ?: tokenVault.getSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN)
            val authorization = ytdlpToken?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (it.startsWith("Bearer ", ignoreCase = true)) it else "Bearer $it"
            }
            val result = catalogRepository.fetchYtdlpPodcastEpisodes(prefs.backendBaseUrl, playlistId, authorizationHeader = authorization)
            result.onSuccess { (show, episodes) ->
                localState.update { it.copy(
                    ytdlpPodcastShows = it.ytdlpPodcastShows + show,
                    ytdlpPodcastEpisodes = it.ytdlpPodcastEpisodes + episodes,
                    ytdlpPodcastStatus = CatalogSyncStatus.LiveBackend("2026.12.6"),
                )}
            }.onFailure { err ->
                localState.update { it.copy(ytdlpPodcastStatus = CatalogSyncStatus.OfflineFallback(err.message ?: "Failed to load yt-dlp podcast")) }
            }
            localState.update { it.copy(isYtdlpPodcastShowLoading = false) }
        }
    }

    fun closeYtdlpPodcastShow() {
        localState.update { it.copy(activeYtdlpPodcastShowId = null) }
    }

    fun playPodcastEpisode(episode: UiPodcastEpisode) {
        if (episode.isMetadataOnly) {
            notifyMetadataOnlyBlocked()
            return
        }
        val showSpeed = uiState.value.podcastShows.firstOrNull { it.id == episode.showId }?.preferredSpeed ?: 1.0f
        if (savedMusicSpeedBeforePodcast == null) {
            savedMusicSpeedBeforePodcast = PlaybackPreferencesStore.state.value.dsp.playbackSpeed
        }
        PlaybackPreferencesStore.setPlaybackSpeed(showSpeed)
        episode.enclosureUrl?.trim()?.takeIf { it.startsWith("https://") }?.let { feedAudioUrl ->
            AuthorizedPlaybackUriRegistry.register(
                AuthorizedStreamDescriptor(
                    trackId = episode.id,
                    playbackUri = feedAudioUrl,
                    qualityLabel = "Podcast · RSS Audio",
                    codec = if (feedAudioUrl.contains(".m4a", ignoreCase = true)) "aac" else "mp3",
                    mimeType = if (feedAudioUrl.contains(".m4a", ignoreCase = true)) "audio/mp4" else "audio/mpeg",
                    offlinePermitted = true,
                ),
            )
        }
        val resumeMs = if (episode.isPlayed) 0L else episode.resumePositionMs.coerceAtLeast(0L)
        val uiTrack = episode.toUiTrack()
        localState.update {
            it.copy(fallbackQueue = listOf(uiTrack), fallbackTrackIndex = 0)
        }
        playbackConnection.playTracks(listOf(uiTrack), 0, startPositionMs = resumeMs)
    }

    fun playYtdlpPodcastEpisode(episode: UiPodcastEpisode) {
        // yt-dlp episodes are metadata-only until resolved via StreamResolver
        // The trackId will be "yt:<video_id>" which StreamResolver handles
        val showSpeed = uiState.value.ytdlpPodcastShows.firstOrNull { it.id == episode.showId }?.preferredSpeed ?: 1.0f
        if (savedMusicSpeedBeforePodcast == null) {
            savedMusicSpeedBeforePodcast = PlaybackPreferencesStore.state.value.dsp.playbackSpeed
        }
        PlaybackPreferencesStore.setPlaybackSpeed(showSpeed)
        val resumeMs = if (episode.isPlayed) 0L else episode.resumePositionMs.coerceAtLeast(0L)
        val uiTrack = episode.toUiTrack()
        localState.update {
            it.copy(fallbackQueue = listOf(uiTrack), fallbackTrackIndex = 0)
        }
        playbackConnection.playTracks(listOf(uiTrack), 0, startPositionMs = resumeMs)
    }

    fun togglePodcastEpisodePlayed(episode: UiPodcastEpisode) {
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.setPodcastEpisodePlayed(episode.id, !episode.isPlayed)
        }
    }

    fun setPodcastShowSpeed(showId: String, speed: Float) {
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.setPodcastShowSpeed(showId, speed)
        }
        val activeTrack = playbackConnection.snapshot.value.currentTrack
        if (activeTrack?.isPodcastEpisode == true && activeTrack.podcastShowId == showId) {
            PlaybackPreferencesStore.setPlaybackSpeed(speed)
        }
    }

    fun togglePodcastAutoDownload(show: UiPodcastShow) {
        val next = !show.autoDownloadEnabled
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.upsertPodcastShowAndEpisodes(show.copy(autoDownloadEnabled = next), emptyList())
            libraryRepo.setPodcastShowAutoDownload(show.id, next)
        }
        if (next) {
            val unplayed = uiState.value.podcastEpisodes
                .filter { it.showId == show.id && !it.isPlayed }
                .map { it.toUiTrack() }
            if (unplayed.isNotEmpty()) {
                downloadManager.enqueueBatch(unplayed)
            }
        }
    }

    fun togglePodcastSubscription(show: UiPodcastShow) {
        val next = !show.isSubscribed
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.upsertPodcastShowAndEpisodes(show.copy(isSubscribed = next), emptyList())
            libraryRepo.setPodcastShowSubscribed(show.id, next)
        }
    }

    fun downloadPodcastEpisode(episode: UiPodcastEpisode) {
        toggleTrackDownload(episode.toUiTrack())
    }

    fun findAlbum(albumId: String): UiAlbum? =
        uiState.value.albums.firstOrNull { it.id == albumId }
            ?: uiState.value.searchAlbums.firstOrNull { it.id == albumId }
            ?: uiState.value.artists.asSequence().flatMap { it.albums.asSequence() }.firstOrNull { it.id == albumId }

    fun findArtist(artistId: String): UiArtist? =
        uiState.value.artists.firstOrNull { it.id == artistId }
            ?: uiState.value.searchArtists.firstOrNull { it.id == artistId }

    fun findPlaylist(playlistId: String): UiPlaylist? =
        uiState.value.playlists.firstOrNull { it.id == playlistId }
            ?: uiState.value.searchPlaylists.firstOrNull { it.id == playlistId }

    fun findTrack(trackId: String): UiTrack? =
        uiState.value.tracks.firstOrNull { it.id == trackId }
            ?: uiState.value.searchTracks.firstOrNull { it.id == trackId }
            ?: uiState.value.queue.firstOrNull { it.id == trackId }
            ?: uiState.value.albums.asSequence().flatMap { it.tracks.asSequence() }.firstOrNull { it.id == trackId }
            ?: uiState.value.artists.asSequence().flatMap { it.topTracks.asSequence() }.firstOrNull { it.id == trackId }
            ?: uiState.value.playlists.asSequence().flatMap { it.tracks.asSequence() }.firstOrNull { it.id == trackId }

    // --- Phase 7: Playlists CRUD, Importers/Exporters & Matcher ---

    fun createPlaylist(title: String, onCreated: (UiPlaylist) -> Unit = {}) {
        viewModelScope.launch {
            val created = withContext(Dispatchers.IO) {
                libraryRepo.createPlaylist(title = title)
            }
            onCreated(created)
        }
    }

    fun renamePlaylist(playlistId: String, newTitle: String) {
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.renamePlaylist(playlistId, newTitle)
        }
    }

    fun deletePlaylist(playlistId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.deletePlaylist(playlistId)
        }
    }

    fun addTrackToPlaylist(
        playlistId: String,
        track: UiTrack,
        onResult: (addedCount: Int, duplicateCount: Int) -> Unit,
    ) {
        viewModelScope.launch {
            val (added, duplicates) = withContext(Dispatchers.IO) {
                libraryRepo.addTracksToPlaylist(playlistId, listOf(track))
            }
            onResult(added, duplicates)
        }
    }

    fun movePlaylistTrack(playlistId: String, fromIndex: Int, toIndex: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.movePlaylistTrack(playlistId, fromIndex, toIndex)
        }
    }

    fun removePlaylistTrack(playlistId: String, index: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            libraryRepo.removePlaylistTrack(playlistId, index)
        }
    }

    fun enqueuePlaylist(playlist: UiPlaylist) {
        if (playlist.tracks.isEmpty()) return
        if (playbackConnection.snapshot.value.queue.isEmpty()) {
            val current = localState.value.fallbackQueue
            val existingIds = current.map { it.id }.toSet()
            val updated = current + playlist.tracks.filterNot { it.id in existingIds }
            localState.update { it.copy(fallbackQueue = updated) }
            viewModelScope.launch(Dispatchers.IO) {
                libraryRepo.persistQueue(
                    tracks = updated,
                    currentIndex = localState.value.fallbackTrackIndex,
                    positionMs = 0L,
                    repeatMode = uiState.value.repeatMode,
                    wasPlaying = false,
                )
            }
        } else {
            playbackConnection.enqueueTracks(playlist.tracks)
        }
    }

    fun downloadPlaylist(playlist: UiPlaylist) {
        if (playlist.tracks.isEmpty()) return
        val downloadable = playlist.tracks.filter {
            !it.id.startsWith("local:") && !OfflineDownloadManager.isDownloadBlocked(it.id)
        }
        if (downloadable.isEmpty()) {
            if (playlist.tracks.any { OfflineDownloadManager.isDownloadBlocked(it.id) }) {
                localState.update {
                    it.copy(
                        userNoticeMessage = getApplication<Application>().getString(R.string.download_metadata_only_notice),
                    )
                }
            }
            return
        }
        downloadManager.enqueueBatch(downloadable)
    }

    fun openImportSheet(initialLink: String = "") {
        val extracted = if (initialLink.isNotBlank()) {
            ShareLinkParser.extractShareUrl(initialLink) ?: initialLink.trim()
        } else {
            ""
        }
        localState.update { state ->
            state.copy(
                isImportSheetOpen = true,
                pendingImportLink = extracted.ifBlank { state.pendingImportLink },
                playlistImportState = if (extracted.isNotBlank()) PlaylistImportState.Idle else state.playlistImportState,
            )
        }
    }

    fun closeImportSheet() {
        localState.update {
            it.copy(
                isImportSheetOpen = false,
                playlistImportState = PlaylistImportState.Idle,
            )
        }
    }

    fun updatePendingImportLink(text: String) {
        localState.update { it.copy(pendingImportLink = text) }
    }

    fun startImportFromLink(rawLink: String = localState.value.pendingImportLink) {
        val cleaned = rawLink.trim()
        if (cleaned.isEmpty()) return
        val prefs = PlaybackPreferencesStore.state.value
        viewModelScope.launch {
            localState.update {
                it.copy(
                    isImportSheetOpen = true,
                    pendingImportLink = cleaned,
                    playlistImportState = PlaylistImportState.ResolvingLink,
                )
            }
            val parsedResult = withContext(Dispatchers.IO) {
                shareLinkImporter.importFromLink(cleaned, prefs.backendBaseUrl)
            }
            parsedResult.onSuccess { parsed ->
                runMatcherOnParsedImport(parsed)
            }.onFailure { err ->
                localState.update {
                    it.copy(
                        playlistImportState = PlaylistImportState.Error(
                            err.message ?: "Failed to resolve share link.",
                        ),
                    )
                }
            }
        }
    }

    fun startImportFromFileUri(
        uri: Uri,
        displayName: String,
        contentResolver: ContentResolver,
    ) {
        viewModelScope.launch {
            localState.update {
                it.copy(
                    isImportSheetOpen = true,
                    playlistImportState = PlaylistImportState.ResolvingLink,
                )
            }
            val parsedResult = withContext(Dispatchers.IO) {
                runCatching {
                    val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                        it.readText()
                    } ?: error("Unable to open playlist file.")
                    val fallbackName = displayName.substringBeforeLast('.').ifBlank { "Imported Playlist" }
                    val isJson = displayName.endsWith(".json", ignoreCase = true) ||
                        raw.trimStart().startsWith("{") ||
                        raw.trimStart().startsWith("[")
                    if (isJson) {
                        PlaylistPortability.parseJson(raw, fallbackName).getOrThrow()
                    } else {
                        PlaylistPortability.parseM3u(raw, fallbackName).getOrThrow()
                    }
                }
            }
            parsedResult.onSuccess { parsed ->
                runMatcherOnParsedImport(parsed)
            }.onFailure { err ->
                localState.update {
                    it.copy(
                        playlistImportState = PlaylistImportState.Error(
                            err.message ?: "Unable to parse playlist file.",
                        ),
                    )
                }
            }
        }
    }

    private suspend fun runMatcherOnParsedImport(parsed: ParsedPlaylistImport) {
        val prefs = PlaybackPreferencesStore.state.value
        val localTracks = localState.value.tracks
        val total = parsed.seeds.size
        localState.update {
            it.copy(playlistImportState = PlaylistImportState.Matching(parsed.title, 0, total))
        }
        val report = importMatcher.matchPlaylist(
            parsedImport = parsed,
            localLibraryTracks = localTracks,
            backendBaseUrl = prefs.backendBaseUrl,
            includeMusicVideosInSearch = prefs.includeMusicVideos,
            offlineModeEnabled = prefs.offlineModeEnabled,
            onProgress = { done, count ->
                localState.update { state ->
                    if (state.playlistImportState is PlaylistImportState.Matching) {
                        state.copy(
                            playlistImportState = PlaylistImportState.Matching(parsed.title, done, count),
                        )
                    } else {
                        state
                    }
                }
            },
        )
        localState.update {
            it.copy(playlistImportState = PlaylistImportState.ReviewReady(report))
        }
    }

    fun selectImportCandidate(itemId: String, candidate: MatchCandidate) {
        localState.update { state ->
            val current = (state.playlistImportState as? PlaylistImportState.ReviewReady)?.report
                ?: return@update state
            val updatedItems = current.items.map { item ->
                if (item.id == itemId) {
                    item.copy(
                        selectedCandidate = candidate,
                        tier = MatchTier.AUTO_ACCEPTED,
                        bestScore = candidate.score,
                    )
                } else {
                    item
                }
            }
            state.copy(
                playlistImportState = PlaylistImportState.ReviewReady(current.copy(items = updatedItems)),
            )
        }
    }

    fun confirmReviewItem(itemId: String) {
        localState.update { state ->
            val current = (state.playlistImportState as? PlaylistImportState.ReviewReady)?.report
                ?: return@update state
            val updatedItems = current.items.map { item ->
                if (item.id == itemId && item.selectedCandidate != null) {
                    item.copy(tier = MatchTier.AUTO_ACCEPTED)
                } else {
                    item
                }
            }
            state.copy(
                playlistImportState = PlaylistImportState.ReviewReady(current.copy(items = updatedItems)),
            )
        }
    }

    fun rejectImportItem(itemId: String) {
        localState.update { state ->
            val current = (state.playlistImportState as? PlaylistImportState.ReviewReady)?.report
                ?: return@update state
            val updatedItems = current.items.map { item ->
                if (item.id == itemId) {
                    item.copy(tier = MatchTier.UNMATCHED, selectedCandidate = null)
                } else {
                    item
                }
            }
            state.copy(
                playlistImportState = PlaylistImportState.ReviewReady(current.copy(items = updatedItems)),
            )
        }
    }

    fun commitImportReport(
        customTitle: String? = null,
        onSaved: (UiPlaylist) -> Unit = {},
    ) {
        val current = (localState.value.playlistImportState as? PlaylistImportState.ReviewReady)?.report
            ?: return
        val acceptedTracks = current.items
            .filter { it.tier == MatchTier.AUTO_ACCEPTED && it.selectedCandidate != null }
            .mapNotNull { it.selectedCandidate?.track }
        if (acceptedTracks.isEmpty()) return

        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                libraryRepo.createPlaylist(
                    title = customTitle?.trim()?.takeIf { it.isNotEmpty() } ?: current.playlistTitle,
                    subtitle = current.subtitle,
                    source = current.source,
                    sourceUrl = current.sourceUrl,
                    initialTracks = acceptedTracks,
                )
            }
            localState.update {
                it.copy(
                    isImportSheetOpen = false,
                    pendingImportLink = "",
                    playlistImportState = PlaylistImportState.Idle,
                    activeLibraryTab = LibraryTab.PLAYLISTS,
                )
            }
            onSaved(saved)
        }
    }

    fun exportPlaylistToUri(
        playlist: UiPlaylist,
        formatM3u: Boolean,
        uri: Uri,
        contentResolver: ContentResolver,
        onFinished: (Result<Unit>) -> Unit,
    ) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val content = if (formatM3u) {
                        PlaylistPortability.exportM3u(playlist)
                    } else {
                        PlaylistPortability.exportJson(playlist)
                    }
                    val stream = contentResolver.openOutputStream(uri)
                        ?: error("Unable to open destination file.")
                    stream.bufferedWriter(Charsets.UTF_8).use { it.write(content) }
                }
            }
            onFinished(result)
        }
    }

    private fun triggerSearch(immediate: Boolean) {
        searchDebounceJob?.cancel()
        searchDebounceJob = viewModelScope.launch {
            if (!immediate) {
                delay(350L)
            }
            val query = localState.value.searchQuery
            val category = localState.value.searchCategory
            val prefs = PlaybackPreferencesStore.state.value

            if (query.isBlank()) {
                localState.update {
                    it.copy(
                        searchTracks = FakeCatalogRepository.tracks,
                        searchAlbums = FakeCatalogRepository.albums,
                        searchArtists = FakeCatalogRepository.artists,
                        searchPlaylists = FakeCatalogRepository.playlists,
                        searchStatus = CatalogSyncStatus.Idle,
                    )
                }
                return@launch
            }

            if (prefs.offlineModeEnabled) {
                val q = query.trim().lowercase()
                localState.update { state ->
                    state.copy(
                        searchTracks = state.tracks.filter {
                            it.title.lowercase().contains(q) || it.artistName.lowercase().contains(q)
                        },
                        searchAlbums = state.albums.filter {
                            it.title.lowercase().contains(q) || it.artistName.lowercase().contains(q)
                        },
                        searchArtists = state.artists.filter {
                            it.name.lowercase().contains(q)
                        },
                        searchPlaylists = state.playlists.filter {
                            it.title.lowercase().contains(q)
                        },
                        searchStatus = CatalogSyncStatus.OfflineFallback("Offline mode enabled"),
                    )
                }
                return@launch
            }

            localState.update { it.copy(searchStatus = CatalogSyncStatus.Loading) }
            val acceptCodecs = CodecCapabilityMatrix.inspect(getApplication()).acceptCodecsParam()
            val result = catalogRepository.search(
                baseUrl = prefs.backendBaseUrl,
                query = query,
                category = category,
                includeMusicVideos = prefs.includeMusicVideos,
                acceptCodecs = acceptCodecs,
            )
            localState.update { state ->
                if (result.status is CatalogSyncStatus.OfflineFallback) {
                    val q = query.trim().lowercase()
                    val mergedTracks = (
                        state.tracks.filter {
                            it.title.lowercase().contains(q) ||
                                it.artistName.lowercase().contains(q) ||
                                it.albumTitle.lowercase().contains(q)
                        } + result.tracks
                    ).distinctBy { it.id }
                    val mergedAlbums = (
                        state.albums.filter {
                            it.title.lowercase().contains(q) || it.artistName.lowercase().contains(q)
                        } + result.albums
                    ).distinctBy { it.id }
                    val mergedArtists = (
                        state.artists.filter { it.name.lowercase().contains(q) } + result.artists
                    ).distinctBy { it.id }
                    val mergedPlaylists = (
                        state.playlists.filter { it.title.lowercase().contains(q) } + result.playlists
                    ).distinctBy { it.id }
                    state.copy(
                        searchTracks = mergedTracks,
                        searchAlbums = mergedAlbums,
                        searchArtists = mergedArtists,
                        searchPlaylists = mergedPlaylists,
                        searchStatus = result.status,
                    )
                } else {
                    state.copy(
                        searchTracks = result.tracks,
                        searchAlbums = result.albums,
                        searchArtists = result.artists,
                        searchPlaylists = result.playlists,
                        searchStatus = result.status,
                    )
                }
            }
        }
    }

    private fun triggerYtdlpSearch(immediate: Boolean) {
        searchDebounceJob?.cancel()
        searchDebounceJob = viewModelScope.launch {
            if (!immediate) {
                delay(350L)
            }
            val query = localState.value.searchQuery

            if (query.isBlank()) {
                localState.update {
                    it.copy(
                        searchYtdlpItems = emptyList(),
                        searchYtdlpStatus = CatalogSyncStatus.Idle,
                    )
                }
                return@launch
            }

            val prefs = PlaybackPreferencesStore.state.value
            if (prefs.offlineModeEnabled) {
                localState.update {
                    it.copy(
                        searchYtdlpItems = emptyList(),
                        searchYtdlpStatus = CatalogSyncStatus.OfflineFallback("Offline mode enabled"),
                    )
                }
                return@launch
            }

            localState.update { it.copy(searchYtdlpStatus = CatalogSyncStatus.Loading) }
            val acceptCodecs = CodecCapabilityMatrix.inspect(getApplication()).acceptCodecsParam()
            val ytdlpToken = tokenVault.getSecret(KeystoreTokenVault.KEY_YTDLP_API_TOKEN)
                ?: tokenVault.getSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN)
            val authorization = ytdlpToken?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (it.startsWith("Bearer ", ignoreCase = true)) it else "Bearer $it"
            }
            val result = if (prefs.preferInnerTubeResolver) {
                val innerTubeResult = catalogRepository.searchInnerTube(
                    baseUrl = prefs.backendBaseUrl,
                    query = query,
                    kind = "all",
                    limit = 20,
                    sort = "relevance",
                    authorizationHeader = authorization,
                )
                if (innerTubeResult.isSuccess) {
                    innerTubeResult
                } else {
                    catalogRepository.searchYtdlp(
                        baseUrl = prefs.backendBaseUrl,
                        query = query,
                        kind = "all",
                        limit = 20,
                        sort = "relevance",
                        acceptCodecs = acceptCodecs,
                        authorizationHeader = authorization,
                    )
                }
            } else {
                catalogRepository.searchYtdlp(
                    baseUrl = prefs.backendBaseUrl,
                    query = query,
                    kind = "all",
                    limit = 20,
                    sort = "relevance",
                    acceptCodecs = acceptCodecs,
                    authorizationHeader = authorization,
                )
            }
            localState.update { state ->
                val failure = result.exceptionOrNull()
                when {
                    result.isSuccess -> {
                        val response = result.getOrThrow()
                        val items = response.items.mapNotNull { dto ->
                            val (kind, resultType) = when {
                                dto.playlistId != null && dto.videoId == null ->
                                    YtdlpItemKind.MUSIC to YtdlpResultType.PLAYLIST
                                dto.kind == com.example.data.contract.StreamKindDto.PODCAST ->
                                    YtdlpItemKind.PODCAST to YtdlpResultType.PODCAST_EPISODE
                                else ->
                                    YtdlpItemKind.MUSIC to YtdlpResultType.SONG
                            }
                            val rawId = if (dto.playlistId != null && dto.videoId == null) {
                                dto.playlistId
                            } else {
                                dto.videoId
                            }
                            if (rawId.isNullOrBlank()) return@mapNotNull null
                            val id = if (resultType == YtdlpResultType.PLAYLIST) {
                                "yt:playlist:$rawId"
                            } else {
                                "yt:$rawId"
                            }
                            UiYtdlpSearchItem(
                                id = id,
                                title = dto.title,
                                artistName = dto.channelOrAuthor ?: "Unknown",
                                durationSeconds = dto.durationSeconds,
                                artworkRes = com.example.R.drawable.img_album_midnight_echo_1795789382133,
                                artworkUrl = dto.thumbnailUrl,
                                kind = kind,
                                resultType = resultType,
                                publishedLabel = dto.publishedAt?.let { formatPublished(it) },
                            )
                        }
                        state.copy(
                            searchYtdlpItems = items,
                            searchYtdlpStatus = CatalogSyncStatus.LiveBackend(response.resolverVersion),
                        )
                    }
                    failure is retrofit2.HttpException -> {
                        state.copy(
                            searchYtdlpItems = emptyList(),
                            searchYtdlpStatus = CatalogSyncStatus.OfflineFallback("Online search failed: HTTP ${failure.code()}"),
                        )
                    }
                    else -> {
                        state.copy(
                            searchYtdlpItems = emptyList(),
                            searchYtdlpStatus = CatalogSyncStatus.OfflineFallback(failure?.message ?: "Online search failed"),
                        )
                    }
                }
            }
        }
    }

    private fun formatPublished(iso: String): String? {
        return try {
            val instant = java.time.Instant.parse(iso)
            val now = java.time.Instant.now()
            val diff = java.time.Duration.between(instant, now)
            when {
                diff.toDays() >= 365 -> "${diff.toDays() / 365}y ago"
                diff.toDays() >= 30 -> "${diff.toDays() / 30}mo ago"
                diff.toDays() > 0 -> "${diff.toDays()}d ago"
                diff.toHours() > 0 -> "${diff.toHours()}h ago"
                diff.toMinutes() > 0 -> "${diff.toMinutes()}m ago"
                else -> "Just now"
            }
        } catch (_: java.time.format.DateTimeParseException) {
            null
        }
    }

    private fun updatePaletteAccent(artworkRes: Int) {
        val safeArtworkRes = com.example.ui.model.ArtworkResResolver.sanitizeArtworkRes(artworkRes)
        viewModelScope.launch {
            val extracted = withContext(Dispatchers.Default) {
                val options = BitmapFactory.Options().apply { inSampleSize = 4 }
                val bitmap = BitmapFactory.decodeResource(
                    getApplication<Application>().resources,
                    safeArtworkRes,
                    options,
                ) ?: return@withContext Color(0xFF1A2638)

                val palette = Palette.from(bitmap).generate()
                bitmap.recycle()
                val raw = palette.getDarkMutedColor(
                    palette.getDarkVibrantColor(
                        palette.getMutedColor(0xFF1A2638.toInt()),
                    ),
                )
                Color(raw)
            }
            localState.update { it.copy(playerAccentColor = extracted) }
        }
    }

    // --- Phase 10: Updater, Extractor Rules & Diagnostics ---

    fun saveProviderToken(rawToken: String, providerLabel: String) {
        val trimmed = rawToken.trim().removePrefix("Bearer ").removePrefix("bearer ").trim()
        if (trimmed.isEmpty()) {
            localState.update { it.copy(providerTokenMessage = "Paste a provider Bearer token first.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            tokenVault.putSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN, trimmed)
            val label = providerLabel.trim().ifBlank { "Authorized Catalog" }
            tokenVault.putSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_LABEL, label)
            CadenceDiagnosticsLog.info("Provider Auth", "Saved encrypted provider token in Keystore ($label)")
            localState.update {
                it.copy(
                    providerTokenConfigured = true,
                    providerAccountLabel = label,
                    providerTokenMessage = "Encrypted provider token stored in Android Keystore.",
                )
            }
        }
    }

    fun clearProviderToken() {
        viewModelScope.launch(Dispatchers.IO) {
            tokenVault.removeSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN)
            tokenVault.removeSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_LABEL)
            CadenceDiagnosticsLog.info("Provider Auth", "Cleared stored provider token")
            localState.update {
                it.copy(
                    providerTokenConfigured = false,
                    providerAccountLabel = null,
                    providerTokenMessage = "Stored provider token cleared.",
                )
            }
        }
    }

    fun saveYtmSession(creds: YtmSessionCredentials) {
        viewModelScope.launch(Dispatchers.IO) {
            localState.update {
                it.copy(
                    ytmAuthChecking = true,
                    ytmAuthStatusMessage = "Verifying Google session with YouTube Music…",
                )
            }
            ytmAccountSessionStore.saveSession(creds)
            val canary = ytmAccountSessionStore.verifySessionCanary(creds)
            val label = listOfNotNull(canary.accountDisplayName, canary.accountHandle)
                .joinToString(" · ")
                .ifBlank { creds.accountLabel ?: "Google Account" }
            if (canary.state == YtmAuthState.SESSION_ACTIVE) {
                ytmAccountSessionStore.saveSession(creds.copy(accountLabel = label))
            }
            CadenceDiagnosticsLog.info("Account Auth", "Google sign-in canary state=${canary.state}")
            localState.update {
                it.copy(
                    ytmAuthChecking = false,
                    ytmAuthState = canary.state,
                    ytmAccountLabel = if (canary.state == YtmAuthState.SESSION_ACTIVE) label else it.ytmAccountLabel,
                    ytmAuthStatusMessage = canary.message,
                )
            }
            if (canary.state == YtmAuthState.SESSION_ACTIVE) {
                refreshFeatured()
                refreshUploads()
            }
        }
    }

    fun verifyYtmSession() {
        viewModelScope.launch(Dispatchers.IO) {
            val saved = ytmAccountSessionStore.loadSession()
            if (saved == null) {
                localState.update {
                    it.copy(
                        ytmAuthState = YtmAuthState.UNAUTHENTICATED,
                        ytmAccountLabel = null,
                        ytmAuthStatusMessage = "No stored Google session found.",
                    )
                }
                return@launch
            }
            localState.update {
                it.copy(
                    ytmAuthChecking = true,
                    ytmAuthStatusMessage = "Verifying saved session…",
                )
            }
            val canary = ytmAccountSessionStore.verifySessionCanary(saved)
            val label = listOfNotNull(canary.accountDisplayName, canary.accountHandle)
                .joinToString(" · ")
                .ifBlank { saved.accountLabel ?: "Google Account" }
            if (canary.state == YtmAuthState.SESSION_ACTIVE) {
                ytmAccountSessionStore.saveSession(saved.copy(accountLabel = label))
            }
            localState.update {
                it.copy(
                    ytmAuthChecking = false,
                    ytmAuthState = canary.state,
                    ytmAccountLabel = if (canary.state == YtmAuthState.SESSION_ACTIVE) label else it.ytmAccountLabel,
                    ytmAuthStatusMessage = canary.message,
                )
            }
        }
    }

    fun launchBrowserSignIn(context: android.content.Context) {
        val backendUrl = PlaybackPreferencesStore.state.value.backendBaseUrl
        val result = ytmAuthRelayManager.launchInDefaultBrowser(
            context = context,
            backendBaseUrl = backendUrl,
            defaultBackendBaseUrl = BuildConfig.BACKEND_BASE_URL,
        )
        when (result) {
            is BrowserAuthLaunchResult.Launched -> {
                val msg = if (result.usingBackendRelay) {
                    "Opened Google Sign-In in your default browser. It will redirect back into Cadence automatically."
                } else {
                    "Opened Google Sign-In in your browser. Without a configured relay backend URL, external browsers like Firefox do not share cookies back to Cadence—use In-app sign-in to save your session in Android Keystore."
                }
                CadenceDiagnosticsLog.info(
                    "Account Auth",
                    "Launched default browser auth (relay=${result.usingBackendRelay}, pkg=${result.targetPackage ?: "system"})",
                )
                localState.update {
                    it.copy(
                        ytmAuthChecking = false,
                        ytmAuthState = if (ytmAccountSessionStore.hasSession()) {
                            it.ytmAuthState
                        } else {
                            YtmAuthState.BROWSER_AUTH_PENDING
                        },
                        ytmAuthStatusMessage = msg,
                    )
                }
            }
            is BrowserAuthLaunchResult.Failed -> {
                CadenceDiagnosticsLog.warn("Account Auth", "Default browser launch failed: ${result.reason}")
                localState.update {
                    it.copy(
                        ytmAuthChecking = false,
                        ytmAuthStatusMessage = "Could not open default browser: ${result.reason}. You can still use In-app sign-in.",
                    )
                }
            }
        }
    }

    fun handleBrowserAuthCallback(callback: DeepLinkAction.AuthCallback) {
        val stateValid = ytmAuthRelayManager.consumeAndValidateState(callback.state)
        if (!stateValid) {
            CadenceDiagnosticsLog.warn("Account Auth", "Rejected browser auth callback: invalid or expired state nonce")
            localState.update {
                it.copy(
                    ytmAuthChecking = false,
                    ytmAuthState = if (ytmAccountSessionStore.hasSession()) it.ytmAuthState else YtmAuthState.UNAUTHENTICATED,
                    ytmAuthStatusMessage = "Browser sign-in session expired or did not match. Please try again.",
                )
            }
            return
        }
        if (!callback.error.isNullOrBlank()) {
            val detail = callback.errorDescription?.takeIf { it.isNotBlank() } ?: callback.error
            localState.update {
                it.copy(
                    ytmAuthChecking = false,
                    ytmAuthState = if (ytmAccountSessionStore.hasSession()) it.ytmAuthState else YtmAuthState.UNAUTHENTICATED,
                    ytmAuthStatusMessage = "Browser sign-in cancelled or failed: $detail",
                )
            }
            return
        }
        val cookieHeader = callback.cookieHeader?.takeIf { it.isNotBlank() }
        if (cookieHeader != null) {
            val creds = YtmAuthSigner.extractCredentials(
                rawCookieHeader = cookieHeader,
                visitorData = callback.visitorData,
                dataSyncId = callback.dataSyncId,
                accountLabel = callback.accountLabel,
            )
            if (creds != null) {
                saveYtmSession(creds)
                return
            }
        }
        // Callback returned without cookies (e.g. standalone redirect): re-verify if stored, else guide user.
        if (ytmAccountSessionStore.hasSession()) {
            verifyYtmSession()
        } else {
            localState.update {
                it.copy(
                    ytmAuthChecking = false,
                    ytmAuthState = YtmAuthState.BROWSER_AUTH_PENDING,
                    ytmAuthStatusMessage = "Returned from browser. Android keeps browser cookies private — tap In-app sign-in to finish connecting your verified session.",
                )
            }
        }
    }

    fun onAppResumedFromBrowserAuth() {
        if (!ytmAuthRelayManager.hasPendingAuth()) return
        val wasRelay = ytmAuthRelayManager.pendingModeIsRelay()
        if (!wasRelay) {
            ytmAuthRelayManager.clearPendingAuth()
            if (ytmAccountSessionStore.hasSession()) {
                verifyYtmSession()
            } else {
                localState.update {
                    it.copy(
                        ytmAuthChecking = false,
                        ytmAuthState = YtmAuthState.BROWSER_AUTH_PENDING,
                        ytmAuthStatusMessage = "Welcome back. If you signed in or cleared verification in your browser, tap In-app sign-in to save the session to Android Keystore.",
                    )
                }
            }
        }
    }

    fun signOutYtmAccount() {
        viewModelScope.launch(Dispatchers.IO) {
            ytmAuthRelayManager.clearPendingAuth()
            ytmAccountSessionStore.clearSession()
            CadenceDiagnosticsLog.info("Account Auth", "Cleared stored Google session from Keystore")
            localState.update {
                it.copy(
                    ytmAuthChecking = false,
                    ytmAuthState = YtmAuthState.UNAUTHENTICATED,
                    ytmAccountLabel = null,
                    ytmAuthStatusMessage = "Signed out and removed session from Android Keystore.",
                    uploadTracks = emptyList(),
                    uploadsSignInRequired = true,
                    uploadsStatus = CatalogSyncStatus.Idle,
                )
            }
        }
    }

    fun checkForAppUpdates(repoSlug: String = uiState.value.updaterRepoSlug) {
        val cleaned = repoSlug.trim().ifBlank { ReleaseUpdater.DEFAULT_GITHUB_REPO }
        PlaybackPreferencesStore.setUpdaterRepoSlug(cleaned)
        viewModelScope.launch {
            preferencesRepo.setUpdaterRepoSlug(cleaned)
            localState.update { it.copy(updaterCheckState = UpdaterCheckState.Checking) }
            val result = ReleaseUpdater.checkLatestRelease(repoSlug = cleaned)
            localState.update { it.copy(updaterCheckState = result) }
        }
    }

    fun downloadAndVerifyUpdate(candidate: VerifiedUpdateCandidate) {
        viewModelScope.launch {
            localState.update { it.copy(updaterCheckState = UpdaterCheckState.Checking) }
            val result = ReleaseUpdater.downloadAndVerifyUpdate(getApplication(), candidate)
            localState.update { it.copy(updaterCheckState = result) }
        }
    }

    fun refreshExtractorRules() {
        val baseUrl = PlaybackPreferencesStore.state.value.backendBaseUrl
        viewModelScope.launch {
            localState.update { it.copy(extractorSyncMessage = "Refreshing JSON rules…") }
            extractorRulesManager.refreshFromBackend(baseUrl)
                .onSuccess { manifest ->
                    localState.update {
                        it.copy(
                            extractorManifest = manifest,
                            extractorSyncMessage = "Updated to rules v${manifest.bundleVersion} (SHA-256 verified)",
                        )
                    }
                }
                .onFailure { err ->
                    localState.update {
                        it.copy(extractorSyncMessage = err.message ?: "Unable to fetch rules")
                    }
                }
        }
    }

    fun resetExtractorRules() {
        viewModelScope.launch {
            val defaults = withContext(Dispatchers.IO) {
                extractorRulesManager.resetToBundledDefaults()
            }
            localState.update {
                it.copy(
                    extractorManifest = defaults,
                    extractorSyncMessage = "Reset to bundled rules v${defaults.bundleVersion}",
                )
            }
        }
    }

    private suspend fun fetchDataApiDiagnosticsInfo(): com.example.diagnostics.DataApiDiagnosticsInfo {
        val prefs = PlaybackPreferencesStore.state.value
        val baseUrl = prefs.backendBaseUrl.trim()
        if (prefs.offlineModeEnabled) {
            return com.example.diagnostics.DataApiDiagnosticsInfo.unreachable("Offline mode enabled")
        }
        if (baseUrl.isBlank()) {
            return com.example.diagnostics.DataApiDiagnosticsInfo.unreachable("Backend URL not configured")
        }
        return catalogRepository.checkHealth(baseUrl).fold(
            onSuccess = { health ->
                com.example.diagnostics.DataApiDiagnosticsInfo.fromHealth(health)
            },
            onFailure = { err ->
                com.example.diagnostics.DataApiDiagnosticsInfo.unreachable(
                    err.message ?: "Unable to reach backend /v1/health",
                )
            },
        )
    }

    fun refreshDiagnosticsSnapshot() {
        viewModelScope.launch {
            val manifest = localState.value.extractorManifest ?: extractorRulesManager.currentManifest()
            val snapshot = withContext(Dispatchers.IO) {
                val dataApiInfo = fetchDataApiDiagnosticsInfo()
                DiagnosticsReportBuilder.collect(
                    context = getApplication(),
                    extractorRulesVersion = manifest.bundleVersion,
                    dataApiStatus = dataApiInfo,
                )
            }
            localState.update { it.copy(diagnosticsSnapshot = snapshot) }
        }
    }

    fun clearDiagnosticsLogs() {
        CadenceDiagnosticsLog.clear()
        com.example.diagnostics.PlaybackTrace.clear()
        refreshDiagnosticsSnapshot()
    }

    fun exportDiagnosticsToUri(
        uri: Uri,
        contentResolver: ContentResolver,
        onFinished: (Result<Unit>) -> Unit,
    ) {
        viewModelScope.launch {
            val manifest = localState.value.extractorManifest ?: extractorRulesManager.currentManifest()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val dataApiInfo = fetchDataApiDiagnosticsInfo()
                    val snapshot = DiagnosticsReportBuilder.collect(
                        context = getApplication(),
                        extractorRulesVersion = manifest.bundleVersion,
                        dataApiStatus = dataApiInfo,
                    )
                    val bundleText = DiagnosticsReportBuilder.serializeBundleJson(snapshot)
                    val stream = contentResolver.openOutputStream(uri)
                        ?: error("Unable to open destination file.")
                    stream.bufferedWriter(Charsets.UTF_8).use { it.write(bundleText) }
                    localState.update { it.copy(diagnosticsSnapshot = snapshot) }
                }
            }
            onFinished(result)
        }
    }

    override fun onCleared() {
        searchDebounceJob?.cancel()
        suggestionsDebounceJob?.cancel()
        podcastSearchJob?.cancel()
        lyricsJob?.cancel()
        playbackConnection.disconnect()
        super.onCleared()
    }

    companion object {
        fun buildLocalRadioQueue(seed: UiTrack, catalogTracks: List<UiTrack>): List<UiTrack> {
            val candidates = catalogTracks
                .filterNot { it.id == seed.id || it.isPodcastEpisode }
            val ranked = candidates.sortedByDescending { track ->
                var score = 0
                if (track.artistId == seed.artistId ||
                    track.artistName.equals(seed.artistName, ignoreCase = true)
                ) {
                    score += 10
                }
                if (track.albumId == seed.albumId) {
                    score += 4
                }
                if (track.year == seed.year) {
                    score += 1
                }
                score
            }
            return ranked.take(25)
        }
    }
}
