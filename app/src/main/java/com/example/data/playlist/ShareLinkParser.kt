package com.example.data.playlist

import com.example.data.remote.BackendClientFactory
import com.example.data.repository.CatalogRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.net.URI
import java.net.URLDecoder

enum class ShareLinkProvider(val displayName: String) {
    YOUTUBE_MUSIC("YouTube Music"),
    SPOTIFY("Spotify"),
    DEEZER("Deezer"),
    APPLE_MUSIC("Apple Music"),
    CADENCE("Cadence"),
}

enum class ShareEntityKind {
    PLAYLIST,
    ALBUM,
    TRACK,
    ARTIST,
    PODCAST,
}

data class ParsedShareLink(
    val provider: ShareLinkProvider,
    val kind: ShareEntityKind,
    val entityId: String,
    val originalUrl: String,
    val fallbackTitle: String? = null,
)

/**
 * Parses share links (paste dialog or ACTION_SEND text/plain) from YouTube Music, Spotify,
 * Deezer, Apple Music, and Cadence schemes, and resolves track seeds for ImportMatcher.
 */
object ShareLinkParser {
    private val urlRegex = Regex("""https?://[^\s<>"']+|spotify:[^\s<>"']+|cadence://[^\s<>"']+""")

    fun extractShareUrl(rawText: String): String? =
        urlRegex.find(rawText.trim())?.value?.trimEnd('.', ',', ';', ')', ']')

    fun parse(rawInput: String): ParsedShareLink? {
        val candidate = extractShareUrl(rawInput) ?: rawInput.trim()
        if (candidate.isBlank()) return null

        // Custom URIs
        if (candidate.startsWith("spotify:", ignoreCase = true)) {
            val parts = candidate.split(':')
            if (parts.size >= 3) {
                val kind = when (parts[1].lowercase()) {
                    "playlist" -> ShareEntityKind.PLAYLIST
                    "album" -> ShareEntityKind.ALBUM
                    "track" -> ShareEntityKind.TRACK
                    else -> return null
                }
                val id = parts[2].substringBefore('?')
                if (id.isNotBlank()) {
                    return ParsedShareLink(ShareLinkProvider.SPOTIFY, kind, id, candidate)
                }
            }
            return null
        }

        if (candidate.startsWith("cadence://", ignoreCase = true)) {
            val trimmed = candidate.removePrefix("cadence://")
            val kindSegment = trimmed.substringBefore('/').lowercase()
            val entityId = trimmed.substringAfter('/', "").substringBefore('?')
            if (entityId.isBlank()) return null
            val kind = when (kindSegment) {
                "playlist" -> ShareEntityKind.PLAYLIST
                "album" -> ShareEntityKind.ALBUM
                "track" -> ShareEntityKind.TRACK
                "artist" -> ShareEntityKind.ARTIST
                "podcast", "show" -> ShareEntityKind.PODCAST
                else -> return null
            }
            return ParsedShareLink(ShareLinkProvider.CADENCE, kind, entityId, candidate)
        }

        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        val segments = (uri.rawPath ?: "")
            .split('/')
            .filter { it.isNotEmpty() }
            .map { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
        val queryParams = parseQueryParams(uri.rawQuery)

        return when {
            host == "music.youtube.com" || host == "youtube.com" || host == "m.youtube.com" -> {
                val listId = queryParams["list"]?.takeIf { it.isNotBlank() }
                val videoId = queryParams["v"]?.takeIf { it.isNotBlank() }
                when {
                    listId != null -> ParsedShareLink(
                        provider = ShareLinkProvider.YOUTUBE_MUSIC,
                        kind = ShareEntityKind.PLAYLIST,
                        entityId = listId,
                        originalUrl = candidate,
                    )
                    videoId != null -> ParsedShareLink(
                        provider = ShareLinkProvider.YOUTUBE_MUSIC,
                        kind = ShareEntityKind.TRACK,
                        entityId = videoId,
                        originalUrl = candidate,
                    )
                    segments.firstOrNull() == "browse" && segments.size >= 2 -> ParsedShareLink(
                        provider = ShareLinkProvider.YOUTUBE_MUSIC,
                        kind = if (segments[1].startsWith("VL")) ShareEntityKind.PLAYLIST else ShareEntityKind.ALBUM,
                        entityId = segments[1].removePrefix("VL"),
                        originalUrl = candidate,
                    )
                    else -> null
                }
            }

            host == "youtu.be" -> {
                val videoId = segments.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
                ParsedShareLink(ShareLinkProvider.YOUTUBE_MUSIC, ShareEntityKind.TRACK, videoId, candidate)
            }

            host == "open.spotify.com" -> {
                val cleaned = segments.filterNot { it.startsWith("intl-") }
                val type = cleaned.getOrNull(0)?.lowercase() ?: return null
                val id = cleaned.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
                val kind = when (type) {
                    "playlist" -> ShareEntityKind.PLAYLIST
                    "album" -> ShareEntityKind.ALBUM
                    "track" -> ShareEntityKind.TRACK
                    else -> return null
                }
                ParsedShareLink(ShareLinkProvider.SPOTIFY, kind, id, candidate)
            }

            host == "deezer.com" || host == "link.deezer.com" -> {
                val filtered = if (segments.size >= 3 && segments[0].length == 2) {
                    segments.drop(1)
                } else {
                    segments
                }
                val type = filtered.getOrNull(0)?.lowercase() ?: return null
                val id = filtered.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
                val kind = when (type) {
                    "playlist" -> ShareEntityKind.PLAYLIST
                    "album" -> ShareEntityKind.ALBUM
                    "track" -> ShareEntityKind.TRACK
                    else -> return null
                }
                ParsedShareLink(ShareLinkProvider.DEEZER, kind, id, candidate)
            }

            host == "music.apple.com" -> {
                val kindSegmentIdx = segments.indexOfFirst {
                    it == "playlist" || it == "album" || it == "song"
                }
                if (kindSegmentIdx < 0) return null
                val type = segments[kindSegmentIdx]
                val slug = segments.getOrNull(kindSegmentIdx + 1)
                    ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                    ?.replace('-', ' ')
                    ?.trim()
                val songParam = queryParams["i"]?.takeIf { it.isNotBlank() }
                val rawId = songParam ?: segments.getOrNull(kindSegmentIdx + 2) ?: segments.lastOrNull()
                    ?: return null
                val kind = when {
                    songParam != null || type == "song" -> ShareEntityKind.TRACK
                    type == "playlist" -> ShareEntityKind.PLAYLIST
                    else -> ShareEntityKind.ALBUM
                }
                ParsedShareLink(
                    provider = ShareLinkProvider.APPLE_MUSIC,
                    kind = kind,
                    entityId = rawId,
                    originalUrl = candidate,
                    fallbackTitle = slug?.takeIf { it.isNotBlank() },
                )
            }

            else -> null
        }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split('&')
            .mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }
                    .getOrDefault(pair.substring(0, idx))
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }
                    .getOrDefault(pair.substring(idx + 1))
                k to v
            }
            .toMap()
    }
}

class ShareLinkImporter(
    private val catalogRepository: CatalogRepository = CatalogRepository(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun importFromLink(
        rawLink: String,
        backendBaseUrl: String,
    ): Result<ParsedPlaylistImport> = runCatching {
        val parsed = ShareLinkParser.parse(rawLink)
            ?: error("Unsupported link. Paste a YouTube Music, Spotify, Deezer, or Apple Music URL.")

        when (parsed.provider) {
            ShareLinkProvider.YOUTUBE_MUSIC -> importYouTubeMusic(parsed, backendBaseUrl)
            ShareLinkProvider.DEEZER -> importDeezer(parsed)
            ShareLinkProvider.SPOTIFY -> importOpenGraphLink(parsed, "https://open.spotify.com/${parsed.kind.name.lowercase()}/${parsed.entityId}")
            ShareLinkProvider.APPLE_MUSIC -> importOpenGraphLink(parsed, parsed.originalUrl)
            ShareLinkProvider.CADENCE -> error("Cadence track or playlist links open locally from your library.")
        }
    }

    private suspend fun importYouTubeMusic(
        parsed: ParsedShareLink,
        backendBaseUrl: String,
    ): ParsedPlaylistImport {
        return when (parsed.kind) {
            ShareEntityKind.PLAYLIST -> {
                val summary = catalogRepository.fetchPlaylist(backendBaseUrl, parsed.entityId).getOrThrow()
                val seeds = summary.tracks.map { dto ->
                    val uiTrack = catalogRepository.dtoToUiTrack(dto)
                    ImportedTrackSeed(
                        title = uiTrack.title,
                        artist = uiTrack.artistName,
                        album = uiTrack.albumTitle,
                        durationSeconds = dto.durationSeconds,
                        uri = parsed.originalUrl,
                        preResolvedTrack = uiTrack,
                    )
                }
                require(seeds.isNotEmpty()) { "YouTube Music playlist had no allowed music tracks." }
                ParsedPlaylistImport(
                    title = summary.title,
                    subtitle = summary.description ?: "Imported from YouTube Music",
                    source = "youtube_music",
                    sourceUrl = parsed.originalUrl,
                    seeds = seeds,
                )
            }
            ShareEntityKind.TRACK -> {
                val dto = catalogRepository.fetchTrackMetadata(backendBaseUrl, parsed.entityId).getOrThrow()
                val uiTrack = catalogRepository.dtoToUiTrack(dto)
                ParsedPlaylistImport(
                    title = uiTrack.title,
                    subtitle = "Imported track from YouTube Music",
                    source = "youtube_music",
                    sourceUrl = parsed.originalUrl,
                    seeds = listOf(
                        ImportedTrackSeed(
                            title = uiTrack.title,
                            artist = uiTrack.artistName,
                            album = uiTrack.albumTitle,
                            durationSeconds = dto.durationSeconds,
                            uri = parsed.originalUrl,
                            preResolvedTrack = uiTrack,
                        ),
                    ),
                )
            }
            ShareEntityKind.ALBUM -> {
                val summary = catalogRepository.fetchPlaylist(backendBaseUrl, parsed.entityId).getOrThrow()
                val seeds = summary.tracks.map { dto ->
                    val uiTrack = catalogRepository.dtoToUiTrack(dto)
                    ImportedTrackSeed(
                        title = uiTrack.title,
                        artist = uiTrack.artistName,
                        album = uiTrack.albumTitle,
                        durationSeconds = dto.durationSeconds,
                        uri = parsed.originalUrl,
                        preResolvedTrack = uiTrack,
                    )
                }
                ParsedPlaylistImport(
                    title = summary.title,
                    subtitle = "Imported from YouTube Music",
                    source = "youtube_music",
                    sourceUrl = parsed.originalUrl,
                    seeds = seeds,
                )
            }
            ShareEntityKind.ARTIST, ShareEntityKind.PODCAST -> error("Unsupported playlist import type for YouTube Music.")
        }
    }

    private fun importDeezer(parsed: ParsedShareLink): ParsedPlaylistImport {
        val kindPath = parsed.kind.name.lowercase()
        val apiUrl = "https://api.deezer.com/$kindPath/${parsed.entityId}"
        val body = fetchText(apiUrl)
        val root = json.parseToJsonElement(body).jsonObject
        if (root["error"] != null) {
            error("Deezer link is private or unavailable.")
        }
        val title = root["title"]?.jsonPrimitive?.contentOrNull
            ?: parsed.fallbackTitle
            ?: "Deezer Import"

        val seeds = when (parsed.kind) {
            ShareEntityKind.TRACK -> {
                val artist = root["artist"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull ?: "Unknown Artist"
                val album = root["album"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull ?: ""
                val duration = root["duration"]?.jsonPrimitive?.intOrNull
                listOf(ImportedTrackSeed(title = title, artist = artist, album = album, durationSeconds = duration, uri = parsed.originalUrl))
            }
            ShareEntityKind.PLAYLIST, ShareEntityKind.ALBUM -> {
                val dataArray: JsonArray = root["tracks"]?.jsonObject?.get("data")?.jsonArray
                    ?: JsonArray(emptyList())
                dataArray.mapNotNull { el ->
                    val item = el as? JsonObject ?: return@mapNotNull null
                    val t = item["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val artist = item["artist"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull ?: "Unknown Artist"
                    val album = item["album"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull ?: title
                    val duration = item["duration"]?.jsonPrimitive?.intOrNull
                    ImportedTrackSeed(title = t, artist = artist, album = album, durationSeconds = duration, uri = parsed.originalUrl)
                }
            }
            else -> emptyList()
        }
        require(seeds.isNotEmpty()) { "No tracks returned from Deezer link." }
        return ParsedPlaylistImport(
            title = title,
            subtitle = "Imported from Deezer",
            source = "deezer",
            sourceUrl = parsed.originalUrl,
            seeds = seeds,
        )
    }

    private fun importOpenGraphLink(parsed: ParsedShareLink, targetUrl: String): ParsedPlaylistImport {
        val html = runCatching { fetchText(targetUrl) }.getOrNull().orEmpty()
        val titleMeta = extractMeta(html, "og:title") ?: parsed.fallbackTitle ?: "${parsed.provider.displayName} Import"
        val descriptionMeta = extractMeta(html, "og:description").orEmpty()

        val seeds = parseEmbeddedMetaTracks(html, titleMeta, descriptionMeta, parsed)
        if (seeds.isEmpty() && !parsed.fallbackTitle.isNullOrBlank()) {
            return ParsedPlaylistImport(
                title = titleMeta,
                subtitle = "Imported from ${parsed.provider.displayName}",
                source = parsed.provider.name.lowercase(),
                sourceUrl = parsed.originalUrl,
                seeds = listOf(
                    ImportedTrackSeed(
                        title = parsed.fallbackTitle,
                        artist = descriptionMeta.substringBefore(" · ").ifBlank { "Unknown Artist" },
                        uri = parsed.originalUrl,
                    ),
                ),
            )
        }
        require(seeds.isNotEmpty()) {
            "Could not extract public tracks from ${parsed.provider.displayName} link. Try exporting M3U/JSON if the playlist is private."
        }
        return ParsedPlaylistImport(
            title = titleMeta,
            subtitle = "Imported from ${parsed.provider.displayName}",
            source = parsed.provider.name.lowercase(),
            sourceUrl = parsed.originalUrl,
            seeds = seeds,
        )
    }

    private fun parseEmbeddedMetaTracks(
        html: String,
        playlistTitle: String,
        descriptionMeta: String,
        parsed: ParsedShareLink,
    ): List<ImportedTrackSeed> {
        val metaTrackRegex = Regex("""content="([^"]+?)\s*-\s*([^"]+?)"""")
        if (parsed.kind == ShareEntityKind.TRACK) {
            val cleanArtist = descriptionMeta
                .substringAfter("Listen to ", descriptionMeta)
                .substringAfter("by ", "")
                .substringBefore(" on Spotify")
                .substringBefore(" · ")
                .trim()
                .ifBlank { "Unknown Artist" }
            val cleanTitle = playlistTitle.substringBefore(" - song by ").trim()
            if (cleanTitle.isNotBlank()) {
                return listOf(ImportedTrackSeed(title = cleanTitle, artist = cleanArtist, uri = parsed.originalUrl))
            }
        }
        // Look for structured JSON-LD track arrays inside public Spotify/Apple Music HTML pages
        val jsonLdRegex = Regex("""<script[^>]*type="application/ld\+json"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
        for (match in jsonLdRegex.findAll(html)) {
            val block = match.groupValues.getOrNull(1)?.trim() ?: continue
            val root = runCatching { json.parseToJsonElement(block) }.getOrNull() as? JsonObject ?: continue
            val tracks = root["track"] as? JsonArray ?: continue
            val extracted = tracks.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim() ?: return@mapNotNull null
                val artist = (obj["byArtist"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
                    ?: (obj["byArtist"] as? JsonArray)?.firstOrNull()?.let {
                        (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
                    }
                    ?: "Unknown Artist"
                ImportedTrackSeed(
                    title = name,
                    artist = artist,
                    album = playlistTitle,
                    uri = parsed.originalUrl,
                )
            }
            if (extracted.isNotEmpty()) return extracted
        }

        val ogSongMatches = Regex("""<meta[^>]*name="music:song"[^>]*content="([^"]+)"""").findAll(html).toList()
        if (ogSongMatches.isEmpty()) {
            val trackAria = metaTrackRegex.find(playlistTitle)
            if (trackAria != null) {
                return listOf(
                    ImportedTrackSeed(
                        title = trackAria.groupValues[1].trim(),
                        artist = trackAria.groupValues[2].trim(),
                        uri = parsed.originalUrl,
                    ),
                )
            }
        }
        return emptyList()
    }

    private fun extractMeta(html: String, propertyName: String): String? {
        val pattern = Regex(
            """<meta[^>]*(?:property|name)=["']$propertyName["'][^>]*content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE,
        )
        return pattern.find(html)?.groupValues?.getOrNull(1)?.trim()
    }

    private fun fetchText(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 CadenceAndroid/1.0")
            .get()
            .build()
        BackendClientFactory.sharedOkHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                error("HTTP ${response.code} fetching $url")
            }
            return response.body?.string().orEmpty()
        }
    }
}
