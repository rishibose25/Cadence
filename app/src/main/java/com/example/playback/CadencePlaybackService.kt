package com.example.playback

import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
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
import com.example.diagnostics.PlaybackTrace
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
import kotlinx.coroutines.withContext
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
    private val prematureEndGuard = PrematureEndGuard(backoffPolicy = backoffPolicy)
    private val djStateMachine = DjTransitionStateMachine()
    private var recoveryJob: Job? = null
    private var crossfadeMonitorJob: Job? = null
    private var persistenceTickerJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var sleepEndOfTrackActive = false
    private var activeRetryTrackId: String? = null
    private var retryAttemptsForTrack = 0
    @Volatile
    private var currentTrackNeedsWifiLock = false
    private var hasCompletedInitialRestore = false
    private var audioManager: AudioManager? = null
    private var likedTrackIds: Set<String> = emptySet()
    private var cachedAutoCatalog: AndroidAutoCatalogData = AndroidAutoCatalogData()
    private var cachedDbPlaylists: List<UiPlaylist> = FakeCatalogRepository.playlists
    @Volatile
    private var cachedDbTracks: List<UiTrack> = FakeCatalogRepository.tracks
    private val metadataDurationMsByTrackId: MutableMap<String, Long> =
        java.util.concurrent.ConcurrentHashMap<String, Long>().apply {
            FakeCatalogRepository.tracks.forEach { track ->
                if (track.durationSeconds > 0) {
                    put(track.id, track.durationSeconds.toLong() * 1_000L)
                }
            }
            FakeCatalogRepository.podcastEpisodes.forEach { episode ->
                if (episode.durationSeconds > 0) {
                    put(episode.id, episode.durationSeconds.toLong() * 1_000L)
                }
            }
        }
    private var lastAppliedLockCoverSetting: Boolean? = null
    private var lastAppliedOutputDeviceId: Int? = Int.MIN_VALUE
    @Volatile
    private var lastResolvedCodec: String? = null
    @Volatile
    private var lastResolverNameByTrackId: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()
    @Volatile
    private var excludedResolversByTrackId: MutableMap<String, Set<String>> = java.util.concurrent.ConcurrentHashMap()
    @Volatile
    private var forceRefreshTrackIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private var lastPreloadedTrackId: String? = null
    @Volatile
    private var screenReceiverRegistered = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_SCREEN_OFF) {
                traceServiceLifecycle(
                    event = if (action == Intent.ACTION_SCREEN_ON) "screen_on" else "screen_off",
                )
            }
        }
    }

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
                        if (unifiedPlayer.playbackState == Player.STATE_IDLE) {
                            unifiedPlayer.prepare()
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
        PlaybackTrace.init(applicationContext)
        CadenceDiagnosticsLog.info("Service", "CadencePlaybackService starting")
        streamResolver = streamResolverFactoryForTest?.invoke(applicationContext) ?: StreamResolver(applicationContext)
        lockManager = PlaybackLockManager(applicationContext)
        registerScreenStateReceiver()
        traceServiceLifecycle("service_create")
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
        serviceScope.launch(Dispatchers.IO) {
            PipelineWarmupCoordinator.warmUpIfNeeded(
                offlineMode = PlaybackPreferencesStore.state.value.offlineModeEnabled,
            )
        }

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
                        unifiedPlayer.seekToNextMediaItem()
                        unifiedPlayer.prepare()
                        unifiedPlayer.play()
                    } else {
                        unifiedPlayer.pause()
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

        val rawHttpFactory = OkHttpDataSource.Factory(BackendClientFactory.streamingOkHttpClient)
            .setUserAgent("CadenceAndroid/0.1.0")
        val httpFactory = TracingHttpDataSource.Factory(rawHttpFactory)
        val upstreamFactory = DefaultDataSource.Factory(this, httpFactory)

        val resolvingFactory = ResolvingDataSource.Factory(upstreamFactory) { dataSpec: DataSpec ->
            val trackId = streamResolver.extractTrackId(dataSpec.uri)
                ?: return@Factory dataSpec
            val forceRefresh = dataSpec.httpRequestHeaders["X-Cadence-Force-Refresh"] == "1" ||
                forceRefreshTrackIds.remove(trackId)
            val excludedResolvers = excludedResolversByTrackId[trackId].orEmpty()
            val knownDurationMs = lookupMetadataDurationMs(trackId)
            val resolved = try {
                runBlocking(Dispatchers.IO) {
                    streamResolver.resolve(
                        trackId = trackId,
                        forceRefresh = forceRefresh,
                        preferredCodec = lastResolvedCodec,
                        metadataDurationMs = knownDurationMs,
                        excludedResolvers = excludedResolvers,
                    )
                }
            } catch (mre: MediaResolutionException) {
                throw mre
            } catch (ioe: IOException) {
                throw ioe
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                throw IOException("Stream resolution failed for $trackId: ${t.message}", t)
            }
            resolved.codec?.let { lastResolvedCodec = it }
            lastResolverNameByTrackId[trackId] = resolved.resolverName
            currentTrackNeedsWifiLock = resolved.engineRoute == AudioEngineRoute.EXOPLAYER_STREAM
            dspProcessor.setTrackLoudnessChain(
                replayGainDb = null,
                streamLoudnessDb = resolved.loudnessDb,
                r128FallbackDb = null,
            )
            PlaybackStateBridge.reportResolvedStream(trackId, resolved)
            val mergedHeaders = LinkedHashMap(dataSpec.httpRequestHeaders)
            mergedHeaders.putIfAbsent(CacheManager.HEADER_CACHE_KEY, trackId)
            resolved.userAgent?.takeIf { it.isNotBlank() }?.let { streamUa ->
                mergedHeaders[BackendClientFactory.HEADER_STREAM_USER_AGENT] = streamUa
            }
            dataSpec.buildUpon()
                .setUri(resolved.uri)
                .setHttpRequestHeaders(mergedHeaders)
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
                15_000,
                60_000,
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
                updateNotificationCustomLayout()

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
                    unifiedPlayer.seekTo(resumePos)
                    unifiedPlayer.prepare()
                    unifiedPlayer.setPlayWhenReady(shouldResume)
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
                val merged = (dbTracks + FakeCatalogRepository.tracks).distinctBy { it.id }
                merged.forEach { track ->
                    if (track.durationSeconds > 0) {
                        metadataDurationMsByTrackId[track.id] = track.durationSeconds.toLong() * 1_000L
                    }
                }
                cachedDbTracks = merged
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
                    if (unifiedPlayer.playbackState == Player.STATE_IDLE) {
                        unifiedPlayer.prepare()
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
                    restored.queue.forEach { track ->
                        if (track.durationSeconds > 0) {
                            metadataDurationMsByTrackId[track.id] = track.durationSeconds.toLong() * 1_000L
                        }
                    }
                    val items = restored.queue.map { track ->
                        MediaItemMapper.toMediaItem(track, streamResolver.buildVirtualUri(track.id))
                    }
                    exoPlayer.repeatMode = when (restored.repeatMode) {
                        RepeatMode.ALL -> Player.REPEAT_MODE_ALL
                        RepeatMode.ONE -> Player.REPEAT_MODE_ONE
                        RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                    }
                    val shouldAutoStart = PlaybackPreferencesStore.state.value.startPlayingOnLaunch
                    val currentId = restored.queue.getOrNull(restored.currentIndex)?.id
                    val isCurrentLocalOrOffline = currentId != null && (
                        currentId.startsWith("sample:") ||
                            currentId.startsWith("sample_pod:") ||
                            currentId.startsWith("local:") ||
                            streamResolver.hasCompletedOfflineFile(currentId)
                        )
                    unifiedPlayer.setMediaItems(items.toMutableList(), restored.currentIndex, restored.positionMs)
                    if (shouldAutoStart || isCurrentLocalOrOffline) {
                        unifiedPlayer.prepare()
                    }
                    if (shouldAutoStart) {
                        runCatching { unifiedPlayer.play() }
                            .onFailure { Log.w(TAG, "Start playing on launch deferred: ${it.message}") }
                    } else {
                        unifiedPlayer.setPlayWhenReady(false)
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
        traceServiceLifecycle(
            event = "task_removed",
            extra = mapOf("keep_playing_setting" to keepPlaying.toString()),
        )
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
        traceServiceLifecycle("service_destroy")
        unregisterScreenStateReceiver()
        CadenceDiagnosticsLog.info("Service", "CadencePlaybackService destroying")
        runCatching { networkMonitor.stop() }
        runCatching { audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback) }
        val destroySnapshot = if (::exoPlayer.isInitialized && ::unifiedPlayer.isInitialized) {
            runCatching { collectQueueSnapshot(wasPlaying = false) to currentRepeatMode() }.getOrNull()
        } else {
            null
        }
        if (destroySnapshot != null) {
            runBlocking(Dispatchers.IO) {
                runCatching {
                    val (snap, repeatMode) = destroySnapshot
                    libraryRepo.persistQueue(
                        tracks = snap.first,
                        currentIndex = snap.second,
                        positionMs = snap.third,
                        repeatMode = repeatMode,
                        wasPlaying = false,
                    )
                }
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
        dspProcessor.releaseNativeResources()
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

        val preferredDevice = AudioOutputCapabilities.findOutputDeviceById(applicationContext, preferredId)
        val route = if (preferredDevice != null) {
            AudioOutputProfileRoute.fromDeviceType(preferredDevice.type)
        } else {
            AudioOutputProfileRoute.fromCapabilities(caps)
        }
        val currentProfiles = PlaybackPreferencesStore.state.value.effectsProfiles
        PlaybackPreferencesStore.applyPlaybackContext(
            contentKind = currentProfiles.activeContentKind,
            outputRoute = route,
            podcastShowId = currentProfiles.activeShowId,
        )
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

        val effectsOn = PlaybackPreferencesStore.state.value.dsp.effectsEnabled
        val effectsButton = CommandButton.Builder()
            .setSessionCommand(SessionCommand(CMD_TOGGLE_EFFECTS, Bundle.EMPTY))
            .setDisplayName(
                getString(if (effectsOn) R.string.notif_action_effects_on else R.string.notif_action_effects_off),
            )
            .setIconResId(R.drawable.ic_notif_effects_eq)
            .build()

        return listOf(likeButton, repeatButton, effectsButton)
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
                val activeId = exoPlayer.currentMediaItem?.mediaId
                val currentPos = unifiedPlayer.currentPosition.coerceAtLeast(0L)
                if (activeId != null) {
                    prematureEndGuard.onPlaybackProgress(activeId, currentPos)
                }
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

                // Pre-resolve the next stream at >=70% progress or <=15s remaining (respecting offline/Data Saver).
                val shouldPrefetchNext = duration > 12_000L && exoPlayer.hasNextMediaItem() &&
                    (remaining in 1L..15_000L || position.toDouble() / duration.toDouble() >= 0.70)
                if (shouldPrefetchNext) {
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
        // When user explicitly selects Android System Equalizer, route via ExoPlayer so
        // system AudioEffect attaches uniformly without double-processing.
        if (dsp.useSystemEqualizer) {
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
            applyDspToActivePath(currentDsp)
        }
        return result.isSuccess
    }

    private fun applyExoPlayerAudioOffloadPolicy(disableOffload: Boolean) {
        if (!::exoPlayer.isInitialized) return
        val desiredMode = if (disableOffload) {
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
        } else {
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
        }
        val currentParams = exoPlayer.trackSelectionParameters
        if (currentParams.audioOffloadPreferences.audioOffloadMode != desiredMode) {
            val offloadPrefs = TrackSelectionParameters.AudioOffloadPreferences.Builder()
                .setAudioOffloadMode(desiredMode)
                .build()
            exoPlayer.trackSelectionParameters = currentParams.buildUpon()
                .setAudioOffloadPreferences(offloadPrefs)
                .build()
        }
    }

    private fun applyDspToActivePath(dsp: DspSettings) {
        val clamped = dsp.clamped()
        val currentTrackId = if (::exoPlayer.isInitialized) exoPlayer.currentMediaItem?.mediaId else null
        val effectsAllowed = AudioEffectsPolicy.areAudioEffectsAllowed(currentTrackId)

        // If user switches to Android System Equalizer while Rust/Oboe is active, hand off to
        // ExoPlayer cleanly so System Equalizer applies without double-processing.
        if (clamped.useSystemEqualizer && rustCoordinator.isNativeActive) {
            val resumePos = rustCoordinator.status.value.positionMs.coerceAtLeast(0L)
            val shouldResume = rustCoordinator.status.value.isPlaying
            rustCoordinator.stop()
            exoPlayer.volume = 1f
            unifiedPlayer.seekTo(resumePos)
            unifiedPlayer.prepare()
            unifiedPlayer.setPlayWhenReady(shouldResume)
        }

        val decision = AudioProcessingPolicy.evaluate(
            settings = clamped,
            effectsAllowedForTrack = effectsAllowed,
            isRustOboeActive = rustCoordinator.isNativeActive,
        )

        // Disable hardware audio offload whenever any effect is active so audio routes through
        // CadenceDspAudioProcessor (never bypassing to offload HAL).
        applyExoPlayerAudioOffloadPolicy(disableOffload = decision.disableAudioOffload)

        if (!effectsAllowed) {
            cancelActiveDjTransition()
            dspProcessor.setAudioEffectsBypassed(true)
            systemEqController.suspendForExternalDsp(clamped.eqPreset)
            PlaybackStateBridge.reportAudioProcessingState(false, decision.activeEngineOwner)
            reportCurrentEqStatus(clamped.copy(eqEnabled = false), decision)
            return
        }

        if (rustCoordinator.isNativeActive) {
            // Rust Oboe callback owns cadence_dsp; bypass ExoPlayer processor & System EQ.
            systemEqController.suspendForExternalDsp(clamped.eqPreset)
            dspProcessor.setAudioEffectsBypassed(true)
            rustCoordinator.updateDsp(clamped)
        } else if (clamped.useSystemEqualizer) {
            // Optional mutually-exclusive System Equalizer mode: bypass Cadence DSP completely.
            dspProcessor.setAudioEffectsBypassed(true)
            if (exoPlayer.audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
                systemEqController.attachToSession(exoPlayer.audioSessionId, clamped)
            } else {
                systemEqController.applySettings(clamped)
            }
            rustCoordinator.updateDsp(clamped)
        } else {
            // Default unified Cadence DSP mode: ExoPlayer CadenceDspAudioProcessor (JNI/JVM)
            // owns all 10-band EQ + auto-headroom + limiter + 8D; suspend System EQ to prevent double-EQ.
            systemEqController.suspendForExternalDsp(clamped.eqPreset)
            dspProcessor.setAudioEffectsBypassed(false)
            dspProcessor.updateDspSettings(clamped)
            rustCoordinator.updateDsp(clamped)
        }

        val backendLabel = when {
            rustCoordinator.isNativeActive -> "Rust DSP (Oboe)"
            clamped.useSystemEqualizer -> "System Equalizer"
            else -> dspProcessor.activeBackendName
        }
        PlaybackStateBridge.reportAudioProcessingState(decision.isProcessed, backendLabel)
        reportCurrentEqStatus(clamped, decision)
    }

    private fun reportCurrentEqStatus(dsp: DspSettings, decision: AudioProcessingDecision? = null) {
        val clamped = dsp.clamped()
        val summary = when {
            clamped.useSystemEqualizer -> systemEqController.currentStatus.summaryLabel()
            !clamped.eqEnabled && !clamped.effectsEnabled && clamped.bassBoostDb <= 0.05f -> "Effects Bypassed"
            rustCoordinator.isNativeActive ->
                "Rust DSP Active (${clamped.eqPreset.label} · 10 bands · Oboe)"
            else ->
                "${dspProcessor.activeBackendName} (${clamped.eqPreset.label} · 10 bands)"
        }
        PlaybackStateBridge.reportEqStatusSummary(summary)
    }

    private inner class CadenceUnifiedPlayer(
        private val delegate: ExoPlayer,
    ) : ForwardingPlayer(delegate) {
        private var preFlightJob: Job? = null
        private var preFlightTrackId: String? = null
        private var pendingPlayAfterPreFlight: Boolean = false

        private fun cancelPreFlight(clearPendingPlay: Boolean = true) {
            preFlightJob?.cancel()
            preFlightJob = null
            preFlightTrackId = null
            if (clearPendingPlay) {
                pendingPlayAfterPreFlight = false
            }
        }

        private fun shouldPreFlightResolve(trackId: String): Boolean {
            if (forceRefreshTrackIds.contains(trackId)) return true
            if (trackId.startsWith("sample:") ||
                trackId.startsWith("sample_pod:") ||
                trackId.startsWith("local:")
            ) {
                return false
            }
            if (streamResolver.hasCompletedOfflineFile(trackId)) return false
            return !streamResolver.hasReadyCachedEntry(trackId)
        }

        private fun stopDelegateIfRemoteNeedsPreFlight(targetTrackId: String?) {
            if (targetTrackId != null && !rustCoordinator.isNativeActive && shouldPreFlightResolve(targetTrackId)) {
                if (delegate.playbackState != Player.STATE_IDLE) {
                    delegate.stop()
                }
            }
        }

        private fun preparePreFlightAfterSeek(targetItem: MediaItem?, shouldAutoPlay: Boolean) {
            if (targetItem != null && !rustCoordinator.isNativeActive && shouldPreFlightResolve(targetItem.mediaId)) {
                if (shouldAutoPlay) {
                    pendingPlayAfterPreFlight = true
                }
                startPreFlightResolution(targetItem)
            }
        }

        private fun startPreFlightResolution(item: MediaItem) {
            preFlightJob?.cancel()
            val trackId = item.mediaId
            preFlightTrackId = trackId
            val forceRefresh = forceRefreshTrackIds.remove(trackId)
            val excluded = excludedResolversByTrackId[trackId].orEmpty()
            val knownDurationMs = lookupMetadataDurationMs(trackId)

            preFlightJob = serviceScope.launch {
                val state = withContext(Dispatchers.IO) {
                    streamResolver.resolveTyped(
                        trackId = trackId,
                        forceRefresh = forceRefresh,
                        preferredCodec = lastResolvedCodec,
                        metadataDurationMs = knownDurationMs,
                        excludedResolvers = excluded,
                    )
                }
                if (delegate.currentMediaItem?.mediaId != trackId) {
                    return@launch
                }
                val shouldAutoPlay = pendingPlayAfterPreFlight
                pendingPlayAfterPreFlight = false
                preFlightTrackId = null
                preFlightJob = null

                when (state) {
                    is MediaResolutionState.Ready -> {
                        delegate.prepare()
                        if (shouldAutoPlay) {
                            play()
                        }
                    }
                    else -> {
                        val mapped = PlaybackErrorMapper.fromResolutionState(state)
                            ?: PlaybackError.SourceUnavailable()
                        val msg = BackendClientFactory.redactSensitiveUrl(mapped.userMessage)
                        CadenceDiagnosticsLog.warn(
                            "Player",
                            "Pre-flight resolution unavailable for $trackId (${mapped::class.simpleName}): $msg",
                        )
                        PlaybackStateBridge.reportError(mapped)
                        lockManager.releaseAll()
                        persistSnapshotNow(wasPlaying = false)
                        syncWidgetState(forcePlaying = false)

                        val isNetworkWideBlock = mapped is PlaybackError.SourceUnavailable &&
                            mapped.detail in setOf(
                                "login_required",
                                "bot_challenge",
                                "bot_challenge_detected",
                                "http_429",
                                "http_451",
                            )
                        val shouldSkipToNext = !isNetworkWideBlock && (
                            mapped is PlaybackError.ProtectedContent ||
                                mapped is PlaybackError.UnsupportedAudioFormat ||
                                mapped is PlaybackError.DecoderFailed ||
                                mapped is PlaybackError.NotAuthorized ||
                                mapped is PlaybackError.UnsupportedSource ||
                                mapped is PlaybackError.SourceUnavailable ||
                                mapped is PlaybackError.PreviewOnly
                            )
                        if (shouldAutoPlay && shouldSkipToNext && delegate.hasNextMediaItem()) {
                            delay(250L)
                            if (delegate.hasNextMediaItem() && delegate.currentMediaItem?.mediaId == trackId) {
                                seekToNextMediaItem()
                                prepare()
                                play()
                            }
                        } else {
                            delegate.playWhenReady = false
                        }
                    }
                }
            }
        }

        override fun setMediaItems(
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ) {
            cancelPreFlight()
            val targetId = mediaItems.getOrNull(startIndex.coerceAtLeast(0))?.mediaId
            stopDelegateIfRemoteNeedsPreFlight(targetId)
            super.setMediaItems(mediaItems, startIndex, startPositionMs)
        }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
            cancelPreFlight()
            val targetId = if (resetPosition) {
                mediaItems.firstOrNull()?.mediaId
            } else {
                mediaItems.getOrNull(delegate.currentMediaItemIndex.coerceAtLeast(0))?.mediaId
            }
            stopDelegateIfRemoteNeedsPreFlight(targetId)
            super.setMediaItems(mediaItems, resetPosition)
        }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>) {
            cancelPreFlight()
            stopDelegateIfRemoteNeedsPreFlight(mediaItems.firstOrNull()?.mediaId)
            super.setMediaItems(mediaItems)
        }

        override fun setMediaItem(mediaItem: MediaItem) {
            cancelPreFlight()
            stopDelegateIfRemoteNeedsPreFlight(mediaItem.mediaId)
            super.setMediaItem(mediaItem)
        }

        override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
            cancelPreFlight()
            stopDelegateIfRemoteNeedsPreFlight(mediaItem.mediaId)
            super.setMediaItem(mediaItem, startPositionMs)
        }

        override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) {
            cancelPreFlight()
            stopDelegateIfRemoteNeedsPreFlight(mediaItem.mediaId)
            super.setMediaItem(mediaItem, resetPosition)
        }

        override fun prepare() {
            if (rustCoordinator.isNativeActive) {
                super.prepare()
                return
            }
            val currentItem = delegate.currentMediaItem
            if (currentItem == null || !shouldPreFlightResolve(currentItem.mediaId)) {
                super.prepare()
                return
            }
            if (preFlightJob?.isActive == true && preFlightTrackId == currentItem.mediaId) {
                return
            }
            startPreFlightResolution(currentItem)
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            val currentItem = delegate.currentMediaItem
            if (playWhenReady && !rustCoordinator.isNativeActive && currentItem != null) {
                if (preFlightJob?.isActive == true && preFlightTrackId == currentItem.mediaId) {
                    pendingPlayAfterPreFlight = true
                    return
                }
                if (shouldPreFlightResolve(currentItem.mediaId)) {
                    pendingPlayAfterPreFlight = true
                    startPreFlightResolution(currentItem)
                    return
                }
            } else if (!playWhenReady &&
                preFlightJob?.isActive == true &&
                preFlightTrackId == currentItem?.mediaId
            ) {
                cancelPreFlight()
            }
            super.setPlayWhenReady(playWhenReady)
        }

        private fun mutateQueueWithPreFlightGuard(
            predictedNextTargetId: String?,
            willReplaceOrRemoveCurrent: Boolean,
            mutate: () -> Unit,
        ) {
            if (!willReplaceOrRemoveCurrent) {
                mutate()
                return
            }
            val shouldAutoPlay = delegate.playWhenReady || pendingPlayAfterPreFlight
            cancelPreFlight()
            stopDelegateIfRemoteNeedsPreFlight(predictedNextTargetId)
            mutate()
            val updatedCurrent = delegate.currentMediaItem
            if (updatedCurrent != null && !rustCoordinator.isNativeActive && shouldPreFlightResolve(updatedCurrent.mediaId)) {
                stopDelegateIfRemoteNeedsPreFlight(updatedCurrent.mediaId)
                preparePreFlightAfterSeek(updatedCurrent, shouldAutoPlay = shouldAutoPlay)
            }
        }

        override fun addMediaItem(index: Int, mediaItem: MediaItem) {
            val wasEmpty = delegate.mediaItemCount == 0
            mutateQueueWithPreFlightGuard(
                predictedNextTargetId = if (wasEmpty) mediaItem.mediaId else null,
                willReplaceOrRemoveCurrent = wasEmpty,
            ) {
                super.addMediaItem(index, mediaItem)
            }
        }

        override fun addMediaItems(index: Int, mediaItems: MutableList<MediaItem>) {
            val wasEmpty = delegate.mediaItemCount == 0
            mutateQueueWithPreFlightGuard(
                predictedNextTargetId = if (wasEmpty) mediaItems.firstOrNull()?.mediaId else null,
                willReplaceOrRemoveCurrent = wasEmpty,
            ) {
                super.addMediaItems(index, mediaItems)
            }
        }

        override fun removeMediaItem(index: Int) {
            val curIdx = delegate.currentMediaItemIndex
            val affectsCurrent = curIdx != C.INDEX_UNSET && index == curIdx
            val nextPredicted = if (affectsCurrent) {
                val count = delegate.mediaItemCount
                when {
                    curIdx + 1 < count -> delegate.getMediaItemAt(curIdx + 1).mediaId
                    curIdx - 1 >= 0 -> delegate.getMediaItemAt(curIdx - 1).mediaId
                    else -> null
                }
            } else {
                null
            }
            mutateQueueWithPreFlightGuard(
                predictedNextTargetId = nextPredicted,
                willReplaceOrRemoveCurrent = affectsCurrent,
            ) {
                super.removeMediaItem(index)
            }
        }

        override fun removeMediaItems(fromIndex: Int, toIndex: Int) {
            val curIdx = delegate.currentMediaItemIndex
            val affectsCurrent = curIdx != C.INDEX_UNSET && curIdx in fromIndex until toIndex
            val nextPredicted = if (affectsCurrent) {
                val count = delegate.mediaItemCount
                when {
                    toIndex < count -> delegate.getMediaItemAt(toIndex).mediaId
                    fromIndex - 1 >= 0 -> delegate.getMediaItemAt(fromIndex - 1).mediaId
                    else -> null
                }
            } else {
                null
            }
            mutateQueueWithPreFlightGuard(
                predictedNextTargetId = nextPredicted,
                willReplaceOrRemoveCurrent = affectsCurrent,
            ) {
                super.removeMediaItems(fromIndex, toIndex)
            }
        }

        override fun replaceMediaItem(index: Int, mediaItem: MediaItem) {
            val curIdx = delegate.currentMediaItemIndex
            val affectsCurrent = curIdx != C.INDEX_UNSET && index == curIdx
            mutateQueueWithPreFlightGuard(
                predictedNextTargetId = if (affectsCurrent) mediaItem.mediaId else null,
                willReplaceOrRemoveCurrent = affectsCurrent,
            ) {
                super.replaceMediaItem(index, mediaItem)
            }
        }

        override fun replaceMediaItems(
            fromIndex: Int,
            toIndex: Int,
            mediaItems: MutableList<MediaItem>,
        ) {
            val curIdx = delegate.currentMediaItemIndex
            val affectsCurrent = curIdx != C.INDEX_UNSET && curIdx in fromIndex until toIndex
            val nextPredicted = if (affectsCurrent) {
                val offset = (curIdx - fromIndex).coerceAtLeast(0)
                mediaItems.getOrNull(offset)?.mediaId ?: mediaItems.firstOrNull()?.mediaId
            } else {
                null
            }
            mutateQueueWithPreFlightGuard(
                predictedNextTargetId = nextPredicted,
                willReplaceOrRemoveCurrent = affectsCurrent,
            ) {
                super.replaceMediaItems(fromIndex, toIndex, mediaItems)
            }
        }

        override fun play() {
            networkMonitor.clearNetworkPauseFlag()
            val currentItem = delegate.currentMediaItem
            try {
                if (rustCoordinator.isNativeActive) {
                    rustCoordinator.resume()
                } else if (currentItem != null &&
                    preFlightJob?.isActive == true &&
                    preFlightTrackId == currentItem.mediaId
                ) {
                    pendingPlayAfterPreFlight = true
                    return
                } else if (currentItem != null && shouldPreFlightResolve(currentItem.mediaId)) {
                    pendingPlayAfterPreFlight = true
                    startPreFlightResolution(currentItem)
                    return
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
            cancelPreFlight()
            prematureEndGuard.onUserAction()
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
            cancelPreFlight()
            prematureEndGuard.onUserAction()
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
            prematureEndGuard.onUserAction()
            djStateMachine.onUserSeek()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            dspProcessor.flushDspState()
            if (rustCoordinator.isNativeActive) {
                rustCoordinator.seekTo(positionMs)
            } else {
                dspProcessor.triggerAntiClickRamp(8)
            }
            super.seekTo(positionMs)
            persistSnapshotNow(wasPlaying = isPlaying)
        }

        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            val shouldAutoPlay = delegate.playWhenReady || pendingPlayAfterPreFlight
            cancelPreFlight()
            prematureEndGuard.onUserAction()
            djStateMachine.onUserSkip()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            val targetItem = if (mediaItemIndex in 0 until delegate.mediaItemCount) {
                delegate.getMediaItemAt(mediaItemIndex)
            } else {
                null
            }
            stopDelegateIfRemoteNeedsPreFlight(targetItem?.mediaId)
            super.seekTo(mediaItemIndex, positionMs)
            preparePreFlightAfterSeek(targetItem, shouldAutoPlay = shouldAutoPlay)
        }

        override fun seekToDefaultPosition(mediaItemIndex: Int) {
            val shouldAutoPlay = delegate.playWhenReady || pendingPlayAfterPreFlight
            cancelPreFlight()
            prematureEndGuard.onUserAction()
            djStateMachine.onUserSkip()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            val targetItem = if (mediaItemIndex in 0 until delegate.mediaItemCount) {
                delegate.getMediaItemAt(mediaItemIndex)
            } else {
                null
            }
            stopDelegateIfRemoteNeedsPreFlight(targetItem?.mediaId)
            super.seekToDefaultPosition(mediaItemIndex)
            preparePreFlightAfterSeek(targetItem, shouldAutoPlay = shouldAutoPlay)
        }

        override fun seekToNextMediaItem() {
            val shouldAutoPlay = delegate.playWhenReady || pendingPlayAfterPreFlight
            cancelPreFlight()
            prematureEndGuard.onUserAction()
            djStateMachine.onUserSkip()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            val nextIdx = delegate.nextMediaItemIndex
            val targetItem = if (nextIdx != C.INDEX_UNSET && nextIdx in 0 until delegate.mediaItemCount) {
                delegate.getMediaItemAt(nextIdx)
            } else {
                null
            }
            stopDelegateIfRemoteNeedsPreFlight(targetItem?.mediaId)
            super.seekToNextMediaItem()
            preparePreFlightAfterSeek(targetItem, shouldAutoPlay = shouldAutoPlay)
        }

        override fun seekToNext() {
            val shouldAutoPlay = delegate.playWhenReady || pendingPlayAfterPreFlight
            cancelPreFlight()
            prematureEndGuard.onUserAction()
            djStateMachine.onUserSkip()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            val nextIdx = delegate.nextMediaItemIndex
            val targetItem = if (nextIdx != C.INDEX_UNSET && nextIdx in 0 until delegate.mediaItemCount) {
                delegate.getMediaItemAt(nextIdx)
            } else {
                null
            }
            stopDelegateIfRemoteNeedsPreFlight(targetItem?.mediaId)
            super.seekToNext()
            preparePreFlightAfterSeek(targetItem, shouldAutoPlay = shouldAutoPlay)
        }

        override fun seekToPreviousMediaItem() {
            val shouldAutoPlay = delegate.playWhenReady || pendingPlayAfterPreFlight
            cancelPreFlight()
            prematureEndGuard.onUserAction()
            djStateMachine.onUserSkip()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            val prevIdx = delegate.previousMediaItemIndex
            val targetItem = if (prevIdx != C.INDEX_UNSET && prevIdx in 0 until delegate.mediaItemCount) {
                delegate.getMediaItemAt(prevIdx)
            } else {
                null
            }
            stopDelegateIfRemoteNeedsPreFlight(targetItem?.mediaId)
            super.seekToPreviousMediaItem()
            preparePreFlightAfterSeek(targetItem, shouldAutoPlay = shouldAutoPlay)
        }

        override fun seekToPrevious() {
            val shouldAutoPlay = delegate.playWhenReady || pendingPlayAfterPreFlight
            cancelPreFlight()
            prematureEndGuard.onUserAction()
            djStateMachine.onUserSkip()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            val prevIdx = delegate.previousMediaItemIndex
            val targetItem = if (prevIdx != C.INDEX_UNSET && prevIdx in 0 until delegate.mediaItemCount) {
                delegate.getMediaItemAt(prevIdx)
            } else {
                null
            }
            stopDelegateIfRemoteNeedsPreFlight(targetItem?.mediaId)
            super.seekToPrevious()
            preparePreFlightAfterSeek(targetItem, shouldAutoPlay = shouldAutoPlay)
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
            } else if (preFlightJob?.isActive == true && pendingPlayAfterPreFlight) {
                true
            } else {
                super.getPlayWhenReady()
            }

        override fun getPlaybackState(): Int =
            if (rustCoordinator.isNativeActive) {
                Player.STATE_READY
            } else if (preFlightJob?.isActive == true) {
                Player.STATE_BUFFERING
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
            if (dsp.useSystemEqualizer && !rustCoordinator.isNativeActive) {
                systemEqController.attachToSession(
                    audioSessionId = audioSessionId,
                    settings = dsp,
                )
            } else {
                // Default Cadence DSP owns EQ; keep System Equalizer explicitly bypassed.
                systemEqController.suspendForExternalDsp(dsp.eqPreset)
            }
            reportCurrentEqStatus(dsp)
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            val currentItem = exoPlayer.currentMediaItem
            val durationMs = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it >= 0L }
            PlaybackTrace.recordPlayer(
                event = "timeline_changed",
                trackId = currentItem?.mediaId,
                playbackState = playbackStateLabel(exoPlayer.playbackState),
                timelineDurationMs = durationMs,
                metadataDurationMs = currentItem?.mediaId?.let(::lookupMetadataDurationMs),
                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                extra = mapOf(
                    "reason" to timelineChangeReasonLabel(reason),
                    "window_count" to timeline.windowCount.toString(),
                ),
            )
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                persistQueueAndSessionNow(wasPlaying = unifiedPlayer.isPlaying)
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            val currentItem = exoPlayer.currentMediaItem
            PlaybackTrace.recordPlayer(
                event = "position_discontinuity",
                trackId = currentItem?.mediaId,
                playbackState = playbackStateLabel(exoPlayer.playbackState),
                timelineDurationMs = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it >= 0L },
                metadataDurationMs = currentItem?.mediaId?.let(::lookupMetadataDurationMs),
                discontinuityReason = discontinuityReasonLabel(reason),
                oldPositionMs = oldPosition.positionMs,
                newPositionMs = newPosition.positionMs,
                extra = mapOf(
                    "old_index" to oldPosition.mediaItemIndex.toString(),
                    "new_index" to newPosition.mediaItemIndex.toString(),
                ),
            )
            // Guard against silent premature auto-skip when ExoPlayer hits an early EOF in a multi-item queue.
            if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION &&
                oldPosition.mediaItemIndex != newPosition.mediaItemIndex &&
                oldPosition.mediaItemIndex in 0 until exoPlayer.mediaItemCount
            ) {
                val previousItem = exoPlayer.getMediaItemAt(oldPosition.mediaItemIndex)
                val previousTrackId = previousItem.mediaId
                val previousKnownDurationMs = lookupMetadataDurationMs(previousTrackId)
                handlePotentialPrematureEnd(
                    trackId = previousTrackId,
                    resumeIndex = oldPosition.mediaItemIndex,
                    positionMs = oldPosition.positionMs.coerceAtLeast(0L),
                    knownDurationMs = previousKnownDurationMs,
                    triggerEvent = "auto_transition",
                )
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            persistSnapshotNow(wasPlaying = unifiedPlayer.isPlaying)
            updateNotificationCustomLayout()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            djStateMachine.onTrackChanged()
            dspProcessor.setCrossfadeEnvelopeGain(1f)
            dspProcessor.flushDspState()
            val id = mediaItem?.mediaId
            mediaItem?.let { item ->
                val uiTrack = MediaItemMapper.toUiTrack(item)
                if (uiTrack.durationSeconds > 0) {
                    metadataDurationMsByTrackId[uiTrack.id] = uiTrack.durationSeconds.toLong() * 1_000L
                }
                val kind = if (uiTrack.isPodcastEpisode) {
                    AudioProfileContentKind.PODCAST
                } else {
                    AudioProfileContentKind.MUSIC
                }
                val showId = if (uiTrack.isPodcastEpisode) uiTrack.albumId.takeIf { it.isNotBlank() } else null
                val currentRoute = PlaybackPreferencesStore.state.value.effectsProfiles.activeOutputRoute
                PlaybackPreferencesStore.applyPlaybackContext(
                    contentKind = kind,
                    outputRoute = currentRoute,
                    podcastShowId = showId,
                )
            }
            applyDspToActivePath(PlaybackPreferencesStore.state.value.dsp)
            if (id != activeRetryTrackId) {
                activeRetryTrackId = id
                retryAttemptsForTrack = 0
                prematureEndGuard.onTrackChanged(id)
                id?.let { excludedResolversByTrackId.remove(it) }
            }
            if (id != null && PlaybackStateBridge.meta.value.activeTrackId != id) {
                val mappedTrack = MediaItemMapper.toUiTrack(mediaItem)
                PlaybackStateBridge.prepareForTrack(
                    trackId = id,
                    initialQualityLabel = mappedTrack.qualityLabel,
                )
            } else {
                PlaybackStateBridge.clearError()
            }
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
                    if (dsp.useSystemEqualizer) {
                        systemEqController.attachToSession(
                            audioSessionId = exoPlayer.audioSessionId,
                            settings = dsp,
                        )
                    } else {
                        systemEqController.suspendForExternalDsp(dsp.eqPreset)
                    }
                    reportCurrentEqStatus(dsp)
                }
            } else {
                // Keep WakeLock/WifiLock held during screen-off rebuffering while playWhenReady is true;
                // release immediately on user pause, stop, idle, or ended states.
                val bufferingInBackground = exoPlayer.playWhenReady &&
                    exoPlayer.playbackState == Player.STATE_BUFFERING
                if (!rustCoordinator.isNativeActive && !bufferingInBackground) {
                    lockManager.releaseAll()
                }
            }
            traceServiceLifecycle(
                event = if (isPlaying) "playing_started" else "playing_stopped",
            )
            startOrSyncCrossfadeMonitor(isPlaying)
            updatePositionPersistenceTicker(isPlaying)
            persistSnapshotNow(wasPlaying = isPlaying)
            syncWidgetState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val currentItem = exoPlayer.currentMediaItem
            val trackId = currentItem?.mediaId
            val timelineDurationMs = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it >= 0L }
            val metadataDurationMs = trackId?.let(::lookupMetadataDurationMs)
            val positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            val referenceDurationMs = maxOf(timelineDurationMs ?: 0L, metadataDurationMs ?: 0L)
                .takeIf { it > 0L }
            val remainingMs = referenceDurationMs?.let { (it - positionMs).coerceAtLeast(0L) }
            PlaybackTrace.recordPlayer(
                event = "state_changed",
                trackId = trackId,
                playbackState = playbackStateLabel(playbackState),
                timelineDurationMs = timelineDurationMs,
                metadataDurationMs = metadataDurationMs,
                positionMs = positionMs,
                remainingMs = remainingMs,
                extra = mapOf(
                    "play_when_ready" to exoPlayer.playWhenReady.toString(),
                    "is_playing" to exoPlayer.isPlaying.toString(),
                ),
            )
            if (playbackState == Player.STATE_BUFFERING && exoPlayer.playWhenReady && !rustCoordinator.isNativeActive) {
                lockManager.acquireForActivePlayback(needsNetworkWifiLock = currentTrackNeedsWifiLock)
            }
            if (playbackState == Player.STATE_ENDED && trackId != null && !sleepEndOfTrackActive) {
                val handledPremature = handlePotentialPrematureEnd(
                    trackId = trackId,
                    resumeIndex = exoPlayer.currentMediaItemIndex,
                    positionMs = positionMs,
                    knownDurationMs = referenceDurationMs,
                    triggerEvent = "state_ended",
                )
                if (handledPremature) {
                    traceServiceLifecycle(event = "state_ended_premature_recovery")
                    syncWidgetState()
                    return
                }
            }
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
            traceServiceLifecycle(
                event = "state_${playbackStateLabel(playbackState).lowercase()}",
            )
            syncWidgetState()
        }

        override fun onPlayerError(error: PlaybackException) {
            val redactedMsg = BackendClientFactory.redactSensitiveUrl(error.message ?: "")
            val isPolicyOrBlock = PlaybackErrorMapper.isPolicyOrBlockCause(error.errorCode, error.cause)
            if (isPolicyOrBlock) {
                CadenceDiagnosticsLog.warn("Player", "Playback unavailable (${error.errorCodeName}): $redactedMsg")
            } else {
                CadenceDiagnosticsLog.error("Player", "Playback error ${error.errorCodeName}: $redactedMsg")
            }
            val errTrackId = exoPlayer.currentMediaItem?.mediaId
            PlaybackTrace.recordPlayer(
                event = "player_error",
                trackId = errTrackId,
                playbackState = playbackStateLabel(exoPlayer.playbackState),
                timelineDurationMs = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it >= 0L },
                metadataDurationMs = errTrackId?.let(::lookupMetadataDurationMs),
                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                errorCode = error.errorCodeName,
                errorMessage = "${error.cause?.javaClass?.simpleName ?: "PlaybackException"}: $redactedMsg",
                levelOverride = if (isPolicyOrBlock) com.example.diagnostics.TraceLevel.WARN else null,
            )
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
                val isNetworkWideBlock = mapped is PlaybackError.SourceUnavailable &&
                    mapped.detail in setOf(
                        "login_required",
                        "bot_challenge",
                        "bot_challenge_detected",
                        "http_429",
                        "http_451",
                    )
                // Fatal format, DRM, authorization, unsupported source, or decoder failures never stall the queue.
                val shouldSkipToNext = !isNetworkWideBlock && (
                    mapped is PlaybackError.ProtectedContent ||
                        mapped is PlaybackError.UnsupportedAudioFormat ||
                        mapped is PlaybackError.DecoderFailed ||
                        mapped is PlaybackError.NotAuthorized ||
                        mapped is PlaybackError.UnsupportedSource ||
                        mapped is PlaybackError.SourceUnavailable
                    )
                if (shouldSkipToNext && exoPlayer.hasNextMediaItem()) {
                    CadenceDiagnosticsLog.warn(
                        "Player",
                        "Skipping unplayable track $trackId (${mapped::class.simpleName}) to keep queue moving",
                    )
                    serviceScope.launch {
                        delay(250L)
                        if (exoPlayer.hasNextMediaItem()) {
                            unifiedPlayer.seekToNextMediaItem()
                            unifiedPlayer.prepare()
                            unifiedPlayer.play()
                        }
                    }
                }
            }
        }
    }

    private fun handlePotentialPrematureEnd(
        trackId: String,
        resumeIndex: Int,
        positionMs: Long,
        knownDurationMs: Long?,
        triggerEvent: String,
    ): Boolean {
        val isSample = trackId.startsWith("sample:") || trackId.startsWith("sample_pod:")
        val currentResolver = lastResolverNameByTrackId[trackId]
        val hasAlternative = streamResolver.hasAlternativeResolver(trackId, currentResolver)
        val decision = prematureEndGuard.evaluateEndedOrStopped(
            trackId = trackId,
            positionMs = positionMs,
            knownDurationMs = knownDurationMs,
            userInitiated = false,
            hasFallbackResolver = hasAlternative,
            isSampleFixture = isSample,
        )
        return when (decision) {
            PrematureEndDecision.NormalEnd -> false

            is PrematureEndDecision.RetrySameResolver -> {
                val remainingMs = knownDurationMs?.let { (it - positionMs).coerceAtLeast(0L) }
                PlaybackTrace.recordPlayer(
                    event = "premature_end_retry",
                    trackId = trackId,
                    playbackState = playbackStateLabel(exoPlayer.playbackState),
                    metadataDurationMs = knownDurationMs,
                    positionMs = positionMs,
                    remainingMs = remainingMs,
                    extra = mapOf(
                        "trigger" to triggerEvent,
                        "attempt" to decision.attemptNumber.toString(),
                        "delay_ms" to decision.delayMs.toString(),
                        "clear_cache" to decision.clearCacheEntry.toString(),
                        "resolver" to (currentResolver ?: "unknown"),
                    ),
                )
                CadenceDiagnosticsLog.warn(
                    "Player",
                    "PrematureEnd detected on $trackId at ${positionMs}ms/${knownDurationMs ?: -1}ms; retry #${decision.attemptNumber} in ${decision.delayMs}ms",
                )
                PlaybackStateBridge.reportRetryAttempt(trackId, decision.attemptNumber)
                schedulePrematureEndRecovery(
                    trackId = trackId,
                    resumeIndex = resumeIndex,
                    resumePositionMs = decision.resumePositionMs,
                    delayMs = decision.delayMs,
                    clearCacheEntry = decision.clearCacheEntry,
                    excludeCurrentResolver = false,
                )
                true
            }

            is PrematureEndDecision.FallbackNextResolver -> {
                val remainingMs = knownDurationMs?.let { (it - positionMs).coerceAtLeast(0L) }
                PlaybackTrace.recordPlayer(
                    event = "premature_end_fallback",
                    trackId = trackId,
                    playbackState = playbackStateLabel(exoPlayer.playbackState),
                    metadataDurationMs = knownDurationMs,
                    positionMs = positionMs,
                    remainingMs = remainingMs,
                    extra = mapOf(
                        "trigger" to triggerEvent,
                        "excluded_resolver" to (currentResolver ?: "unknown"),
                        "delay_ms" to decision.delayMs.toString(),
                    ),
                )
                CadenceDiagnosticsLog.warn(
                    "Player",
                    "PrematureEnd retries exhausted on $trackId; falling back past resolver=${currentResolver ?: "unknown"}",
                )
                schedulePrematureEndRecovery(
                    trackId = trackId,
                    resumeIndex = resumeIndex,
                    resumePositionMs = decision.resumePositionMs,
                    delayMs = decision.delayMs,
                    clearCacheEntry = decision.clearCacheEntry,
                    excludeCurrentResolver = true,
                )
                true
            }

            is PrematureEndDecision.GiveUpWithError -> {
                val remainingMs = (decision.knownDurationMs - decision.positionMs).coerceAtLeast(0L)
                PlaybackTrace.recordPlayer(
                    event = "premature_end_exhausted",
                    trackId = trackId,
                    playbackState = playbackStateLabel(exoPlayer.playbackState),
                    metadataDurationMs = decision.knownDurationMs,
                    positionMs = decision.positionMs,
                    remainingMs = remainingMs,
                    errorCode = "premature_end",
                    errorMessage = decision.userMessage,
                    extra = mapOf(
                        "trigger" to triggerEvent,
                        "attempts_used" to decision.attemptsUsed.toString(),
                        "resolver" to (currentResolver ?: "unknown"),
                    ),
                )
                CadenceDiagnosticsLog.error("Player", decision.userMessage)
                exoPlayer.playWhenReady = false
                lockManager.releaseAll()
                PlaybackStateBridge.reportError(
                    PlaybackError.PrematureEnd(
                        trackId = trackId,
                        positionMs = decision.positionMs,
                        expectedDurationMs = decision.knownDurationMs,
                        attemptsUsed = decision.attemptsUsed,
                        userMessage = decision.userMessage,
                    ),
                )
                true
            }
        }
    }

    private fun schedulePrematureEndRecovery(
        trackId: String,
        resumeIndex: Int,
        resumePositionMs: Long,
        delayMs: Long,
        clearCacheEntry: Boolean,
        excludeCurrentResolver: Boolean,
    ) {
        recoveryJob?.cancel()
        recoveryJob = serviceScope.launch {
            delay(delayMs)
            if (clearCacheEntry) {
                CacheManager.evictResource(cacheKey = trackId, trackId = trackId, reason = "premature_end_recovery")
            }
            if (excludeCurrentResolver) {
                val prevResolver = lastResolverNameByTrackId[trackId]
                if (!prevResolver.isNullOrBlank()) {
                    val updated = excludedResolversByTrackId[trackId].orEmpty() + prevResolver
                    excludedResolversByTrackId[trackId] = updated
                }
            }
            forceRefreshTrackIds.add(trackId)
            streamResolver.invalidate(trackId)
            if (resumeIndex in 0 until exoPlayer.mediaItemCount &&
                exoPlayer.getMediaItemAt(resumeIndex).mediaId == trackId
            ) {
                unifiedPlayer.seekTo(resumeIndex, resumePositionMs)
                unifiedPlayer.prepare()
                unifiedPlayer.play()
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
            CacheManager.evictIfIncomplete(cacheKey = trackId, trackId = trackId, reason = "stream_recovery")
            forceRefreshTrackIds.add(trackId)
            streamResolver.invalidate(trackId)
            val currentIndex = exoPlayer.currentMediaItemIndex
            if (currentIndex == resumeIndex && exoPlayer.currentMediaItem?.mediaId == trackId) {
                unifiedPlayer.seekTo(resumeIndex, resumePositionMs)
                unifiedPlayer.prepare()
                unifiedPlayer.play()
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
                .add(SessionCommand(CMD_CLEAR_CACHE_AND_RETRY, Bundle.EMPTY))
                .add(SessionCommand(CMD_SET_SLEEP_TIMER, Bundle.EMPTY))
                .add(SessionCommand(CMD_CANCEL_SLEEP_TIMER, Bundle.EMPTY))
                .add(SessionCommand(CMD_TOGGLE_LIKE, Bundle.EMPTY))
                .add(SessionCommand(CMD_CYCLE_REPEAT, Bundle.EMPTY))
                .add(SessionCommand(CMD_SET_PREFERRED_OUTPUT_DEVICE, Bundle.EMPTY))
                .add(SessionCommand(CMD_START_PLAYING_ON_LAUNCH, Bundle.EMPTY))
                .add(SessionCommand(CMD_TOGGLE_EFFECTS, Bundle.EMPTY))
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
                        prematureEndGuard.resetForTrack(item.mediaId)
                        excludedResolversByTrackId.remove(item.mediaId)
                        PlaybackStateBridge.clearError()
                        CacheManager.evictIfIncomplete(
                            cacheKey = item.mediaId,
                            trackId = item.mediaId,
                            reason = "retry_current_track",
                        )
                        forceRefreshTrackIds.add(item.mediaId)
                        streamResolver.invalidate(item.mediaId)
                        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                        unifiedPlayer.seekTo(exoPlayer.currentMediaItemIndex, pos)
                        unifiedPlayer.prepare()
                        unifiedPlayer.play()
                    }
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                CMD_CLEAR_CACHE_AND_RETRY -> {
                    val item = exoPlayer.currentMediaItem
                    if (item != null) {
                        retryAttemptsForTrack = 0
                        prematureEndGuard.resetForTrack(item.mediaId)
                        excludedResolversByTrackId.remove(item.mediaId)
                        PlaybackStateBridge.clearError()
                        CacheManager.evictResource(
                            cacheKey = item.mediaId,
                            trackId = item.mediaId,
                            reason = "user_clear_cache_and_retry",
                        )
                        forceRefreshTrackIds.add(item.mediaId)
                        streamResolver.invalidate(item.mediaId)
                        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                        unifiedPlayer.seekTo(exoPlayer.currentMediaItemIndex, pos)
                        unifiedPlayer.prepare()
                        unifiedPlayer.play()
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
                        if (unifiedPlayer.playbackState == Player.STATE_IDLE) {
                            unifiedPlayer.prepare()
                        }
                        unifiedPlayer.play()
                    }
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                CMD_TOGGLE_EFFECTS -> {
                    val nowEnabled = PlaybackPreferencesStore.toggleEffectsMasterBypass()
                    val updatedDsp = PlaybackPreferencesStore.state.value.dsp
                    applyDspToActivePath(updatedDsp)
                    serviceScope.launch(Dispatchers.IO) {
                        PreferencesRepository(applicationContext).saveDspSettings(updatedDsp)
                    }
                    updateNotificationCustomLayout()
                    CadenceDiagnosticsLog.info("DSP", "MediaSession custom action toggled effects=$nowEnabled")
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
            resolved.forEach { item ->
                val secs = MediaItemMapper.toUiTrack(item).durationSeconds
                if (secs > 0) {
                    metadataDurationMsByTrackId[item.mediaId] = secs.toLong() * 1_000L
                }
            }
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

    internal fun lookupMetadataDurationMs(trackId: String): Long? {
        if (::exoPlayer.isInitialized && Looper.myLooper() == exoPlayer.applicationLooper) {
            val current = exoPlayer.currentMediaItem
            if (current?.mediaId == trackId) {
                val secs = MediaItemMapper.toUiTrack(current).durationSeconds
                if (secs > 0) {
                    val durationMs = secs.toLong() * 1_000L
                    metadataDurationMsByTrackId[trackId] = durationMs
                    return durationMs
                }
            }
        }
        metadataDurationMsByTrackId[trackId]?.takeIf { it > 0L }?.let { return it }
        val cachedTrack = cachedDbTracks.firstOrNull { it.id == trackId }
        return cachedTrack?.durationSeconds?.takeIf { it > 0 }?.toLong()?.times(1_000L)
    }

    private fun registerScreenStateReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(screenStateReceiver, filter)
            }
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenStateReceiver() {
        if (!screenReceiverRegistered) return
        runCatching { unregisterReceiver(screenStateReceiver) }
        screenReceiverRegistered = false
    }

    private fun traceServiceLifecycle(
        event: String,
        extra: Map<String, String> = emptyMap(),
    ) {
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenInteractive = runCatching { powerManager?.isInteractive ?: true }.getOrDefault(true)
        val onPlayerThread = ::exoPlayer.isInitialized && Looper.myLooper() == exoPlayer.applicationLooper
        val trackId = if (onPlayerThread) exoPlayer.currentMediaItem?.mediaId else null
        val foregroundActive = if (onPlayerThread && ::unifiedPlayer.isInitialized) {
            unifiedPlayer.isPlaying || unifiedPlayer.playWhenReady
        } else {
            false
        }
        PlaybackTrace.recordService(
            event = event,
            trackId = trackId,
            screenInteractive = screenInteractive,
            wakeLockHeld = if (::lockManager.isInitialized) lockManager.isWakeLockHeld() else false,
            wifiLockHeld = if (::lockManager.isInitialized) lockManager.isWifiLockHeld() else false,
            foregroundActive = foregroundActive,
            extra = extra,
        )
    }

    private fun playbackStateLabel(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "STATE_$state"
    }

    private fun timelineChangeReasonLabel(reason: Int): String = when (reason) {
        Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED -> "PLAYLIST_CHANGED"
        Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE -> "SOURCE_UPDATE"
        else -> "REASON_$reason"
    }

    private fun discontinuityReasonLabel(reason: Int): String = when (reason) {
        Player.DISCONTINUITY_REASON_AUTO_TRANSITION -> "AUTO_TRANSITION"
        Player.DISCONTINUITY_REASON_SEEK -> "SEEK"
        Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT -> "SEEK_ADJUSTMENT"
        Player.DISCONTINUITY_REASON_SKIP -> "SKIP"
        Player.DISCONTINUITY_REASON_REMOVE -> "REMOVE"
        Player.DISCONTINUITY_REASON_INTERNAL -> "INTERNAL"
        else -> "REASON_$reason"
    }

    internal class RoutingCacheDataSource(
        private val streamResolver: StreamResolver,
        private val uncachedSource: DataSource,
        private val cachedSource: DataSource,
    ) : DataSource {
        private var activeSource: DataSource? = null
        private var activeCacheKey: String? = null
        private var activeTrackId: String? = null
        private var activeUsedCache: Boolean = false
        private var bytesServed: Long = 0L
        private var sawEof: Boolean = false

        override fun addTransferListener(transferListener: TransferListener) {
            uncachedSource.addTransferListener(transferListener)
            cachedSource.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val trackId = streamResolver.extractTrackId(dataSpec.uri)
            val isLocalOrOffline = trackId != null && (
                trackId.startsWith("sample:") ||
                    trackId.startsWith("sample_pod:") ||
                    trackId.startsWith("local:") ||
                    streamResolver.hasCompletedOfflineFile(trackId)
                )
            val useCache = !(isLocalOrOffline || dataSpec.uri.scheme == "file")
            val chosen = if (useCache) cachedSource else uncachedSource
            val cacheKey = dataSpec.httpRequestHeaders[CacheManager.HEADER_CACHE_KEY]
                ?: trackId
                ?: dataSpec.key
            val specForOpen = if (useCache && trackId != null && !dataSpec.httpRequestHeaders.containsKey(CacheManager.HEADER_CACHE_KEY)) {
                val headers = LinkedHashMap(dataSpec.httpRequestHeaders)
                headers[CacheManager.HEADER_CACHE_KEY] = trackId
                dataSpec.buildUpon().setHttpRequestHeaders(headers).build()
            } else {
                dataSpec
            }
            activeSource = chosen
            activeCacheKey = cacheKey
            activeTrackId = trackId
            activeUsedCache = useCache
            bytesServed = 0L
            sawEof = false

            if (useCache && !cacheKey.isNullOrBlank()) {
                // Never serve a stale partial/truncated cache entry on a fresh start (position == 0).
                if (dataSpec.position == 0L) {
                    CacheManager.evictIfIncomplete(
                        cacheKey = cacheKey,
                        trackId = trackId,
                        reason = "evict_stale_partial_before_open",
                    )
                }
                val pre = CacheManager.inspectCacheEntry(cacheKey)
                PlaybackTrace.recordCache(
                    event = "cache_open",
                    trackId = trackId,
                    cacheKey = cacheKey,
                    spanCount = pre.spanCount,
                    cachedBytes = pre.cachedBytes,
                    expectedContentLengthBytes = pre.expectedContentLengthBytes,
                    complete = pre.complete,
                )
            }
            return chosen.open(specForOpen)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val readCount = activeSource?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
            if (readCount == C.RESULT_END_OF_INPUT) {
                sawEof = true
            } else if (readCount > 0) {
                bytesServed += readCount.toLong()
            }
            return readCount
        }

        override fun getUri(): Uri? = activeSource?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            activeSource?.responseHeaders ?: emptyMap()

        override fun close() {
            try {
                activeSource?.close()
            } finally {
                if (activeUsedCache && !activeCacheKey.isNullOrBlank()) {
                    val post = if (sawEof) {
                        CacheManager.commitOrEvictOnEof(
                            cacheKey = activeCacheKey!!,
                            trackId = activeTrackId,
                        )
                    } else {
                        CacheManager.inspectCacheEntry(activeCacheKey!!)
                    }
                    PlaybackTrace.recordCache(
                        event = "cache_close",
                        trackId = activeTrackId,
                        cacheKey = activeCacheKey,
                        spanCount = post.spanCount,
                        cachedBytes = post.cachedBytes,
                        expectedContentLengthBytes = post.expectedContentLengthBytes,
                        complete = post.complete,
                        bytesServed = bytesServed,
                    )
                }
                activeSource = null
                activeCacheKey = null
                activeTrackId = null
                activeUsedCache = false
                bytesServed = 0L
                sawEof = false
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun sessionPlayerForTest(): Player = unifiedPlayer

    companion object {
        @androidx.annotation.VisibleForTesting
        internal var streamResolverFactoryForTest: ((Context) -> StreamResolver)? = null
        private const val TAG = "CadencePlaybackService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "cadence_playback_channel"
        const val ROOT_ID = "cadence_root"
        const val NODE_QUICK_PICKS = "cadence_quick_picks"
        const val CMD_RETRY_CURRENT_TRACK = "com.example.cadence.CMD_RETRY_CURRENT_TRACK"
        const val CMD_CLEAR_CACHE_AND_RETRY = "com.example.cadence.CMD_CLEAR_CACHE_AND_RETRY"
        const val CMD_SET_SLEEP_TIMER = "com.example.cadence.CMD_SET_SLEEP_TIMER"
        const val CMD_CANCEL_SLEEP_TIMER = "com.example.cadence.CMD_CANCEL_SLEEP_TIMER"
        const val CMD_TOGGLE_LIKE = "com.example.cadence.CMD_TOGGLE_LIKE"
        const val CMD_CYCLE_REPEAT = "com.example.cadence.CMD_CYCLE_REPEAT"
        const val CMD_SET_PREFERRED_OUTPUT_DEVICE = "com.example.cadence.CMD_SET_PREFERRED_OUTPUT_DEVICE"
        const val CMD_START_PLAYING_ON_LAUNCH = "com.example.cadence.CMD_START_PLAYING_ON_LAUNCH"
        const val CMD_TOGGLE_EFFECTS = "com.example.cadence.CMD_TOGGLE_EFFECTS"
        const val EXTRA_TIMER_MINUTES = "timer_minutes"
        const val EXTRA_TIMER_END_OF_TRACK = "timer_end_of_track"
        const val EXTRA_OUTPUT_DEVICE_ID = "output_device_id"
    }
}
