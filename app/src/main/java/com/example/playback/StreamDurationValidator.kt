package com.example.playback

/**
 * Result of resolve-time duration / byte-length validation against catalog metadata.
 * Prevents 30-second previews or truncated streams from being played as full-length items.
 */
sealed interface StreamDurationValidationResult {
    data object Valid : StreamDurationValidationResult

    data class PreviewOnly(
        val reportedDurationMs: Long,
        val metadataDurationMs: Long,
        val completenessRatio: Double,
        val reason: String,
    ) : StreamDurationValidationResult

    data class TruncatedContentLength(
        val estimatedDurationMs: Long,
        val metadataDurationMs: Long,
        val contentLengthBytes: Long,
        val bitrateKbps: Int,
        val completenessRatio: Double,
        val reason: String,
    ) : StreamDurationValidationResult
}

object StreamDurationValidator {
    /**
     * A resolved stream must cover at least 90% of the catalog metadata duration
     * to be accepted as a full-length track or podcast episode.
     */
    const val MIN_COMPLETENESS_RATIO = 0.90

    /**
     * Metadata shorter than 15s (or unset) is skipped to avoid false positives on short jingles.
     */
    const val MIN_METADATA_DURATION_MS = 15_000L

    fun validate(
        metadataDurationMs: Long?,
        streamDurationMs: Long? = null,
        contentLengthBytes: Long? = null,
        bitrateKbps: Int? = null,
        isSampleFixture: Boolean = false,
    ): StreamDurationValidationResult {
        if (isSampleFixture) return StreamDurationValidationResult.Valid
        if (metadataDurationMs == null || metadataDurationMs < MIN_METADATA_DURATION_MS) {
            return StreamDurationValidationResult.Valid
        }

        if (streamDurationMs != null && streamDurationMs > 0L) {
            val ratio = streamDurationMs.toDouble() / metadataDurationMs.toDouble()
            if (ratio < MIN_COMPLETENESS_RATIO) {
                return StreamDurationValidationResult.PreviewOnly(
                    reportedDurationMs = streamDurationMs,
                    metadataDurationMs = metadataDurationMs,
                    completenessRatio = ratio,
                    reason = "Stream duration (${streamDurationMs / 1000L}s) is less than 90% of expected duration (${metadataDurationMs / 1000L}s).",
                )
            }
            return StreamDurationValidationResult.Valid
        }

        if (contentLengthBytes != null && contentLengthBytes > 0L && bitrateKbps != null && bitrateKbps > 0) {
            // bytes * 8 bits/byte / (kbps * 1000 bits/sec) * 1000 ms/sec == (bytes * 8) / kbps
            val estimatedDurationMs = (contentLengthBytes * 8L) / bitrateKbps.toLong()
            val ratio = estimatedDurationMs.toDouble() / metadataDurationMs.toDouble()
            if (ratio < MIN_COMPLETENESS_RATIO) {
                return StreamDurationValidationResult.TruncatedContentLength(
                    estimatedDurationMs = estimatedDurationMs,
                    metadataDurationMs = metadataDurationMs,
                    contentLengthBytes = contentLengthBytes,
                    bitrateKbps = bitrateKbps,
                    completenessRatio = ratio,
                    reason = "Stream size ($contentLengthBytes bytes at ${bitrateKbps} kbps -> ~${estimatedDurationMs / 1000L}s) is less than 90% of expected duration (${metadataDurationMs / 1000L}s).",
                )
            }
        }

        return StreamDurationValidationResult.Valid
    }
}
