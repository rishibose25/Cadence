package com.example.playback

/**
 * Central policy guarding audio effects, DJ transitions, and resolver fallback eligibility
 * for metadata-only YouTube identifiers.
 */
object AudioEffectsPolicy {
    fun isYouTubeMetadataOnlyId(trackId: String?): Boolean {
        val cleaned = trackId?.trim()?.lowercase().orEmpty()
        return cleaned.startsWith("ytm:") || cleaned.startsWith("yt:")
    }

    fun areAudioEffectsAllowed(trackId: String?): Boolean =
        !isYouTubeMetadataOnlyId(trackId)
}
