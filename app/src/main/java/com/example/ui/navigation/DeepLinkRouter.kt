package com.example.ui.navigation

import android.content.Intent
import android.net.Uri

sealed interface DeepLinkAction {
    data class OpenTrack(val trackId: String, val rawUrl: String? = null) : DeepLinkAction
    data class OpenAlbum(val albumId: String) : DeepLinkAction
    data class OpenArtist(val artistId: String) : DeepLinkAction
    data class OpenPlaylist(val playlistId: String) : DeepLinkAction
    data class ImportLink(val url: String) : DeepLinkAction
    data class OpenSearch(val query: String?) : DeepLinkAction
    data class AuthCallback(
        val state: String? = null,
        val status: String? = null,
        val cookieHeader: String? = null,
        val visitorData: String? = null,
        val dataSyncId: String? = null,
        val accountLabel: String? = null,
        val error: String? = null,
        val errorDescription: String? = null,
    ) : DeepLinkAction
}

object DeepLinkRouter {

    fun parseIntent(intent: Intent?): DeepLinkAction? {
        if (intent == null) return null
        if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)
            val cleaned = sharedText?.trim()
            if (!cleaned.isNullOrBlank()) {
                val extractedUrl = Regex("https?://\\S+").find(cleaned)?.value ?: cleaned
                return parseUriString(extractedUrl) ?: DeepLinkAction.ImportLink(extractedUrl)
            }
        }
        val dataString = intent.dataString ?: intent.data?.toString() ?: return null
        return parseUriString(dataString)
    }

    fun parseUri(uri: Uri?): DeepLinkAction? {
        uri ?: return null
        return parseUriString(uri.toString())
    }

    fun parseUriString(rawUri: String?): DeepLinkAction? {
        val trimmed = rawUri?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val parsed = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        val scheme = parsed.scheme?.lowercase().orEmpty()
        val host = parsed.host?.lowercase().orEmpty()
        val segments = parsed.pathSegments.orEmpty().filter { it.isNotBlank() }

        if (scheme == "cadence") {
            val firstPath = segments.firstOrNull()
            return when (host) {
                "track" -> firstPath?.let { DeepLinkAction.OpenTrack(trackId = normalizeYtmOrDirectId(it)) }
                "album" -> firstPath?.let { DeepLinkAction.OpenAlbum(albumId = normalizeYtmOrDirectId(it)) }
                "artist" -> firstPath?.let { DeepLinkAction.OpenArtist(artistId = normalizeYtmOrDirectId(it)) }
                "playlist" -> firstPath?.let { DeepLinkAction.OpenPlaylist(playlistId = it) }
                "import" -> parsed.getQueryParameter("url")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { DeepLinkAction.ImportLink(it) }
                "search" -> DeepLinkAction.OpenSearch(parsed.getQueryParameter("q"))
                "auth" -> if (firstPath.equals("callback", ignoreCase = true)) {
                    DeepLinkAction.AuthCallback(
                        state = parsed.getQueryParameter("state"),
                        status = parsed.getQueryParameter("status"),
                        cookieHeader = parsed.getQueryParameter("cookie"),
                        visitorData = parsed.getQueryParameter("visitor_data"),
                        dataSyncId = parsed.getQueryParameter("data_sync_id"),
                        accountLabel = parsed.getQueryParameter("account_label"),
                        error = parsed.getQueryParameter("error"),
                        errorDescription = parsed.getQueryParameter("error_description"),
                    )
                } else {
                    null
                }
                else -> firstPath?.let {
                    if (host.isBlank()) DeepLinkAction.OpenSearch(it) else null
                }
            }
        }

        if (scheme == "http" || scheme == "https") {
            if (host.endsWith("youtube.com") || host == "youtu.be") {
                val videoId = parsed.getQueryParameter("v")
                    ?: if (host == "youtu.be") segments.firstOrNull() else null
                val listId = parsed.getQueryParameter("list")
                val path = parsed.path.orEmpty()

                if (!listId.isNullOrBlank() && path.startsWith("/playlist")) {
                    return DeepLinkAction.ImportLink(trimmed)
                }
                if (!videoId.isNullOrBlank()) {
                    return DeepLinkAction.OpenTrack(
                        trackId = normalizeYtmOrDirectId(videoId),
                        rawUrl = trimmed,
                    )
                }
                if (path.startsWith("/browse/") && segments.size >= 2) {
                    val browseId = segments[1]
                    return if (browseId.startsWith("MPRE")) {
                        DeepLinkAction.OpenAlbum(normalizeYtmOrDirectId(browseId))
                    } else {
                        DeepLinkAction.ImportLink(trimmed)
                    }
                }
                if (path.startsWith("/channel/") && segments.size >= 2) {
                    return DeepLinkAction.OpenArtist(normalizeYtmOrDirectId(segments[1]))
                }
                if (path.startsWith("/search")) {
                    return DeepLinkAction.OpenSearch(parsed.getQueryParameter("q"))
                }
                return DeepLinkAction.ImportLink(trimmed)
            }

            if (host == "open.spotify.com") {
                return DeepLinkAction.ImportLink(trimmed)
            }
        }

        return null
    }

    private fun normalizeYtmOrDirectId(rawId: String): String {
        val clean = rawId.trim()
        return if (clean.contains(":")) clean else "ytm:$clean"
    }
}
