package com.example.playback

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager

/**
 * Manages explicit CPU PartialWakeLock and WifiLock during active playback.
 * Strictly releases locks on every pause, stop, completion, error, and service destroy.
 */
class PlaybackLockManager(context: Context) {
    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val wakeLock: PowerManager.WakeLock? by lazy {
        powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Cadence::PlaybackWakeLock")
            ?.apply { setReferenceCounted(false) }
    }

    @Suppress("DEPRECATION")
    private val wifiLock: WifiManager.WifiLock? by lazy {
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiManager?.createWifiLock(mode, "Cadence::PlaybackWifiLock")
            ?.apply { setReferenceCounted(false) }
    }

    @Synchronized
    fun acquireForActivePlayback(needsNetworkWifiLock: Boolean) {
        runCatching {
            val wl = wakeLock
            if (wl != null && !wl.isHeld) {
                // Safety timeout of 4 hours so a dead process can never wedge CPU wake locks.
                wl.acquire(4 * 60 * 60 * 1000L)
            }
        }
        if (needsNetworkWifiLock) {
            runCatching {
                val wfl = wifiLock
                if (wfl != null && !wfl.isHeld) {
                    wfl.acquire()
                }
            }
        } else {
            releaseWifiLockOnly()
        }
    }

    @Synchronized
    fun releaseAll() {
        runCatching {
            val wl = wakeLock
            if (wl != null && wl.isHeld) {
                wl.release()
            }
        }
        releaseWifiLockOnly()
    }

    fun isWakeLockHeld(): Boolean = runCatching { wakeLock?.isHeld == true }.getOrDefault(false)

    fun isWifiLockHeld(): Boolean = runCatching { wifiLock?.isHeld == true }.getOrDefault(false)

    private fun releaseWifiLockOnly() {
        runCatching {
            val wfl = wifiLock
            if (wfl != null && wfl.isHeld) {
                wfl.release()
            }
        }
    }
}
