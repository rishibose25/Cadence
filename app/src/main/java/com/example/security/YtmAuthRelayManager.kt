package com.example.security

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

sealed interface BrowserAuthLaunchResult {
    data class Launched(val usingBackendRelay: Boolean, val targetPackage: String?) : BrowserAuthLaunchResult
    data class Failed(val reason: String) : BrowserAuthLaunchResult
}

/**
 * Coordinates external default-browser Google sign-in and CSRF-protected
 * `cadence://auth/callback` deep-link return into the app.
 */
class YtmAuthRelayManager(
    private val vault: KeystoreTokenVault,
) {
    fun beginPendingAuth(usingBackendRelay: Boolean): String {
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        val state = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        vault.putSecret(KEY_PENDING_AUTH_STATE, state)
        vault.putSecret(KEY_PENDING_AUTH_TS, System.currentTimeMillis().toString())
        vault.putSecret(KEY_PENDING_AUTH_MODE, if (usingBackendRelay) MODE_RELAY else MODE_STANDALONE)
        return state
    }

    fun hasPendingAuth(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
        val state = vault.getSecret(KEY_PENDING_AUTH_STATE)?.takeIf { it.isNotBlank() } ?: return false
        val startedAt = vault.getSecret(KEY_PENDING_AUTH_TS)?.toLongOrNull() ?: return false
        if (state.isEmpty() || nowEpochMs - startedAt > PENDING_AUTH_TTL_MS) {
            clearPendingAuth()
            return false
        }
        return true
    }

    fun pendingModeIsRelay(): Boolean =
        vault.getSecret(KEY_PENDING_AUTH_MODE) == MODE_RELAY

    fun consumeAndValidateState(
        returnedState: String?,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val expected = vault.getSecret(KEY_PENDING_AUTH_STATE)?.takeIf { it.isNotBlank() }
        val startedAt = vault.getSecret(KEY_PENDING_AUTH_TS)?.toLongOrNull() ?: 0L
        clearPendingAuth()
        if (expected == null || returnedState.isNullOrBlank()) return false
        if (nowEpochMs - startedAt > PENDING_AUTH_TTL_MS) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            returnedState.trim().toByteArray(Charsets.UTF_8),
        )
    }

    fun clearPendingAuth() {
        vault.removeSecret(KEY_PENDING_AUTH_STATE)
        vault.removeSecret(KEY_PENDING_AUTH_TS)
        vault.removeSecret(KEY_PENDING_AUTH_MODE)
    }

    fun buildBrowserAuthUri(
        backendBaseUrl: String,
        defaultBackendBaseUrl: String,
        stateNonce: String,
    ): Pair<Uri, Boolean> {
        val normalizedBackend = backendBaseUrl.trim().trimEnd('/')
        val normalizedDefault = defaultBackendBaseUrl.trim().trimEnd('/')
        val hasCustomRelayBackend = normalizedBackend.isNotEmpty() &&
            normalizedBackend != normalizedDefault &&
            (normalizedBackend.startsWith("https://") || normalizedBackend.startsWith("http://"))

        return if (hasCustomRelayBackend) {
            val relayUri = Uri.parse(normalizedBackend)
                .buildUpon()
                .appendEncodedPath("v1/auth/google/start")
                .appendQueryParameter("redirect_uri", CALLBACK_URI)
                .appendQueryParameter("state", stateNonce)
                .build()
            relayUri to true
        } else {
            Uri.parse(GOOGLE_YTM_SIGN_IN_URL) to false
        }
    }

    fun launchInDefaultBrowser(
        context: Context,
        backendBaseUrl: String,
        defaultBackendBaseUrl: String,
    ): BrowserAuthLaunchResult {
        val probeBackend = backendBaseUrl.trim().trimEnd('/')
        val defaultBackend = defaultBackendBaseUrl.trim().trimEnd('/')
        val willUseRelay = probeBackend.isNotEmpty() &&
            probeBackend != defaultBackend &&
            (probeBackend.startsWith("https://") || probeBackend.startsWith("http://"))

        val stateNonce = beginPendingAuth(usingBackendRelay = willUseRelay)
        val (authUri, usingRelay) = buildBrowserAuthUri(
            backendBaseUrl = backendBaseUrl,
            defaultBackendBaseUrl = defaultBackendBaseUrl,
            stateNonce = stateNonce,
        )

        val defaultBrowserPackage = resolveDefaultBrowserPackage(context)
        val intent = Intent(Intent.ACTION_VIEW, authUri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!defaultBrowserPackage.isNullOrBlank()) {
                setPackage(defaultBrowserPackage)
            }
        }

        return runCatching {
            context.startActivity(intent)
            BrowserAuthLaunchResult.Launched(
                usingBackendRelay = usingRelay,
                targetPackage = defaultBrowserPackage,
            )
        }.getOrElse { firstError ->
            // Fallback without explicit package if the resolved default browser rejects the URI.
            if (!defaultBrowserPackage.isNullOrBlank()) {
                runCatching {
                    val genericIntent = Intent(Intent.ACTION_VIEW, authUri).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(genericIntent)
                    BrowserAuthLaunchResult.Launched(
                        usingBackendRelay = usingRelay,
                        targetPackage = null,
                    )
                }.getOrElse {
                    clearPendingAuth()
                    BrowserAuthLaunchResult.Failed(it.message ?: firstError.message ?: "No browser available.")
                }
            } else {
                clearPendingAuth()
                BrowserAuthLaunchResult.Failed(firstError.message ?: "No default browser found on this device.")
            }
        }
    }

    private fun resolveDefaultBrowserPackage(context: Context): String? {
        val pm = context.packageManager
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(probe, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
        }
        val pkg = resolved?.activityInfo?.packageName
        if (!pkg.isNullOrBlank() && pkg != context.packageName && pkg != "android") {
            return pkg
        }
        val candidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(probe, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(probe, PackageManager.MATCH_ALL)
        }
        return candidates
            .mapNotNull { it.activityInfo?.packageName }
            .firstOrNull { it != context.packageName && it != "android" }
    }

    companion object {
        const val CALLBACK_URI = "cadence://auth/callback"
        const val GOOGLE_YTM_SIGN_IN_URL =
            "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fmusic.youtube.com%2F&service=youtube"
        private const val KEY_PENDING_AUTH_STATE = "ytm_pending_auth_state"
        private const val KEY_PENDING_AUTH_TS = "ytm_pending_auth_ts_ms"
        private const val KEY_PENDING_AUTH_MODE = "ytm_pending_auth_mode"
        private const val MODE_RELAY = "relay"
        private const val MODE_STANDALONE = "standalone"
        private const val PENDING_AUTH_TTL_MS = 10 * 60 * 1_000L
        private val secureRandom = SecureRandom()
    }
}
