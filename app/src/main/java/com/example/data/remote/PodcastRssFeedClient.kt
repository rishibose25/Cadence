package com.example.data.remote

import com.example.R
import com.example.playback.AuthorizedPlaybackUriRegistry
import com.example.playback.AuthorizedStreamDescriptor
import com.example.playback.PlaybackUriValidator
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.security.MessageDigest

/**
 * Direct HTTPS RSS/Atom fallback client for publisher-provided podcast feeds.
 * Strictly validates both feed and enclosure URLs as public HTTPS audio endpoints
 * and never logs credentials or disallowed URLs.
 */
class PodcastRssFeedClient(
    private val httpClientProvider: () -> OkHttpClient = { BackendClientFactory.sharedOkHttpClient },
) {
    suspend fun fetchRssPodcastFeed(
        feedUrl: String,
        limit: Int = 30,
    ): Pair<UiPodcastShow, List<UiPodcastEpisode>> = withContext(Dispatchers.IO) {
        val validatedFeedUrl = PlaybackUriValidator.validatePublicHttpsAudioUri(feedUrl)
        val request = Request.Builder()
            .url(validatedFeedUrl)
            .header("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml")
            .build()

        val xml = httpClientProvider().newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                error("RSS feed request failed with HTTP ${response.code}")
            }
            response.body?.string().orEmpty()
        }
        require(xml.isNotBlank()) { "RSS feed response was empty." }
        parseFeedXml(feedUrl = validatedFeedUrl, xml = xml, limit = limit.coerceIn(1, 200))
    }

    private fun parseFeedXml(
        feedUrl: String,
        xml: String,
        limit: Int,
    ): Pair<UiPodcastShow, List<UiPodcastEpisode>> {
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        val showId = "rss_show:${shortHash(feedUrl)}"
        var showTitle = "Podcast"
        var showHost = "Podcast"
        var showDescription: String? = null
        var showArtworkUrl: String? = null

        var inItem = false
        var inShowImage = false
        var itemTitle = ""
        var itemDescription: String? = null
        var itemPubDate: String? = null
        var itemDurationSec = 0
        var itemGuid: String? = null
        var itemArtworkUrl: String? = null
        var itemEnclosureUrl: String? = null
        var itemEnclosureMime: String? = null

        val episodes = mutableListOf<UiPodcastEpisode>()
        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT && episodes.size < limit) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name?.lowercase().orEmpty()
                    if (tag == "item" || tag == "entry") {
                        inItem = true
                        inShowImage = false
                        itemTitle = ""
                        itemDescription = null
                        itemPubDate = null
                        itemDurationSec = 0
                        itemGuid = null
                        itemArtworkUrl = null
                        itemEnclosureUrl = null
                        itemEnclosureMime = null
                    } else if (tag == "enclosure" && inItem) {
                        val rawUrl = parser.getAttributeValue(null, "url")?.trim()
                        val rawType = parser.getAttributeValue(null, "type")?.trim()
                        if (!rawUrl.isNullOrBlank()) {
                            runCatching { PlaybackUriValidator.validatePublicHttpsAudioUri(rawUrl) }
                                .getOrNull()?.let { validUrl ->
                                    itemEnclosureUrl = validUrl
                                    itemEnclosureMime = rawType
                                }
                        }
                    } else if (tag == "link" && inItem) {
                        val rel = parser.getAttributeValue(null, "rel")?.trim()?.lowercase()
                        val href = parser.getAttributeValue(null, "href")?.trim()
                        val rawType = parser.getAttributeValue(null, "type")?.trim()
                        if (rel == "enclosure" && !href.isNullOrBlank() && itemEnclosureUrl == null) {
                            runCatching { PlaybackUriValidator.validatePublicHttpsAudioUri(href) }
                                .getOrNull()?.let { validUrl ->
                                    itemEnclosureUrl = validUrl
                                    itemEnclosureMime = rawType
                                }
                        }
                    } else if (tag == "content" && inItem && itemEnclosureUrl == null) {
                        val rawUrl = parser.getAttributeValue(null, "url")?.trim()
                        val rawType = parser.getAttributeValue(null, "type")?.trim()
                        val isAudioCandidate = rawType.isNullOrBlank() ||
                            rawType.startsWith("audio/", ignoreCase = true) ||
                            rawUrl?.contains(".mp3", ignoreCase = true) == true ||
                            rawUrl?.contains(".m4a", ignoreCase = true) == true
                        if (isAudioCandidate && !rawUrl.isNullOrBlank()) {
                            runCatching { PlaybackUriValidator.validatePublicHttpsAudioUri(rawUrl) }
                                .getOrNull()?.let { validUrl ->
                                    itemEnclosureUrl = validUrl
                                    itemEnclosureMime = rawType
                                }
                        }
                    } else if (tag == "image" && !inItem) {
                        inShowImage = true
                        val href = parser.getAttributeValue(null, "href")?.trim()
                        if (!href.isNullOrBlank() && href.startsWith("https://")) {
                            showArtworkUrl = href
                        }
                    } else if (tag == "url" && inShowImage && !inItem) {
                        val urlText = safeNextText(parser).trim()
                        if (urlText.startsWith("https://") && showArtworkUrl == null) {
                            showArtworkUrl = urlText
                        }
                    } else if (tag == "image" && inItem) {
                        val href = parser.getAttributeValue(null, "href")?.trim()
                        if (!href.isNullOrBlank() && href.startsWith("https://")) {
                            itemArtworkUrl = href
                        }
                    } else if (tag == "title" && !inShowImage) {
                        val text = safeNextText(parser).trim()
                        if (text.isNotEmpty()) {
                            if (inItem) itemTitle = text else showTitle = text
                        }
                    } else if (tag == "author") {
                        val text = safeNextText(parser).trim()
                        if (text.isNotEmpty() && !inItem) showHost = text
                    } else if (tag == "description" || tag == "summary") {
                        val text = safeNextText(parser).trim()
                        if (text.isNotEmpty()) {
                            if (inItem) itemDescription = text else showDescription = text
                        }
                    } else if ((tag == "pubdate" || tag == "published") && inItem) {
                        itemPubDate = safeNextText(parser).trim().takeIf { it.isNotEmpty() }
                    } else if (tag == "duration" && inItem) {
                        itemDurationSec = parseDurationSeconds(safeNextText(parser))
                    } else if ((tag == "guid" || tag == "id") && inItem) {
                        itemGuid = safeNextText(parser).trim().takeIf { it.isNotEmpty() }
                    }
                }

                XmlPullParser.END_TAG -> {
                    val tag = parser.name?.lowercase().orEmpty()
                    if (tag == "image" && !inItem) {
                        inShowImage = false
                    }
                    if ((tag == "item" || tag == "entry") && inItem) {
                        inItem = false
                        val audioUrl = itemEnclosureUrl
                        if (audioUrl != null && itemTitle.isNotBlank()) {
                            val epId = "rss_ep:${shortHash(itemGuid ?: audioUrl)}"
                            AuthorizedPlaybackUriRegistry.register(
                                AuthorizedStreamDescriptor(
                                    trackId = epId,
                                    playbackUri = audioUrl,
                                    qualityLabel = "Podcast · RSS Audio",
                                    codec = if (audioUrl.contains(".m4a", ignoreCase = true)) "aac" else "mp3",
                                    mimeType = itemEnclosureMime
                                        ?: if (audioUrl.contains(".m4a", ignoreCase = true)) "audio/mp4" else "audio/mpeg",
                                    offlinePermitted = true,
                                ),
                            )
                            episodes += UiPodcastEpisode(
                                id = epId,
                                showId = showId,
                                showTitle = showTitle,
                                title = itemTitle,
                                description = itemDescription,
                                publishedLabel = itemPubDate,
                                durationSeconds = itemDurationSec,
                                artworkRes = R.drawable.img_album_velvet_static_1795789382118,
                                artworkUrl = itemArtworkUrl ?: showArtworkUrl,
                                enclosureUrl = audioUrl,
                                enclosureMimeType = itemEnclosureMime,
                                feedUrl = feedUrl,
                            )
                        }
                    }
                }
            }
            eventType = parser.next()
        }

        val show = UiPodcastShow(
            id = showId,
            title = showTitle,
            host = showHost,
            artworkRes = R.drawable.img_album_velvet_static_1795789382118,
            artworkUrl = showArtworkUrl,
            description = showDescription?.takeIf { it.isNotBlank() }?.let { "$it\nRSS: $feedUrl" } ?: "RSS: $feedUrl",
            episodeCount = episodes.size,
            latestEpisodeTitle = episodes.firstOrNull()?.title.orEmpty(),
        )
        return show to episodes
    }

    private fun safeNextText(parser: XmlPullParser): String =
        runCatching { parser.nextText() }.getOrDefault("")

    private fun parseDurationSeconds(raw: String): Int {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return 0
        cleaned.toIntOrNull()?.let { return it.coerceAtLeast(0) }
        val parts = cleaned.split(':').mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]).coerceAtLeast(0)
            2 -> (parts[0] * 60 + parts[1]).coerceAtLeast(0)
            else -> 0
        }
    }

    private fun shortHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }
}
