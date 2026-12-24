package com.example.data.remote

import com.example.R
import com.example.playback.AuthorizedPlaybackUriRegistry
import com.example.playback.AuthorizedStreamDescriptor
import com.example.playback.PlaybackUriValidator
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Unauthenticated public HTTPS podcast discovery client using the iTunes Podcast Search API.
 * Strictly validates all feed and audio enclosure URLs as public HTTPS endpoints before
 * surfacing them or registering them in [AuthorizedPlaybackUriRegistry].
 */
class DirectPodcastClient(
    private val httpClient: OkHttpClient = defaultHttpClient,
    private val searchEndpoint: String = ITUNES_SEARCH_URL,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun search(
        query: String,
        limit: Int = 15,
    ): Result<Pair<List<UiPodcastShow>, List<UiPodcastEpisode>>> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return@withContext Result.success(emptyList<UiPodcastShow>() to emptyList())
        }
        val cappedLimit = limit.coerceIn(1, 25)
        try {
            coroutineScope {
                val showsDeferred = async { fetchSearchResults(trimmed, entity = "podcast", limit = cappedLimit) }
                val episodesDeferred = async { fetchSearchResults(trimmed, entity = "podcastEpisode", limit = cappedLimit) }
                val showItems = runCatching { showsDeferred.await() }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
                val episodeItems = runCatching { episodesDeferred.await() }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()

                if (showItems == null && episodeItems == null) {
                    return@coroutineScope Result.failure(IOException("Unable to reach public podcast directory."))
                }

                val shows = showItems.orEmpty().mapNotNull { (it as? JsonObject)?.let(::parsePodcastShow) }
                val episodes = episodeItems.orEmpty().mapNotNull { (it as? JsonObject)?.let(::parsePodcastEpisode) }
                Result.success(shows.distinctBy { it.id } to episodes.distinctBy { it.id })
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun fetchSearchResults(
        query: String,
        entity: String,
        limit: Int,
    ): JsonArray {
        val url = searchEndpoint.toHttpUrl().newBuilder()
            .addQueryParameter("media", "podcast")
            .addQueryParameter("entity", entity)
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("term", query)
            .build()
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .build()

        return suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val bodyText = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            if (cont.isActive) {
                                cont.resumeWithException(IOException("Podcast directory HTTP ${resp.code}"))
                            }
                            return
                        }
                        try {
                            val root = json.parseToJsonElement(bodyText).jsonObject
                            val results = root["results"]?.jsonArray ?: JsonArray(emptyList())
                            if (cont.isActive) cont.resume(results)
                        } catch (t: Throwable) {
                            if (cont.isActive) {
                                cont.resumeWithException(IOException("Invalid podcast directory JSON", t))
                            }
                        }
                    }
                }
            })
        }
    }

    private fun parsePodcastShow(obj: JsonObject): UiPodcastShow? {
        val rawFeed = obj["feedUrl"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
        val validatedFeedUrl = runCatching {
            PlaybackUriValidator.validatePublicHttpsAudioUri(rawFeed)
        }.getOrNull() ?: return null

        val title = obj["collectionName"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: obj["trackName"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return null
        val host = obj["artistName"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "Podcast"
        val artworkUrl = listOf("artworkUrl600", "artworkUrl100", "artworkUrl60")
            .firstNotNullOfOrNull { key ->
                obj[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.startsWith("https://") }
            }
        val genre = obj["primaryGenreName"]?.jsonPrimitive?.contentOrNull?.trim()
        val count = obj["trackCount"]?.jsonPrimitive?.intOrNull ?: 0
        val description = buildString {
            if (!genre.isNullOrBlank()) {
                append(genre)
                append('\n')
            }
            append("RSS: ")
            append(validatedFeedUrl)
        }
        return UiPodcastShow(
            id = "rss_show:${shortHash(validatedFeedUrl)}",
            title = title,
            host = host,
            artworkRes = R.drawable.img_album_velvet_static_1795789382118,
            artworkUrl = artworkUrl,
            description = description,
            episodeCount = count,
            latestEpisodeTitle = "",
        )
    }

    private fun parsePodcastEpisode(obj: JsonObject): UiPodcastEpisode? {
        val rawAudioUrl = obj["episodeUrl"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
        val validatedAudioUrl = runCatching {
            PlaybackUriValidator.validatePublicHttpsAudioUri(rawAudioUrl)
        }.getOrNull() ?: return null

        val title = obj["trackName"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val showTitle = obj["collectionName"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "Podcast"
        val rawFeedUrl = obj["feedUrl"]?.jsonPrimitive?.contentOrNull?.trim()
        val validatedFeedUrl = rawFeedUrl?.let {
            runCatching { PlaybackUriValidator.validatePublicHttpsAudioUri(it) }.getOrNull()
        }
        val showKey = validatedFeedUrl ?: obj["collectionId"]?.jsonPrimitive?.contentOrNull ?: showTitle
        val showId = "rss_show:${shortHash(showKey)}"
        val guid = obj["episodeGuid"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val episodeId = "rss_ep:${shortHash(guid ?: validatedAudioUrl)}"
        val durationSeconds = obj["trackTimeMillis"]?.jsonPrimitive?.longOrNull
            ?.let { (it / 1000L).toInt().coerceAtLeast(0) }
            ?: 0
        val ext = obj["episodeFileExtension"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        val contentType = obj["episodeContentType"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        val (codec, mimeType) = when {
            ext == "m4a" || ext == "mp4" || contentType == "m4a" || validatedAudioUrl.contains(".m4a", ignoreCase = true) ->
                "aac" to "audio/mp4"
            ext == "ogg" || ext == "opus" || validatedAudioUrl.contains(".opus", ignoreCase = true) ->
                "opus" to "audio/ogg"
            else -> "mp3" to "audio/mpeg"
        }
        val artworkUrl = listOf("artworkUrl600", "artworkUrl160", "artworkUrl60", "artworkUrl100")
            .firstNotNullOfOrNull { key ->
                obj[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.startsWith("https://") }
            }
        val published = obj["releaseDate"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.substringBefore('T')
            ?.takeIf { it.isNotEmpty() }
        val description = obj["description"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.ifEmpty { obj["shortDescription"]?.jsonPrimitive?.contentOrNull?.trim() }

        AuthorizedPlaybackUriRegistry.register(
            AuthorizedStreamDescriptor(
                trackId = episodeId,
                playbackUri = validatedAudioUrl,
                qualityLabel = "Podcast · RSS Audio",
                codec = codec,
                mimeType = mimeType,
                durationSeconds = durationSeconds.takeIf { it > 0 },
                offlinePermitted = true,
            ),
        )

        return UiPodcastEpisode(
            id = episodeId,
            showId = showId,
            showTitle = showTitle,
            title = title,
            description = description,
            publishedLabel = published,
            durationSeconds = durationSeconds,
            artworkRes = R.drawable.img_album_velvet_static_1795789382118,
            artworkUrl = artworkUrl,
            enclosureUrl = validatedAudioUrl,
            enclosureMimeType = mimeType,
            feedUrl = validatedFeedUrl,
        )
    }

    private fun shortHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val ITUNES_SEARCH_URL = "https://itunes.apple.com/search"

        private val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .build()
        }
    }
}
