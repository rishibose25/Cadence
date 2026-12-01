package com.example.data.playlist

import com.example.ui.model.UiPlaylist
import com.example.ui.model.UiTrack
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class PortablePlaylistTrackJson(
    val id: String? = null,
    val title: String,
    val artist: String = "Unknown Artist",
    val album: String = "",
    @SerialName("duration_seconds")
    val durationSeconds: Int? = null,
    val uri: String? = null,
)

@Serializable
data class PortablePlaylistDocument(
    val format: String = "cadence_playlist",
    val version: Int = 1,
    val title: String,
    val subtitle: String = "",
    val tracks: List<PortablePlaylistTrackJson>,
)

data class ImportedTrackSeed(
    val title: String,
    val artist: String,
    val album: String = "",
    val durationSeconds: Int? = null,
    val uri: String? = null,
    val preResolvedTrack: UiTrack? = null,
)

data class ParsedPlaylistImport(
    val title: String,
    val subtitle: String = "",
    val source: String,
    val sourceUrl: String? = null,
    val seeds: List<ImportedTrackSeed>,
)

object PlaylistPortability {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun parseM3u(raw: String, fallbackTitle: String = "Imported M3U Playlist"): Result<ParsedPlaylistImport> =
        runCatching {
            val cleanedFallback = fallbackTitle.trim().ifBlank { "Imported M3U Playlist" }
            var playlistTitle = cleanedFallback
            val seeds = mutableListOf<ImportedTrackSeed>()

            var pendingDuration: Int? = null
            var pendingArtist: String? = null
            var pendingTitle: String? = null

            raw.lineSequence().forEach { rawLine ->
                val line = rawLine.trim().trimStart('\uFEFF')
                if (line.isEmpty() || line.equals("#EXTM3U", ignoreCase = true)) {
                    return@forEach
                }
                if (line.startsWith("#PLAYLIST:", ignoreCase = true)) {
                    val name = line.substringAfter(':').trim()
                    if (name.isNotEmpty()) {
                        playlistTitle = name
                    }
                    return@forEach
                }
                if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                    val payload = line.substringAfter(':')
                    val commaIdx = payload.indexOf(',')
                    val durText = if (commaIdx >= 0) payload.substring(0, commaIdx) else payload
                    val meta = if (commaIdx >= 0) payload.substring(commaIdx + 1).trim() else ""
                    pendingDuration = durText.trim()
                        .split(' ')
                        .firstOrNull()
                        ?.toIntOrNull()
                        ?.takeIf { it > 0 }
                    if (" - " in meta) {
                        val splitIdx = meta.indexOf(" - ")
                        pendingArtist = meta.substring(0, splitIdx).trim()
                        pendingTitle = meta.substring(splitIdx + 3).trim()
                    } else if (meta.isNotEmpty()) {
                        pendingTitle = meta
                    }
                    return@forEach
                }
                if (line.startsWith('#')) {
                    return@forEach
                }

                val filenameStem = line
                    .substringAfterLast('/')
                    .substringAfterLast('\\')
                    .substringBeforeLast('.')
                    .replace('_', ' ')
                    .trim()

                val title = pendingTitle?.takeIf { it.isNotBlank() } ?: filenameStem
                val artist = pendingArtist?.takeIf { it.isNotBlank() } ?: "Unknown Artist"
                val duration = pendingDuration

                pendingTitle = null
                pendingArtist = null
                pendingDuration = null

                if (title.isNotBlank()) {
                    seeds += ImportedTrackSeed(
                        title = title,
                        artist = artist,
                        album = playlistTitle,
                        durationSeconds = duration,
                        uri = line,
                    )
                }
            }

            require(seeds.isNotEmpty()) { "No playable entries found in M3U playlist." }
            ParsedPlaylistImport(
                title = playlistTitle,
                subtitle = "${seeds.size} imported entries",
                source = "m3u",
                seeds = seeds,
            )
        }

    fun parseJson(raw: String, fallbackTitle: String = "Imported JSON Playlist"): Result<ParsedPlaylistImport> =
        runCatching {
            val cleaned = raw.trim().trimStart('\uFEFF')
            require(cleaned.isNotEmpty()) { "JSON playlist file is empty." }

            val element = json.parseToJsonElement(cleaned)
            val cleanedFallback = fallbackTitle.trim().ifBlank { "Imported JSON Playlist" }

            val (title, subtitle, trackArray) = when (element) {
                is JsonArray -> Triple(cleanedFallback, "", element)
                is JsonObject -> {
                    val objTitle = element["title"]?.jsonPrimitive?.contentOrNull
                        ?: element["name"]?.jsonPrimitive?.contentOrNull
                        ?: cleanedFallback
                    val objSubtitle = element["subtitle"]?.jsonPrimitive?.contentOrNull
                        ?: element["description"]?.jsonPrimitive?.contentOrNull
                        ?: ""
                    val tracksEl = element["tracks"] ?: element["items"]
                        ?: error("JSON playlist object is missing a 'tracks' array.")
                    Triple(objTitle, objSubtitle, tracksEl.jsonArray)
                }
                else -> error("Unsupported JSON playlist format.")
            }

            val seeds = trackArray.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val trackTitle = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: obj["name"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: return@mapNotNull null
                if (trackTitle.isEmpty()) return@mapNotNull null
                val artist = obj["artist"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: obj["artistName"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: obj["artists"]?.let { artistsEl ->
                        runCatching {
                            artistsEl.jsonArray.mapNotNull { a ->
                                (a as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
                                    ?: a.jsonPrimitive.contentOrNull
                            }.joinToString(", ")
                        }.getOrNull()
                    }
                    ?: "Unknown Artist"
                val album = obj["album"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: obj["albumTitle"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: ""
                val duration = obj["duration_seconds"]?.jsonPrimitive?.intOrNull
                    ?: obj["durationSeconds"]?.jsonPrimitive?.intOrNull
                    ?: obj["duration_ms"]?.jsonPrimitive?.intOrNull?.let { it / 1_000 }
                val uri = obj["uri"]?.jsonPrimitive?.contentOrNull
                    ?: obj["url"]?.jsonPrimitive?.contentOrNull
                    ?: obj["id"]?.jsonPrimitive?.contentOrNull

                ImportedTrackSeed(
                    title = trackTitle,
                    artist = artist.ifBlank { "Unknown Artist" },
                    album = album,
                    durationSeconds = duration?.takeIf { it > 0 },
                    uri = uri,
                )
            }

            require(seeds.isNotEmpty()) { "No valid tracks found in JSON playlist." }
            ParsedPlaylistImport(
                title = title.ifBlank { cleanedFallback },
                subtitle = subtitle.ifBlank { "${seeds.size} imported entries" },
                source = "json",
                seeds = seeds,
            )
        }

    fun exportM3u(playlist: UiPlaylist): String = buildString {
        append("#EXTM3U\n")
        val cleanTitle = playlist.title.replace("\r", " ").replace("\n", " ").trim()
        if (cleanTitle.isNotEmpty()) {
            append("#PLAYLIST:").append(cleanTitle).append('\n')
        }
        playlist.tracks.forEach { track ->
            val duration = track.durationSeconds.takeIf { it > 0 } ?: -1
            val artist = track.artistName.replace("\r", " ").replace("\n", " ")
            val title = track.title.replace("\r", " ").replace("\n", " ")
            append("#EXTINF:").append(duration).append(',').append(artist).append(" - ").append(title).append('\n')
            append(ShareUtils.canonicalTrackUri(track)).append('\n')
        }
    }

    fun exportJson(playlist: UiPlaylist): String {
        val doc = PortablePlaylistDocument(
            title = playlist.title,
            subtitle = playlist.subtitle,
            tracks = playlist.tracks.map { track ->
                PortablePlaylistTrackJson(
                    id = track.id,
                    title = track.title,
                    artist = track.artistName,
                    album = track.albumTitle,
                    durationSeconds = track.durationSeconds.takeIf { it > 0 },
                    uri = ShareUtils.canonicalTrackUri(track),
                )
            },
        )
        return json.encodeToString(doc)
    }
}
