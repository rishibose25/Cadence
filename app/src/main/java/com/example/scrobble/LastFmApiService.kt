package com.example.scrobble

import com.example.data.remote.BackendClientFactory
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.FieldMap
import retrofit2.http.FormUrlEncoded
import retrofit2.http.POST
import java.security.MessageDigest

@Serializable
data class LastFmSessionDto(
    val name: String,
    val key: String,
    val subscriber: Int = 0,
)

@Serializable
data class LastFmAuthResponseDto(
    val session: LastFmSessionDto? = null,
    val error: Int? = null,
    val message: String? = null,
)

@Serializable
data class LastFmGenericResponseDto(
    val error: Int? = null,
    val message: String? = null,
)

interface LastFmApiService {
    @FormUrlEncoded
    @POST("2.0/")
    suspend fun getMobileSession(
        @FieldMap fields: Map<String, String>,
    ): LastFmAuthResponseDto

    @FormUrlEncoded
    @POST("2.0/")
    suspend fun updateNowPlaying(
        @FieldMap fields: Map<String, String>,
    ): LastFmGenericResponseDto

    @FormUrlEncoded
    @POST("2.0/")
    suspend fun scrobbleTrack(
        @FieldMap fields: Map<String, String>,
    ): LastFmGenericResponseDto
}

object LastFmSigner {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /**
     * Computes Last.fm `api_sig` according to the AudioScrobbler 2.0 protocol:
     * concatenate sorted parameter `<key><value>` pairs (excluding `format` and `callback`),
     * append `apiSecret`, and return the lowercase 32-char MD5 hex digest.
     */
    fun computeSignature(params: Map<String, String>, apiSecret: String): String {
        val raw = buildString {
            params.entries
                .asSequence()
                .filter { (key, _) -> key != "format" && key != "callback" }
                .sortedBy { it.key }
                .forEach { (key, value) ->
                    append(key)
                    append(value)
                }
            append(apiSecret)
        }
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun signParams(
        params: Map<String, String>,
        apiSecret: String,
    ): Map<String, String> {
        val signed = LinkedHashMap<String, String>(params.size + 2)
        signed.putAll(params)
        signed["api_sig"] = computeSignature(params, apiSecret)
        signed["format"] = "json"
        return signed
    }

    fun createApiService(
        baseUrl: String = "https://ws.audioscrobbler.com/",
        okHttpClient: OkHttpClient = BackendClientFactory.sharedOkHttpClient,
    ): LastFmApiService {
        val normalized = if (baseUrl.endsWith('/')) baseUrl else "$baseUrl/"
        return Retrofit.Builder()
            .baseUrl(normalized)
            .client(okHttpClient)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(LastFmApiService::class.java)
    }
}
