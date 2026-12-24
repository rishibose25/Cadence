package com.example.data.remote

import com.example.R
import com.example.data.contract.SearchKindDto
import com.example.data.contract.StreamKindDto
import com.example.data.contract.YtdlpResultTypeDto
import com.example.data.contract.YtdlpSearchItemDto
import com.example.data.contract.YtdlpSearchResponseDto
import com.example.data.repository.ArtistDetailHydration
import com.example.data.repository.CatalogSyncStatus
import com.example.data.repository.SearchExecutionResult
import com.example.ui.model.SearchCategory
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiArtist
import com.example.ui.model.UiFeaturedSection
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class DirectInnerTubeTrackResult(
    val videoId: String,
    val title: String,
    val artistName: String,
    val artistId: String?,
    val albumTitle: String?,
    val albumId: String?,
    val durationSeconds: Int?,
    val artworkUrl: String?,
    val year: Int?,
    val isPodcast: Boolean,
)

data class DirectInnerTubeAlbumResult(
    val albumId: String,
    val title: String,
    val artistName: String,
    val artistId: String?,
    val year: Int?,
    val artworkUrl: String?,
)

data class DirectInnerTubeArtistResult(
    val artistId: String,
    val name: String,
    val subtitle: String?,
    val artworkUrl: String?,
)

data class DirectInnerTubePlaylistResult(
    val playlistId: String,
    val title: String,
    val subtitle: String?,
    val artworkUrl: String?,
)

data class DirectInnerTubeAudioStream(
    val videoId: String,
    val url: String,
    val mimeType: String,
    val codec: String,
    val bitrateKbps: Int?,
    val sampleRateHz: Int?,
    val contentLengthBytes: Long?,
    val durationMs: Long?,
    val expiresAtEpochMs: Long,
    val loudnessDb: Double?,
)

sealed interface DirectInnerTubePlayerResult {
    data class Ready(val stream: DirectInnerTubeAudioStream) : DirectInnerTubePlayerResult
    data class CipherProtected(val message: String) : DirectInnerTubePlayerResult
    data class Unavailable(val errorCode: String, val message: String) : DirectInnerTubePlayerResult
    data class NetworkFailure(val message: String) : DirectInnerTubePlayerResult
}

/**
 * Standalone HTTPS client speaking directly to YouTube Music's public unauthenticated
 * InnerTube JSON endpoints (`search`, `browse`, `next`, `player`) when no self-hosted
 * Cadence Python backend is reachable.
 *
 * Strictly non-circumventing: never decodes `signatureCipher`/`cipher`, never decrypts DRM,
 * never spoofs PO tokens, and never sends backend bearer tokens to YouTube hosts.
 */
class DirectInnerTubeClient(
    private val httpClient: OkHttpClient = defaultHttpClient,
    private val locale: String = "en",
    private val region: String = "US",
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun searchCatalog(
        query: String,
        category: SearchCategory,
        limit: Int = 20,
    ): Result<SearchExecutionResult> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return@withContext Result.success(
                SearchExecutionResult(status = CatalogSyncStatus.Idle),
            )
        }
        val params = filterParamsFor(category)
        try {
            var root = postJson(
                url = "$BASE_URL/search?prettyPrint=false",
                payload = buildSearchBody(trimmed, params),
            )
            var result = mapSearchExecution(root, category, limit)
            if (isEmptyForCategory(result, category) && params != null && category == SearchCategory.SONGS) {
                root = postJson(
                    url = "$BASE_URL/search?prettyPrint=false",
                    payload = buildSearchBody(trimmed, params = null),
                )
                result = mapSearchExecution(root, category, limit)
            }
            Result.success(result)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun searchItems(
        query: String,
        kind: String = "all",
        limit: Int = 20,
    ): Result<YtdlpSearchResponseDto> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return@withContext Result.success(
                YtdlpSearchResponseDto(
                    query = "",
                    resolverVersion = RESOLVER_VERSION,
                ),
            )
        }
        try {
            val params = if (kind == "music") PARAMS_SONGS else null
            var root = postJson(
                url = "$BASE_URL/search?prettyPrint=false",
                payload = buildSearchBody(trimmed, params),
            )
            var items = parseYtdlpSearchItems(root, kind = kind, limit = limit)
            if (items.isEmpty() && params != null) {
                root = postJson(
                    url = "$BASE_URL/search?prettyPrint=false",
                    payload = buildSearchBody(trimmed, params = null),
                )
                items = parseYtdlpSearchItems(root, kind = kind, limit = limit)
            }
            Result.success(
                YtdlpSearchResponseDto(
                    query = trimmed,
                    kind = when (kind.lowercase()) {
                        "music" -> SearchKindDto.MUSIC
                        "podcast" -> SearchKindDto.PODCAST
                        else -> SearchKindDto.ALL
                    },
                    items = items,
                    resolverVersion = RESOLVER_VERSION,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun quickPicks(limit: Int = 16): Result<YtdlpSearchResponseDto> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject {
                putContext()
                put("browseId", "FEmusic_home")
            }
            val root = postJson("$BASE_URL/browse?prettyPrint=false", body)
            val items = parseYtdlpSearchItems(root, kind = "music", limit = limit)
            Result.success(
                YtdlpSearchResponseDto(
                    query = "",
                    kind = SearchKindDto.MUSIC,
                    items = items,
                    resolverVersion = RESOLVER_VERSION,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun searchSuggestions(query: String, limit: Int = 8): Result<List<String>> =
        withContext(Dispatchers.IO) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext Result.success(emptyList())
            try {
                val body = buildJsonObject {
                    putContext()
                    put("input", trimmed)
                }
                val root = postJson("$BASE_URL/music/get_search_suggestions?prettyPrint=false", body)
                Result.success(InnerTubeBrowseParser.parseSearchSuggestions(root, limit = limit))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    suspend fun quickPickTracks(limit: Int = 16): Result<List<UiTrack>> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject {
                putContext()
                put("browseId", "FEmusic_home")
            }
            val root = postJson("$BASE_URL/browse?prettyPrint=false", body)
            val tracks = InnerTubeJsonParser.parseTracks(root, limit)
                .map { with(InnerTubeBrowseParser) { it.toUiTrack() } }
            Result.success(tracks)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun featuredSections(limitPerSection: Int = 12): Result<List<UiFeaturedSection>> =
        withContext(Dispatchers.IO) {
            try {
                val body = buildJsonObject {
                    putContext()
                    put("browseId", "FEmusic_home")
                }
                val root = postJson("$BASE_URL/browse?prettyPrint=false", body)
                Result.success(InnerTubeBrowseParser.parseFeaturedSections(root, limitPerSection = limitPerSection))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    suspend fun albumDetail(albumId: String): Result<UiAlbum> = withContext(Dispatchers.IO) {
        val cleanId = albumId.removePrefix("ytm:").removePrefix("yt:").trim()
        if (cleanId.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Empty album ID"))
        }
        try {
            val body = buildJsonObject {
                putContext()
                put("browseId", cleanId)
            }
            val root = postJson("$BASE_URL/browse?prettyPrint=false", body)
            val album = InnerTubeBrowseParser.parseAlbumDetail(root, albumId = cleanId)
                ?: return@withContext Result.failure(IOException("Album details unavailable for $cleanId"))
            Result.success(album)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun artistDetail(artistId: String): Result<ArtistDetailHydration> = withContext(Dispatchers.IO) {
        val cleanId = artistId.removePrefix("ytm:").removePrefix("yt:").trim()
        if (cleanId.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Empty artist ID"))
        }
        try {
            val body = buildJsonObject {
                putContext()
                put("browseId", cleanId)
            }
            val root = postJson("$BASE_URL/browse?prettyPrint=false", body)
            val (artist, related) = InnerTubeBrowseParser.parseArtistDetail(root, artistId = cleanId)
                ?: return@withContext Result.failure(IOException("Artist details unavailable for $cleanId"))
            Result.success(ArtistDetailHydration(artist = artist, relatedArtists = related))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun playlistDetail(playlistId: String): Result<UiPlaylist> = withContext(Dispatchers.IO) {
        val cleanId = playlistId.removePrefix("yt:playlist:").removePrefix("ytm:").removePrefix("VL").trim()
        if (cleanId.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Empty playlist ID"))
        }
        try {
            val body = buildJsonObject {
                putContext()
                put("browseId", "VL$cleanId")
            }
            val root = postJson("$BASE_URL/browse?prettyPrint=false", body)
            val playlist = InnerTubeBrowseParser.parsePlaylistDetail(root, playlistId = cleanId)
                ?: return@withContext Result.failure(IOException("Playlist details unavailable for $cleanId"))
            Result.success(playlist)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun radioTracks(videoId: String, limit: Int = 25): Result<List<UiTrack>> =
        radioQueue(videoId = videoId, limit = limit).map { response ->
            response.items.mapNotNull { dto ->
                val vid = dto.videoId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                UiTrack(
                    id = "yt:$vid",
                    title = dto.title,
                    artistId = "yt_artist_unknown",
                    artistName = dto.channelOrAuthor ?: "YouTube Music",
                    albumId = "yt_album_$vid",
                    albumTitle = "Radio",
                    durationSeconds = dto.durationSeconds ?: 0,
                    artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
                    artworkUrl = dto.thumbnailUrl,
                    qualityLabel = "InnerTube",
                    isPodcastEpisode = dto.kind == StreamKindDto.PODCAST,
                )
            }
        }

    suspend fun radioQueue(videoId: String, limit: Int = 25): Result<YtdlpSearchResponseDto> =
        withContext(Dispatchers.IO) {
            val cleanId = videoId.removePrefix("yt:").removePrefix("ytm:").trim()
            if (!VIDEO_ID_REGEX.matches(cleanId)) {
                return@withContext Result.failure(IllegalArgumentException("Invalid video ID for radio queue"))
            }
            try {
                val body = buildJsonObject {
                    putContext()
                    put("videoId", cleanId)
                    put("playlistId", "RDAMVM$cleanId")
                }
                val root = postJson("$BASE_URL/next?prettyPrint=false", body)
                val items = parseWatchNextItems(root, limit = limit)
                Result.success(
                    YtdlpSearchResponseDto(
                        query = cleanId,
                        kind = SearchKindDto.MUSIC,
                        items = items,
                        resolverVersion = RESOLVER_VERSION,
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    suspend fun resolveDirectAudioStream(
        videoId: String,
        quality: String = "high",
        acceptCodecs: String? = null,
    ): DirectInnerTubePlayerResult = withContext(Dispatchers.IO) {
        if (!VIDEO_ID_REGEX.matches(videoId)) {
            return@withContext DirectInnerTubePlayerResult.Unavailable(
                errorCode = "invalid_video_id",
                message = "Invalid YouTube video identifier.",
            )
        }
        try {
            val body = buildJsonObject {
                putContext()
                put("videoId", videoId)
            }
            val root = postJson("$BASE_URL/player?prettyPrint=false", body)
            parsePlayerResponse(root, videoId = videoId, quality = quality, acceptCodecs = acceptCodecs)
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            DirectInnerTubePlayerResult.NetworkFailure(io.message ?: "Unable to reach YouTube Music.")
        } catch (t: Throwable) {
            DirectInnerTubePlayerResult.Unavailable("innertube_error", t.message ?: "InnerTube playback error.")
        }
    }

    private fun buildSearchBody(query: String, params: String?): JsonObject = buildJsonObject {
        putContext()
        put("query", query)
        if (!params.isNullOrBlank()) {
            put("params", params)
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putContext() {
        putJsonObject("context") {
            putJsonObject("client") {
                put("clientName", "WEB_REMIX")
                put("clientVersion", CLIENT_VERSION)
                put("hl", locale)
                put("gl", region)
            }
        }
    }

    private suspend fun postJson(url: String, payload: JsonObject): JsonObject {
        val requestBody = payload.toString().toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(url)
            .post(requestBody)
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Accept", "application/json")
            .header("Origin", "https://music.youtube.com")
            .header("Referer", "https://music.youtube.com/")
            .header("User-Agent", USER_AGENT)
            .header("X-YouTube-Client-Name", "67")
            .header("X-YouTube-Client-Version", CLIENT_VERSION)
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
                        val text = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    IOException("InnerTube HTTP ${resp.code}"),
                                )
                            }
                            return
                        }
                        try {
                            val parsed = json.parseToJsonElement(text).jsonObject
                            if (cont.isActive) cont.resume(parsed)
                        } catch (t: Throwable) {
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    IOException("Invalid InnerTube JSON response", t),
                                )
                            }
                        }
                    }
                }
            })
        }
    }

    private fun isEmptyForCategory(result: SearchExecutionResult, category: SearchCategory): Boolean =
        when (category) {
            SearchCategory.SONGS, SearchCategory.YTDLP -> result.tracks.isEmpty()
            SearchCategory.ALBUMS -> result.albums.isEmpty()
            SearchCategory.ARTISTS -> result.artists.isEmpty()
            SearchCategory.PLAYLISTS -> result.playlists.isEmpty()
        }

    private fun mapSearchExecution(
        root: JsonObject,
        category: SearchCategory,
        limit: Int,
    ): SearchExecutionResult {
        val status = CatalogSyncStatus.LiveBackend(RESOLVER_VERSION)
        return when (category) {
            SearchCategory.SONGS, SearchCategory.YTDLP -> {
                val tracks = InnerTubeJsonParser.parseTracks(root, limit).map { item ->
                    with(InnerTubeBrowseParser) { item.toUiTrack() }
                }
                SearchExecutionResult(tracks = tracks, status = status)
            }
            SearchCategory.ALBUMS -> {
                val albums = InnerTubeJsonParser.parseAlbums(root, limit).map { item ->
                    UiAlbum(
                        id = "ytm:${item.albumId}",
                        title = item.title,
                        artistId = item.artistId ?: "yt_artist_unknown",
                        artistName = item.artistName,
                        year = item.year ?: 2024,
                        artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
                        artworkUrl = item.artworkUrl,
                        tracks = emptyList(),
                    )
                }
                SearchExecutionResult(albums = albums, status = status)
            }
            SearchCategory.ARTISTS -> {
                val artists = InnerTubeJsonParser.parseArtists(root, limit).map { item ->
                    UiArtist(
                        id = "ytm:${item.artistId}",
                        name = item.name,
                        monthlyListenersLabel = item.subtitle ?: "YouTube Music",
                        artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                        artworkUrl = item.artworkUrl,
                        topTracks = emptyList(),
                        albums = emptyList(),
                        relatedArtistIds = emptyList(),
                    )
                }
                SearchExecutionResult(artists = artists, status = status)
            }
            SearchCategory.PLAYLISTS -> {
                val playlists = InnerTubeJsonParser.parsePlaylists(root, limit).map { item ->
                    UiPlaylist(
                        id = "yt:playlist:${item.playlistId}",
                        title = item.title,
                        subtitle = item.subtitle ?: "YouTube Music Playlist",
                        artworkRes = R.drawable.img_album_abyssal_bloom_1795789384016,
                        artworkUrl = item.artworkUrl,
                        tracks = emptyList(),
                    )
                }
                SearchExecutionResult(playlists = playlists, status = status)
            }
        }
    }

    private fun parseYtdlpSearchItems(
        root: JsonObject,
        kind: String,
        limit: Int,
    ): List<YtdlpSearchItemDto> {
        val tracks = InnerTubeJsonParser.parseTracks(root, limit)
        val out = mutableListOf<YtdlpSearchItemDto>()
        val seen = HashSet<String>()
        for (t in tracks) {
            val streamKind = if (t.isPodcast) StreamKindDto.PODCAST else StreamKindDto.MUSIC
            if (kind == "music" && streamKind != StreamKindDto.MUSIC) continue
            if (kind == "podcast" && streamKind != StreamKindDto.PODCAST) continue
            if (!seen.add(t.videoId)) continue
            out.add(
                YtdlpSearchItemDto(
                    videoId = t.videoId,
                    resultType = if (t.isPodcast) YtdlpResultTypeDto.EPISODE else YtdlpResultTypeDto.TRACK,
                    title = t.title,
                    channelOrAuthor = t.artistName,
                    durationS = t.durationSeconds?.toFloat(),
                    thumbnailUrl = t.artworkUrl,
                    kind = streamKind,
                ),
            )
            if (out.size >= limit) return out
        }
        if (kind == "all" && out.size < limit) {
            val playlists = InnerTubeJsonParser.parsePlaylists(root, limit - out.size)
            for (pl in playlists) {
                val key = "pl:${pl.playlistId}"
                if (!seen.add(key)) continue
                out.add(
                    YtdlpSearchItemDto(
                        playlistId = pl.playlistId,
                        resultType = YtdlpResultTypeDto.PLAYLIST,
                        title = pl.title,
                        channelOrAuthor = pl.subtitle,
                        thumbnailUrl = pl.artworkUrl,
                        kind = StreamKindDto.MUSIC,
                    ),
                )
                if (out.size >= limit) break
            }
        }
        return out
    }

    private fun parseWatchNextItems(root: JsonObject, limit: Int): List<YtdlpSearchItemDto> {
        val matched = mutableListOf<JsonObject>()
        InnerTubeJsonParser.collectRenderers(root, setOf("playlistPanelVideoRenderer"), matched)
        val out = mutableListOf<YtdlpSearchItemDto>()
        val seen = HashSet<String>()
        for (renderer in matched) {
            if (out.size >= limit) break
            val videoId = renderer["videoId"]?.jsonPrimitive?.contentOrNull?.trim() ?: continue
            if (!VIDEO_ID_REGEX.matches(videoId) || !seen.add(videoId)) continue
            val title = InnerTubeJsonParser.extractText(renderer["title"]) ?: continue
            val author = InnerTubeJsonParser.extractText(renderer["shortBylineText"])
                ?: InnerTubeJsonParser.extractText(renderer["longBylineText"])
                ?: "Unknown"
            val durationS = InnerTubeJsonParser.parseDurationSeconds(
                InnerTubeJsonParser.extractText(renderer["lengthText"]),
            )?.toFloat()
            val thumb = InnerTubeJsonParser.pickBestThumbnail(renderer["thumbnail"])
            out.add(
                YtdlpSearchItemDto(
                    videoId = videoId,
                    resultType = YtdlpResultTypeDto.TRACK,
                    title = title,
                    channelOrAuthor = author,
                    durationS = durationS,
                    thumbnailUrl = thumb,
                    kind = StreamKindDto.MUSIC,
                ),
            )
        }
        return out
    }

    private fun parsePlayerResponse(
        root: JsonObject,
        videoId: String,
        quality: String,
        acceptCodecs: String?,
    ): DirectInnerTubePlayerResult {
        val playability = root["playabilityStatus"]?.jsonObject
        val status = playability?.get("status")?.jsonPrimitive?.contentOrNull?.uppercase()
        if (status != null && status != "OK") {
            val reason = playability["reason"]?.jsonPrimitive?.contentOrNull
                ?: "Track unavailable on YouTube Music ($status)."
            return DirectInnerTubePlayerResult.Unavailable(
                errorCode = status.lowercase(),
                message = reason,
            )
        }

        val details = root["videoDetails"]?.jsonObject
        if (details?.get("isLive")?.jsonPrimitive?.contentOrNull == "true") {
            return DirectInnerTubePlayerResult.Unavailable(
                errorCode = "live_stream",
                message = "Live streams are not supported.",
            )
        }

        val streamingData = root["streamingData"]?.jsonObject
        val adaptive = streamingData?.get("adaptiveFormats")?.jsonArray ?: JsonArray(emptyList())
        val audioFormats = adaptive.mapNotNull { it as? JsonObject }.filter { fmt ->
            fmt["mimeType"]?.jsonPrimitive?.contentOrNull?.lowercase()?.startsWith("audio/") == true
        }
        if (audioFormats.isEmpty()) {
            return DirectInnerTubePlayerResult.Unavailable(
                errorCode = "no_audio_format",
                message = "No audio-only format returned by InnerTube.",
            )
        }

        val direct = mutableListOf<JsonObject>()
        var sawCipherOrDrm = false
        for (fmt in audioFormats) {
            val drm = fmt["drmFamilies"]
            if (drm is JsonArray && drm.isNotEmpty()) {
                sawCipherOrDrm = true
                continue
            }
            val url = fmt["url"]?.jsonPrimitive?.contentOrNull?.trim()
            if (url.isNullOrBlank()) {
                if (fmt.containsKey("signatureCipher") || fmt.containsKey("cipher")) {
                    sawCipherOrDrm = true
                }
                continue
            }
            if (url.startsWith("https://")) {
                direct.add(fmt)
            }
        }

        if (direct.isEmpty()) {
            return if (sawCipherOrDrm) {
                DirectInnerTubePlayerResult.CipherProtected(
                    "This track requires protected stream signing. Configure the self-hosted Cadence backend for playback.",
                )
            } else {
                DirectInnerTubePlayerResult.Unavailable(
                    errorCode = "no_audio_format",
                    message = "No direct unencrypted audio URL returned by InnerTube.",
                )
            }
        }

        val sorted = direct.sortedByDescending { it["bitrate"]?.jsonPrimitive?.intOrNull ?: 0 }
        val accepted = acceptCodecs
            ?.split(',')
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        val pool = if (accepted.isNotEmpty()) {
            sorted.filter { normalizeCodec(it["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()) in accepted }
                .ifEmpty { sorted }
        } else {
            sorted
        }

        val capKbps = when (quality.lowercase()) {
            "low" -> 72
            "normal" -> 136
            "high" -> 200
            else -> 1000
        }
        val selected = pool.firstOrNull { ((it["bitrate"]?.jsonPrimitive?.intOrNull ?: 0) / 1000) <= capKbps }
            ?: pool.last()

        val url = selected["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawMime = selected["mimeType"]?.jsonPrimitive?.contentOrNull ?: "audio/webm"
        val baseMime = rawMime.substringBefore(';').trim()
        val codec = normalizeCodec(rawMime)
        val bitrateKbps = selected["bitrate"]?.jsonPrimitive?.intOrNull?.let { (it / 1000).coerceAtLeast(1) }
        val sampleRate = selected["audioSampleRate"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        val contentLength = selected["contentLength"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val lengthSec = details?.get("lengthSeconds")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val approxMs = selected["approxDurationMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val durationMs = lengthSec?.takeIf { it > 0 }?.times(1000L) ?: approxMs
        val loudnessDb = selected["loudnessDb"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
        val expiresInS = streamingData?.get("expiresInSeconds")?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
        val expiresAtEpochMs = extractExpiryEpochMs(url, expiresInS)

        return DirectInnerTubePlayerResult.Ready(
            DirectInnerTubeAudioStream(
                videoId = videoId,
                url = url,
                mimeType = baseMime,
                codec = codec,
                bitrateKbps = bitrateKbps,
                sampleRateHz = sampleRate,
                contentLengthBytes = contentLength,
                durationMs = durationMs,
                expiresAtEpochMs = expiresAtEpochMs,
                loudnessDb = loudnessDb,
            ),
        )
    }

    private fun normalizeCodec(mime: String): String {
        val lowered = mime.lowercase()
        return when {
            "opus" in lowered -> "opus"
            "mp4a" in lowered || "aac" in lowered || "audio/mp4" in lowered -> "aac"
            "vorbis" in lowered -> "vorbis"
            "webm" in lowered -> "webm"
            else -> "audio"
        }
    }

    private fun extractExpiryEpochMs(url: String, fallbackTtlS: Long): Long {
        val nowMs = System.currentTimeMillis()
        val query = url.substringAfter('?', "")
        if (query.isNotEmpty()) {
            for (part in query.split('&')) {
                val kv = part.split('=', limit = 2)
                if (kv.size == 2 && kv[0] == "expire") {
                    val decoded = runCatching { URLDecoder.decode(kv[1], StandardCharsets.UTF_8.name()) }.getOrNull()
                    val expSec = decoded?.toLongOrNull()
                    if (expSec != null && expSec * 1000L > nowMs) {
                        return expSec * 1000L
                    }
                }
            }
        }
        return nowMs + fallbackTtlS.coerceAtLeast(60L) * 1000L
    }

    companion object {
        const val RESOLVER_VERSION = "innertube-direct/web_remix"
        private const val BASE_URL = "https://music.youtube.com/youtubei/v1"
        private const val CLIENT_VERSION = "1.20250115.01.00"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val PARAMS_SONGS = "EgWKAQIIAWoKEAkQBRAKEAMQBA=="
        private const val PARAMS_ALBUMS = "EgWKAQIYAWoKEAkQChAFEAMQBA=="
        private const val PARAMS_ARTISTS = "EgWKAQIgAWoKEAkQChAFEAMQBA=="
        private const val PARAMS_PLAYLISTS = "EgeKAQQoAEABagoQAxAEEAoQCRAF"

        internal val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .build()
        }

        internal fun filterParamsFor(category: SearchCategory): String? = when (category) {
            SearchCategory.SONGS -> PARAMS_SONGS
            SearchCategory.ALBUMS -> PARAMS_ALBUMS
            SearchCategory.ARTISTS -> PARAMS_ARTISTS
            SearchCategory.PLAYLISTS -> PARAMS_PLAYLISTS
            SearchCategory.YTDLP -> null
        }
    }
}
