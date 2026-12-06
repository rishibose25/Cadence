package com.example.playback

import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.example.MainActivity
import com.example.R
import com.example.data.fake.FakeCatalogRepository
import com.example.data.local.CacheManager
import com.example.data.local.LibraryPersistenceRepository
import com.example.data.local.PreferencesRepository
import com.example.data.local.db.CadenceDatabase
import com.example.data.remote.BackendClientFactory
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.ui.model.RepeatMode
import com.example.ui.model.SleepTimerMode
import com.example.ui.model.SleepTimerState
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiTrack
import com.example.widget.CadenceWidgetProvider
import com.example.widget.CadenceWidgetStateStore
import com.example.widget.WidgetPlaybackState
import kotlin.math.abs
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.IOException

/**
 * Single owner of background audio playback, ExoPlayer, Rust Symphonia->Oboe coordinator,
 * Media3 SimpleCache LRU audio cache, Room queue/session persistence, AudioFocus,
 * WakeLock/WifiLock, and MediaLibrarySession.
 */
@OptIn(UnstableApi::class)
class CadencePlaybackService : MediaLibraryService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var streamResolver: StreamResolver
    private lateinit var lockManager: PlaybackLockManager
    private lateinit var dspProcessor: CadenceDspAudioProcessor
    private lateinit var systemEqController: SystemEqualizerController
    private lateinit var rustCoordinator: RustAudioPlaybackCoordinator
    private lateinit var libraryRepo: LibraryPersistenceRepository
    private lateinit var preferencesRepo: PreferencesRepository
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var unifiedPlayer: CadenceUnifiedPlayer
    private lateinit var networkMonitor: PlaybackNetworkMonitor
    private var mediaLibrarySession: MediaLibrarySession? = null

    private val backoffPolicy = BackoffPolicy()
    private val djStateMachine = DjTransitionStateMachine()
    private var recoveryJob: Job? = null
    private var crossfadeMonitorJob: Job? = null
    private var persistenceTickerJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var sleepEndOfTrackActive = false
    private var activeRetryTrackId: String? = null
    private var retryAttemptsForTrack = 0
    private var currentTrackNeedsWifiLock = false
    private var hasCompletedInitialRestore = false
    private var audioManager: AudioManager? = null
    private var likedTrackIds: Set<String> = emptySet()
    private var cachedAutoCatalog: AndroidAutoCatalogData = AndroidAutoCatalogData()
    private var cachedDbPlaylists: List<UiPlaylist> = FakeCatalogRepository.playlists
    private var cachedDbTracks: List<UiTrack> = FakeCatalogRepository.tracks
    private var lastAppliedLockCoverSetting: Boolean? = null
    private var lastAppliedOutputDeviceId: Int? = Int.MIN_VALUE
    @Volatile
    private var lastResolvedCodec: String? = null
    private var lastPreloadedTrackId: String? = null

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refreshAudioOutputDevices()
            applyPreferredAudioOutputDevice(PlaybackPreferencesStore.state.value.preferredAudioOutputDeviceId)
            val hasExternalAudio = addedDevices.any { AudioOutputCapabilities.isWiredOrBluetoothAudioDevice(it) }
            if (hasExternalAudio &&
                PlaybackPreferencesStore.state.value.resumeOnDeviceConnect &&
                !unifiedPlayer.isPlaying &&
                exoPlayer.mediaItemCount > 0
            ) {
                serviceScope.launch {
                    runCatching {
                        if (exoPlayer.playbackState == Player.STATE_IDLE) {
                            exoPlayer.prepare()
                        }
                        unifiedPlayer.play()
                    }
                }
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refreshAudioOutputDevices()
        }
    }

    override fun onCreate() {
        super.onCreate()
        CadenceDiagnosticsLog.init(applicationContext)
        CadenceDiagnosticsLog.info("Service", "CadencePlaybackService starting")
        streamResolver = StreamResolver(applicationContext)
        lockManager = PlaybackLockManager(applicationContext)
        dspProcessor = CadenceDspAudioProcessor()
        systemEqController = SystemEqualizerController()
        libraryRepo = LibraryPersistenceRepository(CadenceDatabase.getInstance(applicationContext))
        preferencesRepo = PreferencesRepository(applicationContext)

        // Hydrate DataStore preferences synchronously once so cache size & DSP start with user settings.
        val initialPrefs = runBlocking(Dispatchers.IO) {
            runCatching { preferencesRepo.preferencesFlow.first() }.getOrNull()
        }
        if (initialPrefs != null) {
            preferencesRepo.applySnapshotToRuntimeStore(initialPrefs)
            PlaybackPreferencesStore.setCacheLimits(
                initialPrefs.songCacheMaxMb,
                initialPrefs.imageCacheMaxMb,
            )
        }

        val initialCaps = AudioOutputCapabilities.inspect(applicationContext)
        PlaybackStateBridge.reportCapabilitiesSummary(initialCaps.outputPathSummary())
        PlaybackStateBridge.reportBluetoothOutputActive(initialCaps.isBluetoothOutputActive)
        val codecMatrix = CodecCapabilityMatrix.inspect(applicationContext)
        PlaybackStateBridge.reportCodecCapabilitySummary(codecMatrix.formatDiagnosticsSummary())
        CadenceDiagnosticsLog.info("Codecs", codecMatrix.formatDiagnosticsSummary())

        rustCoordinator = RustAudioPlaybackCoordinator(
            context = applicationContext,
            scope = serviceScope,
            lockManager = lockManager,
            onTrackCompleted = {
                serviceScope.launch {
                    if (sleepEndOfTrackActive) {
                        sleepEndOfTrackActive = false
                        PlaybackStateBridge.reportSleepTimer(SleepTimerState())
                        exoPlayer.pause()
                        lockManager.releaseAll()
                        persistSnapshotNow(wasPlaying = false)
                    } else if (exoPlayer.hasNextMediaItem()) {
                        exoPlayer.seekToNextMediaItem()
                        exoPlayer.play()
                    } else {
                        exoPlayer.pause()
                    }
                    syncWidgetState()
                }
            },
            onFocusPauseRequested = {
                serviceScope.launch {
                    exoPlayer.pause()
                    lockManager.releaseAll()
                    persistSnapshotNow(wasPlaying = false)
                    syncWidgetState()
                }
            },
            onFocusResumeRequested = {
                serviceScope.launch {
                    syncWidgetState()
                }
            },
        )

        val httpFactory = OkHttpDataSource.Factory(BackendClientFactory.sharedOkHttpClient)
            .setUserAgent("CadenceAndroid/0.1.0")
        val upstreamFactory = DefaultDataSource.Factory(this, httpFactory)

        val resolvingFactory = ResolvingDataSource.Factory(upstreamFactory) { dataSpec: DataSpec ->
            val trackId = streamResolver.extractTrackId(dataSpec.uri)
                ?: return@Factory dataSpec
            val forceRefresh = dataSpec.httpRequestHeaders["X-Cadence-Force-Refresh"] == "1"
            val resolved = try {
                runBlocking(Dispatchers.IO) {
                    streamResolver.resolve(
                        trackId = trackId,
                        forceRefresh = forceRefresh,
                        preferredCodec = lastResolvedCodec,
                    )
                }
            } catch (mre: MediaResolutionException) {
                throw mre
            } catch (ioe: IOException) {
                throw ioe
            } catch (t: Throwable) {
                throw IOException("Stream resolution failed for $trackId: ${t.message}", t)
            }
            resolved.codec?.let { lastResolvedCodec = it }
            currentTrackNeedsWifiLock = resolved.engineRoute == AudioEngineRoute.EXOPLAYER_STREAM
            dspProcessor.setTrackLoudnessChain(
                replayGainDb = null,
                streamLoudnessDb = resolved.loudnessDb,
                r128FallbackDb = null,
            )
            PlaybackStateBridge.reportResolvedStream(trackId, resolved)
            dataSpec.buildUpon()
                .setUri(resolved.uri)
                .build()
        }

        val songMaxMb = PlaybackPreferencesStore.state.value.songCacheMaxMb
        val cachedFactory = CacheManager.buildAudioCacheDataSourceFactory(
            context = applicationContext,
            upstreamFactory = resolvingFactory,
            maxSizeMb = songMaxMb,
        )

        // Bypass disk caching for local/sample WAV/FLAC files; apply SimpleCache LRU for remote streams.
        val smartDataSourceFactory = DataSource.Factory {
            RoutingCacheDataSource(
                streamResolver = streamResolver,
                uncachedSource = resolvingFactory.createDataSource(),
                cachedSource = cachedFactory.createDataSource(),
            )
        }

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(dspProcessor))
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
            }
        }

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val audioOnlySelection = TrackSelectionParameters.Builder(this)
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()

        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                10_000,
                30_000,
                1_500,
                3_000,
            )
            .build()

        exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(smartDataSourceFactory, extractorsFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .apply {
                trackSelectionParameters = audioOnlySelection
                addListener(playerListener)
            }

        unifiedPlayer = CadenceUnifiedPlayer(exoPlayer)

        serviceScope.launch {
            PlaybackPreferencesStore.state.collectLatest { prefs ->
                val dsp = prefs.dsp.clamped()
                applyDspToActivePath(dsp)

                if (lastAppliedLockCoverSetting != prefs.lockScreenCoverEnabled) {
                    lastAppliedLockCoverSetting = prefs.lockScreenCoverEnabled
                    applyLockScreenCoverToQueue(prefs.lockScreenCoverEnabled)
                }
                if (lastAppliedOutputDeviceId != prefs.preferredAudioOutputDeviceId) {
                    lastAppliedOutputDeviceId = prefs.preferredAudioOutputDeviceId
                    applyPreferredAudioOutputDevice(prefs.preferredAudioOutputDeviceId)
                }

                val speed = dsp.playbackSpeed
                val pitch = dsp.playbackPitch
                exoPlayer.playbackParameters = PlaybackParameters(speed, pitch)
                if ((abs(speed - 1.0f) > 0.01f || abs(pitch - 1.0f) > 0.01f) &&
                    rustCoordinator.isNativeActive
                ) {
                    val resumePos = rustCoordinator.status.value.positionMs.coerceAtLeast(0L)
                    val shouldResume = rustCoordinator.status.value.isPlaying
                    rustCoordinator.stop()
                    exoPlayer.volume = 1f
                    exoPlayer.seekTo(resumePos)
                    exoPlayer.prepare()
                    exoPlayer.playWhenReady = shouldResume
                    applyDspToActivePath(dsp)
                }
            }
        }

        serviceScope.launch {
            libraryRepo.likedTrackIdsFlow.collectLatest { ids ->
                likedTrackIds = ids
                updateNotificationCustomLayout()
            }
        }

        serviceScope.launch {
            libraryRepo.tracksFlow.collectLatest { dbTracks ->
                cachedDbTracks = (dbTracks + FakeCatalogRepository.tracks).distinctBy { it.id }
                rebuildAutoCatalog()
            }
        }

        serviceScope.launch {
            libraryRepo.playlistsFlow.collectLatest { playlists ->
                cachedDbPlaylists = playlists.ifEmpty { FakeCatalogRepository.playlists }
                rebuildAutoCatalog()
            }
        }

        networkMonitor = PlaybackNetworkMonitor(
            context = applicationContext,
            scope = serviceScope,
            isRemoteStreamingActive = {
                currentTrackNeedsWifiLock && (exoPlayer.isPlaying || exoPlayer.playWhenReady)
            },
            onGracePeriodExpiredPause = {
                exoPlayer.pause()
                lockManager.releaseAll()
                PlaybackStateBridge.reportNetworkPaused(true)
                PlaybackStateBridge.reportError(
                    PlaybackError.NetworkUnavailable(
                        userMessage = getString(R.string.playback_network_paused_notice),
                    ),
                )
                persistSnapshotNow(wasPlaying = false)
                syncWidgetState()
            },
            onNetworkRestoredResume = {
                PlaybackStateBridge.clearError()
                if (exoPlayer.mediaItemCount > 0) {
                    if (exoPlayer.playbackState == Player.STATE_IDLE) {
                        exoPlayer.prepare()
                    }
                    runCatching { unifiedPlayer.play() }
                        .onFailure {
                            CadenceDiagnosticsLog.warn("Network", "Auto-resume deferred: ${it.message}")
                        }
                }
                syncWidgetState()
            },
        )
        networkMonitor.start()

        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        audioManager?.registerAudioDeviceCallback(
            audioDeviceCallback,
            Handler(Looper.getMainLooper()),
        )
        refreshAudioOutputDevices()
        applyPreferredAudioOutputDevice(PlaybackPreferencesStore.state.value.preferredAudioOutputDeviceId)

        restorePersistentQueueOnCreate()

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setNotificationId(NOTIFICATION_ID)
                .setChannelId(CHANNEL_ID)
                .setChannelName(R.string.notification_channel_playback)
                .build(),
        )

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        mediaLibrarySession = MediaLibrarySession.Builder(this, unifiedPlayer, libraryCallback)
            .setSessionActivity(sessionActivityPendingIntent)
            .build()
        updateNotificationCustomLayout()
        syncWidgetState()
    }

    private fun restorePersistentQueueOnCreate() {
        serviceScope.launch(Dispatchers.IO) {
            libraryRepo.seedInitialDataIfEmpty()
            val restored = libraryRepo.loadRestoredQueue()
            serviceScope.launch(Dispatchers.Main.immediate) {
                hasCompletedInitialRestore = true
                if (restored != null && exoPlayer.mediaItemCount == 0 && restored.queue.isNotEmpty()) {
                    val items = restored.queue.map { track ->
                        MediaItemMapper.toMediaItem(track, streamResolver.buildVirtualUri(track.id))
                    }
                    exoPlayer.repeatMode = when (restored.repeatMode) {
                        RepeatMode.ALL -> Player.REPEAT_MODE_ALL
                        RepeatMode.ONE -> Player.REPEAT_MODE_ONE
                        RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                    }
                    val shouldAutoStart = PlaybackPreferencesStore.state.value.startPlayingOnLaunch
                    exoPlayer.setMediaItems(items, restored.currentIndex, restored.positionMs)
                    exoPlayer.prepare()
                    exoPlayer.playWhenReady = shouldAutoStart
                    if (shouldAutoStart) {
                        runCatching { unifiedPlayer.play() }
                            .onFailure { Log.w(TAG, "Start playing on launch deferred: ${it.message}") }
                    }
                    updateNotificationCustomLayout()
                }
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return try {
            super.onStartCommand(intent, flags, startId)
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                Log.w(TAG, "Foreground service start blocked by OS background restrictions", e)
                START_NOT_STICKY
            } else {
                throw e
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val keepPlaying = PlaybackPreferencesStore.state.value.keepPlayingOnTaskRemoved
        val currentPlayer = mediaLibrarySession?.player
        if (!keepPlaying) {
            unifiedPlayer.pause()
            persistSnapshotNow(wasPlaying = false)
            lockManager.releaseAll()
            stopSelf()
        } else {
            persistSnapshotNow(wasPlaying = unifiedPlayer.isPlaying)
            if (currentPlayer == null || !currentPlayer.playWhenReady || currentPlayer.mediaItemCount == 0) {
                lockManager.releaseAll()
                stopSelf()
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        CadenceDiagnosticsLog.info("Service", "CadencePlaybackService destroying")
        runCatching { networkMonitor.stop() }
        runCatching { audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback) }
        runBlocking(Dispatchers.IO) {
            runCatching {
                val snap = collectQueueSnapshot(wasPlaying = false)
                libraryRepo.persistQueue(
                    tracks = snap.first,
                    currentIndex = snap.second,
                    positionMs = snap.third,
                    repeatMode = currentRepeatMode(),
                    wasPlaying = false,
                )
            }
        }
        recoveryJob?.cancel()
        crossfadeMonitorJob?.cancel()
        persistenceTickerJob?.cancel()
        sleepTimerJob?.cancel()
        sleepEndOfTrackActive = false
        PlaybackStateBridge.reportSleepTimer(SleepTimerState())
        rustCoordinator.stop()
        lockManager.releaseAll()
        systemEqController.release()
        serviceScope.cancel()
        mediaLibrarySession?.run {
            exoPlayer.removeListener(playerListener)
            exoPlayer.release()
            release()
        }
        CacheManager.releaseAudioCache()
        mediaLibrarySession = null
        syncWidgetState(forcePlaying = false)
        super.onDestroy()
    }

    private fun refreshAudioOutputDevices() {
        val preferredId = PlaybackPreferencesStore.state.value.preferredAudioOutputDeviceId
        val devices = AudioOutputCapabilities.enumerateOutputDevices(applicationContext, preferredId)
        val caps = AudioOutputCapabilities.inspect(applicationContext)
        PlaybackStateBridge.reportAudioOutputDevices(devices, preferredId)
        PlaybackStateBridge.reportCapabilitiesSummary(caps.outputPathSummary())
        PlaybackStateBridge.reportBluetoothOutputActive(caps.isBluetoothOutputActive)
    }

    private fun applyPreferredAudioOutputDevice(deviceId: Int?) {
        val targetDevice = AudioOutputCapabilities.findOutputDeviceById(applicationContext, deviceId)
        runCatching { exoPlayer.setPreferredAudioDevice(targetDevice) }
        refreshAudioOutputDevices()
    }

    private fun applyLockScreenCoverToQueue(showCover: Boolean) {
        if (!::exoPlayer.isInitialized) return
        for (idx in 0 until exoPlayer.mediaItemCount) {
            val existing = exoPlayer.getMediaItemAt(idx)
            val updated = MediaItemMapper.withLockScreenCoverApplied(existing, showCover)
            if (updated !== existing) {
                exoPlayer.replaceMediaItem(idx, updated)
            }
        }
    }

    private fun buildNotificationCustomLayout(): List<CommandButton> {
        val currentTrackId = if (::exoPlayer.isInitialized) exoPlayer.currentMediaItem?.mediaId else null
        val isLiked = currentTrackId != null && currentTrackId in likedTrackIds
        val likeButton = CommandButton.Builder()
            .setSessionCommand(SessionCommand(CMD_TOGGLE_LIKE, Bundle.EMPTY))
            .setDisplayName(
                getString(if (isLiked) R.string.notif_action_unlike else R.string.notif_action_like),
            )
            .setIconResId(
                if (isLiked) R.drawable.ic_notif_favorite_filled else R.drawable.ic_notif_favorite_border,
            )
            .build()

        val repeatMode = if (::exoPlayer.isInitialized) currentRepeatMode() else RepeatMode.OFF
        val repeatIcon = if (repeatMode == RepeatMode.ONE) {
            R.drawable.ic_notif_repeat_one
        } else {
            R.drawable.ic_notif_repeat
        }
        val repeatLabel = when (repeatMode) {
            RepeatMode.ALL -> getString(R.string.repeat_all)
            RepeatMode.ONE -> getString(R.string.repeat_one)
            RepeatMode.OFF -> getString(R.string.repeat_off)
        }
        val repeatButton = CommandButton.Builder()
            .setSessionCommand(SessionCommand(CMD_CYCLE_REPEAT, Bundle.EMPTY))
            .setDisplayName(repeatLabel)
            .setIconResId(repeatIcon)
            .build()

        return listOf(likeButton, repeatButton)
    }

    private fun updateNotificationCustomLayout() {
        val session = mediaLibrarySession ?: return
        session.setCustomLayout(buildNotificationCustomLayout())
    }

    private fun currentRepeatMode(): RepeatMode = when (exoPlayer.repeatMode) {
        Player.REPEAT_MODE_ALL -> RepeatMode.ALL
        Player.REPEAT_MODE_ONE -> RepeatMode.ONE
        else -> RepeatMode.OFF
    }

    private fun collectQueueSnapshot(wasPlaying: Boolean): Triple<List<UiTrack>, Int, Long> {
        val tracks = (0 until exoPlayer.mediaItemCount).map { idx ->
            MediaItemMapper.toUiTrack(exoPlayer.getMediaItemAt(idx))
        }
        val idx = exoPlayer.currentMediaItemIndex.coerceAtLeast(0)
        val posMs = unifiedPlayer.currentPosition.coerceAtLeast(0L)
        return Triple(tracks, idx, posMs)
    }

    private fun persistQueueAndSessionNow(wasPlaying: Boolean) {
        if (!hasCompletedInitialRestore) return
        val (tracks, idx, posMs) = collectQueueSnapshot(wasPlaying)
        val repeat = currentRepeatMode()
        serviceScope.launch(Dispatchers.IO) {
            libraryRepo.persistQueue(
                tracks = tracks,
                currentIndex = idx,
                positionMs = posMs,
                repeatMode = repeat,
                wasPlaying = wasPlaying,
            )
        }
    }

    private fun persistSnapshotNow(wasPlaying: Boolean) {
        if (!hasCompletedInitialRestore) return
        val idx = exoPlayer.currentMediaItemIndex.coerceAtLeast(0)
        val posMs = unifiedPlayer.currentPosition.coerceAtLeast(0L)
        val repeat = currentRepeatMode()
        serviceScope.launch(Dispatchers.IO) {
            libraryRepo.persistSessionPosition(
                currentIndex = idx,
                positionMs = posMs,
                repeatMode = repeat,
                wasPlaying = wasPlaying,
            )
        }
    }

    private fun updatePositionPersistenceTicker(isPlaying: Boolean) {
        persistenceTickerJob?.cancel()
        if (!isPlaying) return
        persistenceTickerJob = serviceScope.launch {
            while (unifiedPlayer.isPlaying) {
                delay(2_000L)
                persistSnapshotNow(wasPlaying = true)
            }
        }
    }

    private fun cancelActiveDjTransition() {
        djStateMachine.cancelAndReset()
        dspProcessor.setCrossfadeEnvelopeGain(1f)
    }

    private fun startOrSyncCrossfadeMonitor(isPlaying: Boolean) {
        crossfadeMonitorJob?.cancel()
        if (!isPlaying || rustCoordinator.isNativeActive) {
            cancelActiveDjTransition()
            return
        }
        crossfadeMonitorJob = serviceScope.launch {
            while (exoPlayer.isPlaying && !rustCoordinator.isNativeActive) {
                val dsp = PlaybackPreferencesStore.state.value.dsp.clamped()
                val currentItem = exoPlayer.currentMediaItem
                val currentTrackId = currentItem?.mediaId
                val isPodcast = currentItem != null && MediaItemMapper.isPodcastMediaItem(currentItem)
                val duration = exoPlayer.duration
                val position = exoPlayer.currentPosition
                val remaining = if (duration > 0L) (duration - position).coerceAtLeast(0L) else Long.MAX_VALUE

                // Pre-resolve the next stream ~10s before the end while respecting offline/Data Saver.
                if (duration > 12_000L && remaining in 1L..10_500L && exoPlayer.hasNextMediaItem()) {
                    val nextTrackId = exoPlayer.getMediaItemAt(exoPlayer.nextMediaItemIndex).mediaId
                    if (nextTrackId != lastPreloadedTrackId) {
                        lastPreloadedTrackId = nextTrackId
                        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            streamResolver.preloadTrackIfPermitted(nextTrackId, lastResolvedCodec)
                        }
                    }
                }

                val hasNext = exoPlayer.hasNextMediaItem()
                val nextTrackId = if (hasNext) {
                    exoPlayer.getMediaItemAt(exoPlayer.nextMediaItemIndex).mediaId
                } else {
                    null
                }
                val activeCrossfadeMs = if (dsp.djModeEnabled) {
                    dsp.djTransitionDurationSeconds * 1_000L
                } else {
                    dsp.crossfadeSeconds * 1_000L
                }

                if (dsp.djModeEnabled && hasNext && !isPodcast) {
                    val requestedMode = if (dsp.djBpmAwareEnabled) {
                        DjTransitionMode.BPM_AWARE
                    } else {
                        DjTransitionMode.CROSSFADE
                    }
                    val transitionState = djStateMachine.evaluateTick(
                        outgoingTrackId = currentTrackId,
                        incomingTrackId = nextTrackId,
                        positionMs = position,
                        durationMs = duration,
                        isPlaying = true,
                        isPodcast = false,
                        requestedMode = requestedMode,
                        requestedDurationMs = activeCrossfadeMs,
                    )
                    when (transitionState) {
                        is DjTransitionState.Active -> {
                            PlaybackStateBridge.reportTransitionMode(TransitionKind.DJ_CROSSFADE.label)
                            dspProcessor.setCrossfadeEnvelopeGain(transitionState.outgoingGain)
                        }
                        is DjTransitionState.Idle -> {
                            if (position in 0L until activeCrossfadeMs && duration > activeCrossfadeMs * 2) {
                                PlaybackStateBridge.reportTransitionMode(TransitionKind.DJ_CROSSFADE.label)
                                val inProgress = position.toFloat() / activeCrossfadeMs.toFloat()
                                val (_, inGain) = DjAudioMixer.equalPowerGains(inProgress)
                                dspProcessor.setCrossfadeEnvelopeGain(inGain.coerceAtLeast(0.15f))
                            } else {
                                dspProcessor.setCrossfadeEnvelopeGain(1f)
                            }
                        }
                    }
                } else if (activeCrossfadeMs > 0L && duration > activeCrossfadeMs * 2 && hasNext && !isPodcast && AudioEffectsPolicy.areAudioEffectsAllowed(currentTrackId)) {
                    djStateMachine.cancelAndReset()
                    if (remaining <= activeCrossfadeMs) {
                        PlaybackStateBridge.reportTransitionMode(TransitionKind.CROSSFADE.label)
                        val progress = 1f - (remaining.toFloat() / activeCrossfadeMs.toFloat())
                        val (outGain, _) = CrossfadeMath.equalPowerGains(progress)
                        dspProcessor.setCrossfadeEnvelopeGain(outGain)
                    } else if (position < activeCrossfadeMs) {
                        PlaybackStateBridge.reportTransitionMode(TransitionKind.CROSSFADE.label)
                        val progress = position.toFloat() / activeCrossfadeMs.toFloat()
                        val (_, inGain) = CrossfadeMath.equalPowerGains(progress)
                        dspProcessor.setCrossfadeEnvelopeGain(inGain.coerceAtLeast(0.15f))
                    } else {
                        dspProcessor.setCrossfadeEnvelopeGain(1f)
                    }
                } else {
                    djStateMachine.cancelAndReset()
                    dspProcessor.setCrossfadeEnvelopeGain(1f)
                }
                delay(80L)
            }
            cancelActiveDjTransition()
        }
    }

    private fun tryActivateRustOboeForCurrentTrack(mediaItem: MediaItem?): Boolean {
        val item = mediaItem ?: return false
        val prefs = PlaybackPreferencesStore.state.value
        val dsp = prefs.dsp.clamped()
        if (abs(dsp.playbackSpeed - 1.0f) > 0.01f || abs(dsp.playbackPitch - 1.0f) > 0.01f) {
            return false
        }
        if (MediaItemMapper.isPodcastMediaItem(item)) {
            return false
        }
        if (!rustCoordinator.isRustEngineAvailable()) return false
        val isLocalCandidate = AudioPathRouter.isLocalLosslessCandidate(item.mediaId, "") ||
            (prefs.rustEngineForAllFormats && (item.mediaId.startsWith("sample:") || item.mediaId.startsWith("local:") || streamResolver.hasCompletedOfflineFile(item.mediaId)))
        if (!isLocalCandidate) return false

        val resolved = runCatching {
            runBlocking(Dispatchers.IO) { streamResolver.resolve(item.mediaId) }
        }.getOrNull() ?: return false

        val localPath = resolved.localFilePath ?: return false
        if (resolved.engineRoute != AudioEngineRoute.RUST_SYMPHONIA_OBOE) return false

        val nextCandidate = if (exoPlayer.hasNextMediaItem()) {
            val nextItem = exoPlayer.getMediaItemAt(exoPlayer.nextMediaItemIndex)
            runCatching {
                runBlocking(Dispatchers.IO) { streamResolver.resolve(nextItem.mediaId) }
            }.getOrNull()?.localFilePath?.let { nextPath ->
                nextItem.mediaId to nextPath
            }
        } else {
            null
        }

        exoPlayer.volume = 0f
        exoPlayer.pause()

        val currentDsp = PlaybackPreferencesStore.state.value.dsp.clamped()
        val result = rustCoordinator.startLocalTrack(
            trackId = item.mediaId,
            filePath = localPath,
            startPositionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
            dspSettings = currentDsp,
            nextTrackCandidate = nextCandidate,
        )
        if (result.isSuccess) {
            // Suspend system EQ while Rust/Oboe owns the path so EQ is never applied twice.
            systemEqController.suspendForExternalDsp(currentDsp.eqPreset)
            reportCurrentEqStatus(currentDsp)
        }
        return result.isSuccess
    }

    private fun applyDspToActivePath(dsp: DspSettings) {
        val clamped = dsp.clamped()
        val currentTrackId = if (::exoPlayer.isInitialized) exoPlayer.currentMediaItem?.mediaId else null
        val effectsAllowed = AudioEffectsPolicy.areAudioEffectsAllowed(currentTrackId)
        dspProcessor.setAudioEffectsBypassed(!effectsAllowed)
        if (!effectsAllowed) {
            cancelActiveDjTransition()
            systemEqController.applySettings(clamped.copy(eqEnabled = false))
            reportCurrentEqStatus(clamped.copy(eqEnabled = false))
            return
        }
        if (rustCoordinator.isNativeActive) {
            // Rust biquad EQ owns the active path; disable system EQ to avoid double-EQ.
            systemEqController.suspendForExternalDsp(clamped.eqPreset)
            rustCoordinator.updateDsp(clamped)
            dspProcessor.updateDspSettings(clamped.copy(eqEnabled = false, spatial8dEnabled = false))
        } else {
            // ExoPlayer path: CadenceDspAudioProcessor applies preamp/loudness/8D/limiter (no band EQ),
            // while SystemEqualizerController maps the 10-band curve to Android AudioEffect EQ.
            dspProcessor.updateDspSettings(clamped)
            systemEqController.applySettings(clamped)
            rustCoordinator.updateDsp(clamped)
        }
        reportCurrentEqStatus(clamped)
    }

    private fun reportCurrentEqStatus(dsp: DspSettings) {
        val clamped = dsp.clamped()
        val summary = if (!clamped.eqEnabled) {
            "Equalizer Disabled"
        } else if (rustCoordinator.isNativeActive) {
            "Rust Biquad EQ Active (${clamped.eqPreset.label} · 10 bands)"
        } else {
            systemEqController.currentStatus.summaryLabel()
        }
        PlaybackStateBridge.reportEqStatusSummary(summary)
    }

    private inner class CadenceUnifiedPlayer(
        private val delegate: ExoPlayer,
    ) : ForwardingPlayer(delegate) {

        override fun play() {
            networkMonitor.clearNetworkPauseFlag()
            val currentItem = delegate.currentMediaItem
            try {
                if (rustCoordinator.isNativeActive) {
                    rustCoordinator.resume()
                } else if (!tryActivateRustOboeForCurrentTrack(currentItem)) {
                    dspProcessor.triggerAntiClickRamp(8)
                    delegate.volume = 1f
                    super.play()
                }
                syncWidgetState()
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                ) {
                    CadenceDiagnosticsLog.warn("Service", "Foreground service start blocked during play()")
                } else {
                    throw e
                }
            }
        }

        override fun pause() {
            networkMonitor.clearNetworkPauseFlag()
            djStateMachine.onPause()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            if (rustCoordinator.isNativeActive) {
                rustCoordinator.pause()
            } else {
                dspProcessor.triggerAntiClickRamp(8)
            }
            super.pause()
            lockManager.releaseAll()
            persistSnapshotNow(wasPlaying = false)
            syncWidgetState(forcePlaying = false)
        }

        override fun stop() {
            networkMonitor.clearNetworkPauseFlag()
            cancelActiveDjTransition()
            if (rustCoordinator.isNativeActive) {
                rustCoordinator.stop()
            }
            super.stop()
            lockManager.releaseAll()
            persistSnapshotNow(wasPlaying = false)
            syncWidgetState(forcePlaying = false)
        }

        override fun seekTo(positionMs: Long) {
            djStateMachine.onUserSeek()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            if (rustCoordinator.isNativeActive) {
                rustCoordinator.seekTo(positionMs)
            } else {
                dspProcessor.triggerAntiClickRamp(8)
            }
            super.seekTo(positionMs)
            persistSnapshotNow(wasPlaying = isPlaying)
        }

        override fun seekToNextMediaItem() {
            djStateMachine.onUserSkip()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            super.seekToNextMediaItem()
        }

        override fun seekToPreviousMediaItem() {
            djStateMachine.onUserSkip()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            super.seekToPreviousMediaItem()
        }

        override fun isPlaying(): Boolean =
            if (rustCoordinator.isNativeActive) {
                rustCoordinator.status.value.isPlaying
            } else {
                super.isPlaying()
            }

        override fun getPlayWhenReady(): Boolean =
            if (rustCoordinator.isNativeActive) {
                rustCoordinator.status.value.isPlaying
            } else {
                super.getPlayWhenReady()
            }

        override fun getPlaybackState(): Int =
            if (rustCoordinator.isNativeActive) {
                Player.STATE_READY
            } else {
                super.getPlaybackState()
            }

        override fun getDuration(): Long =
            if (rustCoordinator.isNativeActive) {
                rustCoordinator.status.value.durationMs.takeIf { it > 0L } ?: super.getDuration()
            } else {
                super.getDuration()
            }

        override fun getCurrentPosition(): Long =
            if (rustCoordinator.isNativeActive) {
                rustCoordinator.status.value.positionMs
            } else {
                super.getCurrentPosition()
            }
    }

    private val playerListener = object : Player.Listener {
        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            val dsp = PlaybackPreferencesStore.state.value.dsp.clamped()
            if (rustCoordinator.isNativeActive) {
                systemEqController.attachToSession(
                    audioSessionId = audioSessionId,
                    settings = dsp.copy(eqEnabled = false),
                )
            } else {
                systemEqController.attachToSession(
                    audioSessionId = audioSessionId,
                    settings = dsp,
                )
            }
            reportCurrentEqStatus(dsp)
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                persistQueueAndSessionNow(wasPlaying = unifiedPlayer.isPlaying)
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            persistSnapshotNow(wasPlaying = unifiedPlayer.isPlaying)
            updateNotificationCustomLayout()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            djStateMachine.onTrackChanged()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            val id = mediaItem?.mediaId
            dspProcessor.setAudioEffectsBypassed(!AudioEffectsPolicy.areAudioEffectsAllowed(id))
            if (id != activeRetryTrackId) {
                activeRetryTrackId = id
                retryAttemptsForTrack = 0
            }
            PlaybackStateBridge.clearError()
            updateNotificationCustomLayout()

            if (sleepEndOfTrackActive && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                sleepEndOfTrackActive = false
                PlaybackStateBridge.reportSleepTimer(SleepTimerState())
                unifiedPlayer.pause()
                lockManager.releaseAll()
                persistSnapshotNow(wasPlaying = false)
                syncWidgetState(forcePlaying = false)
                return
            }

            if (rustCoordinator.isNativeActive) {
                rustCoordinator.stop()
                exoPlayer.volume = 1f
                applyDspToActivePath(PlaybackPreferencesStore.state.value.dsp)
            }
            if (exoPlayer.playWhenReady) {
                tryActivateRustOboeForCurrentTrack(mediaItem)
            }
            mediaItem?.let { item ->
                val uiTrack = MediaItemMapper.toUiTrack(item)
                if (!uiTrack.isPodcastEpisode) {
                    serviceScope.launch(Dispatchers.IO) {
                        libraryRepo.recordTrackPlayed(uiTrack)
                    }
                }
            }
            persistSnapshotNow(wasPlaying = exoPlayer.playWhenReady)
            syncWidgetState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                retryAttemptsForTrack = 0
                PlaybackStateBridge.clearError()
                networkMonitor.clearNetworkPauseFlag()
                lockManager.acquireForActivePlayback(needsNetworkWifiLock = currentTrackNeedsWifiLock)
                if (exoPlayer.audioSessionId != C.AUDIO_SESSION_ID_UNSET && !rustCoordinator.isNativeActive) {
                    val dsp = PlaybackPreferencesStore.state.value.dsp.clamped()
                    systemEqController.attachToSession(
                        audioSessionId = exoPlayer.audioSessionId,
                        settings = dsp,
                    )
                    reportCurrentEqStatus(dsp)
                }
            } else {
                if (!rustCoordinator.isNativeActive) {
                    lockManager.releaseAll()
                }
            }
            startOrSyncCrossfadeMonitor(isPlaying)
            updatePositionPersistenceTicker(isPlaying)
            persistSnapshotNow(wasPlaying = isPlaying)
            syncWidgetState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED && sleepEndOfTrackActive) {
                sleepEndOfTrackActive = false
                PlaybackStateBridge.reportSleepTimer(SleepTimerState())
                exoPlayer.playWhenReady = false
                lockManager.releaseAll()
            } else if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
                if (!rustCoordinator.isNativeActive) {
                    lockManager.releaseAll()
                }
            }
            syncWidgetState()
        }

        override fun onPlayerError(error: PlaybackException) {
            val redactedMsg = BackendClientFactory.redactSensitiveUrl(error.message ?: "")
            CadenceDiagnosticsLog.error("Player", "Playback error ${error.errorCodeName}: $redactedMsg")
            lockManager.releaseAll()
            persistSnapshotNow(wasPlaying = false)
            syncWidgetState(forcePlaying = false)
            val currentItem = exoPlayer.currentMediaItem ?: return
            val trackId = currentItem.mediaId
            val isAuthDenied = PlaybackErrorMapper.isAuthorizationDeniedCause(error.errorCode, error.cause)
            val isExpired = !isAuthDenied && PlaybackErrorMapper.isRecoverableHttpExpiry(error)

            if (isExpired && retryAttemptsForTrack < backoffPolicy.maxAttempts) {
                scheduleStreamRecovery(
                    trackId = trackId,
                    resumeIndex = exoPlayer.currentMediaItemIndex,
                    resumePositionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                )
            } else {
                val backendUrl = PlaybackPreferencesStore.state.value.backendBaseUrl
                val mapped = PlaybackErrorMapper.fromPlaybackException(error, backendUrl)
                PlaybackStateBridge.reportError(mapped)
                // Fatal format, DRM, authorization, unsupported source, or decoder failures never stall the queue.
                val shouldSkipToNext = mapped is PlaybackError.ProtectedContent ||
                    mapped is PlaybackError.UnsupportedAudioFormat ||
                    mapped is PlaybackError.DecoderFailed ||
                    mapped is PlaybackError.NotAuthorized ||
                    mapped is PlaybackError.UnsupportedSource ||
                    mapped is PlaybackError.SourceUnavailable
                if (shouldSkipToNext && exoPlayer.hasNextMediaItem()) {
                    CadenceDiagnosticsLog.warn(
                        "Player",
                        "Skipping unplayable track $trackId (${mapped::class.simpleName}) to keep queue moving",
                    )
                    serviceScope.launch {
                        delay(250L)
                        if (exoPlayer.hasNextMediaItem()) {
                            exoPlayer.seekToNextMediaItem()
                            exoPlayer.prepare()
                            exoPlayer.playWhenReady = true
                        }
                    }
                }
            }
        }
    }

    private fun scheduleStreamRecovery(
        trackId: String,
        resumeIndex: Int,
        resumePositionMs: Long,
    ) {
        if (activeRetryTrackId != trackId) {
            activeRetryTrackId = trackId
            retryAttemptsForTrack = 0
        }
        val attempt = retryAttemptsForTrack
        retryAttemptsForTrack += 1
        PlaybackStateBridge.reportRetryAttempt(trackId, retryAttemptsForTrack)

        recoveryJob?.cancel()
        recoveryJob = serviceScope.launch {
            delay(backoffPolicy.delayForAttempt(attempt))
            streamResolver.invalidate(trackId)
            val currentIndex = exoPlayer.currentMediaItemIndex
            if (currentIndex == resumeIndex && exoPlayer.currentMediaItem?.mediaId == trackId) {
                exoPlayer.seekTo(resumeIndex, resumePositionMs)
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
            }
        }
    }

    private fun startCountdownSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        sleepEndOfTrackActive = false
        val safeMinutes = minutes.coerceIn(1, 240)
        sleepTimerJob = serviceScope.launch {
            var remainingSeconds = safeMinutes * 60
            while (remainingSeconds > 0) {
                PlaybackStateBridge.reportSleepTimer(
                    SleepTimerState(
                        mode = SleepTimerMode.COUNTDOWN,
                        remainingSeconds = remainingSeconds,
                        totalMinutes = safeMinutes,
                    ),
                )
                delay(1_000L)
                remainingSeconds -= 1
            }
            PlaybackStateBridge.reportSleepTimer(SleepTimerState())
            unifiedPlayer.pause()
            lockManager.releaseAll()
            persistSnapshotNow(wasPlaying = false)
        }
    }

    private fun enableEndOfTrackSleepTimer() {
        sleepTimerJob?.cancel()
        sleepEndOfTrackActive = true
        PlaybackStateBridge.reportSleepTimer(
            SleepTimerState(mode = SleepTimerMode.END_OF_TRACK),
        )
    }

    private fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepEndOfTrackActive = false
        PlaybackStateBridge.reportSleepTimer(SleepTimerState())
    }

    private val libraryCallback = object : MediaLibrarySession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                .buildUpon()
                .add(SessionCommand(CMD_RETRY_CURRENT_TRACK, Bundle.EMPTY))
                .add(SessionCommand(CMD_SET_SLEEP_TIMER, Bundle.EMPTY))
                .add(SessionCommand(CMD_CANCEL_SLEEP_TIMER, Bundle.EMPTY))
                .add(SessionCommand(CMD_TOGGLE_LIKE, Bundle.EMPTY))
                .add(SessionCommand(CMD_CYCLE_REPEAT, Bundle.EMPTY))
                .add(SessionCommand(CMD_SET_PREFERRED_OUTPUT_DEVICE, Bundle.EMPTY))
                .add(SessionCommand(CMD_START_PLAYING_ON_LAUNCH, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            return when (customCommand.customAction) {
                CMD_RETRY_CURRENT_TRACK -> {
                    val item = exoPlayer.currentMediaItem
                    if (item != null) {
                        retryAttemptsForTrack = 0
                        PlaybackStateBridge.clearError()
                        streamResolver.invalidate(item.mediaId)
                        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                        exoPlayer.seekTo(exoPlayer.currentMediaItemIndex, pos)
                        exoPlayer.prepare()
                        exoPlayer.playWhenReady = true
                    }
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                CMD_SET_SLEEP_TIMER -> {
                    val endOfTrack = args.getBoolean(EXTRA_TIMER_END_OF_TRACK, false)
                    val minutes = args.getInt(EXTRA_TIMER_MINUTES, 0)
                    if (endOfTrack) {
                        enableEndOfTrackSleepTimer()
                    } else if (minutes > 0) {
                        startCountdownSleepTimer(minutes)
                    } else {
                        cancelSleepTimer()
                    }
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                CMD_CANCEL_SLEEP_TIMER -> {
                    cancelSleepTimer()
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                CMD_TOGGLE_LIKE -> {
                    val currentItem = exoPlayer.currentMediaItem
                    if (currentItem != null) {
                        val uiTrack = MediaItemMapper.toUiTrack(currentItem)
                        val currentlyLiked = uiTrack.id in likedTrackIds
                        serviceScope.launch(Dispatchers.IO) {
                            libraryRepo.toggleLike(uiTrack, currentlyLiked = currentlyLiked)
                        }
                    }
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                CMD_CYCLE_REPEAT -> {
                    val nextMode = when (exoPlayer.repeatMode) {
                        Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                        Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                        else -> Player.REPEAT_MODE_OFF
                    }
                    exoPlayer.repeatMode = nextMode
                    updateNotificationCustomLayout()
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                CMD_SET_PREFERRED_OUTPUT_DEVICE -> {
                    val rawId = args.getInt(EXTRA_OUTPUT_DEVICE_ID, -1)
                    val targetId = rawId.takeIf { it > 0 }
                    PlaybackPreferencesStore.setPreferredAudioOutputDeviceId(targetId)
                    lastAppliedOutputDeviceId = targetId
                    applyPreferredAudioOutputDevice(targetId)
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                CMD_START_PLAYING_ON_LAUNCH -> {
                    if (PlaybackPreferencesStore.state.value.startPlayingOnLaunch &&
                        !unifiedPlayer.isPlaying &&
                        exoPlayer.mediaItemCount > 0
                    ) {
                        if (exoPlayer.playbackState == Player.STATE_IDLE) {
                            exoPlayer.prepare()
                        }
                        unifiedPlayer.play()
                    }
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                else -> super.onCustomCommand(session, controller, customCommand, args)
            }
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> {
            val showCover = PlaybackPreferencesStore.state.value.lockScreenCoverEnabled
            val resolved = AndroidAutoLibraryTree.resolvePlayableMediaItems(
                requestedItems = mediaItems,
                catalog = cachedAutoCatalog,
                virtualUriBuilder = { id -> streamResolver.buildVirtualUri(id) },
                includeLockScreenCover = showCover,
            )
            return Futures.immediateFuture(resolved)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaItemsWithStartPosition> {
            val restored = runBlocking(Dispatchers.IO) { libraryRepo.loadRestoredQueue() }
            if (restored == null || restored.queue.isEmpty()) {
                return Futures.immediateFailedFuture(IllegalStateException("No saved queue to resume"))
            }
            val items = restored.queue.map { track ->
                MediaItemMapper.toMediaItem(track, streamResolver.buildVirtualUri(track.id))
            }
            return Futures.immediateFuture(
                MediaItemsWithStartPosition(items, restored.currentIndex, restored.positionMs),
            )
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            return Futures.immediateFuture(
                LibraryResult.ofItem(AndroidAutoLibraryTree.buildRootItem(applicationContext), params),
            )
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val items = AndroidAutoLibraryTree.getChildren(
                context = applicationContext,
                parentId = parentId,
                page = page,
                pageSize = pageSize,
                catalog = cachedAutoCatalog,
                virtualUriBuilder = { id -> streamResolver.buildVirtualUri(id) },
                includeLockScreenCover = PlaybackPreferencesStore.state.value.lockScreenCoverEnabled,
            )
            return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val item = AndroidAutoLibraryTree.getItem(
                context = applicationContext,
                mediaId = mediaId,
                catalog = cachedAutoCatalog,
                virtualUriBuilder = { id -> streamResolver.buildVirtualUri(id) },
                includeLockScreenCover = PlaybackPreferencesStore.state.value.lockScreenCoverEnabled,
            )
            return if (item != null) {
                Futures.immediateFuture(LibraryResult.ofItem(item, null))
            } else {
                Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            }
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            val results = AndroidAutoLibraryTree.search(
                query = query,
                page = 0,
                pageSize = 50,
                catalog = cachedAutoCatalog,
                virtualUriBuilder = { id -> streamResolver.buildVirtualUri(id) },
                includeLockScreenCover = PlaybackPreferencesStore.state.value.lockScreenCoverEnabled,
            )
            session.notifySearchResultChanged(browser, query, results.size, params)
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val results = AndroidAutoLibraryTree.search(
                query = query,
                page = page,
                pageSize = pageSize,
                catalog = cachedAutoCatalog,
                virtualUriBuilder = { id -> streamResolver.buildVirtualUri(id) },
                includeLockScreenCover = PlaybackPreferencesStore.state.value.lockScreenCoverEnabled,
            )
            return Futures.immediateFuture(LibraryResult.ofItemList(results, params))
        }
    }

    private fun rebuildAutoCatalog() {
        cachedAutoCatalog = AndroidAutoCatalogData(
            tracks = cachedDbTracks,
            albums = FakeCatalogRepository.albums,
            artists = FakeCatalogRepository.artists,
            playlists = cachedDbPlaylists,
        )
    }

    private fun syncWidgetState(forcePlaying: Boolean? = null) {
        if (!::exoPlayer.isInitialized) return
        val item = exoPlayer.currentMediaItem
        val uiTrack = item?.let { MediaItemMapper.toUiTrack(it) }
        val meta = PlaybackStateBridge.meta.value
        val state = WidgetPlaybackState(
            trackId = uiTrack?.id,
            title = uiTrack?.title.orEmpty(),
            artist = uiTrack?.artistName.orEmpty(),
            albumTitle = uiTrack?.albumTitle.orEmpty(),
            qualityLabel = meta.activeQualityLabel,
            isPlaying = forcePlaying ?: unifiedPlayer.isPlaying,
            artworkRes = uiTrack?.artworkRes ?: R.drawable.ic_widget_music_note,
        )
        CadenceWidgetStateStore.save(applicationContext, state)
        CadenceWidgetProvider.requestUpdate(applicationContext)
    }

    private class RoutingCacheDataSource(
        private val streamResolver: StreamResolver,
        private val uncachedSource: DataSource,
        private val cachedSource: DataSource,
    ) : DataSource {
        private var activeSource: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            uncachedSource.addTransferListener(transferListener)
            cachedSource.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val trackId = streamResolver.extractTrackId(dataSpec.uri)
            val isLocalOrOffline = trackId != null && (
                trackId.startsWith("sample:") ||
                    trackId.startsWith("local:") ||
                    streamResolver.hasCompletedOfflineFile(trackId)
                )
            val chosen = if (isLocalOrOffline || dataSpec.uri.scheme == "file") {
                uncachedSource
            } else {
                cachedSource
            }
            activeSource = chosen
            return chosen.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            return activeSource?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        }

        override fun getUri(): Uri? = activeSource?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            activeSource?.responseHeaders ?: emptyMap()

        override fun close() {
            try {
                activeSource?.close()
            } finally {
                activeSource = null
            }
        }
    }

    companion object {
        private const val TAG = "CadencePlaybackService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "cadence_playback_channel"
        const val ROOT_ID = "cadence_root"
        const val NODE_QUICK_PICKS = "cadence_quick_picks"
        const val CMD_RETRY_CURRENT_TRACK = "com.example.cadence.CMD_RETRY_CURRENT_TRACK"
        const val CMD_SET_SLEEP_TIMER = "com.example.cadence.CMD_SET_SLEEP_TIMER"
        const val CMD_CANCEL_SLEEP_TIMER = "com.example.cadence.CMD_CANCEL_SLEEP_TIMER"
        const val CMD_TOGGLE_LIKE = "com.example.cadence.CMD_TOGGLE_LIKE"
        const val CMD_CYCLE_REPEAT = "com.example.cadence.CMD_CYCLE_REPEAT"
        const val CMD_SET_PREFERRED_OUTPUT_DEVICE = "com.example.cadence.CMD_SET_PREFERRED_OUTPUT_DEVICE"
        const val CMD_START_PLAYING_ON_LAUNCH = "com.example.cadence.CMD_START_PLAYING_ON_LAUNCH"
        const val EXTRA_TIMER_MINUTES = "timer_minutes"
        const val EXTRA_TIMER_END_OF_TRACK = "timer_end_of_track"
        const val EXTRA_OUTPUT_DEVICE_ID = "output_device_id"
    }
}
