package com.example.scrobble

import android.content.Context
import com.example.BuildConfig
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.security.KeystoreTokenVault
import com.example.ui.model.UiTrack
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class PendingScrobbleEntry(
    @SerialName("track_id")
    val trackId: String,
    val artist: String,
    val title: String,
    val album: String,
    @SerialName("duration_seconds")
    val durationSeconds: Int,
    @SerialName("started_at_epoch_sec")
    val startedAtEpochSec: Long,
)

data class ScrobbleAccountStatus(
    val enabled: Boolean = false,
    val credentialsConfigured: Boolean = false,
    val username: String? = null,
    val pendingQueueCount: Int = 0,
    val lastStatusMessage: String? = null,
)

object ScrobblePolicy {
    private const val MIN_TRACK_SECONDS = 30
    private const val MAX_THRESHOLD_MS = 240_000L

    fun shouldScrobble(durationSeconds: Int, listenedMs: Long): Boolean {
        if (durationSeconds < MIN_TRACK_SECONDS) return false
        val halfDurationMs = durationSeconds.toLong() * 500L
        val thresholdMs = halfDurationMs.coerceAtMost(MAX_THRESHOLD_MS)
        return listenedMs >= thresholdMs
    }
}

/**
 * Optional Last.fm scrobbler (strictly OFF by default).
 * Session keys live inside KeystoreTokenVault; offline scrobbles queue to
 * `filesDir/pending_scrobbles.json` and never log credentials.
 */
class ScrobbleManager(
    context: Context,
    private val vault: KeystoreTokenVault = KeystoreTokenVault(context),
    private val apiFactory: () -> LastFmApiService = { LastFmSigner.createApiService() },
) {
    private val appContext = context.applicationContext
    private val pendingFile = File(appContext.filesDir, PENDING_SCROBBLES_FILE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun hasValidBuildKeys(): Boolean {
        val key = BuildConfig.LASTFM_API_KEY
        val secret = BuildConfig.LASTFM_API_SECRET
        return key.isNotBlank() &&
            secret.isNotBlank() &&
            key != "LASTFM_API_KEY_DEFAULT_VALUE" &&
            secret != "LASTFM_API_SECRET_DEFAULT_VALUE"
    }

    fun currentStatus(enabled: Boolean): ScrobbleAccountStatus {
        val username = vault.getSecret(KeystoreTokenVault.KEY_LASTFM_USERNAME)
        val hasSession = vault.hasSecret(KeystoreTokenVault.KEY_LASTFM_SESSION_KEY)
        return ScrobbleAccountStatus(
            enabled = enabled,
            credentialsConfigured = hasSession && !username.isNullOrBlank(),
            username = username,
            pendingQueueCount = loadPendingScrobbles().size,
        )
    }

    suspend fun signInWithPassword(
        username: String,
        password: String,
    ): Result<String> = runCatching {
        val cleanUser = username.trim()
        require(cleanUser.isNotEmpty() && password.isNotEmpty()) {
            "Enter both Last.fm username and password."
        }
        require(hasValidBuildKeys()) {
            "Last.fm API keys are missing; configure LASTFM_API_KEY and LASTFM_API_SECRET in AI Studio Secrets."
        }
        val params = LastFmSigner.signParams(
            params = mapOf(
                "method" to "auth.getMobileSession",
                "username" to cleanUser,
                "password" to password,
                "api_key" to BuildConfig.LASTFM_API_KEY,
            ),
            apiSecret = BuildConfig.LASTFM_API_SECRET,
        )
        val response = apiFactory().getMobileSession(params)
        val session = response.session
            ?: error(response.message ?: "Last.fm authentication rejected credentials.")

        vault.putSecret(KeystoreTokenVault.KEY_LASTFM_SESSION_KEY, session.key)
        vault.putSecret(KeystoreTokenVault.KEY_LASTFM_USERNAME, session.name)
        CadenceDiagnosticsLog.info("Scrobble", "Last.fm session authorized for ${session.name}")
        session.name
    }

    fun signOut() {
        vault.removeSecret(KeystoreTokenVault.KEY_LASTFM_SESSION_KEY)
        vault.removeSecret(KeystoreTokenVault.KEY_LASTFM_USERNAME)
        CadenceDiagnosticsLog.info("Scrobble", "Last.fm session cleared by user")
    }

    suspend fun notifyNowPlaying(track: UiTrack, enabled: Boolean) {
        if (!enabled || track.isPodcastEpisode || !hasValidBuildKeys()) return
        val sessionKey = vault.getSecret(KeystoreTokenVault.KEY_LASTFM_SESSION_KEY) ?: return
        runCatching {
            val baseParams = buildMap {
                put("method", "track.updateNowPlaying")
                put("artist", track.artistName)
                put("track", track.title)
                if (track.albumTitle.isNotBlank()) put("album", track.albumTitle)
                if (track.durationSeconds > 0) put("duration", track.durationSeconds.toString())
                put("api_key", BuildConfig.LASTFM_API_KEY)
                put("sk", sessionKey)
            }
            apiFactory().updateNowPlaying(
                LastFmSigner.signParams(baseParams, BuildConfig.LASTFM_API_SECRET),
            )
        }.onFailure { err ->
            CadenceDiagnosticsLog.warn("Scrobble", "Now playing update failed: ${err.message}")
        }
    }

    suspend fun recordCompletedOrThresholdListen(
        track: UiTrack,
        listenedMs: Long,
        startedAtEpochSec: Long,
        enabled: Boolean,
    ): Boolean {
        if (!enabled || track.isPodcastEpisode) return false
        if (!ScrobblePolicy.shouldScrobble(track.durationSeconds, listenedMs)) return false

        val entry = PendingScrobbleEntry(
            trackId = track.id,
            artist = track.artistName,
            title = track.title,
            album = track.albumTitle,
            durationSeconds = track.durationSeconds,
            startedAtEpochSec = startedAtEpochSec,
        )
        val submitted = submitSingle(entry)
        if (!submitted) {
            enqueuePending(entry)
            return false
        }
        flushPendingQueue(enabled = true)
        return true
    }

    suspend fun flushPendingQueue(enabled: Boolean): Int {
        if (!enabled || !hasValidBuildKeys()) return 0
        if (!vault.hasSecret(KeystoreTokenVault.KEY_LASTFM_SESSION_KEY)) return 0
        val current = loadPendingScrobbles()
        if (current.isEmpty()) return 0

        val remaining = mutableListOf<PendingScrobbleEntry>()
        var sentCount = 0
        for (item in current) {
            if (submitSingle(item)) {
                sentCount += 1
            } else {
                remaining.add(item)
            }
        }
        savePendingScrobbles(remaining)
        return sentCount
    }

    @Synchronized
    fun loadPendingScrobbles(): List<PendingScrobbleEntry> {
        if (!pendingFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<PendingScrobbleEntry>>(pendingFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun clearPendingScrobbles() {
        runCatching { pendingFile.delete() }
    }

    @Synchronized
    private fun enqueuePending(entry: PendingScrobbleEntry) {
        val list = loadPendingScrobbles().toMutableList()
        val duplicate = list.any {
            it.trackId == entry.trackId && kotlin.math.abs(it.startedAtEpochSec - entry.startedAtEpochSec) <= 30L
        }
        if (!duplicate) {
            list.add(entry)
            savePendingScrobbles(list.takeLast(500))
        }
    }

    @Synchronized
    private fun savePendingScrobbles(entries: List<PendingScrobbleEntry>) {
        if (entries.isEmpty()) {
            runCatching { pendingFile.delete() }
        } else {
            pendingFile.parentFile?.mkdirs()
            pendingFile.writeText(json.encodeToString(entries), Charsets.UTF_8)
        }
    }

    private suspend fun submitSingle(entry: PendingScrobbleEntry): Boolean {
        if (!hasValidBuildKeys()) return false
        val sessionKey = vault.getSecret(KeystoreTokenVault.KEY_LASTFM_SESSION_KEY) ?: return false
        return runCatching {
            val baseParams = buildMap {
                put("method", "track.scrobble")
                put("artist", entry.artist)
                put("track", entry.title)
                if (entry.album.isNotBlank()) put("album", entry.album)
                if (entry.durationSeconds > 0) put("duration", entry.durationSeconds.toString())
                put("timestamp", entry.startedAtEpochSec.toString())
                put("api_key", BuildConfig.LASTFM_API_KEY)
                put("sk", sessionKey)
            }
            val resp = apiFactory().scrobbleTrack(
                LastFmSigner.signParams(baseParams, BuildConfig.LASTFM_API_SECRET),
            )
            resp.error == null
        }.getOrDefault(false)
    }

    companion object {
        const val PENDING_SCROBBLES_FILE = "pending_scrobbles.json"
    }
}
