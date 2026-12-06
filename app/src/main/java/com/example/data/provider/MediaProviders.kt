package com.example.data.provider

import com.example.data.local.db.DownloadedTrackEntity
import com.example.data.local.db.LocalTrackEntity
import com.example.data.remote.PodcastRssFeedClient
import com.example.playback.PlaybackUriValidator
import com.example.ui.model.LyricsDocument
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

interface CatalogProvider {
    val providerId: String
    val policyStatus: ProviderPolicyStatus

    suspend fun searchTracks(query: String): List<CatalogTrack>
    suspend fun browseTracks(limit: Int = 50): List<CatalogTrack>
    suspend fun getTrack(catalogItemId: String): CatalogTrack?
}

interface PlaybackProvider {
    val providerId: String

    suspend fun resolvePlayback(
        item: CatalogItem,
        forceRefresh: Boolean = false,
    ): PlaybackDescriptorResult
}

interface PodcastFeedProvider : PlaybackProvider {
    val policyStatus: ProviderPolicyStatus

    suspend fun loadFeed(
        feedUrl: String,
        limit: Int = 30,
    ): Result<Pair<UiPodcastShow, List<PodcastEpisode>>>
}

interface LyricsProvider {
    val providerId: String
    val policyStatus: ProviderPolicyStatus

    suspend fun lookupLyrics(track: CatalogTrack, forceRefresh: Boolean = false): LyricsDocument?
}

sealed interface RecognitionOutcome {
    data class Matched(
        val title: String,
        val artist: String,
        val album: String? = null,
        val providerId: String,
    ) : RecognitionOutcome

    data object NoMatch : RecognitionOutcome

    data class Deferred(
        val reason: String,
    ) : RecognitionOutcome
}

interface RecognitionProvider {
    val providerId: String
    val policyStatus: ProviderPolicyStatus

    suspend fun recognizePcmSample(
        pcmMono16Bit: ByteArray,
        sampleRateHz: Int,
    ): RecognitionOutcome
}

/**
 * Audio recognition remains behind [RecognitionProvider] until an approved SDK/API
 * and compatible license are confirmed.
 */
class DeferredRecognitionProvider : RecognitionProvider {
    override val providerId: String = PROVIDER_ID
    override val policyStatus: ProviderPolicyStatus = ProviderPolicyStatus.NEEDS_APPROVAL

    override suspend fun recognizePcmSample(
        pcmMono16Bit: ByteArray,
        sampleRateHz: Int,
    ): RecognitionOutcome = RecognitionOutcome.Deferred(
        reason = "Audio recognition is deferred until an approved recognition provider and license are configured.",
    )

    companion object {
        const val PROVIDER_ID = "recognition_deferred"
    }
}

/**
 * Local device media provider reading MediaStore tracks and app-private downloaded files.
 * Works completely offline even when the Python FastAPI backend is unavailable.
 */
class LocalMediaProvider(
    private val localTracksProvider: suspend () -> List<LocalTrackEntity>,
    private val downloadedTracksProvider: suspend () -> List<DownloadedTrackEntity> = { emptyList() },
    private val rustNativeAvailable: () -> Boolean = { true },
    private val preferRustForAllFormats: () -> Boolean = { false },
) : CatalogProvider, PlaybackProvider {

    override val providerId: String = PROVIDER_ID
    override val policyStatus: ProviderPolicyStatus = ProviderPolicyStatus.SUPPORTED

    override suspend fun searchTracks(query: String): List<CatalogTrack> {
        val trimmed = query.trim()
        val all = browseTracks(limit = Int.MAX_VALUE)
        if (trimmed.isEmpty()) return all
        return all.filter { track ->
            track.title.contains(trimmed, ignoreCase = true) ||
                track.artist.contains(trimmed, ignoreCase = true) ||
                track.album.contains(trimmed, ignoreCase = true)
        }
    }

    override suspend fun browseTracks(limit: Int): List<CatalogTrack> {
        val localTracks = localTracksProvider().map { entity ->
            CatalogTrack(
                id = entity.id,
                providerId = PROVIDER_ID,
                providerItemId = entity.mediaStoreId.toString(),
                title = entity.title,
                artist = entity.artistName,
                album = entity.albumTitle,
                durationSeconds = entity.durationSeconds,
                artworkUrl = entity.artworkUri,
                trackNumber = entity.trackNumber,
                year = entity.year,
                metadataOnly = false,
            )
        }
        val localIds = localTracks.map { it.id }.toSet()
        val downloadedTracks = downloadedTracksProvider()
            .filter {
                it.status == DownloadedTrackEntity.STATUS_COMPLETED &&
                    it.localFilePath.isNotBlank() &&
                    it.trackId !in localIds
            }
            .map { entity ->
                CatalogTrack(
                    id = entity.trackId,
                    providerId = PROVIDER_ID,
                    providerItemId = entity.trackId,
                    title = entity.title,
                    artist = entity.artistName,
                    album = entity.albumTitle,
                    durationSeconds = 0,
                    metadataOnly = false,
                )
            }
        return (localTracks + downloadedTracks).take(limit)
    }

    override suspend fun getTrack(catalogItemId: String): CatalogTrack? =
        browseTracks(limit = Int.MAX_VALUE).firstOrNull { it.id == catalogItemId }

    override suspend fun resolvePlayback(
        item: CatalogItem,
        forceRefresh: Boolean,
    ): PlaybackDescriptorResult {
        val downloaded = downloadedTracksProvider().firstOrNull {
            it.trackId == item.id &&
                it.status == DownloadedTrackEntity.STATUS_COMPLETED &&
                it.localFilePath.isNotBlank()
        }
        if (downloaded != null) {
            val engine = selectLocalEngine(
                mimeType = downloaded.mimeType,
                pathOrUri = downloaded.localFilePath,
            )
            return PlaybackDescriptorResult.Ready(
                PlaybackDescriptor(
                    catalogItemId = item.id,
                    providerId = PROVIDER_ID,
                    authorizedUri = "file://${downloaded.localFilePath}",
                    authorizationMode = PlaybackAuthorizationMode.LOCAL_NATIVE,
                    engineTarget = engine,
                    mimeType = downloaded.mimeType,
                    codec = downloaded.localFilePath.substringAfterLast('.', "").lowercase(Locale.ROOT).ifBlank { null },
                    expiresAtEpochMs = null,
                    refreshSupported = false,
                    effectsPermitted = true,
                    cachePermitted = true,
                ),
            )
        }

        val local = localTracksProvider().firstOrNull { it.id == item.id }
        if (local != null && local.contentUri.isNotBlank()) {
            val engine = selectLocalEngine(
                mimeType = local.mimeType,
                pathOrUri = local.contentUri,
            )
            return PlaybackDescriptorResult.Ready(
                PlaybackDescriptor(
                    catalogItemId = item.id,
                    providerId = PROVIDER_ID,
                    authorizedUri = local.contentUri,
                    authorizationMode = PlaybackAuthorizationMode.LOCAL_NATIVE,
                    engineTarget = engine,
                    mimeType = local.mimeType,
                    codec = inferCodecFromMime(local.mimeType),
                    bitrateKbps = local.bitrateKbps.takeIf { it > 0 },
                    sampleRateHz = local.sampleRateHz.takeIf { it > 0 },
                    expiresAtEpochMs = null,
                    refreshSupported = false,
                    effectsPermitted = true,
                    cachePermitted = true,
                ),
            )
        }

        return PlaybackDescriptorResult.Unavailable(
            catalogItemId = item.id,
            reason = "Local audio file for '${item.title}' is not available on this device.",
        )
    }

    private fun selectLocalEngine(mimeType: String?, pathOrUri: String): PlaybackEngineTarget {
        if (!rustNativeAvailable()) return PlaybackEngineTarget.MEDIA3_LOCAL
        if (preferRustForAllFormats()) return PlaybackEngineTarget.RUST_NATIVE_DSP
        val mime = mimeType?.lowercase(Locale.ROOT).orEmpty()
        val path = pathOrUri.lowercase(Locale.ROOT)
        val isLosslessOrNative = "flac" in mime || "wav" in mime || "alac" in mime || "aiff" in mime ||
            path.endsWith(".flac") || path.endsWith(".wav") || path.endsWith(".aiff") || path.endsWith(".aif")
        return if (isLosslessOrNative) {
            PlaybackEngineTarget.RUST_NATIVE_DSP
        } else {
            PlaybackEngineTarget.MEDIA3_LOCAL
        }
    }

    private fun inferCodecFromMime(mimeType: String?): String? {
        val lower = mimeType?.lowercase(Locale.ROOT).orEmpty()
        return when {
            "flac" in lower -> "flac"
            "wav" in lower -> "wav"
            "alac" in lower -> "alac"
            "opus" in lower -> "opus"
            "ogg" in lower || "vorbis" in lower -> "vorbis"
            "mp4" in lower || "aac" in lower -> "aac"
            "mpeg" in lower || "mp3" in lower -> "mp3"
            else -> null
        }
    }

    companion object {
        const val PROVIDER_ID = "local_media"
    }
}

/**
 * Publisher RSS/Atom podcast provider.
 * Keeps temporary enclosure playback URLs strictly in memory, separate from permanent catalog models.
 */
class PublisherRssPodcastFeedProvider(
    private val feedLoader: suspend (String, Int) -> Pair<UiPodcastShow, List<UiPodcastEpisode>>,
) : PodcastFeedProvider {

    constructor(rssClient: PodcastRssFeedClient = PodcastRssFeedClient()) : this(
        feedLoader = { url, limit -> rssClient.fetchRssPodcastFeed(feedUrl = url, limit = limit) },
    )

    override val providerId: String = PROVIDER_ID
    override val policyStatus: ProviderPolicyStatus = ProviderPolicyStatus.SUPPORTED

    // Ephemeral in-memory map of episodeId -> validated HTTPS enclosure descriptor (never saved to permanent DB)
    private val ephemeralEnclosures = ConcurrentHashMap<String, PlaybackDescriptor>()

    override suspend fun loadFeed(
        feedUrl: String,
        limit: Int,
    ): Result<Pair<UiPodcastShow, List<PodcastEpisode>>> = runCatching {
        val validatedFeedUrl = PlaybackUriValidator.validatePublicHttpsAudioUri(feedUrl)
        val (show, rawEpisodes) = feedLoader(validatedFeedUrl, limit)
        val normalizedEpisodes = rawEpisodes.mapNotNull { ep ->
            val audioUrl = ep.audioFeedUrl?.trim().orEmpty()
            val safeAudioUrl = runCatching {
                PlaybackUriValidator.validatePublicHttpsAudioUri(audioUrl)
            }.getOrNull() ?: return@mapNotNull null

            val isM4a = safeAudioUrl.lowercase(Locale.ROOT).contains(".m4a")
            ephemeralEnclosures[ep.id] = PlaybackDescriptor(
                catalogItemId = ep.id,
                providerId = PROVIDER_ID,
                authorizedUri = safeAudioUrl,
                authorizationMode = PlaybackAuthorizationMode.AUTHORIZED_NETWORK_STREAM,
                engineTarget = PlaybackEngineTarget.MEDIA3_NETWORK,
                mimeType = if (isM4a) "audio/mp4" else "audio/mpeg",
                codec = if (isM4a) "aac" else "mp3",
                expiresAtEpochMs = System.currentTimeMillis() + ENCLOSURE_TTL_MS,
                refreshSupported = true,
                effectsPermitted = true,
                cachePermitted = false,
            )

            PodcastEpisode(
                id = ep.id,
                providerId = PROVIDER_ID,
                providerItemId = ep.id,
                showId = ep.showId,
                showTitle = ep.showTitle,
                title = ep.title,
                description = ep.description,
                publishedLabel = ep.publishedLabel,
                durationSeconds = ep.durationSeconds,
                artworkUrl = ep.artworkUrl,
                artworkRes = ep.artworkRes,
                metadataOnly = false,
            )
        }
        show to normalizedEpisodes
    }

    override suspend fun resolvePlayback(
        item: CatalogItem,
        forceRefresh: Boolean,
    ): PlaybackDescriptorResult {
        val descriptor = ephemeralEnclosures[item.id]
            ?: return PlaybackDescriptorResult.Unavailable(
                catalogItemId = item.id,
                reason = "Reload the publisher RSS feed to refresh this episode's audio enclosure.",
            )
        val safeUri = runCatching {
            PlaybackUriValidator.validatePublicHttpsAudioUri(descriptor.authorizedUri)
        }.getOrNull() ?: return PlaybackDescriptorResult.AuthorizationDenied(
            catalogItemId = item.id,
            reason = "Podcast enclosure host failed HTTPS security validation.",
            retryAllowed = false,
        )
        return PlaybackDescriptorResult.Ready(descriptor.copy(authorizedUri = safeUri))
    }

    fun clearEphemeralDescriptors() {
        ephemeralEnclosures.clear()
    }

    companion object {
        const val PROVIDER_ID = "podcast_rss"
        private const val ENCLOSURE_TTL_MS = 30 * 60 * 1000L
    }
}

/**
 * Coordinates the 7-step catalog-to-playback pipeline while keeping catalog items,
 * queue entries, ephemeral playback descriptors, and playback state strictly separated.
 */
class ProviderCoordinator(
    private val catalogProviders: List<CatalogProvider>,
    private val playbackProviders: Map<String, PlaybackProvider>,
    val podcastFeedProvider: PodcastFeedProvider? = null,
    val lyricsProvider: LyricsProvider? = null,
    val recognitionProvider: RecognitionProvider = DeferredRecognitionProvider(),
) {
    private val catalogIndex = ConcurrentHashMap<String, CatalogItem>()
    private val ephemeralDescriptorCache = ConcurrentHashMap<String, PlaybackDescriptor>()
    private val queueEntries = mutableListOf<QueueItem>()
    private var _playbackState: PlaybackState = PlaybackState()

    val playbackState: PlaybackState
        get() = _playbackState

    val queue: List<QueueItem>
        get() = queueEntries.toList()

    /**
     * Step 1 & 2: Search enabled catalog providers and normalize into [CatalogTrack] items.
     */
    suspend fun searchEnabledCatalogs(query: String): List<CatalogTrack> {
        val results = mutableListOf<CatalogTrack>()
        for (provider in catalogProviders) {
            if (provider.policyStatus == ProviderPolicyStatus.OMIT) continue
            val tracks = runCatching { provider.searchTracks(query) }.getOrDefault(emptyList())
            tracks.forEach { track ->
                catalogIndex[track.id] = track
                results += track
            }
        }
        return results
    }

    /**
     * Step 1 & 2 (Podcasts): Load an authorized publisher RSS/Atom feed.
     */
    suspend fun loadPodcastFeed(
        feedUrl: String,
        limit: Int = 30,
    ): Result<Pair<UiPodcastShow, List<PodcastEpisode>>> {
        val provider = podcastFeedProvider
            ?: return Result.failure(IllegalStateException("PodcastFeedProvider is not configured."))
        return provider.loadFeed(feedUrl, limit).onSuccess { (_, episodes) ->
            episodes.forEach { ep -> catalogIndex[ep.id] = ep }
        }
    }

    /**
     * Step 3: Add a stable catalog item reference to the queue without storing playback URLs.
     */
    fun enqueue(item: CatalogItem, nowMs: Long = System.currentTimeMillis()): QueueItem {
        catalogIndex[item.id] = item
        val entry = QueueItem(
            queueId = "q_${UUID.randomUUID()}",
            catalogItemId = item.id,
            providerId = item.providerId,
            contentType = item.contentType,
            positionIndex = queueEntries.size,
            addedAtMs = nowMs,
        )
        queueEntries += entry
        return entry
    }

    /**
     * Steps 4, 5, 6 & 7: Resolve a temporary [PlaybackDescriptor] only when authorized,
     * enforce refresh cutoff when denied/unsupported, and update [PlaybackState].
     */
    suspend fun prepareQueueItem(
        queueItem: QueueItem,
        forceRefresh: Boolean = false,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): PlaybackDescriptorResult {
        val item = catalogIndex[queueItem.catalogItemId]
            ?: return updateErrorState(
                queueItem = queueItem,
                item = null,
                result = PlaybackDescriptorResult.Unavailable(
                    catalogItemId = queueItem.catalogItemId,
                    reason = "Catalog item is not loaded.",
                ),
            )

        if (item.metadataOnly) {
            return updateErrorState(
                queueItem = queueItem,
                item = item,
                result = PlaybackDescriptorResult.MetadataOnly(
                    catalogItemId = item.id,
                    reason = "This item is metadata-only and does not include an authorized playback stream.",
                ),
            )
        }

        val cached = ephemeralDescriptorCache[item.id]
        if (!forceRefresh && cached != null) {
            if (!cached.isExpired(nowEpochMs)) {
                return applyReadyDescriptor(queueItem, item, cached)
            }
            // Step 7: Refresh ONLY if provider explicitly supports refresh; otherwise stop retrying.
            if (!cached.refreshSupported) {
                ephemeralDescriptorCache.remove(item.id)
                return updateErrorState(
                    queueItem = queueItem,
                    item = item,
                    result = PlaybackDescriptorResult.Expired(
                        catalogItemId = item.id,
                        refreshSupported = false,
                        reason = "Temporary playback descriptor expired and refresh is unavailable for this provider.",
                    ),
                )
            }
        }

        val provider = playbackProviders[item.providerId]
            ?: return updateErrorState(
                queueItem = queueItem,
                item = item,
                result = PlaybackDescriptorResult.Unavailable(
                    catalogItemId = item.id,
                    reason = "No authorized playback provider registered for '${item.providerId}'.",
                ),
            )

        val resolved = provider.resolvePlayback(item = item, forceRefresh = forceRefresh)
        return when (resolved) {
            is PlaybackDescriptorResult.Ready -> {
                ephemeralDescriptorCache[item.id] = resolved.descriptor
                applyReadyDescriptor(queueItem, item, resolved.descriptor)
            }
            is PlaybackDescriptorResult.Expired -> {
                // Single controlled refresh only when explicitly supported and not already refreshing
                if (!forceRefresh && resolved.refreshSupported) {
                    val refreshed = provider.resolvePlayback(item = item, forceRefresh = true)
                    if (refreshed is PlaybackDescriptorResult.Ready) {
                        ephemeralDescriptorCache[item.id] = refreshed.descriptor
                        applyReadyDescriptor(queueItem, item, refreshed.descriptor)
                    } else {
                        ephemeralDescriptorCache.remove(item.id)
                        updateErrorState(queueItem, item, refreshed)
                    }
                } else {
                    ephemeralDescriptorCache.remove(item.id)
                    updateErrorState(queueItem, item, resolved)
                }
            }
            else -> {
                ephemeralDescriptorCache.remove(item.id)
                updateErrorState(queueItem, item, resolved)
            }
        }
    }

    fun updatePlayerProgress(
        progressMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
        isBuffering: Boolean = false,
    ): PlaybackState {
        _playbackState = _playbackState.copy(
            progressMs = progressMs.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L),
            isPlaying = isPlaying,
            isBuffering = isBuffering,
        )
        return _playbackState
    }

    private fun applyReadyDescriptor(
        queueItem: QueueItem,
        item: CatalogItem,
        descriptor: PlaybackDescriptor,
    ): PlaybackDescriptorResult.Ready {
        _playbackState = PlaybackState(
            currentQueueItem = queueItem,
            currentCatalogItem = item,
            activeDescriptor = descriptor,
            progressMs = 0L,
            durationMs = item.durationSeconds * 1_000L,
            isPlaying = false,
            isBuffering = false,
            errorMessage = null,
            fallbackUrl = null,
            nowPlayingTitle = item.title,
            nowPlayingSubtitle = item.subtitle,
        )
        return PlaybackDescriptorResult.Ready(descriptor)
    }

    private fun updateErrorState(
        queueItem: QueueItem,
        item: CatalogItem?,
        result: PlaybackDescriptorResult,
    ): PlaybackDescriptorResult {
        val message = when (result) {
            is PlaybackDescriptorResult.Ready -> null
            is PlaybackDescriptorResult.MetadataOnly -> result.reason
            is PlaybackDescriptorResult.ExternalLinkOnly -> result.reason
            is PlaybackDescriptorResult.AuthorizationDenied -> result.reason
            is PlaybackDescriptorResult.Expired -> result.reason
            is PlaybackDescriptorResult.Unavailable -> result.reason
        }
        val fallbackUrl = (result as? PlaybackDescriptorResult.ExternalLinkOnly)?.officialUrl
        _playbackState = PlaybackState(
            currentQueueItem = queueItem,
            currentCatalogItem = item,
            activeDescriptor = null,
            progressMs = 0L,
            durationMs = (item?.durationSeconds ?: 0) * 1_000L,
            isPlaying = false,
            isBuffering = false,
            errorMessage = message,
            fallbackUrl = fallbackUrl,
            nowPlayingTitle = item?.title.orEmpty(),
            nowPlayingSubtitle = item?.subtitle.orEmpty(),
        )
        return result
    }
}
