package com.example.scrobble

import android.content.Context
import com.example.BuildConfig
import com.example.data.remote.BackendClientFactory
import com.example.diagnostics.CadenceLogger
import com.example.security.KeystoreSecretVault
import com.example.ui.model.UiTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.TreeMap

@Serializable
data class PendingScrobble(
    val trackId: String,
    val title: String,
    val artist: String,
    val album: String,
    val timestampEpochSec: Long,
    val durationSec: Int,
)

@Serializable
private data class PendingScrobbleEnvelope(
    val items: List<PendingScrobble> = emptyList(),
)

data class LastFmConfigStatus(
    val enabled: Boolean = false,
    val username: String = "",
    val hasSessionKey: Boolean = false,
    val hasApiCredentials: Boolean = false,
    val pendingCount: Int = 0,
)

object ScrobblePolicy {
    const val MIN_TRACK_DURATION_MS = 30_000L
    const val MAX_SCROBBLE_THRESHOLD_MS = 240_000L

    fun isEligible(playedMs: Long, durationMs: Long): Boolean {
        if (durationMs < MIN_TRACK_DURATION_MS) return false
        val thresholdMs = minOf(durationMs / 2L, MAX_SCROBBLE_THRESHOLD_MS)
        return playedMs >= thresholdMs
    }

    /**
     * Computes Last.fm AudioScrobbler 2.0 `api_sig` (MD5 of sorted UTF-8 key-value pairs + apiSecret).
     */
    fun computeApiSignature(params: Map<String, String>, apiSecret: String): String {
        val sorted = TreeMap(params)
        val raw = buildString {
            sorted.forEach { (k, v) ->
                append(k)
                append(v)
            }
            append(apiSecret)
        }
        val md5 = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return md5.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Optional Last.fm AudioScrobbler client and offline pending queue.
 * Strictly OFF by default. Never logs passwords, session keys, or API signatures.
 */
class LastFmScrobbler(
    context: Context,
    private val httpClient: OkHttpClient = BackendClientFactory.sharedOkHttpClient,
    private val vault: KeystoreSecretVault = KeystoreSecretVault(context),
) {
    private val appContext = context.applicationContext
    private val queueFile = File(appContext.filesDir, PENDING_SCROBBLES_FILENAME)
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    fun getStatus(enabled: Boolean): LastFmConfigStatus {
        val (apiKey, apiSecret) = resolveApiCredentials()
        return LastFmConfigStatus(
            enabled = enabled,
            username = vault.getSecret(KeystoreSecretVault.KEY_LASTFM_USERNAME).orEmpty(),
            hasSessionKey = !vault.getSecret(KeystoreSecretVault.KEY_LASTFM_SESSION).isNullOrBlank(),
            hasApiCredentials = apiKey.isNotBlank() && apiSecret.isNotBlank(),
            pendingCount = readPendingQueue().size,
        )
    }

    fun saveCredentials(
        username: String,
        sessionKeyOrPasswordToken: String,
        customApiKey: String? = null,
        customApiSecret: String? = null,
    ) {
        val trimmedUser = username.trim()
        val trimmedSession = sessionKeyOrPasswordToken.trim()
        if (trimmedUser.isNotBlank()) {
            vault.putSecret(KeystoreSecretVault.KEY_LASTFM_USERNAME, trimmedUser)
        }
        if (trimmedSession.isNotBlank()) {
            vault.putSecret(KeystoreSecretVault.KEY_LASTFM_SESSION, trimmedSession)
        }
        if (!customApiKey.isNullOrBlank()) {
            vault.putSecret(KeystoreSecretVault.KEY_LASTFM_API_KEY, customApiKey.trim())
        }
        if (!customApiSecret.isNullOrBlank()) {
            vault.putSecret(KeystoreSecretVault.KEY_LASTFM_API_SECRET, customApiSecret.trim())
        }
        CadenceLogger.i(TAG, "Updated encrypted Last.fm session configuration for user=$trimmedUser")
    }

    fun clearCredentials() {
        vault.removeSecret(KeystoreSecretVault.KEY_LASTFM_USERNAME)
        vault.removeSecret(KeystoreSecretVault.KEY_LASTFM_SESSION)
        vault.removeSecret(KeystoreSecretVault.KEY_LASTFM_API_KEY)
        vault.removeSecret(KeystoreSecretVault.KEY_LASTFM_API_SECRET)
        CadenceLogger.i(TAG, "Cleared Last.fm encrypted credentials")
    }

    fun enqueueScrobble(track: UiTrack, timestampEpochSec: Long = System.currentTimeMillis() / 1000L): Int {
        if (track.isPodcastEpisode) return readPendingQueue().size
        val entry = PendingScrobble(
            trackId = track.id,
            title = track.title,
            artist = track.artistName,
            album = track.albumTitle,
            timestampEpochSec = timestampEpochSec,
            durationSec = track.durationSeconds,
        )
        return synchronized(lock) {
            val current = readPendingQueueLocked().toMutableList()
            val duplicate = current.any {
                it.trackId == entry.trackId && kotlin.math.abs(it.timestampEpochSec - entry.timestampEpochSec) < 30
            }
            if (!duplicate) {
                current.add(entry)
                if (current.size > MAX_QUEUE_SIZE) {
                    current.removeAt(0)
                }
                writePendingQueueLocked(current)
            }
            current.size
        }
    }

    suspend fun updateNowPlaying(track: UiTrack): Result<Unit> = withContext(Dispatchers.IO) {
        if (track.isPodcastEpisode) return@withContext Result.success(Unit)
        val (apiKey, apiSecret) = resolveApiCredentials()
        val sessionKey = vault.getSecret(KeystoreSecretVault.KEY_LASTFM_SESSION)
        if (apiKey.isBlank() || apiSecret.isBlank() || sessionKey.isNullOrBlank()) {
            return@withContext Result.failure(IllegalStateException("Last.fm credentials incomplete"))
        }
        val params = mutableMapOf(
            "method" to "track.updateNowPlaying",
            "artist" to track.artistName,
            "track" to track.title,
            "album" to track.albumTitle,
            "api_key" to apiKey,
            "sk" to sessionKey,
        )
        if (track.durationSeconds > 0) {
            params["duration"] = track.durationSeconds.toString()
        }
        postSignedMethod(params, apiSecret)
    }

    suspend fun flushPendingScrobbles(): Result<Int> = withContext(Dispatchers.IO) {
        val (apiKey, apiSecret) = resolveApiCredentials()
        val sessionKey = vault.getSecret(KeystoreSecretVault.KEY_LASTFM_SESSION)
        if (apiKey.isBlank() || apiSecret.isBlank() || sessionKey.isNullOrBlank()) {
            return@withContext Result.failure(IllegalStateException("Last.fm credentials not configured"))
        }
        val snapshot = readPendingQueue()
        if (snapshot.isEmpty()) return@withContext Result.success(0)

        var sentCount = 0
        val remaining = mutableListOf<PendingScrobble>()
        var hitNetworkError = false
        for (item in snapshot) {
            if (hitNetworkError) {
                remaining.add(item)
                continue
            }
            val params = mutableMapOf(
                "method" to "track.scrobble",
                "artist" to item.artist,
                "track" to item.title,
                "album" to item.album,
                "timestamp" to item.timestampEpochSec.toString(),
                "api_key" to apiKey,
                "sk" to sessionKey,
            )
            if (item.durationSec > 0) {
                params["duration"] = item.durationSec.toString()
            }
            val res = postSignedMethod(params, apiSecret)
            if (res.isSuccess) {
                sentCount += 1
            } else {
                hitNetworkError = true
                remaining.add(item)
            }
        }
        synchronized(lock) {
            writePendingQueueLocked(remaining)
        }
        Result.success(sentCount)
    }

    fun readPendingQueue(): List<PendingScrobble> = synchronized(lock) {
        readPendingQueueLocked()
    }

    private fun readPendingQueueLocked(): List<PendingScrobble> {
        if (!queueFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<PendingScrobbleEnvelope>(queueFile.readText(Charsets.UTF_8)).items
        }.getOrDefault(emptyList())
    }

    private fun writePendingQueueLocked(items: List<PendingScrobble>) {
        queueFile.parentFile?.mkdirs()
        queueFile.writeText(json.encodeToString(PendingScrobbleEnvelope(items)), Charsets.UTF_8)
    }

    private fun postSignedMethod(params: Map<String, String>, apiSecret: String): Result<Unit> {
        return runCatching {
            val sig = ScrobblePolicy.computeApiSignature(params, apiSecret)
            val bodyBuilder = FormBody.Builder()
            params.forEach { (k, v) -> bodyBuilder.add(k, v) }
            bodyBuilder.add("api_sig", sig)
            bodyBuilder.add("format", "json")

            val request = Request.Builder()
                .url(LASTFM_API_ENDPOINT)
                .post(bodyBuilder.build())
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    error("Last.fm HTTP ${response.code}")
                }
            }
        }
    }

    private fun resolveApiCredentials(): Pair<String, String> {
        val userKey = vault.getSecret(KeystoreSecretVault.KEY_LASTFM_API_KEY).orEmpty()
        val userSecret = vault.getSecret(KeystoreSecretVault.KEY_LASTFM_API_SECRET).orEmpty()
        val buildKey = BuildConfig.LASTFM_API_KEY.takeUnless {
            it.isBlank() || it == "LASTFM_API_KEY_DEFAULT_VALUE"
        }.orEmpty()
        val buildSecret = BuildConfig.LASTFM_API_SECRET.takeUnless {
            it.isBlank() || it == "LASTFM_API_SECRET_DEFAULT_VALUE"
        }.orEmpty()
        return (userKey.ifBlank { buildKey }) to (userSecret.ifBlank { buildSecret })
    }

    companion object {
        private const val TAG = "LastFmScrobbler"
        private const val PENDING_SCROBBLES_FILENAME = "pending_scrobbles.json"
        private const val LASTFM_API_ENDPOINT = "https://ws.audioscrobbler.com/2.0/"
        private const val MAX_QUEUE_SIZE = 500
    }
}
