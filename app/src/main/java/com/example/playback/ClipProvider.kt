package com.example.playback

import android.content.Context
import android.net.ConnectivityManager
import android.os.PowerManager
import android.provider.Settings
import com.example.data.repository.CatalogRepository
import com.example.ui.model.AnimatedClipMode
import com.example.ui.model.ClipResolutionInfo
import com.example.ui.model.UiTrack
import kotlin.math.abs

/**
 * Resolves optional, video-only muted decorative clips for the full player.
 * Kept isolated from audio stream resolution and catalog search results.
 */
interface ClipProvider {
    suspend fun resolveClip(track: UiTrack, maxHeight: Int): ClipResolutionInfo?
}

class RemoteClipProvider(
    private val catalogRepository: CatalogRepository,
    private val baseUrlProvider: () -> String,
) : ClipProvider {
    override suspend fun resolveClip(track: UiTrack, maxHeight: Int): ClipResolutionInfo? {
        if (track.isPodcastEpisode) return null
        if (track.id.startsWith("local:") || track.id.startsWith("sample:")) {
            return null
        }
        return catalogRepository.resolveClip(
            baseUrl = baseUrlProvider(),
            trackId = track.id,
            maxHeight = maxHeight,
        )
    }
}

data class DeviceClipEnvironment(
    val isScreenOn: Boolean = true,
    val isMeteredNetwork: Boolean = false,
    val isBatterySaverActive: Boolean = false,
    val isDataSaverEnabled: Boolean = false,
    val isReduceMotionEnabled: Boolean = false,
)

data class ClipPolicyInput(
    val clipMode: AnimatedClipMode,
    val isFullPlayerVisible: Boolean,
    val isAppInForeground: Boolean,
    val isScreenOn: Boolean,
    val isOfflineMode: Boolean,
    val isPodcastEpisode: Boolean,
    val isMeteredNetwork: Boolean,
    val isBatterySaverActive: Boolean,
    val isDataSaverEnabled: Boolean,
    val isReduceMotionEnabled: Boolean,
)

data class ClipPolicyDecision(
    val allowed: Boolean,
    val maxHeight: Int = 480,
    val reason: String = "allowed",
)

object ClipLifecyclePolicy {

    const val SYNC_DRIFT_THRESHOLD_MS = 300L

    fun evaluate(input: ClipPolicyInput): ClipPolicyDecision {
        return when {
            input.clipMode == AnimatedClipMode.OFF ->
                ClipPolicyDecision(allowed = false, reason = "mode_off")
            !input.isFullPlayerVisible ->
                ClipPolicyDecision(allowed = false, reason = "player_collapsed")
            !input.isAppInForeground ->
                ClipPolicyDecision(allowed = false, reason = "app_backgrounded")
            !input.isScreenOn ->
                ClipPolicyDecision(allowed = false, reason = "screen_off")
            input.isOfflineMode ->
                ClipPolicyDecision(allowed = false, reason = "offline_mode")
            input.isPodcastEpisode ->
                ClipPolicyDecision(allowed = false, reason = "podcast_episode")
            input.isBatterySaverActive ->
                ClipPolicyDecision(allowed = false, reason = "battery_saver")
            input.isReduceMotionEnabled ->
                ClipPolicyDecision(allowed = false, reason = "reduce_motion")
            input.isMeteredNetwork && input.isDataSaverEnabled ->
                ClipPolicyDecision(allowed = false, reason = "data_saver")
            input.isMeteredNetwork && input.clipMode == AnimatedClipMode.WIFI_ONLY ->
                ClipPolicyDecision(allowed = false, reason = "wifi_only_on_mobile")
            else -> ClipPolicyDecision(
                allowed = true,
                maxHeight = if (input.isMeteredNetwork) 360 else 480,
                reason = "allowed",
            )
        }
    }

    fun readEnvironment(context: Context): DeviceClipEnvironment {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val animatorScale = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1.0f,
            )
        }.getOrDefault(1.0f)

        val isScreenOn = powerManager?.isInteractive ?: true
        val isBatterySaver = powerManager?.isPowerSaveMode ?: false
        val isMetered = connectivityManager?.isActiveNetworkMetered ?: false
        val isDataSaver = connectivityManager?.restrictBackgroundStatus ==
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED

        return DeviceClipEnvironment(
            isScreenOn = isScreenOn,
            isMeteredNetwork = isMetered,
            isBatterySaverActive = isBatterySaver,
            isDataSaverEnabled = isDataSaver,
            isReduceMotionEnabled = animatorScale == 0f,
        )
    }

    /**
     * When optional audio-sync mode is enabled, maps the current audio timeline position
     * into the clip loop window and returns a target seek offset if drift exceeds 300ms.
     */
    fun computeSyncSeekTargetMs(
        audioPositionMs: Long,
        clipPositionMs: Long,
        loopStartMs: Long,
        loopEndMs: Long,
        thresholdMs: Long = SYNC_DRIFT_THRESHOLD_MS,
    ): Long? {
        val loopSpan = (loopEndMs - loopStartMs).coerceAtLeast(1_000L)
        val expectedClipPosMs = loopStartMs + (audioPositionMs.coerceAtLeast(0L) % loopSpan)
        val clampedCurrent = clipPositionMs.coerceAtLeast(0L)
        return if (abs(clampedCurrent - expectedClipPosMs) > thresholdMs) {
            expectedClipPosMs
        } else {
            null
        }
    }
}
