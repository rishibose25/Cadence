package com.example.data.remote

import java.text.Normalizer
import kotlin.math.abs

/**
 * Parse-time audio-first classification for YouTube Music (`WEB_REMIX`) items.
 */
enum class InnerTubeMediaKind {
    SONG,
    VIDEO,
    PODCAST,
    UPLOAD,
    UNKNOWN,
}

/**
 * Interactive mood or activity filter chip returned by `FEmusic_home` (`chipCloudChipRenderer`).
 */
data class InnerTubeMoodChip(
    val id: String,
    val label: String,
    val params: String,
)

/**
 * Combined response from an audio-first `FEmusic_home` browse call.
 */
data class HomeDiscoveryPayload(
    val moodChips: List<InnerTubeMoodChip>,
    val quickPicks: List<DirectInnerTubeTrackResult>,
    val sections: List<com.example.ui.model.UiFeaturedSection>,
)

/**
 * Result of fetching authenticated personal library uploads (`FEmusic_library_privately_owned_tracks`).
 */
sealed interface UploadsBrowseResult {
    data class Ready(val tracks: List<DirectInnerTubeTrackResult>) : UploadsBrowseResult
    data object SignInRequired : UploadsBrowseResult
    data class Unavailable(val reason: String) : UploadsBrowseResult
}

/**
 * Deterministic audio-first classification, filtering, and official-audio-over-MV deduplication.
 * Preserves legitimate alternate editions (`remix`, `live`, `acoustic`, `cover`, `instrumental`).
 */
internal object AudioFirstSearchClassifier {
    private val NOISE_SUFFIX_REGEX = Regex(
        """[\(\[]\s*(official\s*(music\s*)?video|mv|m/v|lyric\s*video|lyrics?|visualizer|4k|hd|hq|official\s*audio|audio)\s*[\)\]]""",
        RegexOption.IGNORE_CASE,
    )
    private val NON_WORD_REGEX = Regex("""[^a-z0-9\s]""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    fun classify(
        musicVideoType: String?,
        thumbWidth: Int,
        thumbHeight: Int,
        isPodcastHeuristic: Boolean,
        shelfHint: String? = null,
    ): InnerTubeMediaKind {
        when (musicVideoType?.uppercase()) {
            "MUSIC_VIDEO_TYPE_ATV" -> return InnerTubeMediaKind.SONG
            "MUSIC_VIDEO_TYPE_PODCAST_EPISODE" -> return InnerTubeMediaKind.PODCAST
            "MUSIC_VIDEO_TYPE_PRIVATELY_OWNED_TRACK" -> return InnerTubeMediaKind.UPLOAD
            "MUSIC_VIDEO_TYPE_OMV",
            "MUSIC_VIDEO_TYPE_UGC",
            -> return InnerTubeMediaKind.VIDEO
        }
        if (isPodcastHeuristic) return InnerTubeMediaKind.PODCAST
        val shelf = shelfHint?.lowercase().orEmpty()
        if ("upload" in shelf) return InnerTubeMediaKind.UPLOAD
        if ("episode" in shelf || "podcast" in shelf) return InnerTubeMediaKind.PODCAST
        if ("video" in shelf) return InnerTubeMediaKind.VIDEO
        if (thumbWidth > 0 && thumbHeight > 0) {
            val ratio = thumbWidth.toDouble() / thumbHeight.toDouble()
            if (ratio >= 1.5) return InnerTubeMediaKind.VIDEO
            if (abs(thumbWidth - thumbHeight) <= 8) return InnerTubeMediaKind.SONG
        }
        return InnerTubeMediaKind.UNKNOWN
    }

    fun filterAndRank(
        raw: List<DirectInnerTubeTrackResult>,
        includeVideos: Boolean,
        limit: Int,
    ): List<DirectInnerTubeTrackResult> {
        if (raw.isEmpty()) return emptyList()
        val indexed = raw.withIndex().toList()
        val grouped = indexed.groupBy { dedupKey(it.value.title, it.value.artistName) }
        val winners = mutableListOf<IndexedValue<DirectInnerTubeTrackResult>>()

        for ((_, candidates) in grouped) {
            val ordered = candidates.sortedWith(
                compareBy<IndexedValue<DirectInnerTubeTrackResult>>(
                    { kindRank(it.value.mediaKind) },
                    { if (it.value.albumId?.startsWith("MPREb_") == true) 0 else 1 },
                    { it.index },
                ),
            )
            val primary = ordered.first()
            winners.add(primary)
            for (alt in ordered.drop(1)) {
                val pDur = primary.value.durationSeconds
                val aDur = alt.value.durationSeconds
                val isDuplicate = pDur == null || aDur == null || abs(pDur - aDur) <= 15
                if (!isDuplicate) {
                    winners.add(alt)
                }
            }
        }

        return winners
            .filter { entry ->
                when (entry.value.mediaKind) {
                    InnerTubeMediaKind.SONG,
                    InnerTubeMediaKind.PODCAST,
                    InnerTubeMediaKind.UPLOAD,
                    -> true
                    InnerTubeMediaKind.VIDEO,
                    InnerTubeMediaKind.UNKNOWN,
                    -> includeVideos
                }
            }
            .sortedWith(
                compareBy<IndexedValue<DirectInnerTubeTrackResult>>(
                    { kindRank(it.value.mediaKind) },
                    { it.index },
                ),
            )
            .map { it.value }
            .distinctBy { it.videoId }
            .take(limit)
    }

    private fun kindRank(kind: InnerTubeMediaKind): Int = when (kind) {
        InnerTubeMediaKind.SONG -> 0
        InnerTubeMediaKind.UPLOAD -> 1
        InnerTubeMediaKind.PODCAST -> 2
        InnerTubeMediaKind.UNKNOWN -> 3
        InnerTubeMediaKind.VIDEO -> 4
    }

    internal fun dedupKey(title: String, artist: String): String {
        val cleaned = NOISE_SUFFIX_REGEX.replace(
            Normalizer.normalize(title, Normalizer.Form.NFKC).lowercase(),
            "",
        )
        val normTitle = MULTI_SPACE_REGEX.replace(NON_WORD_REGEX.replace(cleaned, " "), " ").trim()
        val normArtist = MULTI_SPACE_REGEX.replace(
            NON_WORD_REGEX.replace(Normalizer.normalize(artist, Normalizer.Form.NFKC).lowercase(), " "),
            " ",
        ).trim()
        return "$normTitle::$normArtist"
    }
}
