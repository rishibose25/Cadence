package com.example.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.example.diagnostics.CadenceDiagnosticsLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Monitors connectivity during remote stream playback.
 * Applies a short grace window (default 12s) when network drops mid-stream, pauses cleanly
 * while releasing wake/wifi locks, and automatically resumes when connectivity returns.
 */
class PlaybackNetworkMonitor(
    context: Context,
    private val scope: CoroutineScope,
    private val gracePeriodMs: Long = DEFAULT_GRACE_PERIOD_MS,
    private val isRemoteStreamingActive: () -> Boolean,
    private val onGracePeriodExpiredPause: () -> Unit,
    private val onNetworkRestoredResume: () -> Unit,
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private var graceJob: Job? = null
    private var pausedDueToNetworkDrop = false
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            scope.launch {
                graceJob?.cancel()
                graceJob = null
                if (pausedDueToNetworkDrop) {
                    pausedDueToNetworkDrop = false
                    CadenceDiagnosticsLog.info("Network", "Connectivity restored; resuming paused stream")
                    onNetworkRestoredResume()
                }
            }
        }

        override fun onLost(network: Network) {
            scope.launch {
                if (!hasValidatedInternet() && isRemoteStreamingActive()) {
                    scheduleGracePause()
                }
            }
        }
    }

    fun start() {
        if (registered) return
        val cm = connectivityManager ?: return
        runCatching {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, callback)
            registered = true
        }.onFailure { err ->
            CadenceDiagnosticsLog.warn("Network", "Unable to register NetworkCallback: ${err.message}")
        }
    }

    fun stop() {
        graceJob?.cancel()
        graceJob = null
        pausedDueToNetworkDrop = false
        if (registered) {
            runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
            registered = false
        }
    }

    fun clearNetworkPauseFlag() {
        graceJob?.cancel()
        graceJob = null
        pausedDueToNetworkDrop = false
    }

    fun isPausedForNetworkDrop(): Boolean = pausedDueToNetworkDrop

    fun hasValidatedInternet(): Boolean {
        val cm = connectivityManager ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun scheduleGracePause() {
        if (graceJob?.isActive == true) return
        graceJob = scope.launch {
            CadenceDiagnosticsLog.warn("Network", "Stream connectivity lost; waiting ${gracePeriodMs}ms grace period")
            delay(gracePeriodMs)
            if (!hasValidatedInternet() && isRemoteStreamingActive()) {
                pausedDueToNetworkDrop = true
                CadenceDiagnosticsLog.warn("Network", "Grace period elapsed; pausing remote stream until network returns")
                onGracePeriodExpiredPause()
            }
        }
    }

    companion object {
        const val DEFAULT_GRACE_PERIOD_MS = 12_000L
    }
}
