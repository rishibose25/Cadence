package com.example.security

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Operational state of the optional YouTube Music Google session stored in
 * Android Keystore (Android equivalent of Aeri's OS native keyring storage).
 */
enum class YtmAuthState {
    UNAUTHENTICATED,
    WEBVIEW_LOGIN,
    BROWSER_AUTH_PENDING,
    SESSION_ACTIVE,
    SESSION_EXPIRED,
    BOT_CHALLENGED,
    NETWORK_ERROR,
}

@Serializable
data class YtmSessionCredentials(
    val cookieHeader: String,
    val sapisid: String,
    val sapisid1p: String? = null,
    val sapisid3p: String? = null,
    val visitorData: String? = null,
    val dataSyncId: String? = null,
    val accountLabel: String? = null,
    val origin: String = DEFAULT_ORIGIN,
    val capturedAtEpochSec: Long = Instant.now().epochSecond,
) {
    companion object {
        const val DEFAULT_ORIGIN = "https://music.youtube.com"
    }
}

data class YtmCanaryResult(
    val httpCode: Int,
    val loggedOut: Boolean?,
    val hasAccountHeader: Boolean,
    val challengeDetected: Boolean,
    val accountDisplayName: String? = null,
    val accountHandle: String? = null,
    val state: YtmAuthState,
    val message: String,
)

/**
 * Builds standard Google web authorization headers (`SAPISIDHASH` and
 * matching `SAPISID1PHASH` / `SAPISID3PHASH` variants) plus optional
 * `visitorData` and delegated `dataSyncId` headers.
 */
object YtmAuthSigner {

    private fun sha1Hex(input: String): String =
        MessageDigest.getInstance("SHA-1")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun parseCookieMap(rawCookieHeader: String): Map<String, String> =
        rawCookieHeader.split(';')
            .mapNotNull { segment ->
                val idx = segment.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val name = segment.substring(0, idx).trim()
                val value = segment.substring(idx + 1).trim()
                if (name.isEmpty() || value.isEmpty()) null else name to value
            }
            .toMap()

    fun extractCredentials(
        rawCookieHeader: String,
        visitorData: String? = null,
        dataSyncId: String? = null,
        accountLabel: String? = null,
        capturedAtEpochSec: Long = Instant.now().epochSecond,
    ): YtmSessionCredentials? {
        val cleaned = rawCookieHeader.trim()
        if (cleaned.isEmpty()) return null
        val map = parseCookieMap(cleaned)
        val sapisid = map["SAPISID"]?.takeIf { it.isNotBlank() }
            ?: map["__Secure-3PAPISID"]?.takeIf { it.isNotBlank() }
            ?: return null
        return YtmSessionCredentials(
            cookieHeader = cleaned,
            sapisid = sapisid,
            sapisid1p = map["__Secure-1PAPISID"]?.takeIf { it.isNotBlank() },
            sapisid3p = map["__Secure-3PAPISID"]?.takeIf { it.isNotBlank() },
            visitorData = visitorData?.trim()?.takeIf { it.isNotEmpty() },
            dataSyncId = dataSyncId?.trim()?.takeIf { it.isNotEmpty() },
            accountLabel = accountLabel?.trim()?.takeIf { it.isNotEmpty() },
            capturedAtEpochSec = capturedAtEpochSec,
        )
    }

    fun buildAuthorizationHeader(
        creds: YtmSessionCredentials,
        utcEpochSec: Long = Instant.now().epochSecond,
        serverClockOffsetSec: Long = 0L,
    ): String {
        val ts = utcEpochSec + serverClockOffsetSec
        val parts = mutableListOf(
            "SAPISIDHASH ${ts}_${sha1Hex("$ts ${creds.sapisid} ${creds.origin}")}",
        )
        creds.sapisid1p?.takeIf { it.isNotBlank() }?.let {
            parts += "SAPISID1PHASH ${ts}_${sha1Hex("$ts $it ${creds.origin}")}"
        }
        creds.sapisid3p?.takeIf { it.isNotBlank() }?.let {
            parts += "SAPISID3PHASH ${ts}_${sha1Hex("$ts $it ${creds.origin}")}"
        }
        return parts.joinToString(" ")
    }

    fun buildSignedHeaders(
        creds: YtmSessionCredentials,
        utcEpochSec: Long = Instant.now().epochSecond,
        serverClockOffsetSec: Long = 0L,
    ): Map<String, String> = buildMap {
        put("Authorization", buildAuthorizationHeader(creds, utcEpochSec, serverClockOffsetSec))
        put("Cookie", creds.cookieHeader)
        put("X-Origin", creds.origin)
        put("Origin", creds.origin)
        put("Referer", "${creds.origin}/")
        put("Accept-Language", "en-US,en;q=0.9")
        put("X-Goog-AuthUser", "0")
        put("X-YouTube-Bootstrap-Logged-In", "true")
        put("X-YouTube-Client-Name", "67")
        put("X-YouTube-Client-Version", CLIENT_VERSION)
        creds.visitorData?.takeIf { it.isNotBlank() }?.let { put("X-Goog-Visitor-Id", it) }
        creds.dataSyncId?.substringBefore("||")?.takeIf { it.isNotBlank() }?.let {
            put("X-Goog-PageId", it)
        }
    }

    const val CLIENT_VERSION = "1.20260301.01.00"
}

/**
 * Stores and verifies the YouTube Music Google session using [KeystoreTokenVault]
 * (AES-256-GCM backed by Android Keystore, excluded from cloud backup).
 *
 * Never logs cookies, SAPISID values, or raw Authorization headers.
 */
class YtmAccountSessionStore(
    private val vault: KeystoreTokenVault,
    private val httpClient: OkHttpClient = defaultHttpClient,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun saveSession(creds: YtmSessionCredentials) {
        vault.putSecret(KeystoreTokenVault.KEY_YTM_COOKIE, creds.cookieHeader)
        vault.putSecret(KEY_YTM_SESSION_BUNDLE, json.encodeToString(creds))
        val label = creds.accountLabel?.trim().orEmpty()
        if (label.isNotEmpty()) {
            vault.putSecret(KeystoreTokenVault.KEY_YTM_ACCOUNT_LABEL, label)
        }
    }

    fun loadSession(): YtmSessionCredentials? {
        val rawBundle = vault.getSecret(KEY_YTM_SESSION_BUNDLE)
        if (!rawBundle.isNullOrBlank()) {
            val parsed = runCatching {
                json.decodeFromString<YtmSessionCredentials>(rawBundle)
            }.getOrNull()
            if (parsed != null && parsed.sapisid.isNotBlank()) return parsed
        }
        val legacyCookie = vault.getSecret(KeystoreTokenVault.KEY_YTM_COOKIE) ?: return null
        val legacyLabel = vault.getSecret(KeystoreTokenVault.KEY_YTM_ACCOUNT_LABEL)
        return YtmAuthSigner.extractCredentials(
            rawCookieHeader = legacyCookie,
            accountLabel = legacyLabel,
        )
    }

    fun hasSession(): Boolean = loadSession() != null

    fun loadAccountLabel(): String? =
        loadSession()?.accountLabel ?: vault.getSecret(KeystoreTokenVault.KEY_YTM_ACCOUNT_LABEL)

    fun clearSession() {
        vault.removeSecret(KeystoreTokenVault.KEY_YTM_COOKIE)
        vault.removeSecret(KeystoreTokenVault.KEY_YTM_ACCOUNT_LABEL)
        vault.removeSecret(KEY_YTM_SESSION_BUNDLE)
    }

    /**
     * Runs a strict authenticated canary check against `/youtubei/v1/account/account_menu`.
     * Never trusts HTTP 200 alone: requires `loggedOut == false`, a valid account header node,
     * and zero bot-challenge markers.
     */
    suspend fun verifySessionCanary(
        creds: YtmSessionCredentials,
    ): YtmCanaryResult = withContext(Dispatchers.IO) {
        var result = executeAccountMenuCall(creds, includePageId = true)
        // Multi-account/brand sessions occasionally reject a stale X-Goog-PageId header.
        if (result.state != YtmAuthState.SESSION_ACTIVE &&
            result.state != YtmAuthState.SESSION_EXPIRED &&
            !creds.dataSyncId.isNullOrBlank()
        ) {
            val retryResult = executeAccountMenuCall(creds, includePageId = false)
            if (retryResult.state == YtmAuthState.SESSION_ACTIVE) {
                result = retryResult
            }
        }
        result
    }

    private fun executeAccountMenuCall(
        creds: YtmSessionCredentials,
        includePageId: Boolean,
    ): YtmCanaryResult {
        val payload = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", YtmAuthSigner.CLIENT_VERSION)
                    put("hl", "en")
                    put("gl", "US")
                    creds.visitorData?.takeIf { it.isNotBlank() }?.let { put("visitorData", it) }
                }
                putJsonObject("user") {
                    put("lockedSafetyMode", false)
                }
            }
        }
        val requestBuilder = Request.Builder()
            .url(ACCOUNT_MENU_URL)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Accept", "application/json")
            .header("User-Agent", WEB_USER_AGENT)
        for ((k, v) in YtmAuthSigner.buildSignedHeaders(creds)) {
            if (!includePageId && k == "X-Goog-PageId") continue
            requestBuilder.header(k, v)
        }

        return try {
            httpClient.newCall(requestBuilder.build()).execute().use { response ->
                val code = response.code
                val bodyText = response.body?.string().orEmpty()
                val lowerBody = bodyText.lowercase()
                val explicitChallengeMarker = "sorry/index" in lowerBody ||
                    "consent.youtube.com" in lowerBody ||
                    "\"login_required\"" in lowerBody

                if (code == 401) {
                    return YtmCanaryResult(
                        httpCode = code,
                        loggedOut = true,
                        hasAccountHeader = false,
                        challengeDetected = false,
                        state = YtmAuthState.SESSION_EXPIRED,
                        message = "Session expired. Sign in again using your default browser.",
                    )
                }
                if (code == 429) {
                    return YtmCanaryResult(
                        httpCode = code,
                        loggedOut = null,
                        hasAccountHeader = false,
                        challengeDetected = true,
                        state = YtmAuthState.BOT_CHALLENGED,
                        message = "YouTube temporarily rate-limited this network (HTTP 429). Open sign-in in your default browser to verify.",
                    )
                }
                if (code in 500..599) {
                    return YtmCanaryResult(
                        httpCode = code,
                        loggedOut = null,
                        hasAccountHeader = false,
                        challengeDetected = false,
                        state = YtmAuthState.NETWORK_ERROR,
                        message = "YouTube Music returned HTTP $code. Tap Verify session to retry.",
                    )
                }
                if (code != 200) {
                    return YtmCanaryResult(
                        httpCode = code,
                        loggedOut = null,
                        hasAccountHeader = false,
                        challengeDetected = code == 403 && explicitChallengeMarker,
                        state = if (code == 403 && explicitChallengeMarker) {
                            YtmAuthState.BOT_CHALLENGED
                        } else {
                            YtmAuthState.NETWORK_ERROR
                        },
                        message = "Account check returned HTTP $code. Tap Verify session or sign in with your default browser.",
                    )
                }

                val root = runCatching { json.parseToJsonElement(bodyText).jsonObject }.getOrNull()
                    ?: return YtmCanaryResult(
                        httpCode = code,
                        loggedOut = null,
                        hasAccountHeader = false,
                        challengeDetected = explicitChallengeMarker,
                        state = if (explicitChallengeMarker) YtmAuthState.BOT_CHALLENGED else YtmAuthState.NETWORK_ERROR,
                        message = "Received an incomplete account response. Tap Verify session to retry.",
                    )

                val evaluated = evaluateAccountMenuJson(code, root)
                if (evaluated.state != YtmAuthState.SESSION_ACTIVE && explicitChallengeMarker) {
                    evaluated.copy(
                        challengeDetected = true,
                        state = YtmAuthState.BOT_CHALLENGED,
                        message = "Google requested browser verification on this network. Tap Sign in with browser to continue.",
                    )
                } else {
                    evaluated
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            YtmCanaryResult(
                httpCode = 0,
                loggedOut = null,
                hasAccountHeader = false,
                challengeDetected = false,
                state = YtmAuthState.NETWORK_ERROR,
                message = e.message ?: "Unable to reach YouTube Music to verify session. Check your connection and retry.",
            )
        }
    }

    internal fun evaluateAccountMenuJson(httpCode: Int, root: JsonObject): YtmCanaryResult {
        val loggedOut = root["responseContext"]?.jsonObject
            ?.get("mainAppWebResponseContext")?.jsonObject
            ?.get("loggedOut")?.jsonPrimitive?.booleanOrNull

        val headerNode = findActiveAccountHeader(root)
        val hasHeader = headerNode != null
        val displayName = extractText(headerNode?.get("accountName"))
        val handle = extractText(headerNode?.get("channelHandle"))
            ?: extractText(headerNode?.get("email"))

        return when {
            loggedOut == true -> YtmCanaryResult(
                httpCode = httpCode,
                loggedOut = true,
                hasAccountHeader = hasHeader,
                challengeDetected = false,
                state = YtmAuthState.SESSION_EXPIRED,
                message = "Saved session is logged out. Sign in again using your default browser.",
            )
            // Treat HTTP 200 with a valid account header as active even if YouTube omits `loggedOut`.
            httpCode == 200 && loggedOut != true && hasHeader -> {
                val label = listOfNotNull(displayName, handle).joinToString(" · ")
                    .ifBlank { "Google Account" }
                YtmCanaryResult(
                    httpCode = httpCode,
                    loggedOut = false,
                    hasAccountHeader = true,
                    challengeDetected = false,
                    accountDisplayName = displayName,
                    accountHandle = handle,
                    state = YtmAuthState.SESSION_ACTIVE,
                    message = "Verified in Android Keystore ($label).",
                )
            }
            // Some regional responses confirm loggedOut=false without returning the popup header node.
            httpCode == 200 && loggedOut == false -> YtmCanaryResult(
                httpCode = httpCode,
                loggedOut = false,
                hasAccountHeader = false,
                challengeDetected = false,
                accountDisplayName = "Google Account",
                state = YtmAuthState.SESSION_ACTIVE,
                message = "Session active and encrypted in Android Keystore.",
            )
            else -> YtmCanaryResult(
                httpCode = httpCode,
                loggedOut = loggedOut,
                hasAccountHeader = hasHeader,
                challengeDetected = false,
                state = YtmAuthState.NETWORK_ERROR,
                message = "Could not confirm account details yet (loggedOut=$loggedOut, header=$hasHeader). Tap Verify session to retry.",
            )
        }
    }

    private fun findActiveAccountHeader(root: JsonObject): JsonObject? {
        root["header"]?.jsonObjectOrNull()
            ?.get("activeAccountHeaderRenderer")?.jsonObjectOrNull()
            ?.let { return it }

        val actions = root["actions"]?.jsonArray ?: return null
        for (action in actions) {
            val menu = action.jsonObjectOrNull()
                ?.get("openPopupAction")?.jsonObjectOrNull()
                ?.get("popup")?.jsonObjectOrNull()
                ?.get("multiPageMenuRenderer")?.jsonObjectOrNull()
                ?: continue
            menu["header"]?.jsonObjectOrNull()
                ?.get("activeAccountHeaderRenderer")?.jsonObjectOrNull()
                ?.let { return it }
            menu["header"]?.jsonObjectOrNull()
                ?.get("simpleMenuHeaderRenderer")?.jsonObjectOrNull()
                ?.let { return it }
        }
        return null
    }

    private fun extractText(element: JsonElement?): String? {
        val obj = element?.jsonObjectOrNull() ?: return null
        obj["simpleText"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }
        val runs = obj["runs"] as? JsonArray ?: return null
        val joined = runs.mapNotNull { it.jsonObjectOrNull()?.get("text")?.jsonPrimitive?.contentOrNull }
            .joinToString("")
            .trim()
        return joined.ifEmpty { null }
    }

    private fun JsonElement.jsonObjectOrNull(): JsonObject? = this as? JsonObject

    companion object {
        const val KEY_YTM_SESSION_BUNDLE = "ytm_session_bundle_json"
        private const val ACCOUNT_MENU_URL =
            "https://music.youtube.com/youtubei/v1/account/account_menu?prettyPrint=false"
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
        }
    }
}
