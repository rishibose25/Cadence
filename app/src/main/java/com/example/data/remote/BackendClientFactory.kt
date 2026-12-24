package com.example.data.remote

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.security.KeystoreTokenVault
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit

object BackendClientFactory {
    const val HEADER_STREAM_USER_AGENT = "X-Cadence-Stream-User-Agent"

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /**
     * Optional bearer token for the self-hosted yt-dlp backend (`/v1/` routes), supplied
     * by [installYtdlpTokenProvider]. Read at request time; null/blank = no header
     * (default deployment has CADENCE_YTDLP_API_TOKEN unset on the server).
     */
    @Volatile
    var ytdlpTokenProvider: (() -> String?)? = null

    fun installYtdlpTokenProvider(context: Context) {
        val appContext = context.applicationContext
        ytdlpTokenProvider = {
            runCatching {
                KeystoreTokenVault(appContext).getSecret(KeystoreTokenVault.KEY_YTDLP_API_TOKEN)
            }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    /**
     * Adds `Authorization: Bearer <ytdlp token>` only to backend `/v1/` requests
     * that don't already carry Authorization. Path-scoped so the token can never
     * leak to third-party licensed/stream hosts sharing these OkHttp clients.
     */
    private val ytdlpAuthInterceptor = Interceptor { chain ->
        val request = chain.request()
        val token = if (request.header("Authorization") == null && request.url.encodedPath.startsWith("/v1/")) {
            ytdlpTokenProvider?.invoke()
        } else {
            null
        }
        if (token.isNullOrBlank()) {
            chain.proceed(request)
        } else {
            chain.proceed(
                request.newBuilder().header("Authorization", "Bearer $token").build(),
            )
        }
    }

    private val sensitiveQueryRegex =
        Regex(
            """([?&](?:sig|signature|lsig|s|n|ip|ipbits|pot|token|auth|key|cookie|expire|expires|x-amz-signature|x-amz-credential|x-amz-security-token|x-goog-signature|key-pair-id|policy)=)([^&\s]+)""",
            RegexOption.IGNORE_CASE,
        )

    fun redactSensitiveUrl(raw: String): String =
        sensitiveQueryRegex.replace(raw) { match -> "${match.groupValues[1]}[REDACTED]" }

    /**
     * Single shared OkHttpClient pooled across Retrofit catalog requests.
     */
    val sharedOkHttpClient: OkHttpClient by lazy {
        createOkHttpClient(isDebug = BuildConfig.DEBUG)
    }

    /**
     * Dedicated OkHttpClient for Media3 audio streaming and 3-hour podcasts:
     * enforces connect + per-read idle timeouts only (callTimeout = 0 / disabled) so long
     * continuous streams are never terminated by a total transfer deadline.
     */
    val streamingOkHttpClient: OkHttpClient by lazy {
        createStreamingOkHttpClient()
    }

    private val streamUserAgentInterceptor = Interceptor { chain ->
        val request = chain.request()
        val streamUserAgent = request.header(HEADER_STREAM_USER_AGENT)?.trim()?.takeIf { it.isNotEmpty() }
        if (streamUserAgent == null) {
            chain.proceed(request)
        } else {
            chain.proceed(
                request.newBuilder()
                    .removeHeader(HEADER_STREAM_USER_AGENT)
                    .header("User-Agent", streamUserAgent)
                    .build(),
            )
        }
    }

    fun createStreamingOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(streamUserAgentInterceptor)
        .addInterceptor(ytdlpAuthInterceptor)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun createOkHttpClient(isDebug: Boolean = BuildConfig.DEBUG): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .addInterceptor(ytdlpAuthInterceptor)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)

        if (isDebug) {
            builder.addInterceptor(
                HttpLoggingInterceptor { message ->
                    val cleaned = redactSensitiveUrl(message)
                    runCatching { Log.d("CadenceHttp", cleaned) }
                    CadenceDiagnosticsLog.info("HTTP", cleaned)
                }.apply {
                    redactHeader("Authorization")
                    redactHeader("Cookie")
                    redactHeader("Set-Cookie")
                    redactHeader("X-Playback-Session")
                    level = HttpLoggingInterceptor.Level.BASIC
                },
            )
        }
        return builder.build()
    }

    fun isDisallowedDirectYouTubeApiUrl(rawUrl: String): Boolean {
        val lower = rawUrl.trim().lowercase()
        if (lower.isEmpty()) return false
        return lower.contains("youtube.googleapis.com") ||
            lower.contains("googleapis.com/youtube") ||
            lower.contains("://youtube.com") ||
            lower.contains("://www.youtube.com") ||
            lower.contains("://m.youtube.com") ||
            lower.contains("://music.youtube.com")
    }

    fun sanitizeStoredBaseUrl(rawUrl: String, fallback: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || isDisallowedDirectYouTubeApiUrl(trimmed)) {
            return fallback
        }
        return if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
            trimmed.trimEnd('/')
        } else {
            fallback
        }
    }

    fun normalizeBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        require(trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
            "Backend URL must start with https:// or http://"
        }
        require(!isDisallowedDirectYouTubeApiUrl(trimmed)) {
            "Direct Google YouTube API URLs cannot be used as the FastAPI backend base URL"
        }
        return if (trimmed.endsWith('/')) trimmed else "$trimmed/"
    }

    fun createApiService(
        baseUrl: String = BuildConfig.BACKEND_BASE_URL,
        okHttpClient: OkHttpClient = sharedOkHttpClient,
    ): CadenceApiService {
        val normalizedUrl = normalizeBaseUrl(baseUrl)
        return Retrofit.Builder()
            .baseUrl(normalizedUrl)
            .client(okHttpClient)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(CadenceApiService::class.java)
    }
}
