package com.example.ui.model

import androidx.annotation.DrawableRes
import com.example.R

/**
 * Resolves and validates bundled artwork drawable IDs across APK upgrades.
 *
 * Android `R.drawable.*` integer constants are re-assigned by `aapt2` whenever any drawable
 * resource is added or removed. Persisting raw `R.drawable.*` integers in Room or
 * SharedPreferences can cause a previously saved ID to shift onto an unrelated drawable
 * (such as a widget/notification icon) after an app update.
 *
 * This resolver:
 * 1. Maps known bundled catalog entities deterministically by stable string ID (never trusting
 *    stale persisted integers for bundled items).
 * 2. Validates persisted integers for non-bundled items against the allowlist of valid album
 *    artwork drawables, falling back safely if an integer no longer refers to album artwork.
 */
object ArtworkResResolver {
    @DrawableRes
    val ART_MIDNIGHT: Int = R.drawable.img_album_midnight_echo_1795789382133

    @DrawableRes
    val ART_SOLAR: Int = R.drawable.img_album_solar_drift_1795789382308

    @DrawableRes
    val ART_VELVET: Int = R.drawable.img_album_velvet_static_1795789382118

    @DrawableRes
    val ART_ABYSSAL: Int = R.drawable.img_album_abyssal_bloom_1795789384016

    val VALID_ARTWORK_RES_IDS: Set<Int> = setOf(
        ART_MIDNIGHT,
        ART_SOLAR,
        ART_VELVET,
        ART_ABYSSAL,
    )

    private val trackArtworkById: Map<String, Int> = mapOf(
        "sample:t1" to ART_MIDNIGHT,
        "sample:t2" to ART_MIDNIGHT,
        "sample:t3" to ART_SOLAR,
        "sample:t4" to ART_VELVET,
        "sample:t5" to ART_ABYSSAL,
        "sample:t6" to ART_VELVET,
        "sample:t7" to ART_SOLAR,
        "sample:t8" to ART_ABYSSAL,
    )

    private val albumArtworkById: Map<String, Int> = mapOf(
        "alb_midnight" to ART_MIDNIGHT,
        "alb_solar" to ART_SOLAR,
        "alb_velvet" to ART_VELVET,
        "alb_abyssal" to ART_ABYSSAL,
    )

    private val artistArtworkById: Map<String, Int> = mapOf(
        "art_kestrel" to ART_MIDNIGHT,
        "art_solaris" to ART_SOLAR,
        "art_velvet" to ART_VELVET,
        "art_abyss" to ART_ABYSSAL,
    )

    private val playlistArtworkById: Map<String, Int> = mapOf(
        "pl_night_drive" to ART_MIDNIGHT,
        "pl_crimson" to ART_VELVET,
        "pl_deep_focus" to ART_ABYSSAL,
    )

    private val podcastShowArtworkById: Map<String, Int> = mapOf(
        "pod_1" to ART_VELVET,
        "pod_2" to ART_SOLAR,
    )

    private val podcastEpisodeArtworkById: Map<String, Int> = mapOf(
        "sample_pod:ep_24" to ART_VELVET,
        "sample_pod:ep_23" to ART_VELVET,
        "sample_pod:ep_22" to ART_VELVET,
        "sample_pod:ep_12" to ART_SOLAR,
        "sample_pod:ep_11" to ART_SOLAR,
    )

    @DrawableRes
    fun sanitizeArtworkRes(
        persistedRes: Int,
        @DrawableRes fallbackRes: Int = ART_MIDNIGHT,
    ): Int {
        if (persistedRes in VALID_ARTWORK_RES_IDS) return persistedRes
        return if (fallbackRes in VALID_ARTWORK_RES_IDS) fallbackRes else ART_MIDNIGHT
    }

    @DrawableRes
    fun resolveTrackArtwork(
        trackId: String?,
        albumId: String? = null,
        artistId: String? = null,
        persistedRes: Int = 0,
        @DrawableRes fallbackRes: Int = ART_MIDNIGHT,
    ): Int {
        trackId?.let { trackArtworkById[it] }?.let { return it }
        trackId?.let { podcastEpisodeArtworkById[it] }?.let { return it }
        albumId?.let { albumArtworkById[it] }?.let { return it }
        albumId?.let { podcastShowArtworkById[it] }?.let { return it }
        artistId?.let { artistArtworkById[it] }?.let { return it }
        return sanitizeArtworkRes(persistedRes, fallbackRes)
    }

    @DrawableRes
    fun resolvePlaylistArtwork(
        playlistId: String?,
        persistedRes: Int = 0,
        firstTrackArtworkRes: Int? = null,
        @DrawableRes fallbackRes: Int = ART_ABYSSAL,
    ): Int {
        playlistId?.let { playlistArtworkById[it] }?.let { return it }
        if (persistedRes in VALID_ARTWORK_RES_IDS) return persistedRes
        if (firstTrackArtworkRes != null && firstTrackArtworkRes in VALID_ARTWORK_RES_IDS) {
            return firstTrackArtworkRes
        }
        return sanitizeArtworkRes(fallbackRes, ART_ABYSSAL)
    }

    @DrawableRes
    fun resolvePodcastShowArtwork(
        showId: String?,
        persistedRes: Int = 0,
        @DrawableRes fallbackRes: Int = ART_VELVET,
    ): Int {
        showId?.let { podcastShowArtworkById[it] }?.let { return it }
        return sanitizeArtworkRes(persistedRes, fallbackRes)
    }

    @DrawableRes
    fun resolvePodcastEpisodeArtwork(
        episodeId: String?,
        showId: String? = null,
        persistedRes: Int = 0,
        @DrawableRes fallbackRes: Int = ART_VELVET,
    ): Int {
        episodeId?.let { podcastEpisodeArtworkById[it] }?.let { return it }
        showId?.let { podcastShowArtworkById[it] }?.let { return it }
        return sanitizeArtworkRes(persistedRes, fallbackRes)
    }

    @DrawableRes
    fun resolveWidgetArtwork(
        trackId: String?,
        persistedRes: Int,
    ): Int {
        trackId?.let { trackArtworkById[it] }?.let { return it }
        trackId?.let { podcastEpisodeArtworkById[it] }?.let { return it }
        if (persistedRes in VALID_ARTWORK_RES_IDS || persistedRes == R.drawable.ic_widget_music_note) {
            return persistedRes
        }
        return R.drawable.ic_widget_music_note
    }
}
