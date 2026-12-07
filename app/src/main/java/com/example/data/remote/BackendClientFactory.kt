package com.example.data.remote

import android.util.Log
import com.example.BuildConfig
import com.example.diagnostics.CadenceDiagnosticsLog
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit

object BackendClientFactory {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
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

    fun createStreamingOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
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
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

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

    private val disallowedDirectApiHosts = setOf(
        "youtube.googleapis.com",
        "www.googleapis.com",
        "googleapis.com",
        "youtube.com",
        "www.youtube.com",
        "music.youtube.com",
    )

    fun isDisallowedDirectYouTubeApiUrl(rawUrl: String): Boolean {
        val host = runCatching { java.net.URI(rawUrl.trim()).host?.lowercase() }.getOrNull()
            ?: return false
        return host in disallowedDirectApiHosts || host.endsWith(".googleapis.com")
    }

    fun sanitizeStoredBaseUrl(
        rawUrl: String?,
        fallback: String = BuildConfig.BACKEND_BASE_URL,
    ): String {
        val candidate = rawUrl?.trim().orEmpty()
        if (candidate.isEmpty() || isDisallowedDirectYouTubeApiUrl(candidate)) {
            return fallback
        }
        return if (candidate.startsWith("https://") || candidate.startsWith("http://")) {
            candidate.removeSuffix("/")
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
            "Enter your Cadence FastAPI server URL (not Google's YouTube API URL). The Python backend calls YouTube Data API v3 on your behalf."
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
