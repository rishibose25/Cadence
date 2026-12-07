package com.example.playback

import java.util.LinkedHashMap

/**
 * Authorized remote playback descriptor attached to a podcast episode or licensed audio item
 * from a source with documented audio playback permission (e.g., publisher-provided podcast
 * RSS/Atom audio enclosures).
 */
data class AuthorizedStreamDescriptor(
    val trackId: String,
    val playbackUri: String,
    val qualityLabel: String,
    val codec: String? = null,
    val mimeType: String? = null,
    val bitrateKbps: Int? = null,
    val offlinePermitted: Boolean = false,
    val durationSeconds: Int? = null,
    val contentLengthBytes: Long? = null,
)

/**
 * Process-scoped, bounded thread-safe registry mapping track/episode IDs to verified
 * authorized HTTPS audio playback descriptors. Never stores YouTube video streams.
 */
object AuthorizedPlaybackUriRegistry {
    private const val MAX_ENTRIES = 512
    private val lock = Any()
    private val descriptors = object : LinkedHashMap<String, AuthorizedStreamDescriptor>(64, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, AuthorizedStreamDescriptor>?,
        ): Boolean = size > MAX_ENTRIES
    }

    fun register(descriptor: AuthorizedStreamDescriptor) {
        val cleanId = descriptor.trackId.trim()
        val cleanUri = descriptor.playbackUri.trim()
        if (cleanId.isEmpty() || cleanUri.isEmpty()) return
        if (cleanId.startsWith("ytm:") || cleanId.startsWith("yt:")) return
        if (runCatching { PlaybackUriValidator.validatePublicHttpsAudioUri(cleanUri) }.isFailure) {
            return
        }
        synchronized(lock) {
            descriptors[cleanId] = descriptor.copy(trackId = cleanId, playbackUri = cleanUri)
        }
    }

    fun get(trackId: String): AuthorizedStreamDescriptor? = synchronized(lock) {
        descriptors[trackId.trim()]
    }

    fun clear() {
        synchronized(lock) {
            descriptors.clear()
        }
    }
}
