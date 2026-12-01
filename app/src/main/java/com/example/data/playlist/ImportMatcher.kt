package com.example.data.playlist

import com.example.data.contract.ResultType
import com.example.data.contract.TrackDto
import com.example.data.repository.CatalogRepository
import com.example.ui.model.UiTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class MatchTier {
    AUTO_ACCEPTED,
    NEEDS_REVIEW,
    UNMATCHED,
}

data class MatchCandidate(
    val track: UiTrack,
    val score: Double,
    val isLocalLossless: Boolean = false,
    val isVideoResult: Boolean = false,
)

data class MatchedPlaylistItem(
    val id: String,
    val seed: ImportedTrackSeed,
    val tier: MatchTier,
    val bestScore: Double,
    val selectedCandidate: MatchCandidate?,
    val alternatives: List<MatchCandidate> = emptyList(),
)

data class ImportMatchReport(
    val playlistTitle: String,
    val subtitle: String,
    val source: String,
    val sourceUrl: String?,
    val items: List<MatchedPlaylistItem>,
) {
    val autoAcceptedCount: Int get() = items.count { it.tier == MatchTier.AUTO_ACCEPTED && it.selectedCandidate != null }
    val reviewCount: Int get() = items.count { it.tier == MatchTier.NEEDS_REVIEW }
    val unmatchedCount: Int get() = items.count { it.tier == MatchTier.UNMATCHED || it.selectedCandidate == null }
}

/**
 * Normalizes track titles by removing edition noise ("Remastered", "Radio Edit", "feat.", etc.)
 * and punctuation before fuzzy Jaro-Winkler comparison.
 */
object TitleNormalizer {
    private val bracketPattern = Regex("""\([^)]*\)|\[[^\]]*]""")
    private val suffixPattern = Regex(
        """\s*[-–—]\s*(remaster(ed)?(\s+\d{4})?|radio\s+edit|official\s+(audio|video)|lyric\s+video|live(\s+version)?|deluxe(\s+edition)?|explicit|single\s+version).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val featPattern = Regex(
        """\s+(feat\.?|ft\.?|featuring)\s+.*$""",
        RegexOption.IGNORE_CASE,
    )
    private val combiningMarks = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val nonAlphaNum = Regex("""[^\p{Alnum}\s]+""")
    private val multiSpace = Regex("""\s+""")

    fun normalize(raw: String): String {
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD)
        val ascii = combiningMarks.replace(decomposed, "")
        val noBrackets = bracketPattern.replace(ascii, " ")
        val noFeat = featPattern.replace(noBrackets, " ")
        val noSuffix = suffixPattern.replace(noFeat, " ")
        val alphaNumOnly = nonAlphaNum.replace(noSuffix.lowercase(), " ")
        return multiSpace.replace(alphaNumOnly, " ").trim()
    }

    fun tokenizeArtists(raw: String): Set<String> {
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD)
        val cleaned = combiningMarks.replace(decomposed, "").lowercase()
        return cleaned
            .split(Regex("""[,&/;+]|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\bx\b"""))
            .map { multiSpace.replace(nonAlphaNum.replace(it, " "), " ").trim() }
            .filter { it.length >= 2 && it != "unknown artist" }
            .toSet()
    }
}

object MatchSimilarity {
    const val AUTO_ACCEPT_THRESHOLD = 0.85
    const val REVIEW_THRESHOLD = 0.60
    private const val DURATION_TOLERANCE_SEC = 3

    fun jaroWinkler(s1: String, s2: String): Double {
        if (s1 == s2) return 1.0
        if (s1.isEmpty() || s2.isEmpty()) return 0.0

        val matchDistance = max(0, max(s1.length, s2.length) / 2 - 1)
        val s1Matches = BooleanArray(s1.length)
        val s2Matches = BooleanArray(s2.length)
        var matches = 0

        for (i in s1.indices) {
            val start = max(0, i - matchDistance)
            val end = min(i + matchDistance + 1, s2.length)
            for (j in start until end) {
                if (!s2Matches[j] && s1[i] == s2[j]) {
                    s1Matches[i] = true
                    s2Matches[j] = true
                    matches++
                    break
                }
            }
        }
        if (matches == 0) return 0.0

        var k = 0
        var transpositions = 0
        for (i in s1.indices) {
            if (!s1Matches[i]) continue
            while (!s2Matches[k]) k++
            if (s1[i] != s2[k]) transpositions++
            k++
        }

        val m = matches.toDouble()
        val jaro = ((m / s1.length) + (m / s2.length) + ((m - transpositions / 2.0) / m)) / 3.0
        var prefix = 0
        val maxPrefix = min(4, min(s1.length, s2.length))
        while (prefix < maxPrefix && s1[prefix] == s2[prefix]) {
            prefix++
        }
        return (jaro + prefix * 0.1 * (1.0 - jaro)).coerceIn(0.0, 1.0)
    }

    fun artistOverlap(seedArtist: String, candidateArtist: String): Double {
        val seedTokens = TitleNormalizer.tokenizeArtists(seedArtist)
        val candTokens = TitleNormalizer.tokenizeArtists(candidateArtist)
        if (seedTokens.isEmpty() || candTokens.isEmpty()) return 0.5
        val exactMatches = seedTokens.count { s ->
            candTokens.any { c -> c == s || jaroWinkler(s, c) >= 0.88 }
        }
        return (exactMatches.toDouble() / seedTokens.size.toDouble()).coerceIn(0.0, 1.0)
    }

    fun durationScore(seedSec: Int?, candidateSec: Int?): Double {
        if (seedSec == null || seedSec <= 0 || candidateSec == null || candidateSec <= 0) {
            return 0.75
        }
        val diff = abs(seedSec - candidateSec)
        return when {
            diff <= DURATION_TOLERANCE_SEC -> 1.0
            diff <= 8 -> 0.70
            diff <= 20 -> 0.40
            else -> 0.10
        }
    }

    fun scoreCandidate(
        seed: ImportedTrackSeed,
        candidateTitle: String,
        candidateArtist: String,
        candidateDurationSec: Int?,
    ): Double {
        val normSeedTitle = TitleNormalizer.normalize(seed.title)
        val normCandTitle = TitleNormalizer.normalize(candidateTitle)
        val titleSim = jaroWinkler(normSeedTitle, normCandTitle)
        val artistSim = artistOverlap(seed.artist, candidateArtist)
        val durSim = durationScore(seed.durationSeconds, candidateDurationSec)
        val combined = (titleSim * 0.60) + (artistSim * 0.25) + (durSim * 0.15)
        return combined.coerceIn(0.0, 1.0)
    }
}

/**
 * Matches imported playlist seeds preferring local lossless tracks first, then querying the Python
 * catalog contract with up to 4 concurrent rate-limited lookups.
 */
class ImportMatcher(
    private val catalogRepository: CatalogRepository = CatalogRepository(),
    private val maxConcurrency: Int = 4,
    private val minDispatchIntervalMs: Long = 120L,
) {
    private val semaphore = Semaphore(permits = maxConcurrency.coerceIn(1, 4))
    private val rateMutex = Mutex()
    private var lastDispatchMs = 0L

    suspend fun matchPlaylist(
        parsedImport: ParsedPlaylistImport,
        localLibraryTracks: List<UiTrack>,
        backendBaseUrl: String,
        includeMusicVideosInSearch: Boolean,
        offlineModeEnabled: Boolean,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportMatchReport = coroutineScope {
        val total = parsedImport.seeds.size
        var completedCount = 0
        val progressMutex = Mutex()

        val deferredItems = parsedImport.seeds.mapIndexed { idx, seed ->
            async(Dispatchers.IO) {
                val matched = matchSingleSeed(
                    index = idx,
                    seed = seed,
                    localLibraryTracks = localLibraryTracks,
                    backendBaseUrl = backendBaseUrl,
                    includeMusicVideosInSearch = includeMusicVideosInSearch,
                    offlineModeEnabled = offlineModeEnabled,
                )
                progressMutex.withLock {
                    completedCount++
                    onProgress(completedCount, total)
                }
                matched
            }
        }

        ImportMatchReport(
            playlistTitle = parsedImport.title,
            subtitle = parsedImport.subtitle,
            source = parsedImport.source,
            sourceUrl = parsedImport.sourceUrl,
            items = deferredItems.awaitAll(),
        )
    }

    suspend fun matchSingleSeed(
        index: Int,
        seed: ImportedTrackSeed,
        localLibraryTracks: List<UiTrack>,
        backendBaseUrl: String,
        includeMusicVideosInSearch: Boolean,
        offlineModeEnabled: Boolean,
    ): MatchedPlaylistItem {
        // Pre-resolved YouTube Music playlist track from Python GET /playlists/{id}
        seed.preResolvedTrack?.let { preResolved ->
            val candidate = MatchCandidate(
                track = preResolved,
                score = 1.0,
                isLocalLossless = isLosslessTrack(preResolved),
                isVideoResult = preResolved.qualityLabel.equals("Video", ignoreCase = true),
            )
            return MatchedPlaylistItem(
                id = "match_${index}_${preResolved.id}",
                seed = seed,
                tier = MatchTier.AUTO_ACCEPTED,
                bestScore = 1.0,
                selectedCandidate = candidate,
                alternatives = listOf(candidate),
            )
        }

        // 1. Prefer local lossless match first
        val localCandidates = scoreLocalCandidates(seed, localLibraryTracks)
        val bestLocal = localCandidates.firstOrNull()
        if (bestLocal != null && bestLocal.score >= MatchSimilarity.AUTO_ACCEPT_THRESHOLD) {
            return MatchedPlaylistItem(
                id = "match_${index}_${bestLocal.track.id}",
                seed = seed,
                tier = MatchTier.AUTO_ACCEPTED,
                bestScore = bestLocal.score,
                selectedCandidate = bestLocal,
                alternatives = localCandidates.take(4),
            )
        }

        // 2. Query Python catalog contract with concurrency <= 4 + rate limiting
        val remoteDtos: List<TrackDto> = if (!offlineModeEnabled) {
            semaphore.withPermit {
                paceNetworkRequest()
                val query = buildSearchQuery(seed)
                catalogRepository.searchCatalogCandidates(
                    baseUrl = backendBaseUrl,
                    query = query,
                    includeMusicVideos = includeMusicVideosInSearch,
                ).getOrDefault(emptyList())
            }
        } else {
            emptyList()
        }

        val songCandidates = remoteDtos
            .filter { it.resultType == ResultType.SONG }
            .map { dto ->
                val ui = catalogRepository.dtoToUiTrack(dto)
                val s = MatchSimilarity.scoreCandidate(
                    seed = seed,
                    candidateTitle = dto.title,
                    candidateArtist = ui.artistName,
                    candidateDurationSec = dto.durationSeconds,
                )
                MatchCandidate(track = ui, score = s, isLocalLossless = false, isVideoResult = false)
            }
            .sortedByDescending { it.score }

        val bestSongScore = songCandidates.firstOrNull()?.score ?: 0.0
        val useVideoFallback = includeMusicVideosInSearch && bestSongScore < MatchSimilarity.REVIEW_THRESHOLD

        val videoCandidates = if (useVideoFallback) {
            remoteDtos
                .filter { it.resultType == ResultType.VIDEO }
                .map { dto ->
                    val ui = catalogRepository.dtoToUiTrack(dto)
                    val s = MatchSimilarity.scoreCandidate(
                        seed = seed,
                        candidateTitle = dto.title,
                        candidateArtist = ui.artistName,
                        candidateDurationSec = dto.durationSeconds,
                    )
                    MatchCandidate(track = ui, score = s, isLocalLossless = false, isVideoResult = true)
                }
                .sortedByDescending { it.score }
        } else {
            emptyList()
        }

        val combined = (localCandidates + songCandidates + videoCandidates)
            .distinctBy { it.track.id }
            .sortedWith(
                compareByDescending<MatchCandidate> { it.score }
                    .thenByDescending { it.isLocalLossless },
            )
        val best = combined.firstOrNull()
        val bestScore = best?.score ?: 0.0

        val tier = when {
            bestScore >= MatchSimilarity.AUTO_ACCEPT_THRESHOLD -> MatchTier.AUTO_ACCEPTED
            bestScore >= MatchSimilarity.REVIEW_THRESHOLD -> MatchTier.NEEDS_REVIEW
            else -> MatchTier.UNMATCHED
        }

        return MatchedPlaylistItem(
            id = "match_${index}_${best?.track?.id ?: "none"}",
            seed = seed,
            tier = tier,
            bestScore = bestScore,
            selectedCandidate = if (tier == MatchTier.UNMATCHED) null else best,
            alternatives = combined.take(5),
        )
    }

    private suspend fun paceNetworkRequest() {
        rateMutex.withLock {
            val now = System.currentTimeMillis()
            val waitMs = (lastDispatchMs + minDispatchIntervalMs) - now
            if (waitMs > 0L) {
                delay(waitMs)
            }
            lastDispatchMs = System.currentTimeMillis()
        }
    }

    private fun scoreLocalCandidates(
        seed: ImportedTrackSeed,
        localLibraryTracks: List<UiTrack>,
    ): List<MatchCandidate> {
        return localLibraryTracks.map { track ->
            val rawScore = MatchSimilarity.scoreCandidate(
                seed = seed,
                candidateTitle = track.title,
                candidateArtist = track.artistName,
                candidateDurationSec = track.durationSeconds.takeIf { it > 0 },
            )
            val lossless = isLosslessTrack(track)
            val boosted = if (lossless && rawScore >= 0.80) (rawScore + 0.02).coerceAtMost(1.0) else rawScore
            MatchCandidate(
                track = track,
                score = boosted,
                isLocalLossless = lossless,
                isVideoResult = false,
            )
        }
            .filter { it.score >= 0.45 }
            .sortedWith(
                compareByDescending<MatchCandidate> { it.score }
                    .thenByDescending { it.isLocalLossless },
            )
    }

    private fun isLosslessTrack(track: UiTrack): Boolean {
        val badge = track.qualityLabel.uppercase()
        return "FLAC" in badge || "ALAC" in badge || "WAV" in badge || "24/" in badge || "16/" in badge
    }

    private fun buildSearchQuery(seed: ImportedTrackSeed): String {
        val cleanTitle = TitleNormalizer.normalize(seed.title).ifBlank { seed.title.trim() }
        val cleanArtist = if (seed.artist.equals("Unknown Artist", ignoreCase = true)) {
            ""
        } else {
            seed.artist.trim()
        }
        return "$cleanTitle $cleanArtist".trim()
    }
}
