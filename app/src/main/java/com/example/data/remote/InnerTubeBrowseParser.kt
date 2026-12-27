package com.example.data.remote

import com.example.R
import com.example.ui.model.FeaturedSectionKind
import com.example.ui.model.UiAlbum
import com.example.ui.model.UiArtist
import com.example.ui.model.UiFeaturedSection
import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiTrack
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Defensive JSON parsers for InnerTube browse/detail/suggestion payloads
 * (`music/get_search_suggestions`, `FEmusic_home`, album `MPREb_*`, artist `UC*`, playlist `VL*`).
 */
internal object InnerTubeBrowseParser {
    private val YEAR_REGEX = Regex("\\b(19|20)\\d{2}\\b")

    fun parseSearchSuggestions(root: JsonObject, limit: Int = 8): List<String> {
        val out = mutableListOf<String>()
        val seen = HashSet<String>()
        val renderers = mutableListOf<JsonObject>()
        InnerTubeJsonParser.collectRenderers(
            root,
            setOf("searchSuggestionRenderer", "historySuggestionRenderer"),
            renderers,
        )
        for (renderer in renderers) {
            if (out.size >= limit) break
            val text = InnerTubeJsonParser.extractText(renderer["suggestion"])?.trim()
                ?: ((renderer["navigationEndpoint"] as? JsonObject)?.get("searchEndpoint") as? JsonObject)
                    ?.get("query")?.jsonPrimitive?.contentOrNull?.trim()
                ?: continue
            if (text.isNotEmpty() && seen.add(text.lowercase())) {
                out.add(text)
            }
        }
        return out
    }

    fun parseMoodChips(root: JsonObject, limit: Int = 10): List<InnerTubeMoodChip> {
        val chipRenderers = mutableListOf<JsonObject>()
        InnerTubeJsonParser.collectRenderers(root, setOf("chipCloudChipRenderer"), chipRenderers)
        val out = mutableListOf<InnerTubeMoodChip>()
        val seen = HashSet<String>()
        for ((index, chip) in chipRenderers.withIndex()) {
            if (out.size >= limit) break
            val label = InnerTubeJsonParser.extractText(chip["text"])?.trim() ?: continue
            val params = ((chip["navigationEndpoint"] as? JsonObject)
                ?.get("browseEndpoint") as? JsonObject)
                ?.get("params")?.jsonPrimitive?.contentOrNull?.trim()
                ?: continue
            if (params.isEmpty() || !seen.add(label.lowercase())) continue
            out.add(
                InnerTubeMoodChip(
                    id = "mood_${index}_${label.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
                    label = label,
                    params = params,
                ),
            )
        }
        return out
    }

    fun parseFeaturedSections(
        root: JsonObject,
        limitPerSection: Int = 12,
        includeVideos: Boolean = false,
    ): List<UiFeaturedSection> {
        val carousels = mutableListOf<JsonObject>()
        InnerTubeJsonParser.collectRenderers(root, setOf("musicCarouselShelfRenderer"), carousels)
        val sections = mutableListOf<UiFeaturedSection>()

        for ((index, shelf) in carousels.withIndex()) {
            val header = ((shelf["header"] as? JsonObject)
                ?.get("musicCarouselShelfBasicHeaderRenderer") as? JsonObject)
            val title = InnerTubeJsonParser.extractText(header?.get("title")) ?: continue
            val contents = shelf["contents"] as? JsonArray ?: continue
            val shelfJson = JsonObject(mapOf("contents" to contents))

            val lowerTitle = title.lowercase()
            val isMix = "mix" in lowerTitle ||
                "supermix" in lowerTitle ||
                "discover" in lowerTitle ||
                "replay" in lowerTitle ||
                "radio" in lowerTitle ||
                "listen again" in lowerTitle

            val tracks = InnerTubeJsonParser.parseTracks(
                root = shelfJson,
                limit = limitPerSection,
                includeVideos = includeVideos,
                audioFirstDedup = true,
                shelfHint = title,
            )
            val albums = InnerTubeJsonParser.parseAlbums(shelfJson, limitPerSection)
            val playlists = InnerTubeJsonParser.parsePlaylists(shelfJson, limitPerSection)

            val section = when {
                (lowerTitle.contains("playlist") || lowerTitle.contains("mix") || lowerTitle.contains("radio")) && playlists.isNotEmpty() -> {
                    UiFeaturedSection(
                        id = "ytm_featured_pl_$index",
                        title = title,
                        kind = FeaturedSectionKind.PLAYLISTS,
                        playlists = playlists.map { it.toUiPlaylist() },
                        isMixSection = isMix,
                    )
                }
                (lowerTitle.contains("album") || lowerTitle.contains("release") || lowerTitle.contains("single")) && albums.isNotEmpty() -> {
                    UiFeaturedSection(
                        id = "ytm_featured_alb_$index",
                        title = title,
                        kind = FeaturedSectionKind.ALBUMS,
                        albums = albums.map { it.toUiAlbum() },
                    )
                }
                tracks.isNotEmpty() -> {
                    UiFeaturedSection(
                        id = "ytm_featured_trk_$index",
                        title = title,
                        kind = FeaturedSectionKind.TRACKS,
                        tracks = tracks.map { it.toUiTrack() },
                        isMixSection = isMix,
                    )
                }
                albums.isNotEmpty() -> {
                    UiFeaturedSection(
                        id = "ytm_featured_alb_$index",
                        title = title,
                        kind = FeaturedSectionKind.ALBUMS,
                        albums = albums.map { it.toUiAlbum() },
                    )
                }
                playlists.isNotEmpty() -> {
                    UiFeaturedSection(
                        id = "ytm_featured_pl_$index",
                        title = title,
                        kind = FeaturedSectionKind.PLAYLISTS,
                        playlists = playlists.map { it.toUiPlaylist() },
                        isMixSection = isMix,
                    )
                }
                else -> null
            }
            if (section != null) {
                sections.add(section)
            }
            if (sections.size >= 10) break
        }
        return sections
    }

    fun parseAlbumDetail(root: JsonObject, albumId: String): UiAlbum? {
        val header = findFirstHeader(
            root,
            setOf("musicResponsiveHeaderRenderer", "musicDetailHeaderRenderer"),
        )
        val title = InnerTubeJsonParser.extractText(header?.get("title")) ?: return null
        val subtitle = InnerTubeJsonParser.extractText(header?.get("subtitle")).orEmpty()
        val year = YEAR_REGEX.find(subtitle)?.value?.toIntOrNull() ?: 2024
        val artworkUrl = InnerTubeJsonParser.pickBestThumbnail(header?.get("thumbnail"))
        val description = InnerTubeJsonParser.extractText(header?.get("description"))
            ?: InnerTubeJsonParser.extractText(
                ((header?.get("description") as? JsonObject)?.get("musicDescriptionShelfRenderer") as? JsonObject)
                    ?.get("description"),
            )

        val artistNameFromSubtitle = subtitle
            .split("•", "·")
            .map { it.trim() }
            .firstOrNull {
                it.isNotEmpty() &&
                    it.lowercase() !in setOf("album", "single", "ep") &&
                    !YEAR_REGEX.matches(it)
            }
            ?: "Various Artists"

        val normalizedAlbumId = if (albumId.startsWith("ytm:")) albumId else "ytm:$albumId"
        val parsedTracks = InnerTubeJsonParser.parseTracks(root, limit = 100)
        val tracks = parsedTracks.mapIndexed { idx, item ->
            item.toUiTrack(
                fallbackArtistName = artistNameFromSubtitle,
                fallbackAlbumId = normalizedAlbumId,
                fallbackAlbumTitle = title,
                fallbackArtworkUrl = artworkUrl,
                trackNumber = idx + 1,
                fallbackYear = year,
            )
        }

        return UiAlbum(
            id = normalizedAlbumId,
            title = title,
            artistId = tracks.firstOrNull()?.artistId ?: "yt_artist_unknown",
            artistName = artistNameFromSubtitle,
            year = year,
            artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
            artworkUrl = artworkUrl,
            description = description,
            tracks = tracks,
        )
    }

    fun parseArtistDetail(root: JsonObject, artistId: String): Pair<UiArtist, List<UiArtist>>? {
        val header = findFirstHeader(
            root,
            setOf("musicImmersiveHeaderRenderer", "musicVisualHeaderRenderer", "musicHeaderRenderer"),
        )
        val name = InnerTubeJsonParser.extractText(header?.get("title")) ?: return null
        val description = InnerTubeJsonParser.extractText(header?.get("description"))
        val subscribers = InnerTubeJsonParser.extractText(
            (((header?.get("subscriptionButton") as? JsonObject)
                ?.get("subscribeButtonRenderer") as? JsonObject)
                ?.get("subscriberCountText")),
        ) ?: "YouTube Music Artist"
        val artworkUrl = InnerTubeJsonParser.pickBestThumbnail(
            header?.get("thumbnail") ?: header?.get("foregroundThumbnail"),
        )
        val normalizedArtistId = if (artistId.startsWith("ytm:")) artistId else "ytm:$artistId"

        val topTracks = InnerTubeJsonParser.parseTracks(root, limit = 20).map {
            it.toUiTrack(
                fallbackArtistId = normalizedArtistId,
                fallbackArtistName = name,
                fallbackArtworkUrl = artworkUrl,
            )
        }
        val albums = InnerTubeJsonParser.parseAlbums(root, limit = 16).map {
            it.toUiAlbum(fallbackArtistId = normalizedArtistId, fallbackArtistName = name)
        }
        val related = InnerTubeJsonParser.parseArtists(root, limit = 12)
            .filterNot { it.artistId == artistId.removePrefix("ytm:").removePrefix("yt:") }
            .map {
                UiArtist(
                    id = "ytm:${it.artistId}",
                    name = it.name,
                    monthlyListenersLabel = it.subtitle ?: "Related artist",
                    artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                    artworkUrl = it.artworkUrl,
                    topTracks = emptyList(),
                    albums = emptyList(),
                    relatedArtistIds = emptyList(),
                )
            }

        val artist = UiArtist(
            id = normalizedArtistId,
            name = name,
            monthlyListenersLabel = subscribers,
            artworkRes = R.drawable.img_album_velvet_static_1795789382118,
            artworkUrl = artworkUrl,
            description = description,
            topTracks = topTracks,
            albums = albums,
            relatedArtistIds = related.map { it.id },
        )
        return artist to related
    }

    fun parsePlaylistDetail(root: JsonObject, playlistId: String): UiPlaylist? {
        val header = findFirstHeader(
            root,
            setOf("musicResponsiveHeaderRenderer", "musicDetailHeaderRenderer"),
        )
        val title = InnerTubeJsonParser.extractText(header?.get("title")) ?: return null
        val subtitle = InnerTubeJsonParser.extractText(header?.get("subtitle"))
            ?: "YouTube Music Playlist"
        val artworkUrl = InnerTubeJsonParser.pickBestThumbnail(header?.get("thumbnail"))
        val cleanId = playlistId.removePrefix("yt:playlist:").removePrefix("VL")
        val tracks = InnerTubeJsonParser.parseTracks(root, limit = 100).mapIndexed { idx, item ->
            item.toUiTrack(fallbackArtworkUrl = artworkUrl, trackNumber = idx + 1)
        }
        return UiPlaylist(
            id = "yt:playlist:$cleanId",
            title = title,
            subtitle = subtitle,
            artworkRes = R.drawable.img_album_abyssal_bloom_1795789384016,
            artworkUrl = artworkUrl ?: tracks.firstOrNull()?.artworkUrl,
            tracks = tracks,
        )
    }

    private fun findFirstHeader(root: JsonObject, keys: Set<String>): JsonObject? {
        val matches = mutableListOf<JsonObject>()
        InnerTubeJsonParser.collectRenderers(root, keys, matches)
        return matches.firstOrNull()
    }

    fun DirectInnerTubeTrackResult.toUiTrack(
        fallbackArtistId: String = "yt_artist_unknown",
        fallbackArtistName: String = "YouTube Music",
        fallbackAlbumId: String? = null,
        fallbackAlbumTitle: String? = null,
        fallbackArtworkUrl: String? = null,
        trackNumber: Int = 1,
        fallbackYear: Int = 2024,
    ): UiTrack = UiTrack(
        id = "yt:$videoId",
        title = title,
        artistId = artistId?.let { "ytm:$it" } ?: fallbackArtistId,
        artistName = artistName.ifBlank { fallbackArtistName },
        albumId = albumId?.let { "ytm:$it" } ?: fallbackAlbumId ?: "yt_album_$videoId",
        albumTitle = albumTitle ?: fallbackAlbumTitle ?: "YouTube Music",
        durationSeconds = durationSeconds ?: 0,
        artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
        artworkUrl = artworkUrl ?: fallbackArtworkUrl,
        trackNumber = trackNumber,
        year = year ?: fallbackYear,
        qualityLabel = when (mediaKind) {
            InnerTubeMediaKind.UPLOAD -> "Upload"
            InnerTubeMediaKind.PODCAST -> "Podcast"
            InnerTubeMediaKind.VIDEO -> "Video"
            else -> "InnerTube"
        },
        isPodcastEpisode = isPodcast || mediaKind == InnerTubeMediaKind.PODCAST,
    )

    private fun DirectInnerTubeAlbumResult.toUiAlbum(
        fallbackArtistId: String = "yt_artist_unknown",
        fallbackArtistName: String = "Various Artists",
    ): UiAlbum = UiAlbum(
        id = "ytm:$albumId",
        title = title,
        artistId = artistId?.let { "ytm:$it" } ?: fallbackArtistId,
        artistName = artistName.ifBlank { fallbackArtistName },
        year = year ?: 2024,
        artworkRes = R.drawable.img_album_midnight_echo_1795789382133,
        artworkUrl = artworkUrl,
        tracks = emptyList(),
    )

    private fun DirectInnerTubePlaylistResult.toUiPlaylist(): UiPlaylist = UiPlaylist(
        id = "yt:playlist:$playlistId",
        title = title,
        subtitle = subtitle ?: "YouTube Music Playlist",
        artworkRes = R.drawable.img_album_abyssal_bloom_1795789384016,
        artworkUrl = artworkUrl,
        tracks = emptyList(),
    )
}
