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
import java.io.IOException

/**
 * Dedicated client for fetching and parsing publisher-provided Podcast RSS/Atom XML feeds
 * strictly over validated HTTPS.
 *
 * Scoped exclusively to the opt-in Podcasts section — never used for music catalog search
 * or music playback.
 */
class PodcastRssFeedClient(
    private val httpClient: OkHttpClient = BackendClientFactory.sharedOkHttpClient,
) {
    suspend fun fetchRssPodcastFeed(
        feedUrl: String,
        limit: Int = 30,
    ): Pair<UiPodcastShow, List<UiPodcastEpisode>> {
        val safeFeedUrl = PlaybackUriValidator.validatePublicHttpsAudioUri(feedUrl)
        val xml = executeGet(safeFeedUrl)
        return parseRssPodcastFeedXml(xml = xml, feedUrl = safeFeedUrl, limit = limit)
    }

    private suspend fun executeGet(url: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/rss+xml, application/xml, text/xml")
            .header("User-Agent", "CadenceAndroid/0.1.0")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} from ${request.url.host}")
            }
            response.body?.string() ?: throw IOException("Empty response body from ${request.url.host}")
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
            val durationSec = parseDurationSeconds(extractXmlTag(block, "itunes:duration"))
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

    private fun upgradeToHttps(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.removePrefix("http://")
            else -> null
        }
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

    private fun parseDurationSeconds(raw: String?): Int {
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
}
