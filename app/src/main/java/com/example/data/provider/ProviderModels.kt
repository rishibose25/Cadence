package com.example.data.provider

import androidx.annotation.DrawableRes
import java.net.URI
import java.util.Locale

enum class ProviderPolicyStatus {
    SUPPORTED,
    METADATA_ONLY,
    OMIT,
    NEEDS_APPROVAL,
}

enum class CatalogContentType {
    MUSIC_TRACK,
    PODCAST_EPISODE,
}

enum class PlaybackAuthorizationMode {
    LOCAL_NATIVE,
    AUTHORIZED_NETWORK_STREAM,
    METADATA_ONLY,
    EXTERNAL_OFFICIAL_LINK,
}

enum class PlaybackEngineTarget {
    RUST_NATIVE_DSP,
    MEDIA3_NETWORK,
    MEDIA3_LOCAL,
    NONE,
}

/**
 * Stable catalog and display metadata only.
 * Intentionally excludes temporary remote playback URLs and expiring stream tokens.
 */
sealed interface CatalogItem {
    val id: String
    val providerId: String
    val providerItemId: String
    val title: String
    val subtitle: String
    val durationSeconds: Int
    val artworkUrl: String?
    @get:DrawableRes val artworkRes: Int
    val contentType: CatalogContentType
    val metadataOnly: Boolean
}

data class CatalogTrack(
    override val id: String,
    override val providerId: String,
    override val providerItemId: String,
    override val title: String,
    val artist: String,
    val album: String,
    override val durationSeconds: Int,
    override val artworkUrl: String? = null,
    @DrawableRes override val artworkRes: Int = 0,
    val trackNumber: Int = 1,
    val year: Int? = null,
    val isExplicit: Boolean = false,
    override val metadataOnly: Boolean = false,
) : CatalogItem {
    override val subtitle: String
        get() = artist

    override val contentType: CatalogContentType
        get() = CatalogContentType.MUSIC_TRACK
}

data class PodcastEpisode(
    override val id: String,
    override val providerId: String,
    override val providerItemId: String,
    val showId: String,
    val showTitle: String,
    val seasonLabel: String? = null,
    override val title: String,
    val description: String? = null,
    val publishedLabel: String? = null,
    override val durationSeconds: Int,
    override val artworkUrl: String? = null,
    @DrawableRes override val artworkRes: Int = 0,
    override val metadataOnly: Boolean = false,
) : CatalogItem {
    override val subtitle: String
        get() = showTitle

    override val contentType: CatalogContentType
        get() = CatalogContentType.PODCAST_EPISODE
}

/**
 * Stable queue entry referencing a [CatalogItem] by ID rather than embedding
 * temporary playback URLs or stream session state.
 */
data class QueueItem(
    val queueId: String,
    val catalogItemId: String,
    val providerId: String,
    val contentType: CatalogContentType,
    val positionIndex: Int,
    val addedAtMs: Long,
)

/**
 * Ephemeral, provider-authorized playback descriptor resolved on demand.
 * Must NOT be persisted into permanent music catalog database tables unless
 * a provider explicitly permits caching (`cachePermitted == true`).
 */
data class PlaybackDescriptor(
    val catalogItemId: String,
    val providerId: String,
    val authorizedUri: String,
    val authorizationMode: PlaybackAuthorizationMode,
    val engineTarget: PlaybackEngineTarget,
    val mimeType: String? = null,
    val codec: String? = null,
    val bitrateKbps: Int? = null,
    val sampleRateHz: Int? = null,
    val expiresAtEpochMs: Long? = null,
    val refreshSupported: Boolean = false,
    val effectsPermitted: Boolean = false,
    val cachePermitted: Boolean = false,
) {
    fun isExpired(nowEpochMs: Long = System.currentTimeMillis(), safetyMarginMs: Long = 30_000L): Boolean {
        val expiry = expiresAtEpochMs ?: return false
        return nowEpochMs + safetyMarginMs >= expiry
    }
}

sealed interface PlaybackDescriptorResult {
    data class Ready(val descriptor: PlaybackDescriptor) : PlaybackDescriptorResult

    data class MetadataOnly(
        val catalogItemId: String,
        val reason: String,
    ) : PlaybackDescriptorResult

    data class ExternalLinkOnly(
        val catalogItemId: String,
        val providerLabel: String,
        val officialUrl: String,
        val reason: String,
    ) : PlaybackDescriptorResult

    data class AuthorizationDenied(
        val catalogItemId: String,
        val reason: String,
        val retryAllowed: Boolean = false,
    ) : PlaybackDescriptorResult

    data class Expired(
        val catalogItemId: String,
        val refreshSupported: Boolean,
        val reason: String,
    ) : PlaybackDescriptorResult

    data class Unavailable(
        val catalogItemId: String,
        val reason: String,
    ) : PlaybackDescriptorResult
}

/**
 * Runtime playback state separated from catalog metadata and queue structure.
 */
data class PlaybackState(
    val currentQueueItem: QueueItem? = null,
    val currentCatalogItem: CatalogItem? = null,
    val activeDescriptor: PlaybackDescriptor? = null,
    val progressMs: Long = 0L,
    val durationMs: Long = 0L,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val errorMessage: String? = null,
    val fallbackUrl: String? = null,
    val nowPlayingTitle: String = "",
    val nowPlayingSubtitle: String = "",
) {
    val canApplyAudioEffects: Boolean
        get() = activeDescriptor?.let {
            it.effectsPermitted &&
                (it.authorizationMode == PlaybackAuthorizationMode.LOCAL_NATIVE ||
                    it.authorizationMode == PlaybackAuthorizationMode.AUTHORIZED_NETWORK_STREAM)
        } ?: false
}

sealed interface ExternalLinkClassification {
    data class OfficialExternalOnly(
        val providerLabel: String,
        val normalizedUrl: String,
        val message: String,
    ) : ExternalLinkClassification

    data class PublisherPodcastFeedCandidate(
        val normalizedUrl: String,
    ) : ExternalLinkClassification

    data class UnsupportedOrInvalid(
        val reason: String,
    ) : ExternalLinkClassification
}

/**
 * Enforces that user-supplied YouTube URLs are treated strictly as external links
 * to YouTube's official app/site and never grant audio extraction or DSP permission.
 */
object ExternalLinkPolicy {
    private val youtubeHosts = setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "music.youtube.com",
        "youtu.be",
        "youtube-nocookie.com",
        "www.youtube-nocookie.com",
    )

    fun classifyUserSuppliedUrl(rawUrl: String): ExternalLinkClassification {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return ExternalLinkClassification.UnsupportedOrInvalid("URL is empty.")
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return ExternalLinkClassification.UnsupportedOrInvalid("Malformed URL.")
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "https" && scheme != "http") {
            return ExternalLinkClassification.UnsupportedOrInvalid("Only HTTP(S) links are supported.")
        }
        val host = uri.host?.lowercase(Locale.ROOT)
            ?: return ExternalLinkClassification.UnsupportedOrInvalid("URL is missing a host.")

        if (host in youtubeHosts || host.endsWith(".youtube.com") || host.endsWith(".googlevideo.com")) {
            val safeOfficialUrl = if (scheme == "http") trimmed.replaceFirst("http://", "https://") else trimmed
            return ExternalLinkClassification.OfficialExternalOnly(
                providerLabel = "YouTube",
                normalizedUrl = safeOfficialUrl,
                message = "YouTube links open in the official YouTube app or website. " +
                    "Cadence does not extract YouTube audio or apply audio effects to YouTube links.",
            )
        }

        if (scheme != "https") {
            return ExternalLinkClassification.UnsupportedOrInvalid("Remote podcast feeds must use HTTPS.")
        }
        return ExternalLinkClassification.PublisherPodcastFeedCandidate(normalizedUrl = trimmed)
    }
}
