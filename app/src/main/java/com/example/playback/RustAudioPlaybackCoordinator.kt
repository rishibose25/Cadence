package com.example.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import com.example.core.ffi.RustCoreBridge
import com.example.core.ffi.RustEngineStatusDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Owns the Rust Symphonia -> Rubato -> Oboe playback lifecycle inside CadencePlaybackService,
 * handling AudioFocus, ACTION_AUDIO_BECOMING_NOISY, API 34+ USB bit-perfect mixer setup,
 * wake/Wi-Fi lock coordination, and gapless/crossfade next-track pre-queuing.
 */
class RustAudioPlaybackCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val lockManager: PlaybackLockManager,
    private val onTrackCompleted: () -> Unit,
    private val onFocusPauseRequested: () -> Unit,
    private val onFocusResumeRequested: () -> Unit = {},
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var activeUsbDevice: AudioDeviceInfo? = null
    private var noisyReceiverRegistered = false
    private var pollJob: Job? = null
    private var lastDspSettings: DspSettings = DspSettings()

    @Volatile
    private var pausedByTransientFocusLoss: Boolean = false

    @Volatile
    private var isDuckedByFocus: Boolean = false

    private val _status = MutableStateFlow(RustEngineStatusDto())
    val status: StateFlow<RustEngineStatusDto> = _status.asStateFlow()

    @Volatile
    var isNativeActive: Boolean = false
        private set

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && isNativeActive) {
                pausedByTransientFocusLoss = false
                com.example.diagnostics.CadenceDiagnosticsLog.info(
                    "RustAudio",
                    "Audio becoming noisy; pausing native playback",
                )
                pause()
                onFocusPauseRequested()
            }
        }
    }

    @Suppress("DEPRECATION")
    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausedByTransientFocusLoss = false
                isDuckedByFocus = false
                if (isNativeActive) {
                    com.example.diagnostics.CadenceDiagnosticsLog.info("RustAudio", "AudioFocus lost; pausing")
                    pause()
                    onFocusPauseRequested()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (isNativeActive && _status.value.isPlaying) {
                    pausedByTransientFocusLoss = true
                    com.example.diagnostics.CadenceDiagnosticsLog.info("RustAudio", "AudioFocus lost transiently")
                    pause()
                    onFocusPauseRequested()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (isNativeActive && _status.value.isPlaying && !isDuckedByFocus) {
                    isDuckedByFocus = true
                    if (isRustEngineAvailable()) {
                        RustCoreBridge.updateDsp(
                            lastDspSettings.copy(preampDb = (lastDspSettings.preampDb - 9f).coerceAtLeast(-12f)),
                        )
                    }
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (isDuckedByFocus) {
                    isDuckedByFocus = false
                    if (isRustEngineAvailable()) {
                        RustCoreBridge.updateDsp(lastDspSettings)
                    }
                }
                if (pausedByTransientFocusLoss && isNativeActive) {
                    pausedByTransientFocusLoss = false
                    com.example.diagnostics.CadenceDiagnosticsLog.info("RustAudio", "AudioFocus regained; auto-resuming")
                    resume()
                    onFocusResumeRequested()
                }
            }
        }
    }

    fun isRustEngineAvailable(): Boolean = RustCoreBridge.isNativeLibraryLoaded()

    fun updateDsp(settings: DspSettings) {
        lastDspSettings = settings.clamped()
        val decision = AudioProcessingPolicy.evaluate(
            settings = lastDspSettings,
            effectsAllowedForTrack = true,
            isRustOboeActive = isNativeActive,
        )
        if (decision.isProcessed && activeUsbDevice != null) {
            // Bit-perfect mode and active DSP processing are strictly mutually exclusive.
            AudioOutputCapabilities.clearBitPerfectUsbMixer(context, activeUsbDevice)
            activeUsbDevice = null
        }
        if (isRustEngineAvailable()) {
            val effective = if (isDuckedByFocus) {
                lastDspSettings.copy(preampDb = (lastDspSettings.preampDb - 9f).coerceAtLeast(-12f))
            } else {
                lastDspSettings
            }
            RustCoreBridge.updateDsp(effective)
        }
    }

    fun startLocalTrack(
        trackId: String,
        filePath: String,
        startPositionMs: Long,
        dspSettings: DspSettings,
        nextTrackCandidate: Pair<String, String>?,
    ): Result<RustEngineStatusDto> {
        if (!isRustEngineAvailable()) {
            return Result.failure(IllegalStateException("Rust native engine not bundled"))
        }

        if (!requestAudioFocus()) {
            return Result.failure(IllegalStateException("Audio focus denied"))
        }

        lastDspSettings = dspSettings.clamped()
        pausedByTransientFocusLoss = false
        isDuckedByFocus = false

        val caps = AudioOutputCapabilities.inspect(context)
        val probeMeta = RustCoreBridge.probeAudioFile(filePath).getOrNull()
        val policyDecision = AudioProcessingPolicy.evaluate(
            settings = lastDspSettings,
            effectsAllowedForTrack = true,
            isRustOboeActive = true,
            trackLoudnessOffsetDb = probeMeta?.replayGainDb ?: 0f,
        )
        val (bitPerfectApplied, usbDevice) = if (
            policyDecision.allowBitPerfectUsb &&
            !caps.isBluetoothOutputActive &&
            probeMeta != null &&
            probeMeta.isLossless
        ) {
            AudioOutputCapabilities.tryApplyBitPerfectUsbMixer(
                context = context,
                sampleRateHz = probeMeta.sampleRateHz,
                bitsPerSample = probeMeta.bitsPerSample,
            )
        } else {
            false to null
        }
        activeUsbDevice = usbDevice

        val targetRate = if (bitPerfectApplied && probeMeta != null) {
            probeMeta.sampleRateHz
        } else {
            caps.hardwareSampleRateHz
        }

        RustCoreBridge.updateDsp(lastDspSettings)

        val result = RustCoreBridge.playLocalFile(
            trackId = trackId,
            filePath = filePath,
            startPositionMs = startPositionMs,
            preferredSampleRateHz = targetRate,
            requestExclusive = caps.hasLowLatencyFeature || bitPerfectApplied,
            isBitPerfectUsb = bitPerfectApplied,
        )

        result.onSuccess { snap ->
            isNativeActive = true
            _status.value = snap
            registerNoisyReceiver()
            lockManager.acquireForActivePlayback(needsNetworkWifiLock = false)
            if (nextTrackCandidate != null && (dspSettings.gaplessEnabled || dspSettings.crossfadeSeconds > 0 || dspSettings.djModeEnabled)) {
                RustCoreBridge.queueNextLocalFile(nextTrackCandidate.first, nextTrackCandidate.second)
            }
            startPolling()
        }.onFailure {
            releaseResources()
        }

        return result
    }

    fun pause() {
        if (!isNativeActive) return
        RustCoreBridge.pauseEngine().onSuccess { _status.value = it }
        lockManager.releaseAll()
    }

    fun resume() {
        if (!isNativeActive) return
        if (!requestAudioFocus()) return
        pausedByTransientFocusLoss = false
        RustCoreBridge.resumeEngine().onSuccess { _status.value = it }
        lockManager.acquireForActivePlayback(needsNetworkWifiLock = false)
    }

    fun seekTo(positionMs: Long) {
        if (!isNativeActive) return
        RustCoreBridge.seekEngine(positionMs.coerceAtLeast(0L)).onSuccess { _status.value = it }
    }

    fun stop() {
        if (isRustEngineAvailable()) {
            RustCoreBridge.stopEngine()
        }
        releaseResources()
    }

    fun releaseResources() {
        isNativeActive = false
        pausedByTransientFocusLoss = false
        isDuckedByFocus = false
        pollJob?.cancel()
        pollJob = null
        unregisterNoisyReceiver()
        abandonAudioFocus()
        AudioOutputCapabilities.clearBitPerfectUsbMixer(context, activeUsbDevice)
        activeUsbDevice = null
        lockManager.releaseAll()
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var wasPlaying = true
            while (isNativeActive) {
                delay(200L)
                val snap = RustCoreBridge.pollStatus().getOrNull() ?: continue
                _status.value = snap
                if (snap.qualityBadge.isNotBlank()) {
                    val caps = AudioOutputCapabilities.inspect(context)
                    val transport = caps.outputPathSummary()
                    val badge = if (caps.isBluetoothOutputActive && !snap.qualityBadge.contains("Bluetooth", ignoreCase = true)) {
                        "${snap.qualityBadge} · Bluetooth (re-encoded)"
                    } else {
                        snap.qualityBadge
                    }
                    PlaybackStateBridge.reportNativeEngineStatus(
                        trackId = snap.trackId,
                        qualityLabel = badge,
                        engineRoute = AudioEngineRoute.RUST_SYMPHONIA_OBOE,
                        transportLabel = transport,
                        transitionLabel = snap.transitionKind.ifBlank { "Gapless" },
                        isBluetoothOutput = caps.isBluetoothOutputActive,
                    )
                }
                if (wasPlaying && !snap.isPlaying && !snap.isActive) {
                    wasPlaying = false
                    releaseResources()
                    onTrackCompleted()
                    break
                }
                wasPlaying = snap.isPlaying
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return true
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
        focusRequest = req
        return am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        focusRequest?.let { am.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(noisyReceiver, filter)
        }
        noisyReceiverRegistered = true
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        runCatching { context.unregisterReceiver(noisyReceiver) }
        noisyReceiverRegistered = false
    }
}
