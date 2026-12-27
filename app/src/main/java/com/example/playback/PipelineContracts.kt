package com.example.playback

import com.example.diagnostics.CadenceDiagnosticsLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Typed Stage 2–4 playback contracts anchored to the Aeri-to-Cadence pipeline.
 * Stream URLs are strictly ephemeral and must never be persisted as permanent database keys.
 */
@Serializable
enum class PipelineAudioCodec {
    OPUS,
    AAC,
    FLAC,
    PCM,
    OTHER,
}

@Serializable
enum class PipelineResolverKind {
    NATIVE_INNERTUBE,
    YT_DLP_SIDECAR,
    LOCAL_FILE,
    OFFLINE_DOWNLOAD,
}

@Serializable
enum class PipelineFallbackReason {
    SIGNATURE_CIPHER,
    PO_TOKEN_REQUIRED,
    AGE_RESTRICTED,
    HTTP_403_EXPIRED,
    HTTP_403_FORBIDDEN,
    TIMEOUT,
    EXTRACTOR_RUNTIME_MISSING,
    NO_MATCHING_AUDIO_FORMAT,
    NETWORK_UNAVAILABLE,
    UNKNOWN_UPSTREAM_ERROR,
}

@Serializable
enum class PipelineHandoffReason {
    SOURCE_BUSY,
    STALL_TIMEOUT,
    HTTP_403_EXHAUSTED,
    USER_PREFERENCE,
}

@Serializable
sealed interface PipelinePlaybackSource {
    val trackId: String
    val durationMs: Long

    @Serializable
    data class RemoteYouTube(
        override val trackId: String,
        override val durationMs: Long,
        val isPremiumAccount: Boolean,
    ) : PipelinePlaybackSource

    @Serializable
    data class LocalOrCustom(
        override val trackId: String,
        override val durationMs: Long,
        val uriString: String,
        val codec: PipelineAudioCodec,
        val isLossless: Boolean,
    ) : PipelinePlaybackSource
}

@Serializable
data class PipelineResolvedStream(
    val videoId: String,
    val streamUrl: String,
    val itag: Int,
    val codec: PipelineAudioCodec,
    val container: String,
    val bitrateKbps: Int,
    val contentLengthBytes: Long? = null,
    val expiresAtEpochMs: Long,
    val resolvedBy: PipelineResolverKind,
    val requestHeaders: Map<String, String> = emptyMap(),
) {
    fun isExpired(nowEpochMs: Long, safetySkewMs: Long = 30_000L): Boolean =
        nowEpochMs + safetySkewMs >= expiresAtEpochMs
}

@Serializable
data class PipelineFallbackReport(
    val videoId: String,
    val fromResolver: PipelineResolverKind,
    val toResolver: PipelineResolverKind?,
    val reason: PipelineFallbackReason,
    val httpStatus: Int? = null,
    val latencyMs: Long,
    val extractorVersion: String? = null,
    val jsRuntimeUsed: String? = null,
    val occurredAtEpochMs: Long = System.currentTimeMillis(),
)

/**
 * Bounded on-device recorder for resolver fallback transitions.
 * Redacts sensitive tokens via [CadenceDiagnosticsLog] and stores no stream URLs.
 */
object FallbackReportRecorder {
    private const val MAX_EVENTS = 200
    private val lock = Any()
    private val events = ArrayDeque<PipelineFallbackReport>(MAX_EVENTS)

    fun record(report: PipelineFallbackReport) {
        synchronized(lock) {
            if (events.size >= MAX_EVENTS) {
                events.removeFirst()
            }
            events.addLast(report)
        }
        CadenceDiagnosticsLog.info(
            component = "StreamFallback",
            message = "track=${report.videoId} ${report.fromResolver.name}->${report.toResolver?.name ?: "NONE"} " +
                "reason=${report.reason.name} status=${report.httpStatus ?: -1} latencyMs=${report.latencyMs}",
        )
    }

    fun snapshot(): List<PipelineFallbackReport> = synchronized(lock) { events.toList() }

    fun clear() = synchronized(lock) { events.clear() }

    fun classifyReason(errorCode: String?, message: String?): PipelineFallbackReason {
        val code = errorCode?.lowercase().orEmpty()
        val msg = message?.lowercase().orEmpty()
        return when {
            "age" in code || "age-restricted" in msg || "confirm your age" in msg ->
                PipelineFallbackReason.AGE_RESTRICTED
            "po_token" in code || "po token" in msg ->
                PipelineFallbackReason.PO_TOKEN_REQUIRED
            "cipher" in code || "signature" in msg || "ejs" in msg ->
                PipelineFallbackReason.SIGNATURE_CIPHER
            "403" in code && "expir" in msg ->
                PipelineFallbackReason.HTTP_403_EXPIRED
            "403" in code || "http 403" in msg || "forbidden" in msg ->
                PipelineFallbackReason.HTTP_403_FORBIDDEN
            "timeout" in code || "timed out" in msg ->
                PipelineFallbackReason.TIMEOUT
            "runtime" in code || "yt-dlp" in msg && "not found" in msg ->
                PipelineFallbackReason.EXTRACTOR_RUNTIME_MISSING
            "no_audio" in code || "no matching" in msg ->
                PipelineFallbackReason.NO_MATCHING_AUDIO_FORMAT
            "offline" in code || "network" in code ->
                PipelineFallbackReason.NETWORK_UNAVAILABLE
            else -> PipelineFallbackReason.UNKNOWN_UPSTREAM_ERROR
        }
    }
}

/**
 * Stage 2 cold-start warm-up helper: pre-establishes DNS/TLS connections to
 * `music.youtube.com` off the main thread so the first play fits inside the ~5 s budget.
 */
object PipelineWarmupCoordinator {
    private val warmupClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }
    private val lastWarmupEpochMs = AtomicLong(0L)
    private const val WARMUP_MIN_INTERVAL_MS = 60_000L

    suspend fun warmUpIfNeeded(offlineMode: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (offlineMode) return@withContext false
        val now = System.currentTimeMillis()
        val prev = lastWarmupEpochMs.get()
        if (now - prev < WARMUP_MIN_INTERVAL_MS) return@withContext false
        if (!lastWarmupEpochMs.compareAndSet(prev, now)) return@withContext false

        val request = Request.Builder()
            .url("https://music.youtube.com/generate_204")
            .head()
            .build()
        val ok = runCatching {
            warmupClient.newCall(request).execute().use { resp ->
                resp.code in 200..399
            }
        }.getOrDefault(false)
        CadenceDiagnosticsLog.info(
            component = "WarmUp",
            message = "InnerTube TLS/DNS preconnect ok=$ok",
        )
        ok
    }
}

@Serializable
sealed interface PipelineHandoffState {
    @Serializable
    data object Idle : PipelineHandoffState

    @Serializable
    data class PreparingTarget(
        val generation: Long,
        val from: PipelinePlaybackSource,
        val to: PipelinePlaybackSource,
        val reason: PipelineHandoffReason,
        val snapshotPositionMs: Long,
    ) : PipelineHandoffState

    @Serializable
    data class Switching(
        val generation: Long,
        val to: PipelinePlaybackSource,
        val targetStartMs: Long,
        val crossfadeMs: Long,
    ) : PipelineHandoffState

    @Serializable
    data class Committed(
        val generation: Long,
        val active: PipelinePlaybackSource,
        val committedAtPositionMs: Long,
    ) : PipelineHandoffState

    @Serializable
    data class RolledBack(
        val generation: Long,
        val active: PipelinePlaybackSource,
        val errorMessage: String,
    ) : PipelineHandoffState
}

interface HandoffTargetPreparer {
    suspend fun prepare(target: PipelinePlaybackSource, startPositionMs: Long): Result<Unit>
    suspend fun commitSwap(
        target: PipelinePlaybackSource,
        startPositionMs: Long,
        crossfadeMs: Long,
    ): Result<Unit>
}

/**
 * Stage 4 mid-track source handoff coordinator (e.g., busy/failing remote YouTube -> local/lossless).
 * Guards against race conditions with a monotonic generation token and duration-skew restarts.
 */
class TrackHandoffCoordinator(
    private val preparer: HandoffTargetPreparer,
    private val maxDurationDeltaMs: Long = 3_000L,
    private val defaultCrossfadeMs: Long = 150L,
) {
    private val generationCounter = AtomicLong(0L)

    fun computeTargetPositionMs(
        from: PipelinePlaybackSource,
        to: PipelinePlaybackSource,
        snapshotPositionMs: Long,
    ): Long {
        if (from.durationMs > 0L && to.durationMs > 0L) {
            val deltaMs = abs(from.durationMs - to.durationMs)
            if (deltaMs > maxDurationDeltaMs) return 0L
        }
        val safeMax = if (to.durationMs > 0L) (to.durationMs - 250L).coerceAtLeast(0L) else snapshotPositionMs
        return snapshotPositionMs.coerceIn(0L, safeMax)
    }

    suspend fun switchSource(
        from: PipelinePlaybackSource,
        to: PipelinePlaybackSource,
        snapshotPositionMs: Long,
        reason: PipelineHandoffReason,
        onStateChanged: (PipelineHandoffState) -> Unit = {},
    ): PipelineHandoffState {
        val gen = generationCounter.incrementAndGet()
        val targetPos = computeTargetPositionMs(from, to, snapshotPositionMs)
        onStateChanged(
            PipelineHandoffState.PreparingTarget(
                generation = gen,
                from = from,
                to = to,
                reason = reason,
                snapshotPositionMs = snapshotPositionMs,
            ),
        )

        val prepResult = preparer.prepare(to, targetPos)
        if (prepResult.isFailure || generationCounter.get() != gen) {
            val rolledBack = PipelineHandoffState.RolledBack(
                generation = gen,
                active = from,
                errorMessage = prepResult.exceptionOrNull()?.message ?: "Target prepare superseded or failed",
            )
            onStateChanged(rolledBack)
            return rolledBack
        }

        onStateChanged(
            PipelineHandoffState.Switching(
                generation = gen,
                to = to,
                targetStartMs = targetPos,
                crossfadeMs = defaultCrossfadeMs,
            ),
        )

        val commitResult = preparer.commitSwap(to, targetPos, defaultCrossfadeMs)
        val terminal = if (commitResult.isFailure || generationCounter.get() != gen) {
            PipelineHandoffState.RolledBack(
                generation = gen,
                active = from,
                errorMessage = commitResult.exceptionOrNull()?.message ?: "Source swap failed",
            )
        } else {
            PipelineHandoffState.Committed(
                generation = gen,
                active = to,
                committedAtPositionMs = targetPos,
            )
        }
        onStateChanged(terminal)
        CadenceDiagnosticsLog.info(
            component = "Handoff",
            message = "gen=$gen reason=${reason.name} result=${terminal::class.simpleName} targetPosMs=$targetPos",
        )
        return terminal
    }
}
