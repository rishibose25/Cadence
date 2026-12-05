package com.example.data.remote

import com.example.R
import com.example.playback.AuthorizedPlaybackUriRegistry
import com.example.playback.AuthorizedStreamDescriptor
import com.example.playback.PlaybackUriValidator
import com.example.ui.model.FeaturedSectionKind
import com.example.ui.model.SearchCategory
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiArtist
import com.example.ui.model.UiFeaturedSection
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import com.example.ui.model.UiTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder

data class PublicCatalogSearchResult(
    val tracks: List<UiTrack> = emptyList(),
    val albums: List<UiAlbum> = emptyList(),
    val artists: List<UiArtist> = emptyList(),
    val playlists: List<UiPlaylist> = emptyList(),
)

/**
 * Official zero-key public music catalog client combining:
 * 1. Audius Public REST API (https://api.audius.co/v1/) for artist-authorized full-length HTTPS audio streaming.
 * 2. iTunes Search & Lookup API (https://itunes.apple.com/) for mainstream music metadata and authorized HTTPS AAC previews,
 *    plus public podcast show directory lookup with publisher RSS feed URLs.
 *
 * Strictly separate from YouTube Data API v3 (which stays on the Python backend and is metadata-only).
 */
class PublicMusicCatalogClient(
    private val httpClient: OkHttpClient = BackendClientFactory.sharedOkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun search(
        query: String,
        category: SearchCategory,
    ): PublicCatalogSearchResult = coroutineScope {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@coroutineScope PublicCatalogSearchResult()

        when (category) {
            SearchCategory.SONGS -> {
                val audiusDeferred = async { runCatching { searchAudiusTracks(trimmed, limit = 14) }.getOrNull() }
                val itunesDeferred = async { runCatching { searchItunesSongs(trimmed, limit = 18) }.getOrNull() }
                val audiusTracks = audiusDeferred.await()
                val itunesTracks = itunesDeferred.await()
                if (audiusTracks == null && itunesTracks == null) {
                    throw IOException("Public music catalog services unreachable.")
                }
                val merged = interleaveAndDedupeTracks(
                    primary = itunesTracks.orEmpty(),
                    secondary = audiusTracks.orEmpty(),
                )
                PublicCatalogSearchResult(tracks = merged)
            }

            SearchCategory.ALBUMS -> {
                val albums = searchItunesAlbums(trimmed, limit = 18)
                PublicCatalogSearchResult(albums = albums)
            }

            SearchCategory.ARTISTS -> {
                val audiusDeferred = async { runCatching { searchAudiusArtists(trimmed, limit = 10) }.getOrNull() }
                val itunesDeferred = async { runCatching { searchItunesArtists(trimmed, limit = 12) }.getOrNull() }
                val audiusArtists = audiusDeferred.await()
                val itunesArtists = itunesDeferred.await()
                if (audiusArtists == null && itunesArtists == null) {
                    throw IOException("Public music catalog services unreachable.")
                }
                val combined = (itunesArtists.orEmpty() + audiusArtists.orEmpty()).distinctBy { it.id }
                PublicCatalogSearchResult(artists = combined)
            }

            SearchCategory.PLAYLISTS -> {
                val playlists = searchAudiusPlaylists(trimmed, limit = 14)
                PublicCatalogSearchResult(playlists = playlists)
            }
        }
    }

    suspend fun fetchQuickPicks(limit: Int = 16): List<UiTrack> = coroutineScope {
        val audiusDeferred = async { runCatching { fetchAudiusTrendingTracks(limit = limit) }.getOrNull() }
        val itunesDeferred = async { runCatching { searchItunesSongs("electronic chill indie", limit = 10) }.getOrNull() }
        val audius = audiusDeferred.await()
        val itunes = itunesDeferred.await()
        if (audius == null && itunes == null) {
            throw IOException("Public music catalog services unreachable.")
        }
        interleaveAndDedupeTracks(
            primary = audius.orEmpty(),
            secondary = itunes.orEmpty(),
        ).take(limit)
    }

    suspend fun fetchFeaturedSections(limitPerSection: Int = 10): List<UiFeaturedSection> = coroutineScope {
        val playlistsDeferred = async { runCatching { fetchAudiusTrendingPlaylists(limit = limitPerSection) }.getOrNull() }
        val albumsDeferred = async { runCatching { searchItunesAlbums("synthwave jazz indie", limit = limitPerSection) }.getOrNull() }
        val tracksDeferred = async { runCatching { fetchAudiusTrendingTracks(limit = limitPerSection) }.getOrNull() }

        val playlists = playlistsDeferred.await()
        val albums = albumsDeferred.await()
        val tracks = tracksDeferred.await()
        if (playlists == null && albums == null && tracks == null) {
            throw IOException("Public music catalog services unreachable.")
        }

        buildList {
            if (!playlists.isNullOrEmpty()) {
                add(
                    UiFeaturedSection(
                        id = "featured_audius_playlists",
                        title = "Trending playlists",
                        kind = FeaturedSectionKind.PLAYLISTS,
                        playlists = playlists,
                    ),
                )
            }
            if (!albums.isNullOrEmpty()) {
                add(
                    UiFeaturedSection(
                        id = "featured_public_albums",
                        title = "Featured releases",
                        kind = FeaturedSectionKind.ALBUMS,
                        albums = albums,
                    ),
                )
            }
            if (!tracks.isNullOrEmpty()) {
                add(
                    UiFeaturedSection(
                        id = "featured_audius_tracks",
                        title = "Full-length streams",
                        kind = FeaturedSectionKind.TRACKS,
                        tracks = tracks,
                    ),
                )
            }
        }
    }

    suspend fun fetchAlbumDetail(albumId: String): UiAlbum {
        val rawId = albumId.removePrefix("itunes_alb:")
        val url = "$ITUNES_BASE_URL/lookup?id=${encode(rawId)}&entity=song&limit=50"
        val body = executeGet(url)
        return parseItunesAlbumDetailJson(body, albumId)
            ?: throw IOException("Album $albumId not found.")
    }

    suspend fun fetchArtistDetail(artistId: String): Pair<UiArtist, List<UiArtist>> {
        return when {
            artistId.startsWith("audius_artist:") -> {
                val rawId = artistId.removePrefix("audius_artist:")
                val userUrl = "$AUDIUS_BASE_URL/users/${encode(rawId)}?app_name=$AUDIUS_APP_NAME"
                val tracksUrl = "$AUDIUS_BASE_URL/users/${encode(rawId)}/tracks?limit=20&app_name=$AUDIUS_APP_NAME"
                coroutineScope {
                    val userDeferred = async { runCatching { executeGet(userUrl) }.getOrNull() }
                    val tracksDeferred = async { executeGet(tracksUrl) }
                    val tracks = parseAudiusTracksJson(tracksDeferred.await())
                    val artist = userDeferred.await()?.let { parseAudiusSingleArtistJson(it, tracks) }
                        ?: UiArtist(
                            id = artistId,
                            name = tracks.firstOrNull()?.artistName ?: "Artist",
                            monthlyListenersLabel = "Audius · Full Streams",
                            artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                            artworkUrl = tracks.firstOrNull()?.artworkUrl,
                            topTracks = tracks,
                            albums = emptyList(),
                            relatedArtistIds = emptyList(),
                        )
                    artist to emptyList()
                }
            }

            artistId.startsWith("itunes_art:") -> {
                val rawId = artistId.removePrefix("itunes_art:")
                coroutineScope {
                    val songsDeferred = async {
                        executeGet("$ITUNES_BASE_URL/lookup?id=${encode(rawId)}&entity=song&limit=20")
                    }
                    val albumsDeferred = async {
                        runCatching {
                            executeGet("$ITUNES_BASE_URL/lookup?id=${encode(rawId)}&entity=album&limit=12")
                        }.getOrNull()
                    }
                    val songsBody = songsDeferred.await()
                    val albumsBody = albumsDeferred.await()
                    val artist = parseItunesArtistDetailJson(songsBody, albumsBody, artistId)
                        ?: throw IOException("Artist $artistId not found.")
                    artist to emptyList()
                }
            }

            else -> throw IOException("Unsupported public artist ID: $artistId")
        }
    }

    suspend fun fetchAudiusPlaylistTracks(playlistId: String): List<UiTrack> {
        val rawId = playlistId.removePrefix("audius_pl:")
        val url = "$AUDIUS_BASE_URL/playlists/${encode(rawId)}/tracks?app_name=$AUDIUS_APP_NAME"
        return parseAudiusTracksJson(executeGet(url))
    }

    suspend fun lookupItunesTrackPreview(rawTrackId: String): AuthorizedStreamDescriptor? {
        val cleanId = rawTrackId.removePrefix("itunes:").trim()
        if (cleanId.isEmpty()) return null
        val url = "$ITUNES_BASE_URL/lookup?id=${encode(cleanId)}"
        val body = executeGet(url)
        val tracks = parseItunesSongsJson(body)
        val match = tracks.firstOrNull { it.id == "itunes:$cleanId" } ?: tracks.firstOrNull() ?: return null
        return AuthorizedPlaybackUriRegistry.get(match.id)
    }

    suspend fun fetchRadioQueue(
        seedTrackId: String,
        seedArtistName: String? = null,
        limit: Int = 20,
    ): List<UiTrack> {
        val query = seedArtistName?.trim()?.takeIf { it.isNotEmpty() } ?: "ambient electronic indie"
        val result = search(query = query, category = SearchCategory.SONGS)
        return result.tracks.filterNot { it.id == seedTrackId }.take(limit)
    }

    suspend fun searchPodcasts(query: String, limit: Int = 15): Pair<List<UiPodcastShow>, List<UiPodcastEpisode>> {
        val url = "$ITUNES_BASE_URL/search?term=${encode(query.trim())}&media=podcast&entity=podcast&limit=$limit"
        val body = executeGet(url)
        val shows = parseItunesPodcastShowsJson(body)
        // Hydrate a few latest episodes from the top show's publisher RSS feed when available
        val topFeed = shows.firstOrNull()?.description?.substringAfter("RSS: ", "")?.trim()
            ?.takeIf { it.startsWith("https://") }
        val episodes = if (!topFeed.isNullOrBlank()) {
            runCatching { fetchRssPodcastFeed(topFeed, limit = 8).second }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        return shows to episodes
    }

    suspend fun fetchRssPodcastFeed(
        feedUrl: String,
        limit: Int = 30,
    ): Pair<UiPodcastShow, List<UiPodcastEpisode>> {
        val safeFeedUrl = PlaybackUriValidator.validatePublicHttpsAudioUri(feedUrl)
        val xml = executeGet(safeFeedUrl, acceptHeader = "application/rss+xml, application/xml, text/xml")
        return parseRssPodcastFeedXml(xml = xml, feedUrl = safeFeedUrl, limit = limit)
    }

    private suspend fun searchAudiusTracks(query: String, limit: Int): List<UiTrack> {
        val url = "$AUDIUS_BASE_URL/tracks/search?query=${encode(query)}&limit=$limit&app_name=$AUDIUS_APP_NAME"
        return parseAudiusTracksJson(executeGet(url))
    }

    private suspend fun fetchAudiusTrendingTracks(limit: Int): List<UiTrack> {
        val url = "$AUDIUS_BASE_URL/tracks/trending?limit=$limit&app_name=$AUDIUS_APP_NAME"
        return parseAudiusTracksJson(executeGet(url))
    }

    private suspend fun searchAudiusArtists(query: String, limit: Int): List<UiArtist> {
        val url = "$AUDIUS_BASE_URL/users/search?query=${encode(query)}&limit=$limit&app_name=$AUDIUS_APP_NAME"
        return parseAudiusArtistsJson(executeGet(url))
    }

    private suspend fun searchAudiusPlaylists(query: String, limit: Int): List<UiPlaylist> {
        val url = "$AUDIUS_BASE_URL/playlists/search?query=${encode(query)}&limit=$limit&app_name=$AUDIUS_APP_NAME"
        val playlists = parseAudiusPlaylistsJson(executeGet(url))
        return hydrateFirstAudiusPlaylists(playlists)
    }

    private suspend fun fetchAudiusTrendingPlaylists(limit: Int): List<UiPlaylist> {
        val url = "$AUDIUS_BASE_URL/playlists/trending?limit=$limit&app_name=$AUDIUS_APP_NAME"
        val playlists = parseAudiusPlaylistsJson(executeGet(url))
        return hydrateFirstAudiusPlaylists(playlists)
    }

    private suspend fun hydrateFirstAudiusPlaylists(playlists: List<UiPlaylist>): List<UiPlaylist> = coroutineScope {
        playlists.mapIndexed { idx, playlist ->
            if (idx < 4 && playlist.tracks.isEmpty()) {
                async {
                    val tracks = runCatching { fetchAudiusPlaylistTracks(playlist.id) }.getOrDefault(emptyList())
                    playlist.copy(tracks = tracks)
                }
            } else {
                async { playlist }
            }
        }.map { it.await() }
    }

    private suspend fun searchItunesSongs(query: String, limit: Int): List<UiTrack> {
        val url = "$ITUNES_BASE_URL/search?term=${encode(query)}&media=music&entity=song&limit=$limit"
        return parseItunesSongsJson(executeGet(url))
    }

    private suspend fun searchItunesAlbums(query: String, limit: Int): List<UiAlbum> {
        val url = "$ITUNES_BASE_URL/search?term=${encode(query)}&media=music&entity=album&limit=$limit"
        return parseItunesAlbumsJson(executeGet(url))
    }

    private suspend fun searchItunesArtists(query: String, limit: Int): List<UiArtist> {
        val url = "$ITUNES_BASE_URL/search?term=${encode(query)}&media=music&entity=musicArtist&limit=$limit"
        return parseItunesArtistsJson(executeGet(url))
    }

    private suspend fun executeGet(
        url: String,
        acceptHeader: String = "application/json",
    ): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("Accept", acceptHeader)
            .header("User-Agent", "CadenceAndroid/0.1.0")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} from ${request.url.host}")
            }
            response.body?.string() ?: throw IOException("Empty response body from ${request.url.host}")
        }
    }

    internal fun parseAudiusTracksJson(rawJson: String): List<UiTrack> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val data = root["data"]?.safeArray() ?: return emptyList()
        return data.mapNotNull { elem ->
            val obj = elem.safeObject() ?: return@mapNotNull null
            if (obj["is_streamable"]?.jsonPrimitive?.booleanOrNull == false) return@mapNotNull null
            val rawId = obj["id"]?.str()?.trim().orEmpty()
            val title = obj["title"]?.str()?.trim().orEmpty()
            if (rawId.isEmpty() || title.isEmpty()) return@mapNotNull null

            val user = obj["user"]?.safeObject()
            val artistRawId = user?.get("id")?.str()?.trim().orEmpty()
            val artistName = user?.get("name")?.str()?.trim().orEmpty().ifBlank { "Audius Artist" }
            val durationSec = obj["duration"]?.jsonPrimitive?.intOrNull
                ?: obj["duration"]?.jsonPrimitive?.doubleOrNull?.toInt()
                ?: 0
            val artworkObj = obj["artwork"]?.safeObject()
            val artworkUrl = upgradeToHttps(
                artworkObj?.get("480x480")?.str()
                    ?: artworkObj?.get("1000x1000")?.str()
                    ?: artworkObj?.get("150x150")?.str(),
            )
            val genre = obj["genre"]?.str()?.trim().orEmpty()
            val trackId = "audius:$rawId"
            val streamUri = buildAudiusStreamUri(rawId)

            AuthorizedPlaybackUriRegistry.register(
                AuthorizedStreamDescriptor(
                    trackId = trackId,
                    playbackUri = streamUri,
                    qualityLabel = "Audius · Full Stream",
                    codec = "mp3",
                    mimeType = "audio/mpeg",
                    bitrateKbps = 320,
                    offlinePermitted = false,
                ),
            )

            UiTrack(
                id = trackId,
                title = title,
                artistId = if (artistRawId.isNotEmpty()) "audius_artist:$artistRawId" else "audius_artist_unknown",
                artistName = artistName,
                albumId = "audius_single:$rawId",
                albumTitle = genre.ifBlank { "Audius Single" },
                durationSeconds = durationSec.coerceAtLeast(0),
                artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
                artworkUrl = artworkUrl,
                year = extractYear(obj["release_date"]?.str()),
                qualityLabel = "Audius · Full",
                credits = obj["description"]?.str()?.trim().orEmpty(),
            )
        }
    }

    internal fun parseAudiusArtistsJson(rawJson: String): List<UiArtist> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val data = root["data"]?.safeArray() ?: return emptyList()
        return data.mapNotNull { elem ->
            val obj = elem.safeObject() ?: return@mapNotNull null
            val rawId = obj["id"]?.str()?.trim().orEmpty()
            val name = obj["name"]?.str()?.trim().orEmpty()
            if (rawId.isEmpty() || name.isEmpty()) return@mapNotNull null
            val picObj = obj["profile_picture"]?.safeObject()
            val artworkUrl = upgradeToHttps(
                picObj?.get("480x480")?.str()
                    ?: picObj?.get("1000x1000")?.str()
                    ?: picObj?.get("150x150")?.str(),
            )
            val followers = obj["follower_count"]?.jsonPrimitive?.intOrNull ?: 0
            val label = if (followers > 0) {
                "${formatCompactCount(followers)} followers · Audius"
            } else {
                "Audius Artist"
            }
            UiArtist(
                id = "audius_artist:$rawId",
                name = name,
                monthlyListenersLabel = label,
                artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                artworkUrl = artworkUrl,
                description = obj["bio"]?.str()?.trim(),
                topTracks = emptyList(),
                albums = emptyList(),
                relatedArtistIds = emptyList(),
            )
        }
    }

    internal fun parseAudiusSingleArtistJson(rawJson: String, tracks: List<UiTrack>): UiArtist? {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val obj = root["data"]?.safeObject() ?: return null
        val rawId = obj["id"]?.str()?.trim().orEmpty()
        val name = obj["name"]?.str()?.trim().orEmpty()
        if (rawId.isEmpty() || name.isEmpty()) return null
        val picObj = obj["profile_picture"]?.safeObject()
        val artworkUrl = upgradeToHttps(
            picObj?.get("480x480")?.str()
                ?: picObj?.get("1000x1000")?.str()
                ?: picObj?.get("150x150")?.str(),
        )
        val followers = obj["follower_count"]?.jsonPrimitive?.intOrNull ?: 0
        return UiArtist(
            id = "audius_artist:$rawId",
            name = name,
            monthlyListenersLabel = if (followers > 0) {
                "${formatCompactCount(followers)} followers · Audius"
            } else {
                "Audius · Full Streams"
            },
            artworkRes = R.drawable.img_album_velvet_static_1795789382118,
            artworkUrl = artworkUrl,
            description = obj["bio"]?.str()?.trim(),
            topTracks = tracks,
            albums = emptyList(),
            relatedArtistIds = emptyList(),
        )
    }

    internal fun parseAudiusPlaylistsJson(rawJson: String): List<UiPlaylist> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val data = root["data"]?.safeArray() ?: return emptyList()
        return data.mapNotNull { elem ->
            val obj = elem.safeObject() ?: return@mapNotNull null
            val rawId = obj["id"]?.str()?.trim().orEmpty()
            val name = obj["playlist_name"]?.str()?.trim().orEmpty()
            if (rawId.isEmpty() || name.isEmpty()) return@mapNotNull null
            val user = obj["user"]?.safeObject()
            val creator = user?.get("name")?.str()?.trim().orEmpty().ifBlank { "Audius" }
            val artObj = obj["artwork"]?.safeObject()
            val artworkUrl = upgradeToHttps(
                artObj?.get("480x480")?.str()
                    ?: artObj?.get("1000x1000")?.str()
                    ?: artObj?.get("150x150")?.str(),
            )
            UiPlaylist(
                id = "audius_pl:$rawId",
                title = name,
                subtitle = "$creator · Audius",
                artworkRes = R.drawable.img_album_abyssal_bloom_1795789384016,
                artworkUrl = artworkUrl,
                tracks = emptyList(),
            )
        }
    }

    internal fun parseItunesSongsJson(rawJson: String): List<UiTrack> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val results = root["results"]?.safeArray() ?: return emptyList()
        return results.mapNotNull { elem ->
            val obj = elem.safeObject() ?: return@mapNotNull null
            val wrapperType = obj["wrapperType"]?.str().orEmpty()
            val kind = obj["kind"]?.str().orEmpty()
            if (wrapperType != "track" || (kind.isNotEmpty() && kind != "song")) return@mapNotNull null

            val rawTrackId = obj["trackId"]?.jsonPrimitive?.longOrNull?.toString().orEmpty()
            val title = obj["trackName"]?.str()?.trim().orEmpty()
            val previewUrl = upgradeToHttps(obj["previewUrl"]?.str())
            if (rawTrackId.isEmpty() || title.isEmpty() || previewUrl.isNullOrBlank()) return@mapNotNull null

            val artistRawId = obj["artistId"]?.jsonPrimitive?.longOrNull?.toString()
            val artistName = obj["artistName"]?.str()?.trim().orEmpty().ifBlank { "Unknown Artist" }
            val albumRawId = obj["collectionId"]?.jsonPrimitive?.longOrNull?.toString()
            val albumTitle = obj["collectionName"]?.str()?.trim().orEmpty().ifBlank { "Single" }
            val durationMs = obj["trackTimeMillis"]?.jsonPrimitive?.longOrNull ?: 0L
            val durationSec = (durationMs / 1000L).toInt().coerceAtLeast(30)
            val artworkUrl = upgradeItunesArtwork(obj["artworkUrl100"]?.str() ?: obj["artworkUrl60"]?.str())
            val trackNumber = obj["trackNumber"]?.jsonPrimitive?.intOrNull ?: 1
            val isExplicit = obj["trackExplicitness"]?.str()?.equals("explicit", ignoreCase = true) == true
            val trackId = "itunes:$rawTrackId"

            AuthorizedPlaybackUriRegistry.register(
                AuthorizedStreamDescriptor(
                    trackId = trackId,
                    playbackUri = previewUrl,
                    qualityLabel = "AAC · Preview",
                    codec = "aac",
                    mimeType = "audio/mp4",
                    bitrateKbps = 256,
                    offlinePermitted = false,
                ),
            )

            UiTrack(
                id = trackId,
                title = title,
                artistId = artistRawId?.let { "itunes_art:$it" } ?: "itunes_art_unknown",
                artistName = artistName,
                albumId = albumRawId?.let { "itunes_alb:$it" } ?: "itunes_alb_unknown",
                albumTitle = albumTitle,
                durationSeconds = durationSec,
                artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
                artworkUrl = artworkUrl,
                trackNumber = trackNumber,
                year = extractYear(obj["releaseDate"]?.str()),
                qualityLabel = "AAC · Preview",
                credits = obj["primaryGenreName"]?.str()?.trim().orEmpty(),
                isExplicit = isExplicit,
            )
        }
    }

    internal fun parseItunesAlbumsJson(rawJson: String): List<UiAlbum> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val results = root["results"]?.safeArray() ?: return emptyList()
        return results.mapNotNull { elem ->
            val obj = elem.safeObject() ?: return@mapNotNull null
            val rawId = obj["collectionId"]?.jsonPrimitive?.longOrNull?.toString().orEmpty()
            val title = obj["collectionName"]?.str()?.trim().orEmpty()
            if (rawId.isEmpty() || title.isEmpty()) return@mapNotNull null
            val artistRawId = obj["artistId"]?.jsonPrimitive?.longOrNull?.toString()
            val artistName = obj["artistName"]?.str()?.trim().orEmpty().ifBlank { "Various Artists" }
            val artworkUrl = upgradeItunesArtwork(obj["artworkUrl100"]?.str() ?: obj["artworkUrl60"]?.str())
            UiAlbum(
                id = "itunes_alb:$rawId",
                title = title,
                artistId = artistRawId?.let { "itunes_art:$it" } ?: "itunes_art_unknown",
                artistName = artistName,
                year = extractYear(obj["releaseDate"]?.str()),
                artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
                artworkUrl = artworkUrl,
                description = obj["primaryGenreName"]?.str()?.trim(),
                tracks = emptyList(),
            )
        }
    }

    internal fun parseItunesArtistsJson(rawJson: String): List<UiArtist> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val results = root["results"]?.safeArray() ?: return emptyList()
        return results.mapNotNull { elem ->
            val obj = elem.safeObject() ?: return@mapNotNull null
            val rawId = obj["artistId"]?.jsonPrimitive?.longOrNull?.toString().orEmpty()
            val name = obj["artistName"]?.str()?.trim().orEmpty()
            if (rawId.isEmpty() || name.isEmpty()) return@mapNotNull null
            val genre = obj["primaryGenreName"]?.str()?.trim().orEmpty()
            UiArtist(
                id = "itunes_art:$rawId",
                name = name,
                monthlyListenersLabel = genre.ifBlank { "Music Artist" },
                artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                artworkUrl = null,
                topTracks = emptyList(),
                albums = emptyList(),
                relatedArtistIds = emptyList(),
            )
        }
    }

    internal fun parseItunesAlbumDetailJson(rawJson: String, albumId: String): UiAlbum? {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val results = root["results"]?.safeArray() ?: return null
        val collectionObj = results.firstOrNull { it.safeObject()?.get("wrapperType")?.str() == "collection" }
            ?.safeObject()
        val tracks = parseItunesSongsJson(rawJson)
        if (collectionObj == null && tracks.isEmpty()) return null
        val title = collectionObj?.get("collectionName")?.str()?.trim()
            ?: tracks.firstOrNull()?.albumTitle
            ?: return null
        val artistRawId = collectionObj?.get("artistId")?.jsonPrimitive?.longOrNull?.toString()
        val artistName = collectionObj?.get("artistName")?.str()?.trim()
            ?: tracks.firstOrNull()?.artistName
            ?: "Various Artists"
        val artworkUrl = upgradeItunesArtwork(
            collectionObj?.get("artworkUrl100")?.str()
                ?: tracks.firstOrNull()?.artworkUrl,
        )
        return UiAlbum(
            id = albumId,
            title = title,
            artistId = artistRawId?.let { "itunes_art:$it" } ?: tracks.firstOrNull()?.artistId ?: "itunes_art_unknown",
            artistName = artistName,
            year = extractYear(collectionObj?.get("releaseDate")?.str()),
            artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
            artworkUrl = artworkUrl,
            description = collectionObj?.get("copyright")?.str()?.trim()
                ?: collectionObj?.get("primaryGenreName")?.str()?.trim(),
            tracks = tracks.mapIndexed { idx, track ->
                track.copy(albumId = albumId, albumTitle = title, trackNumber = idx + 1)
            },
        )
    }

    internal fun parseItunesArtistDetailJson(
        songsJson: String,
        albumsJson: String?,
        artistId: String,
    ): UiArtist? {
        val root = json.parseToJsonElement(songsJson).jsonObject
        val results = root["results"]?.safeArray() ?: return null
        val artistObj = results.firstOrNull { it.safeObject()?.get("wrapperType")?.str() == "artist" }
            ?.safeObject()
        val topTracks = parseItunesSongsJson(songsJson)
        val albums = albumsJson?.let { raw ->
            val albumResults = json.parseToJsonElement(raw).jsonObject["results"]?.safeArray().orEmpty()
            albumResults.mapNotNull { elem ->
                val obj = elem.safeObject() ?: return@mapNotNull null
                if (obj["wrapperType"]?.str() != "collection") return@mapNotNull null
                val rawColId = obj["collectionId"]?.jsonPrimitive?.longOrNull?.toString().orEmpty()
                val title = obj["collectionName"]?.str()?.trim().orEmpty()
                if (rawColId.isEmpty() || title.isEmpty()) return@mapNotNull null
                UiAlbum(
                    id = "itunes_alb:$rawColId",
                    title = title,
                    artistId = artistId,
                    artistName = obj["artistName"]?.str()?.trim().orEmpty(),
                    year = extractYear(obj["releaseDate"]?.str()),
                    artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
                    artworkUrl = upgradeItunesArtwork(obj["artworkUrl100"]?.str()),
                    tracks = emptyList(),
                )
            }
        }.orEmpty()

        val name = artistObj?.get("artistName")?.str()?.trim()
            ?: topTracks.firstOrNull()?.artistName
            ?: return null
        val genre = artistObj?.get("primaryGenreName")?.str()?.trim().orEmpty()
        return UiArtist(
            id = artistId,
            name = name,
            monthlyListenersLabel = genre.ifBlank { "Music Artist" },
            artworkRes = R.drawable.img_album_velvet_static_1795789382118,
            artworkUrl = topTracks.firstOrNull()?.artworkUrl ?: albums.firstOrNull()?.artworkUrl,
            topTracks = topTracks,
            albums = albums,
            relatedArtistIds = emptyList(),
        )
    }

    internal fun parseItunesPodcastShowsJson(rawJson: String): List<UiPodcastShow> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val results = root["results"]?.safeArray() ?: return emptyList()
        return results.mapNotNull { elem ->
            val obj = elem.safeObject() ?: return@mapNotNull null
            val rawId = obj["collectionId"]?.jsonPrimitive?.longOrNull?.toString().orEmpty()
            val title = obj["collectionName"]?.str()?.trim().orEmpty()
            if (rawId.isEmpty() || title.isEmpty()) return@mapNotNull null
            val feedUrl = upgradeToHttps(obj["feedUrl"]?.str())
            val artworkUrl = upgradeItunesArtwork(obj["artworkUrl600"]?.str() ?: obj["artworkUrl100"]?.str())
            UiPodcastShow(
                id = "rss_show:$rawId",
                title = title,
                host = obj["artistName"]?.str()?.trim().orEmpty().ifBlank { "Podcast" },
                artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                artworkUrl = artworkUrl,
                description = feedUrl?.let { "RSS: $it" },
                episodeCount = obj["trackCount"]?.jsonPrimitive?.intOrNull ?: 0,
            )
        }
    }

    internal fun parseRssPodcastFeedXml(
        xml: String,
        feedUrl: String,
        limit: Int = 30,
    ): Pair<UiPodcastShow, List<UiPodcastEpisode>> {
        val channelTitle = extractXmlTag(xml, "title") ?: "Podcast"
        val channelAuthor = extractXmlTag(xml, "itunes:author")
            ?: extractXmlTag(xml, "author")
            ?: "Publisher Feed"
        val channelDesc = stripHtmlTags(extractXmlTag(xml, "description").orEmpty())
        val channelArt = Regex("""<itunes:image[^>]+href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(xml)?.groupValues?.getOrNull(1)?.let(::upgradeToHttps)

        val showHash = feedUrl.hashCode().toUInt().toString(16)
        val showId = "rss:$showHash"
        val itemRegex = Regex("""<item\b[^>]*>(.*?)</item>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val enclosureRegex = Regex("""<enclosure\b([^>]+)/?>""", RegexOption.IGNORE_CASE)
        val urlAttrRegex = Regex("""url=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val typeAttrRegex = Regex("""type=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        val episodes = itemRegex.findAll(xml).take(limit).mapIndexedNotNull { idx, match ->
            val block = match.groupValues[1]
            val encMatch = enclosureRegex.find(block) ?: return@mapIndexedNotNull null
            val attrs = encMatch.groupValues[1]
            val audioUrl = upgradeToHttps(urlAttrRegex.find(attrs)?.groupValues?.getOrNull(1))
                ?: return@mapIndexedNotNull null
            val mimeType = typeAttrRegex.find(attrs)?.groupValues?.getOrNull(1)?.lowercase() ?: "audio/mpeg"
            if (!mimeType.startsWith("audio/")) return@mapIndexedNotNull null
            if (runCatching { PlaybackUriValidator.validatePublicHttpsAudioUri(audioUrl) }.isFailure) {
                return@mapIndexedNotNull null
            }

            val epTitle = extractXmlTag(block, "title") ?: "Episode ${idx + 1}"
            val epDesc = stripHtmlTags(extractXmlTag(block, "description").orEmpty()).take(400)
            val pubDate = extractXmlTag(block, "pubDate")?.take(16)
            val durationSec = parseItunesDurationSeconds(extractXmlTag(block, "itunes:duration"))
            val epId = "rss_ep:${showHash}_${idx}_${audioUrl.hashCode().toUInt().toString(16)}"

            AuthorizedPlaybackUriRegistry.register(
                AuthorizedStreamDescriptor(
                    trackId = epId,
                    playbackUri = audioUrl,
                    qualityLabel = "Podcast · RSS Audio",
                    codec = if ("mp4" in mimeType || "aac" in mimeType || "m4a" in audioUrl) "aac" else "mp3",
                    mimeType = mimeType,
                    offlinePermitted = true,
                ),
            )

            UiPodcastEpisode(
                id = epId,
                showId = showId,
                showTitle = channelTitle,
                title = epTitle,
                description = epDesc.ifBlank { null },
                publishedLabel = pubDate,
                durationSeconds = durationSec,
                artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                artworkUrl = channelArt,
                audioFeedUrl = audioUrl,
            )
        }.toList()

        val show = UiPodcastShow(
            id = showId,
            title = channelTitle,
            host = channelAuthor,
            artworkRes = R.drawable.img_album_velvet_static_1795789382118,
            artworkUrl = channelArt,
            description = channelDesc.ifBlank { null },
            episodeCount = episodes.size,
            latestEpisodeTitle = episodes.firstOrNull()?.title.orEmpty(),
        )
        return show to episodes
    }

    private fun interleaveAndDedupeTracks(
        primary: List<UiTrack>,
        secondary: List<UiTrack>,
    ): List<UiTrack> {
        val result = mutableListOf<UiTrack>()
        val seenIds = mutableSetOf<String>()
        var i = 0
        var j = 0
        while (i < primary.size || j < secondary.size) {
            if (i < primary.size) {
                val track = primary[i++]
                if (seenIds.add(track.id)) result.add(track)
            }
            if (j < secondary.size) {
                val track = secondary[j++]
                if (seenIds.add(track.id)) result.add(track)
            }
        }
        return result
    }

    private fun JsonElement.safeObject(): JsonObject? = runCatching { jsonObject }.getOrNull()
    private fun JsonElement.safeArray(): JsonArray? = runCatching { jsonArray }.getOrNull()
    private fun JsonElement.str(): String? = runCatching { jsonPrimitive.contentOrNull }.getOrNull()

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun upgradeToHttps(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.removePrefix("http://")
            else -> null
        }
    }

    private fun upgradeItunesArtwork(raw: String?): String? {
        val https = upgradeToHttps(raw) ?: return null
        return https
            .replace("100x100bb", "600x600bb")
            .replace("60x60bb", "600x600bb")
    }

    private fun extractYear(rawDate: String?): Int {
        val match = Regex("""\b(19|20)\d{2}\b""").find(rawDate.orEmpty())
        return match?.value?.toIntOrNull() ?: 2024
    }

    private fun formatCompactCount(count: Int): String = when {
        count >= 1_000_000 -> "%.1fM".format(count / 1_000_000.0)
        count >= 1_000 -> "%.1fK".format(count / 1_000.0)
        else -> count.toString()
    }

    private fun extractXmlTag(xml: String, tag: String): String? {
        val escaped = Regex.escape(tag)
        val regex = Regex("""<$escaped\b[^>]*>(.*?)</$escaped>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val raw = regex.find(xml)?.groupValues?.getOrNull(1)?.trim() ?: return null
        return raw
            .removePrefix("<![CDATA[")
            .removeSuffix("]]>")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .trim()
            .takeIf { it.isNotEmpty() }
    }

    private fun stripHtmlTags(raw: String): String =
        raw.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()

    private fun parseItunesDurationSeconds(raw: String?): Int {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return 0
        clean.toIntOrNull()?.let { return it.coerceAtLeast(0) }
        val parts = clean.split(':').mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            2 -> parts[0] * 60 + parts[1]
            else -> 0
        }.coerceAtLeast(0)
    }

    companion object {
        const val AUDIUS_BASE_URL = "https://api.audius.co/v1"
        const val AUDIUS_APP_NAME = "Cadence"
        const val ITUNES_BASE_URL = "https://itunes.apple.com"

        fun buildAudiusStreamUri(rawTrackId: String): String {
            val safeId = PlaybackUriValidator.validateSafeIdentifier(rawTrackId.removePrefix("audius:"), "audiusTrackId")
            return "$AUDIUS_BASE_URL/tracks/$safeId/stream?app_name=$AUDIUS_APP_NAME"
        }
    }
}
