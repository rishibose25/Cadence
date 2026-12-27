package com.example.data.remote

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Defensive JSON renderer parser for YouTube Music (`WEB_REMIX`) and YouTube (`WEB`)
 * InnerTube payloads. Never throws on missing/reordered keys.
 */
internal object InnerTubeJsonParser {
    private val DURATION_REGEX = Regex("^(?:(\\d+):)?(\\d{1,2}):(\\d{2})$")
    private val YEAR_REGEX = Regex("^(19|20)\\d{2}$")
    private val SKIP_TYPE_TOKENS = setOf(
        "song", "video", "album", "single", "ep", "playlist", "episode", "artist", "podcast", "audio",
    )
    private val PODCAST_KEYWORDS = listOf("podcast", "episode", "interview", "ep.", "ep ")

    fun extractText(node: JsonElement?): String? {
        if (node == null) return null
        val obj = node as? JsonObject ?: return runCatching { node.jsonPrimitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()
        obj["simpleText"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val runs = obj["runs"] as? JsonArray ?: return null
        val joined = runs.mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }
            .joinToString("")
            .trim()
        return joined.ifEmpty { null }
    }

    fun parseDurationSeconds(label: String?): Int? {
        if (label.isNullOrBlank()) return null
        val match = DURATION_REGEX.matchEntire(label.trim()) ?: return null
        val hours = match.groupValues[1].toIntOrNull() ?: 0
        val minutes = match.groupValues[2].toIntOrNull() ?: return null
        val seconds = match.groupValues[3].toIntOrNull() ?: return null
        val total = hours * 3600 + minutes * 60 + seconds
        return total.takeIf { it > 0 }
    }

    private data class ThumbnailChoice(val url: String, val width: Int, val height: Int)

    fun pickBestThumbnail(node: JsonElement?): String? = pickBestThumbnailInfo(node)?.url

    private fun pickBestThumbnailInfo(node: JsonElement?): ThumbnailChoice? {
        val thumbs: List<JsonObject> = when (node) {
            is JsonArray -> node.mapNotNull { it as? JsonObject }
            is JsonObject -> {
                (node["thumbnails"] as? JsonArray)?.mapNotNull { it as? JsonObject }
                    ?: (node["musicThumbnailRenderer"] as? JsonObject)
                        ?.get("thumbnail")
                        ?.let { return pickBestThumbnailInfo(it) }
                    ?: emptyList()
            }
            else -> emptyList()
        }
        val best = thumbs
            .filter { !it["url"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() }
            .maxByOrNull { (it["width"]?.jsonPrimitive?.intOrNull ?: 0) * (it["height"]?.jsonPrimitive?.intOrNull ?: 0) }
            ?: return null
        var url = best["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (url.startsWith("//")) url = "https:$url"
        if (!url.startsWith("https://")) return null
        return ThumbnailChoice(
            url = url,
            width = best["width"]?.jsonPrimitive?.intOrNull ?: 0,
            height = best["height"]?.jsonPrimitive?.intOrNull ?: 0,
        )
    }

    fun collectRenderers(element: JsonElement?, targetKeys: Set<String>, out: MutableList<JsonObject>) {
        when (element) {
            is JsonObject -> {
                for ((key, value) in element) {
                    if (key in targetKeys && value is JsonObject) {
                        out.add(value)
                    } else {
                        collectRenderers(value, targetKeys, out)
                    }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    collectRenderers(item, targetKeys, out)
                }
            }
            else -> Unit
        }
    }

    fun parseTracks(
        root: JsonObject,
        limit: Int,
        includeVideos: Boolean = true,
        audioFirstDedup: Boolean = false,
        shelfHint: String? = null,
    ): List<DirectInnerTubeTrackResult> {
        val renderers = mutableListOf<JsonObject>()
        collectRenderers(
            root,
            setOf(
                "musicCardShelfRenderer",
                "musicResponsiveListItemRenderer",
                "musicTwoRowItemRenderer",
                "videoRenderer",
            ),
            renderers,
        )
        val rawCap = if (audioFirstDedup) (limit * 2).coerceAtLeast(limit) else limit
        val raw = mutableListOf<DirectInnerTubeTrackResult>()
        val seen = HashSet<String>()
        for (renderer in renderers) {
            if (raw.size >= rawCap) break
            val parsed = parseResponsiveTrack(renderer, shelfHint)
                ?: parseCardShelfTrack(renderer, shelfHint)
                ?: parseTwoRowTrack(renderer, shelfHint)
                ?: parseVideoRendererTrack(renderer, shelfHint)
                ?: continue
            if (!seen.add(parsed.videoId)) continue
            raw.add(parsed)
        }
        return if (audioFirstDedup || !includeVideos) {
            AudioFirstSearchClassifier.filterAndRank(
                raw = raw,
                includeVideos = includeVideos,
                limit = limit,
            )
        } else {
            raw.take(limit)
        }
    }

    fun parseAlbums(root: JsonObject, limit: Int): List<DirectInnerTubeAlbumResult> {
        val renderers = mutableListOf<JsonObject>()
        collectRenderers(root, setOf("musicResponsiveListItemRenderer", "musicTwoRowItemRenderer"), renderers)
        val out = mutableListOf<DirectInnerTubeAlbumResult>()
        val seen = HashSet<String>()
        for (renderer in renderers) {
            if (out.size >= limit) break
            val browseEp = (renderer["navigationEndpoint"] as? JsonObject)?.get("browseEndpoint") as? JsonObject
            val browseId = browseEp?.get("browseId")?.jsonPrimitive?.contentOrNull?.trim()
                ?: extractFirstBrowseId(renderer, prefix = "MPREb_")
                ?: continue
            if (!browseId.startsWith("MPREb_") || !seen.add(browseId)) continue
            val title = extractFlexText(renderer, 0) ?: extractText(renderer["title"]) ?: continue
            val tokens = extractSubtitleTokens(renderer)
            val year = tokens.firstOrNull { YEAR_REGEX.matches(it.text) }?.text?.toIntOrNull()
            val artistToken = tokens.firstOrNull {
                it.text.lowercase() !in SKIP_TYPE_TOKENS && !YEAR_REGEX.matches(it.text) && parseDurationSeconds(it.text) == null
            }
            out.add(
                DirectInnerTubeAlbumResult(
                    albumId = browseId,
                    title = title,
                    artistName = artistToken?.text ?: "Various Artists",
                    artistId = artistToken?.browseId?.takeIf { it.startsWith("UC") },
                    year = year,
                    artworkUrl = pickBestThumbnail(renderer["thumbnail"] ?: renderer["thumbnailRenderer"]),
                ),
            )
        }
        return out
    }

    fun parseArtists(root: JsonObject, limit: Int): List<DirectInnerTubeArtistResult> {
        val renderers = mutableListOf<JsonObject>()
        collectRenderers(root, setOf("musicResponsiveListItemRenderer", "musicTwoRowItemRenderer"), renderers)
        val out = mutableListOf<DirectInnerTubeArtistResult>()
        val seen = HashSet<String>()
        for (renderer in renderers) {
            if (out.size >= limit) break
            val browseEp = (renderer["navigationEndpoint"] as? JsonObject)?.get("browseEndpoint") as? JsonObject
            val browseId = browseEp?.get("browseId")?.jsonPrimitive?.contentOrNull?.trim()
                ?: extractFirstBrowseId(renderer, prefix = "UC")
                ?: continue
            if (!browseId.startsWith("UC") || !seen.add(browseId)) continue
            val name = extractFlexText(renderer, 0) ?: extractText(renderer["title"]) ?: continue
            val tokens = extractSubtitleTokens(renderer)
            val subtitle = tokens
                .map { it.text }
                .filter { it.lowercase() != "artist" }
                .joinToString(" · ")
                .ifBlank { null }
            out.add(
                DirectInnerTubeArtistResult(
                    artistId = browseId,
                    name = name,
                    subtitle = subtitle,
                    artworkUrl = pickBestThumbnail(renderer["thumbnail"] ?: renderer["thumbnailRenderer"]),
                ),
            )
        }
        return out
    }

    fun parsePlaylists(root: JsonObject, limit: Int): List<DirectInnerTubePlaylistResult> {
        val renderers = mutableListOf<JsonObject>()
        collectRenderers(
            root,
            setOf("musicResponsiveListItemRenderer", "musicTwoRowItemRenderer", "playlistRenderer"),
            renderers,
        )
        val out = mutableListOf<DirectInnerTubePlaylistResult>()
        val seen = HashSet<String>()
        for (renderer in renderers) {
            if (out.size >= limit) break
            val directPl = renderer["playlistId"]?.jsonPrimitive?.contentOrNull?.trim()
            val browseEp = (renderer["navigationEndpoint"] as? JsonObject)?.get("browseEndpoint") as? JsonObject
            val browseId = browseEp?.get("browseId")?.jsonPrimitive?.contentOrNull?.trim()
            val playlistId = when {
                !directPl.isNullOrBlank() -> directPl
                browseId != null && browseId.startsWith("VL") -> browseId.removePrefix("VL")
                else -> continue
            }
            if (playlistId.isBlank() || !seen.add(playlistId)) continue
            val title = extractFlexText(renderer, 0) ?: extractText(renderer["title"]) ?: continue
            val tokens = extractSubtitleTokens(renderer)
            val subtitle = tokens
                .map { it.text }
                .filter { it.lowercase() != "playlist" }
                .joinToString(" · ")
                .ifBlank {
                    extractText(renderer["shortBylineText"]) ?: extractText(renderer["longBylineText"])
                }
            out.add(
                DirectInnerTubePlaylistResult(
                    playlistId = playlistId,
                    title = title,
                    subtitle = subtitle,
                    artworkUrl = pickBestThumbnail(renderer["thumbnails"] ?: renderer["thumbnail"] ?: renderer["thumbnailRenderer"]),
                ),
            )
        }
        return out
    }

    private fun parseResponsiveTrack(
        renderer: JsonObject,
        shelfHint: String? = null,
    ): DirectInnerTubeTrackResult? {
        if (!renderer.containsKey("flexColumns")) return null
        val videoId = extractVideoIdFromRenderer(renderer) ?: return null
        val title = extractFlexText(renderer, 0) ?: return null
        val tokens = extractFlexSubtitleTokens(renderer)
        val durationSeconds = extractFixedColumnDuration(renderer)
            ?: tokens.firstNotNullOfOrNull { parseDurationSeconds(it.text) }
        val artistToken = tokens.firstOrNull {
            it.text.lowercase() !in SKIP_TYPE_TOKENS &&
                !YEAR_REGEX.matches(it.text) &&
                parseDurationSeconds(it.text) == null &&
                !it.text.contains("views", ignoreCase = true) &&
                !it.text.contains("plays", ignoreCase = true)
        }
        val albumToken = tokens.firstOrNull { it.browseId?.startsWith("MPREb_") == true }
        val year = tokens.firstOrNull { YEAR_REGEX.matches(it.text) }?.text?.toIntOrNull()
        val artistName = artistToken?.text ?: "YouTube Music"
        val thumbInfo = pickBestThumbnailInfo(renderer["thumbnail"])
        val musicVideoType = extractMusicVideoType(renderer)
        val isPodcast = isPodcastTrack(title, artistName, durationSeconds) ||
            musicVideoType == "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"
        val mediaKind = AudioFirstSearchClassifier.classify(
            musicVideoType = musicVideoType,
            thumbWidth = thumbInfo?.width ?: 0,
            thumbHeight = thumbInfo?.height ?: 0,
            isPodcastHeuristic = isPodcast,
            shelfHint = shelfHint,
        )
        return DirectInnerTubeTrackResult(
            videoId = videoId,
            title = title,
            artistName = artistName,
            artistId = artistToken?.browseId?.takeIf { it.startsWith("UC") },
            albumTitle = albumToken?.text,
            albumId = albumToken?.browseId,
            durationSeconds = durationSeconds,
            artworkUrl = thumbInfo?.url,
            year = year,
            isPodcast = mediaKind == InnerTubeMediaKind.PODCAST,
            mediaKind = mediaKind,
        )
    }

    private fun parseCardShelfTrack(
        renderer: JsonObject,
        shelfHint: String? = null,
    ): DirectInnerTubeTrackResult? {
        if (!renderer.containsKey("onTap")) return null
        val videoId = ((renderer["onTap"] as? JsonObject)?.get("watchEndpoint") as? JsonObject)
            ?.get("videoId")?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { DirectInnerTubeClient.VIDEO_ID_REGEX.matches(it) }
            ?: return null
        val title = extractText(renderer["title"]) ?: return null
        val tokens = extractRunsTokens(renderer["subtitle"] as? JsonObject)
        val durationSeconds = tokens.firstNotNullOfOrNull { parseDurationSeconds(it.text) }
        val artistToken = tokens.firstOrNull {
            it.text.lowercase() !in SKIP_TYPE_TOKENS && parseDurationSeconds(it.text) == null && !YEAR_REGEX.matches(it.text)
        }
        val artistName = artistToken?.text ?: "YouTube Music"
        val thumbInfo = pickBestThumbnailInfo(renderer["thumbnail"])
        val musicVideoType = extractMusicVideoType(renderer)
        val isPodcast = isPodcastTrack(title, artistName, durationSeconds) ||
            musicVideoType == "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"
        val mediaKind = AudioFirstSearchClassifier.classify(
            musicVideoType = musicVideoType,
            thumbWidth = thumbInfo?.width ?: 0,
            thumbHeight = thumbInfo?.height ?: 0,
            isPodcastHeuristic = isPodcast,
            shelfHint = shelfHint,
        )
        return DirectInnerTubeTrackResult(
            videoId = videoId,
            title = title,
            artistName = artistName,
            artistId = artistToken?.browseId?.takeIf { it.startsWith("UC") },
            albumTitle = tokens.firstOrNull { it.browseId?.startsWith("MPREb_") == true }?.text,
            albumId = tokens.firstOrNull { it.browseId?.startsWith("MPREb_") == true }?.browseId,
            durationSeconds = durationSeconds,
            artworkUrl = thumbInfo?.url,
            year = tokens.firstOrNull { YEAR_REGEX.matches(it.text) }?.text?.toIntOrNull(),
            isPodcast = mediaKind == InnerTubeMediaKind.PODCAST,
            mediaKind = mediaKind,
        )
    }

    private fun parseTwoRowTrack(
        renderer: JsonObject,
        shelfHint: String? = null,
    ): DirectInnerTubeTrackResult? {
        if (!renderer.containsKey("thumbnailRenderer")) return null
        val videoId = extractVideoIdFromRenderer(renderer) ?: return null
        val title = extractText(renderer["title"]) ?: return null
        val tokens = extractRunsTokens(renderer["subtitle"] as? JsonObject)
        val artistToken = tokens.firstOrNull {
            it.text.lowercase() !in SKIP_TYPE_TOKENS && !YEAR_REGEX.matches(it.text)
        }
        val artistName = artistToken?.text ?: "YouTube Music"
        val thumbInfo = pickBestThumbnailInfo(renderer["thumbnailRenderer"])
        val musicVideoType = extractMusicVideoType(renderer)
        val isPodcast = isPodcastTrack(title, artistName, null) ||
            musicVideoType == "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"
        val mediaKind = AudioFirstSearchClassifier.classify(
            musicVideoType = musicVideoType,
            thumbWidth = thumbInfo?.width ?: 0,
            thumbHeight = thumbInfo?.height ?: 0,
            isPodcastHeuristic = isPodcast,
            shelfHint = shelfHint,
        )
        return DirectInnerTubeTrackResult(
            videoId = videoId,
            title = title,
            artistName = artistName,
            artistId = artistToken?.browseId?.takeIf { it.startsWith("UC") },
            albumTitle = null,
            albumId = null,
            durationSeconds = null,
            artworkUrl = thumbInfo?.url,
            year = tokens.firstOrNull { YEAR_REGEX.matches(it.text) }?.text?.toIntOrNull(),
            isPodcast = mediaKind == InnerTubeMediaKind.PODCAST,
            mediaKind = mediaKind,
        )
    }

    private fun parseVideoRendererTrack(
        renderer: JsonObject,
        shelfHint: String? = null,
    ): DirectInnerTubeTrackResult? {
        if (!renderer.containsKey("lengthText") && !renderer.containsKey("ownerText")) return null
        val videoId = renderer["videoId"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { DirectInnerTubeClient.VIDEO_ID_REGEX.matches(it) }
            ?: return null
        val title = extractText(renderer["title"]) ?: return null
        val artist = extractText(renderer["ownerText"])
            ?: extractText(renderer["longBylineText"])
            ?: extractText(renderer["shortBylineText"])
            ?: "YouTube"
        val durationSeconds = parseDurationSeconds(extractText(renderer["lengthText"]))
        val thumbInfo = pickBestThumbnailInfo(renderer["thumbnail"])
        val isPodcast = isPodcastTrack(title, artist, durationSeconds)
        val mediaKind = AudioFirstSearchClassifier.classify(
            musicVideoType = if (isPodcast) "MUSIC_VIDEO_TYPE_PODCAST_EPISODE" else "MUSIC_VIDEO_TYPE_UGC",
            thumbWidth = thumbInfo?.width ?: 0,
            thumbHeight = thumbInfo?.height ?: 0,
            isPodcastHeuristic = isPodcast,
            shelfHint = shelfHint,
        )
        return DirectInnerTubeTrackResult(
            videoId = videoId,
            title = title,
            artistName = artist,
            artistId = null,
            albumTitle = null,
            albumId = null,
            durationSeconds = durationSeconds,
            artworkUrl = thumbInfo?.url,
            year = null,
            isPodcast = mediaKind == InnerTubeMediaKind.PODCAST,
            mediaKind = mediaKind,
        )
    }

    private fun extractMusicVideoType(renderer: JsonObject): String? {
        val watchEndpoints = listOfNotNull(
            (renderer["navigationEndpoint"] as? JsonObject)?.get("watchEndpoint") as? JsonObject,
            (renderer["onTap"] as? JsonObject)?.get("watchEndpoint") as? JsonObject,
            ((((renderer["overlay"] as? JsonObject)
                ?.get("musicItemThumbnailOverlayRenderer") as? JsonObject)
                ?.get("content") as? JsonObject)
                ?.get("musicPlayButtonRenderer") as? JsonObject)
                ?.let { (it["playNavigationEndpoint"] as? JsonObject)?.get("watchEndpoint") as? JsonObject },
        )
        for (ep in watchEndpoints) {
            val type = ((ep["watchEndpointMusicSupportedConfigs"] as? JsonObject)
                ?.get("watchEndpointMusicConfig") as? JsonObject)
                ?.get("musicVideoType")?.jsonPrimitive?.contentOrNull?.trim()
            if (!type.isNullOrEmpty()) return type
        }
        return null
    }

    private fun extractVideoIdFromRenderer(renderer: JsonObject): String? {
        val candidates = listOf(
            (renderer["playlistItemData"] as? JsonObject)?.get("videoId")?.jsonPrimitive?.contentOrNull,
            ((renderer["navigationEndpoint"] as? JsonObject)?.get("watchEndpoint") as? JsonObject)
                ?.get("videoId")?.jsonPrimitive?.contentOrNull,
            ((((renderer["overlay"] as? JsonObject)
                ?.get("musicItemThumbnailOverlayRenderer") as? JsonObject)
                ?.get("content") as? JsonObject)
                ?.get("musicPlayButtonRenderer") as? JsonObject)
                ?.let { (it["playNavigationEndpoint"] as? JsonObject)?.get("watchEndpoint") as? JsonObject }
                ?.get("videoId")?.jsonPrimitive?.contentOrNull,
            extractFirstFlexRunVideoId(renderer),
        )
        return candidates
            .mapNotNull { it?.trim() }
            .firstOrNull { DirectInnerTubeClient.VIDEO_ID_REGEX.matches(it) }
    }

    private fun extractFirstFlexRunVideoId(renderer: JsonObject): String? {
        val flexCols = renderer["flexColumns"] as? JsonArray ?: return null
        val firstCol = (flexCols.firstOrNull() as? JsonObject)
            ?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject
            ?: return null
        val runs = (firstCol["text"] as? JsonObject)?.get("runs") as? JsonArray ?: return null
        return runs.firstNotNullOfOrNull { run ->
            (((run as? JsonObject)?.get("navigationEndpoint") as? JsonObject)
                ?.get("watchEndpoint") as? JsonObject)
                ?.get("videoId")?.jsonPrimitive?.contentOrNull
        }
    }

    private fun extractFlexText(renderer: JsonObject, index: Int): String? {
        val flexCols = renderer["flexColumns"] as? JsonArray ?: return null
        val col = (flexCols.getOrNull(index) as? JsonObject)
            ?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject
            ?: return null
        return extractText(col["text"])
    }

    private fun extractFixedColumnDuration(renderer: JsonObject): Int? {
        val fixedCols = renderer["fixedColumns"] as? JsonArray ?: return null
        for (col in fixedCols) {
            val textObj = ((col as? JsonObject)
                ?.get("musicResponsiveListItemFixedColumnRenderer") as? JsonObject)
                ?.get("text")
            parseDurationSeconds(extractText(textObj))?.let { return it }
        }
        return null
    }

    private data class RunToken(val text: String, val browseId: String?)

    private fun extractSubtitleTokens(renderer: JsonObject): List<RunToken> =
        if (renderer.containsKey("flexColumns")) {
            extractFlexSubtitleTokens(renderer)
        } else {
            extractRunsTokens(renderer["subtitle"] as? JsonObject)
        }

    private fun extractFlexSubtitleTokens(renderer: JsonObject): List<RunToken> {
        val flexCols = renderer["flexColumns"] as? JsonArray ?: return emptyList()
        val out = mutableListOf<RunToken>()
        for (idx in 1 until flexCols.size) {
            val textObj = ((flexCols[idx] as? JsonObject)
                ?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject)
                ?.get("text") as? JsonObject
            out.addAll(extractRunsTokens(textObj))
        }
        return out
    }

    private fun extractRunsTokens(textObj: JsonObject?): List<RunToken> {
        val runs = textObj?.get("runs") as? JsonArray ?: return emptyList()
        return runs.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val text = obj["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (text.isEmpty() || text == "•" || text == "·" || text == "&" || text == ",") return@mapNotNull null
            val browseId = ((obj["navigationEndpoint"] as? JsonObject)?.get("browseEndpoint") as? JsonObject)
                ?.get("browseId")?.jsonPrimitive?.contentOrNull?.trim()
            RunToken(text = text, browseId = browseId)
        }
    }

    private fun extractFirstBrowseId(renderer: JsonObject, prefix: String): String? {
        val flexCols = renderer["flexColumns"] as? JsonArray ?: return null
        val firstRuns = (((flexCols.firstOrNull() as? JsonObject)
            ?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject)
            ?.get("text") as? JsonObject)
            ?.get("runs") as? JsonArray ?: return null
        return firstRuns.firstNotNullOfOrNull { run ->
            (((run as? JsonObject)?.get("navigationEndpoint") as? JsonObject)
                ?.get("browseEndpoint") as? JsonObject)
                ?.get("browseId")?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.startsWith(prefix) }
        }
    }

    private fun isPodcastTrack(title: String, artist: String, durationSeconds: Int?): Boolean {
        if (durationSeconds != null && durationSeconds >= 1500) return true
        val lower = "$title $artist".lowercase()
        return PODCAST_KEYWORDS.any { it in lower }
    }
}
