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
import com.example.security.YtmAuthSigner
import com.example.security.YtmSessionCredentials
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
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.TimeZone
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
    val mediaKind: InnerTubeMediaKind = if (isPodcast) InnerTubeMediaKind.PODCAST else InnerTubeMediaKind.SONG,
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
    val userAgent: String? = null,
)

open class InnerTubeHttpException(
    val statusCode: Int,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

class InnerTubeRateLimitException(
    val clientName: String,
    message: String = "InnerTube rate limit (HTTP 429) for $clientName",
) : InnerTubeHttpException(429, message)

class InnerTubeForbiddenException(
    val clientName: String,
    message: String = "InnerTube access forbidden (HTTP 403) for $clientName",
) : InnerTubeHttpException(403, message)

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
    private val region: String = Locale.getDefault().country
        .takeIf { it.length == 2 }
        ?.uppercase(Locale.US)
        ?: "US",
    private val sessionProvider: () -> YtmSessionCredentials? = { null },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    @Volatile
    private var cachedVisitorData: String? = null

    suspend fun searchCatalog(
        query: String,
        category: SearchCategory,
        limit: Int = 20,
        includeMusicVideos: Boolean = false,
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
                allowAuth = true,
            )
            var result = mapSearchExecution(root, category, limit, includeMusicVideos)
            if (isEmptyForCategory(result, category) && params != null && category == SearchCategory.SONGS) {
                root = postJson(
                    url = "$BASE_URL/search?prettyPrint=false",
                    payload = buildSearchBody(trimmed, params = null),
                    allowAuth = true,
                )
                result = mapSearchExecution(root, category, limit, includeMusicVideos)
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

    suspend fun quickPickTracks(
        limit: Int = 16,
        moodParams: String? = null,
        includeVideos: Boolean = false,
    ): Result<List<UiTrack>> = withContext(Dispatchers.IO) {
        homeDiscovery(
            moodParams = moodParams,
            includeVideos = includeVideos,
            quickPickLimit = limit,
        ).map { payload ->
            payload.quickPicks.map { with(InnerTubeBrowseParser) { it.toUiTrack() } }
        }
    }

    suspend fun featuredSections(
        limitPerSection: Int = 12,
        moodParams: String? = null,
        includeVideos: Boolean = false,
    ): Result<List<UiFeaturedSection>> = withContext(Dispatchers.IO) {
        homeDiscovery(
            moodParams = moodParams,
            includeVideos = includeVideos,
            limitPerSection = limitPerSection,
        ).map { it.sections }
    }

    /**
     * Audio-first `FEmusic_home` discovery returning mood filter chips,
     * quick picks, and algorithmic mix / catalog shelves.
     * Uses the Keystore session when available and gracefully falls back
     * to unauthenticated browsing on HTTP 401/403 so discovery never stalls.
     */
    suspend fun homeDiscovery(
        moodParams: String? = null,
        includeVideos: Boolean = false,
        quickPickLimit: Int = 16,
        limitPerSection: Int = 12,
    ): Result<HomeDiscoveryPayload> = withContext(Dispatchers.IO) {
        try {
            val body = buildJsonObject {
                putContext()
                put("browseId", "FEmusic_home")
                moodParams?.trim()?.takeIf { it.isNotEmpty() }?.let { put("params", it) }
            }
            val root = postBrowseWithAuthFallback("$BASE_URL/browse?prettyPrint=false", body)
            val chips = InnerTubeBrowseParser.parseMoodChips(root)
            val sections = InnerTubeBrowseParser.parseFeaturedSections(
                root = root,
                limitPerSection = limitPerSection,
                includeVideos = includeVideos,
            )
            val quickPicks = InnerTubeJsonParser.parseTracks(
                root = root,
                limit = quickPickLimit,
                includeVideos = includeVideos,
                audioFirstDedup = true,
            )
            Result.success(
                HomeDiscoveryPayload(
                    moodChips = chips,
                    quickPicks = quickPicks,
                    sections = sections,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Fetches the authenticated user's uploaded audio tracks from YouTube Music
     * (`FEmusic_library_privately_owned_tracks`). Never fabricates tracks when signed out.
     */
    suspend fun fetchUploads(limit: Int = 50): UploadsBrowseResult = withContext(Dispatchers.IO) {
        val creds = sessionProvider() ?: return@withContext UploadsBrowseResult.SignInRequired
        try {
            val body = buildJsonObject {
                putContext()
                put("browseId", "FEmusic_library_privately_owned_tracks")
            }
            val root = postJsonWithProfile(
                url = "$BASE_URL/browse?prettyPrint=false",
                payload = body,
                profile = WEB_REMIX_PROFILE,
                authCreds = creds,
            )
            val tracks = InnerTubeJsonParser.parseTracks(
                root = root,
                limit = limit,
                includeVideos = false,
                audioFirstDedup = true,
                shelfHint = "Uploads",
            ).map { it.copy(mediaKind = InnerTubeMediaKind.UPLOAD) }
            UploadsBrowseResult.Ready(tracks)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: InnerTubeHttpException) {
            if (e.statusCode == 401) {
                UploadsBrowseResult.SignInRequired
            } else {
                UploadsBrowseResult.Unavailable("Uploads unavailable (HTTP ${e.statusCode}).")
            }
        } catch (t: Throwable) {
            UploadsBrowseResult.Unavailable(t.message ?: "Unable to load uploads.")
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

        var bestFailure: DirectInnerTubePlayerResult? = null
        var attemptedVisitorIdFetch = false
        val activeSession = sessionProvider()
        val sortedProfiles = PLAYER_CLIENT_PROFILES.sortedWith(
            compareBy<PlayerClientProfile>(
                { if (activeSession != null && it.clientName == "WEB_REMIX") 0 else 1 },
                { if (isProfileCooledDown(it.cooldownKey)) 1 else 0 },
            ),
        )
        for (profile in sortedProfiles) {
            val profileAuth = if (profile.clientName == "WEB_REMIX") activeSession else null
            var attempt = attemptPlayerResolve(
                profile = profile,
                videoId = videoId,
                quality = quality,
                acceptCodecs = acceptCodecs,
                authCreds = profileAuth,
            )
            val needsVisitorRetry = attempt is DirectInnerTubePlayerResult.Unavailable &&
                (
                    attempt.errorCode == "login_required" ||
                        attempt.errorCode == "bot_challenge" ||
                        attempt.message.contains("bot", ignoreCase = true) ||
                        attempt.message.contains("sign in", ignoreCase = true)
                    )
            if (needsVisitorRetry &&
                cachedVisitorData.isNullOrBlank() &&
                !attemptedVisitorIdFetch &&
                profileAuth == null
            ) {
                attemptedVisitorIdFetch = true
                val fetchedVisitor = fetchVisitorDataIfNeeded()
                if (!fetchedVisitor.isNullOrBlank()) {
                    attempt = attemptPlayerResolve(
                        profile = profile,
                        videoId = videoId,
                        quality = quality,
                        acceptCodecs = acceptCodecs,
                        authCreds = null,
                    )
                }
            }

            if (attempt is DirectInnerTubePlayerResult.Ready) {
                clearProfileCooldown(profile.cooldownKey)
                return@withContext attempt
            }
            if (attempt is DirectInnerTubePlayerResult.Unavailable) {
                if (attempt.errorCode == "live_stream") {
                    return@withContext attempt
                }
                // Stop hammering remaining profiles on an explicit network rate limit.
                if (attempt.errorCode == "http_429") {
                    return@withContext attempt
                }
            }
            bestFailure = pickMoreInformativeFailure(bestFailure, attempt)
        }

        bestFailure ?: DirectInnerTubePlayerResult.Unavailable(
            errorCode = "no_audio_format",
            message = "No direct unencrypted audio URL returned by InnerTube.",
        )
    }

    private suspend fun attemptPlayerResolve(
        profile: PlayerClientProfile,
        videoId: String,
        quality: String,
        acceptCodecs: String?,
        authCreds: YtmSessionCredentials? = null,
    ): DirectInnerTubePlayerResult = try {
        val body = buildJsonObject {
            putClientContext(profile)
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            if (profile.origin != null) {
                putJsonObject("playbackContext") {
                    putJsonObject("contentPlaybackContext") {
                        put("html5Preference", "HTML5_PREF_WANTS")
                    }
                }
            }
        }
        val root = postJsonWithProfile(
            url = profile.playerEndpoint,
            payload = body,
            profile = profile,
            authCreds = authCreds,
        )
        parsePlayerResponse(
            root = root,
            videoId = videoId,
            quality = quality,
            acceptCodecs = acceptCodecs,
            userAgent = profile.userAgent,
        )
    } catch (ce: CancellationException) {
        throw ce
    } catch (rl: InnerTubeRateLimitException) {
        markProfileCooldown(profile.cooldownKey, 120_000L)
        DirectInnerTubePlayerResult.Unavailable(
            errorCode = "http_429",
            message = "YouTube rate limited client profile ${profile.cooldownKey}.",
        )
    } catch (fb: InnerTubeForbiddenException) {
        markProfileCooldown(profile.cooldownKey, 60_000L)
        DirectInnerTubePlayerResult.Unavailable(
            errorCode = "http_403",
            message = "YouTube rejected client profile ${profile.cooldownKey}.",
        )
    } catch (io: IOException) {
        DirectInnerTubePlayerResult.NetworkFailure(
            io.message ?: "Unable to reach YouTube (${profile.clientName}).",
        )
    } catch (t: Throwable) {
        DirectInnerTubePlayerResult.Unavailable(
            errorCode = "innertube_error",
            message = t.message ?: "InnerTube playback error (${profile.clientName}).",
        )
    }

    private suspend fun fetchVisitorDataIfNeeded(): String? {
        cachedVisitorData?.takeIf { it.isNotBlank() }?.let { return it }
        val endpoints = listOf(
            "$BASE_URL/visitor_id?prettyPrint=false" to WEB_REMIX_PROFILE,
            "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false" to WEB_EMBEDDED_PROFILE,
        )
        for ((endpoint, profile) in endpoints) {
            val resolved = try {
                val body = buildJsonObject {
                    putClientContext(profile)
                }
                val root = postJsonWithProfile(
                    url = endpoint,
                    payload = body,
                    profile = profile,
                )
                val fromResponseContext = root["responseContext"]?.jsonObject
                    ?.get("visitorData")?.jsonPrimitive?.contentOrNull?.trim()
                val fromTopLevel = root["visitorData"]?.jsonPrimitive?.contentOrNull?.trim()
                fromResponseContext?.takeIf { it.isNotEmpty() }
                    ?: fromTopLevel?.takeIf { it.isNotEmpty() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (resolved != null) {
                cachedVisitorData = resolved
                return resolved
            }
        }
        return null
    }

    private fun pickMoreInformativeFailure(
        current: DirectInnerTubePlayerResult?,
        candidate: DirectInnerTubePlayerResult,
    ): DirectInnerTubePlayerResult {
        if (current == null) return candidate
        fun priority(result: DirectInnerTubePlayerResult): Int = when (result) {
            is DirectInnerTubePlayerResult.Ready -> 50
            is DirectInnerTubePlayerResult.CipherProtected -> 40
            is DirectInnerTubePlayerResult.Unavailable -> when (result.errorCode) {
                "login_required", "bot_challenge_detected", "bot_challenge" -> 35
                "no_audio_format", "innertube_error" -> 20
                else -> 30
            }
            is DirectInnerTubePlayerResult.NetworkFailure -> 10
        }
        return if (priority(candidate) > priority(current)) candidate else current
    }

    private fun buildSearchBody(query: String, params: String?): JsonObject = buildJsonObject {
        putContext()
        put("query", query)
        if (!params.isNullOrBlank()) {
            put("params", params)
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putContext() {
        putClientContext(WEB_REMIX_PROFILE)
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putClientContext(profile: PlayerClientProfile) {
        val isPlayerClient = profile != WEB_REMIX_PROFILE
        putJsonObject("context") {
            putJsonObject("client") {
                put("clientName", profile.clientName)
                put("clientVersion", profile.clientVersion)
                if (!isPlayerClient) {
                    put("platform", "DESKTOP")
                    put("originalUrl", ORIGIN)
                    val tz = TimeZone.getDefault()
                    put("timeZone", tz.id)
                    put("utcOffsetMinutes", tz.getOffset(System.currentTimeMillis()) / 60_000)
                    put("hl", locale)
                    put("gl", region)
                } else {
                    put("userAgent", profile.userAgent)
                    put("hl", "en")
                    put("gl", "US")
                }
                cachedVisitorData?.takeIf { it.isNotBlank() }?.let { put("visitorData", it) }
                profile.deviceMake?.let { put("deviceMake", it) }
                profile.deviceModel?.let { put("deviceModel", it) }
                profile.osName?.let { put("osName", it) }
                profile.osVersion?.let { put("osVersion", it) }
                profile.androidSdkVersion?.let { put("androidSdkVersion", it) }
            }
            if (!isPlayerClient) {
                putJsonObject("request") {
                    put("useSsl", true)
                }
                putJsonObject("user") {
                    put("lockedSafetyMode", false)
                }
            }
            profile.thirdPartyEmbedUrl?.let { embedUrl ->
                putJsonObject("thirdParty") {
                    put("embedUrl", embedUrl)
                }
            }
        }
    }

    private suspend fun postBrowseWithAuthFallback(
        url: String,
        payload: JsonObject,
    ): JsonObject {
        val creds = sessionProvider()
        if (creds != null) {
            try {
                return postJsonWithProfile(
                    url = url,
                    payload = payload,
                    profile = WEB_REMIX_PROFILE,
                    authCreds = creds,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: InnerTubeHttpException) {
                if (e.statusCode != 401 && e.statusCode != 403) throw e
            }
        }
        return postJsonWithProfile(url = url, payload = payload, profile = WEB_REMIX_PROFILE)
    }

    private suspend fun postJson(
        url: String,
        payload: JsonObject,
        allowAuth: Boolean = false,
    ): JsonObject {
        val creds = if (allowAuth) sessionProvider() else null
        return if (creds != null) {
            try {
                postJsonWithProfile(
                    url = url,
                    payload = payload,
                    profile = WEB_REMIX_PROFILE,
                    authCreds = creds,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: InnerTubeHttpException) {
                if (e.statusCode == 401 || e.statusCode == 403) {
                    postJsonWithProfile(url = url, payload = payload, profile = WEB_REMIX_PROFILE)
                } else {
                    throw e
                }
            }
        } else {
            postJsonWithProfile(url = url, payload = payload, profile = WEB_REMIX_PROFILE)
        }
    }

    private suspend fun postJsonWithProfile(
        url: String,
        payload: JsonObject,
        profile: PlayerClientProfile,
        authCreds: YtmSessionCredentials? = null,
    ): JsonObject {
        val requestBody = payload.toString().toRequestBody(JSON_MEDIA_TYPE)
        val requestBuilder = Request.Builder()
            .url(url)
            .post(requestBody)
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Accept", "application/json")
            .header("User-Agent", profile.userAgent)
            .header("X-YouTube-Client-Name", profile.headerClientId)
            .header("X-YouTube-Client-Version", profile.clientVersion)
        cachedVisitorData?.takeIf { it.isNotBlank() }?.let {
            requestBuilder.header("X-Goog-Visitor-Id", it)
        }
        profile.origin?.let { requestBuilder.header("Origin", it) }
        profile.xOrigin?.let { requestBuilder.header("X-Origin", it) }
        profile.referer?.let { requestBuilder.header("Referer", it) }
        if (authCreds != null && profile.clientName == "WEB_REMIX") {
            for ((k, v) in YtmAuthSigner.buildSignedHeaders(authCreds)) {
                requestBuilder.header(k, v)
            }
        } else if (profile.clientName == "WEB_REMIX") {
            requestBuilder.header("Cookie", CONSENT_COOKIE)
        }
        val request = requestBuilder.build()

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
                                when (resp.code) {
                                    429 -> cont.resumeWithException(
                                        InnerTubeRateLimitException(profile.clientName),
                                    )
                                    403 -> cont.resumeWithException(
                                        InnerTubeForbiddenException(profile.clientName),
                                    )
                                    else -> cont.resumeWithException(
                                        InnerTubeHttpException(resp.code, "InnerTube HTTP ${resp.code}"),
                                    )
                                }
                            }
                            return
                        }
                        try {
                            val parsed = json.parseToJsonElement(text).jsonObject
                            val respVisitor = parsed["responseContext"]?.jsonObject
                                ?.get("visitorData")?.jsonPrimitive?.contentOrNull?.trim()
                            if (!respVisitor.isNullOrEmpty()) {
                                cachedVisitorData = respVisitor
                            }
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
        includeMusicVideos: Boolean = false,
    ): SearchExecutionResult {
        val status = CatalogSyncStatus.LiveBackend(RESOLVER_VERSION)
        return when (category) {
            SearchCategory.SONGS, SearchCategory.YTDLP -> {
                val tracks = InnerTubeJsonParser.parseTracks(
                    root = root,
                    limit = limit,
                    includeVideos = includeMusicVideos,
                    audioFirstDedup = true,
                ).map { item ->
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
        userAgent: String? = null,
    ): DirectInnerTubePlayerResult {
        val playability = root["playabilityStatus"]?.jsonObject
        val status = playability?.get("status")?.jsonPrimitive?.contentOrNull?.uppercase()
        if (status != null && status != "OK") {
            val reason = InnerTubeJsonParser.extractText(playability["reason"])
                ?: InnerTubeJsonParser.extractText(playability["errorScreen"])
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
        val progressive = streamingData?.get("formats")?.jsonArray ?: JsonArray(emptyList())
        val audioFormats = adaptive.mapNotNull { it as? JsonObject }.filter { fmt ->
            fmt["mimeType"]?.jsonPrimitive?.contentOrNull?.lowercase()?.startsWith("audio/") == true
        }
        val progressiveAudioFormats = progressive.mapNotNull { it as? JsonObject }.filter { fmt ->
            val mime = fmt["mimeType"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            val hasAudioTrack = fmt.containsKey("audioChannels") ||
                fmt.containsKey("audioSampleRate") ||
                "mp4a" in mime ||
                "opus" in mime ||
                "vorbis" in mime ||
                mime.startsWith("audio/")
            hasAudioTrack
        }
        if (audioFormats.isEmpty() && progressiveAudioFormats.isEmpty()) {
            return DirectInnerTubePlayerResult.Unavailable(
                errorCode = "no_audio_format",
                message = "No audio-only format returned by InnerTube.",
            )
        }

        val direct = mutableListOf<JsonObject>()
        var sawCipherOrDrm = false
        fun collectDirectFormats(candidates: List<JsonObject>) {
            for (fmt in candidates) {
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
        }
        collectDirectFormats(audioFormats)
        if (direct.isEmpty()) {
            collectDirectFormats(progressiveAudioFormats)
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
        val baseMime = if (rawMime.startsWith("audio/")) rawMime.substringBefore(';').trim() else "audio/mp4"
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
                userAgent = userAgent,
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

    private data class PlayerClientProfile(
        val clientName: String,
        val clientVersion: String,
        val headerClientId: String,
        val playerEndpoint: String,
        val userAgent: String,
        val origin: String? = null,
        val referer: String? = null,
        val xOrigin: String? = null,
        val deviceMake: String? = null,
        val deviceModel: String? = null,
        val osName: String? = null,
        val osVersion: String? = null,
        val androidSdkVersion: Int? = null,
        val thirdPartyEmbedUrl: String? = null,
        val cooldownKey: String = clientName,
    )

    companion object {
        const val RESOLVER_VERSION = "innertube-direct/web_remix"
        private const val ORIGIN = "https://music.youtube.com"
        private const val YOUTUBE_ORIGIN = "https://www.youtube.com"
        private const val BASE_URL = "$ORIGIN/youtubei/v1"
        private const val YOUTUBE_PLAYER_URL = "$YOUTUBE_ORIGIN/youtubei/v1/player?prettyPrint=false"
        private const val CONSENT_COOKIE = "SOCS=CAISAiAD"
        private const val CLIENT_VERSION = "1.20261006.10.00"
        private const val WEB_REMIX_PLAYER_VERSION = "1.20260707.12.00"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private const val PLAYER_WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val VISIONOS_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        private const val IOS_PRODUCER_UA =
            "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        private const val TV_SAMSUNG_UA =
            "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1"
        private const val TV_COBALT_UA =
            "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"
        private const val WEB_EMBEDDED_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.5 Safari/605.1.15,gzip(gfe)"

        private val WEB_REMIX_PROFILE = PlayerClientProfile(
            clientName = "WEB_REMIX",
            clientVersion = CLIENT_VERSION,
            headerClientId = "67",
            playerEndpoint = "$BASE_URL/player?prettyPrint=false",
            userAgent = USER_AGENT,
            origin = ORIGIN,
            referer = ORIGIN,
            xOrigin = ORIGIN,
        )

        private val WEB_REMIX_PLAYER_PROFILE = PlayerClientProfile(
            clientName = "WEB_REMIX",
            clientVersion = WEB_REMIX_PLAYER_VERSION,
            headerClientId = "67",
            playerEndpoint = "$BASE_URL/player?prettyPrint=false",
            userAgent = PLAYER_WEB_UA,
            origin = ORIGIN,
            referer = "$ORIGIN/",
            xOrigin = ORIGIN,
            cooldownKey = "WEB_REMIX_PLAYER",
        )

        private val VISIONOS_PROFILE = PlayerClientProfile(
            clientName = "VISIONOS",
            clientVersion = "1.02",
            headerClientId = "101",
            playerEndpoint = YOUTUBE_PLAYER_URL,
            userAgent = VISIONOS_UA,
            origin = YOUTUBE_ORIGIN,
            deviceMake = "Apple",
            deviceModel = "RealityDevice17,1",
            osName = "visionOS",
            osVersion = "26.5.23O471",
        )

        private val IOS_PRODUCER_PROFILE = PlayerClientProfile(
            clientName = "IOS_PRODUCER",
            clientVersion = "0.147.945",
            headerClientId = "92",
            playerEndpoint = YOUTUBE_PLAYER_URL,
            userAgent = IOS_PRODUCER_UA,
            origin = YOUTUBE_ORIGIN,
            deviceMake = "Apple",
            deviceModel = "iPhone16,2",
            osName = "iPhone",
            osVersion = "18.3.2.22D82",
        )

        private val TV_SAMSUNG_PROFILE = PlayerClientProfile(
            clientName = "TVHTML5",
            clientVersion = "5.20260707",
            headerClientId = "7",
            playerEndpoint = YOUTUBE_PLAYER_URL,
            userAgent = TV_SAMSUNG_UA,
            origin = YOUTUBE_ORIGIN,
            referer = "$YOUTUBE_ORIGIN/",
            xOrigin = YOUTUBE_ORIGIN,
            deviceMake = "Samsung",
            deviceModel = "UKS9800",
            osName = "Tizen",
            osVersion = "2.4.0",
            cooldownKey = "TV_SAMSUNG",
        )

        private val TV_COBALT_PROFILE = PlayerClientProfile(
            clientName = "TVHTML5",
            clientVersion = "5.20260707",
            headerClientId = "7",
            playerEndpoint = YOUTUBE_PLAYER_URL,
            userAgent = TV_COBALT_UA,
            origin = YOUTUBE_ORIGIN,
            referer = "$YOUTUBE_ORIGIN/",
            xOrigin = YOUTUBE_ORIGIN,
            cooldownKey = "TV_COBALT",
        )

        private val WEB_EMBEDDED_PROFILE = PlayerClientProfile(
            clientName = "WEB_EMBEDDED_PLAYER",
            clientVersion = "2.20260708.00.00",
            headerClientId = "56",
            playerEndpoint = YOUTUBE_PLAYER_URL,
            userAgent = WEB_EMBEDDED_UA,
            origin = YOUTUBE_ORIGIN,
            referer = "$YOUTUBE_ORIGIN/",
            xOrigin = YOUTUBE_ORIGIN,
            thirdPartyEmbedUrl = "$YOUTUBE_ORIGIN/",
        )

        private val profileCooldowns = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private const val DEFAULT_COOLDOWN_MS = 60_000L

        fun markProfileCooldown(clientName: String, durationMs: Long = DEFAULT_COOLDOWN_MS) {
            profileCooldowns[clientName] = System.currentTimeMillis() + durationMs
        }

        fun isProfileCooledDown(clientName: String): Boolean {
            val expiry = profileCooldowns[clientName] ?: return false
            if (System.currentTimeMillis() >= expiry) {
                profileCooldowns.remove(clientName)
                return false
            }
            return true
        }

        fun clearProfileCooldown(clientName: String) {
            profileCooldowns.remove(clientName)
        }

        private val PLAYER_CLIENT_PROFILES = listOf(
            VISIONOS_PROFILE,
            IOS_PRODUCER_PROFILE,
            TV_SAMSUNG_PROFILE,
            WEB_EMBEDDED_PROFILE,
            TV_COBALT_PROFILE,
            WEB_REMIX_PLAYER_PROFILE,
        )

        private const val PARAMS_SONGS = "EgWKAQIIAWoKEAkQBRAKEAMQBA=="
        private const val PARAMS_ALBUMS = "EgWKAQIYAWoKEAkQChAFEAMQBA=="
        private const val PARAMS_ARTISTS = "EgWKAQIgAWoKEAkQChAFEAMQBA=="
        private const val PARAMS_PLAYLISTS = "EgeKAQQoAEABagoQAxAEEAoQCRAF"

        internal val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(10, TimeUnit.SECONDS)
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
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
