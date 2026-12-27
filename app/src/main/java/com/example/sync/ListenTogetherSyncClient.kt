package com.example.sync

import com.example.diagnostics.CadenceDiagnosticsLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Metadata-only "Listen Together" sync control frame.
 * Never carries audio bytes, stream URLs, cookies, or authorization headers.
 */
@Serializable
data class SyncControlFrame(
    val roomId: String,
    val senderClientId: String,
    val sequence: Long,
    val hostEpochMs: Long,
    val trackId: String,
    val isPlaying: Boolean,
    val positionMs: Long,
    val playbackRate: Double = 1.0,
)

@Serializable
data class ClockSyncPing(
    val kind: String = "ping",
    val clientSentEpochMs: Long,
)

@Serializable
data class ClockSyncPong(
    val kind: String = "pong",
    val clientSentEpochMs: Long,
    val serverReceivedEpochMs: Long,
    val serverSentEpochMs: Long,
)

sealed interface DriftCorrection {
    data object NoOp : DriftCorrection
    data class RateNudge(val rate: Double) : DriftCorrection
    data class HardSeek(val targetPositionMs: Long) : DriftCorrection
}

enum class SyncConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR,
}

/**
 * Pure clock-offset & hysteresis drift controller for Listen Together rooms.
 * Prevents audible seek loops using an 80 ms deadband, +-1..2% rate nudge up to 600 ms,
 * and a 2 000 ms cooldown between hard seeks.
 */
class SyncClockController(
    private val deadbandMs: Long = 80L,
    private val hardSeekThresholdMs: Long = 600L,
    private val hardSeekCooldownMs: Long = 2_000L,
) {
    @Volatile
    private var clockOffsetMs: Long = 0L

    @Volatile
    private var lastHardSeekAtEpochMs: Long = 0L

    fun updateClockOffset(
        t0ClientSentMs: Long,
        t1ServerRecvMs: Long,
        t2ServerSentMs: Long,
        t3ClientRecvMs: Long,
    ): Long {
        val offset = ((t1ServerRecvMs - t0ClientSentMs) + (t2ServerSentMs - t3ClientRecvMs)) / 2L
        clockOffsetMs = offset
        return offset
    }

    fun currentServerEpochMs(localEpochMs: Long = System.currentTimeMillis()): Long =
        localEpochMs + clockOffsetMs

    fun computeCorrection(
        remoteFrame: SyncControlFrame,
        localPositionMs: Long,
        localEpochMs: Long = System.currentTimeMillis(),
    ): DriftCorrection {
        val elapsedSinceHostMs = if (remoteFrame.isPlaying) {
            (currentServerEpochMs(localEpochMs) - remoteFrame.hostEpochMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val expectedPosMs = remoteFrame.positionMs + (elapsedSinceHostMs * remoteFrame.playbackRate).toLong()
        val deltaMs = expectedPosMs - localPositionMs
        val absDelta = abs(deltaMs)

        if (absDelta <= deadbandMs) {
            return DriftCorrection.NoOp
        }
        if (absDelta <= hardSeekThresholdMs) {
            val nudge = if (deltaMs > 0L) 1.02 else 0.98
            return DriftCorrection.RateNudge(rate = nudge)
        }
        if (localEpochMs - lastHardSeekAtEpochMs < hardSeekCooldownMs) {
            return DriftCorrection.RateNudge(rate = if (deltaMs > 0L) 1.02 else 0.98)
        }
        lastHardSeekAtEpochMs = localEpochMs
        return DriftCorrection.HardSeek(targetPositionMs = expectedPosMs.coerceAtLeast(0L))
    }
}

/**
 * Control-plane-only WebSocket client for Listen Together rooms (up to 16 peers).
 * Audio resolution always runs independently on each participant device.
 */
class ListenTogetherSyncClient(
    private val clientId: String,
    private val okHttpClient: OkHttpClient = defaultWsClient,
    private val onRemoteFrame: (SyncControlFrame) -> Unit = {},
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val seqCounter = AtomicLong(0L)
    val clockController = SyncClockController()

    private var webSocket: WebSocket? = null

    private val _connectionState = MutableStateFlow(SyncConnectionState.DISCONNECTED)
    val connectionState: StateFlow<SyncConnectionState> = _connectionState.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun connect(wsBaseUrl: String, roomId: String) {
        disconnect()
        val cleanBase = wsBaseUrl.trim().trimEnd('/')
        val cleanRoom = roomId.trim()
        if (cleanBase.isEmpty() || cleanRoom.length < 4) {
            _lastError.value = "Invalid sync relay URL or room code."
            _connectionState.value = SyncConnectionState.ERROR
            return
        }
        val schemeAdjusted = when {
            cleanBase.startsWith("https://") -> "wss://" + cleanBase.removePrefix("https://")
            cleanBase.startsWith("http://") -> "ws://" + cleanBase.removePrefix("http://")
            else -> cleanBase
        }
        val targetUrl = "$schemeAdjusted/v1/sync/rooms/$cleanRoom?client_id=$clientId"
        _lastError.value = null
        _connectionState.value = SyncConnectionState.CONNECTING

        val request = Request.Builder().url(targetUrl).build()
        webSocket = okHttpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    _connectionState.value = SyncConnectionState.CONNECTED
                    CadenceDiagnosticsLog.info("SyncRelay", "Connected to room=$cleanRoom")
                    sendClockPing()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("\"kind\":\"pong\"") || text.contains("\"kind\": \"pong\"")) {
                        val pong = runCatching { json.decodeFromString<ClockSyncPong>(text) }.getOrNull()
                        if (pong != null) {
                            clockController.updateClockOffset(
                                t0ClientSentMs = pong.clientSentEpochMs,
                                t1ServerRecvMs = pong.serverReceivedEpochMs,
                                t2ServerSentMs = pong.serverSentEpochMs,
                                t3ClientRecvMs = System.currentTimeMillis(),
                            )
                        }
                        return
                    }
                    val frame = runCatching { json.decodeFromString<SyncControlFrame>(text) }.getOrNull()
                        ?: return
                    if (frame.senderClientId == clientId) return
                    onRemoteFrame(frame)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    _lastError.value = t.message ?: "Sync relay disconnected."
                    _connectionState.value = SyncConnectionState.ERROR
                    CadenceDiagnosticsLog.warn("SyncRelay", "Socket failure: ${t.message ?: "unknown"}")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    _connectionState.value = SyncConnectionState.DISCONNECTED
                }
            },
        )
    }

    fun sendClockPing() {
        val ping = ClockSyncPing(clientSentEpochMs = System.currentTimeMillis())
        webSocket?.send(json.encodeToString(ping))
    }

    fun broadcastState(
        roomId: String,
        trackId: String,
        isPlaying: Boolean,
        positionMs: Long,
        playbackRate: Double = 1.0,
    ): Boolean {
        val socket = webSocket ?: return false
        val clampedRate = playbackRate.coerceIn(0.98, 1.02)
        val frame = SyncControlFrame(
            roomId = roomId,
            senderClientId = clientId,
            sequence = seqCounter.incrementAndGet(),
            hostEpochMs = clockController.currentServerEpochMs(),
            trackId = trackId,
            isPlaying = isPlaying,
            positionMs = positionMs.coerceAtLeast(0L),
            playbackRate = clampedRate,
        )
        return socket.send(json.encodeToString(frame))
    }

    fun disconnect() {
        webSocket?.close(1000, "client_leave")
        webSocket = null
        _connectionState.value = SyncConnectionState.DISCONNECTED
    }

    companion object {
        private val defaultWsClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }
    }
}
