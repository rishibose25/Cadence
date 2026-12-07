package com.example.playback

import kotlin.math.max

sealed interface PrematureEndDecision {
    data object NormalEnd : PrematureEndDecision

    data class RetrySameResolver(
        val trackId: String,
        val resumePositionMs: Long,
        val attemptNumber: Int,
        val delayMs: Long,
        val clearCacheEntry: Boolean = true,
    ) : PrematureEndDecision

    data class FallbackNextResolver(
        val trackId: String,
        val resumePositionMs: Long,
        val delayMs: Long,
        val clearCacheEntry: Boolean = true,
    ) : PrematureEndDecision

    data class GiveUpWithError(
        val trackId: String,
        val positionMs: Long,
        val knownDurationMs: Long,
        val attemptsUsed: Int,
        val userMessage: String,
    ) : PrematureEndDecision
}

/**
 * Pure, deterministic guard that detects unexpected early playback termination (> 3s before known
 * duration without user action), orchestrates up to 3 exponential-backoff re-resolve & resume
 * attempts at the same position, falls back to the next resolver if available, and finally emits
 * a typed PrematureEnd error instead of silently skipping or looping forever.
 */
class PrematureEndGuard(
    private val backoffPolicy: BackoffPolicy = BackoffPolicy(
        initialDelayMs = 500L,
        multiplier = 2.5,
        maxDelayMs = 8_000L,
        maxAttempts = MAX_RECOVERY_ATTEMPTS,
    ),
    private val prematureToleranceMs: Long = PREMATURE_END_TOLERANCE_MS,
    private val progressResetMarginMs: Long = PROGRESS_RESET_MARGIN_MS,
    private val userActionSuppressionWindowMs: Long = USER_ACTION_SUPPRESSION_WINDOW_MS,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    private var activeTrackId: String? = null
    private var attemptsUsed: Int = 0
    private var fallbackAttempted: Boolean = false
    private var lastRecoveryResumePositionMs: Long = -1L
    private var lastUserActionMs: Long = 0L

    fun onTrackChanged(trackId: String?) {
        if (activeTrackId != trackId) {
            activeTrackId = trackId
            attemptsUsed = 0
            fallbackAttempted = false
            lastRecoveryResumePositionMs = -1L
        }
    }

    fun onUserAction() {
        lastUserActionMs = nowMsProvider()
    }

    fun resetForTrack(trackId: String?) {
        activeTrackId = trackId
        attemptsUsed = 0
        fallbackAttempted = false
        lastRecoveryResumePositionMs = -1L
    }

    /**
     * Only resets the retry counter after playback genuinely advances past the recovery resume
     * point by [progressResetMarginMs], preventing an infinite loop if a source repeatedly ends
     * at the same timestamp (e.g. 30s).
     */
    fun onPlaybackProgress(trackId: String, positionMs: Long) {
        if (activeTrackId != trackId) {
            onTrackChanged(trackId)
            return
        }
        if (lastRecoveryResumePositionMs >= 0L && positionMs >= lastRecoveryResumePositionMs + progressResetMarginMs) {
            attemptsUsed = 0
            fallbackAttempted = false
            lastRecoveryResumePositionMs = -1L
        }
    }

    fun currentAttemptsFor(trackId: String): Int = if (activeTrackId == trackId) attemptsUsed else 0

    fun isRecentlyUserInitiated(): Boolean {
        val elapsed = nowMsProvider() - lastUserActionMs
        return lastUserActionMs > 0L && elapsed in 0L..userActionSuppressionWindowMs
    }

    fun evaluateEndedOrStopped(
        trackId: String,
        positionMs: Long,
        knownDurationMs: Long?,
        userInitiated: Boolean = false,
        hasFallbackResolver: Boolean = false,
        isSampleFixture: Boolean = false,
    ): PrematureEndDecision {
        if (isSampleFixture || userInitiated || isRecentlyUserInitiated()) {
            return PrematureEndDecision.NormalEnd
        }
        val durationMs = knownDurationMs?.takeIf { it > prematureToleranceMs }
            ?: return PrematureEndDecision.NormalEnd

        val safePositionMs = positionMs.coerceAtLeast(0L)
        val remainingMs = durationMs - safePositionMs
        if (remainingMs <= prematureToleranceMs) {
            return PrematureEndDecision.NormalEnd
        }

        if (activeTrackId != trackId) {
            onTrackChanged(trackId)
        }

        val maxAttempts = backoffPolicy.maxAttempts.coerceAtLeast(1)
        if (attemptsUsed < maxAttempts) {
            val attemptIndex = attemptsUsed
            attemptsUsed += 1
            lastRecoveryResumePositionMs = max(lastRecoveryResumePositionMs, safePositionMs)
            return PrematureEndDecision.RetrySameResolver(
                trackId = trackId,
                resumePositionMs = safePositionMs,
                attemptNumber = attemptsUsed,
                delayMs = backoffPolicy.delayForAttempt(attemptIndex),
                clearCacheEntry = true,
            )
        }

        if (hasFallbackResolver && !fallbackAttempted) {
            fallbackAttempted = true
            lastRecoveryResumePositionMs = max(lastRecoveryResumePositionMs, safePositionMs)
            return PrematureEndDecision.FallbackNextResolver(
                trackId = trackId,
                resumePositionMs = safePositionMs,
                delayMs = backoffPolicy.delayForAttempt(maxAttempts),
                clearCacheEntry = true,
            )
        }

        val posSec = safePositionMs / 1_000L
        val durSec = durationMs / 1_000L
        return PrematureEndDecision.GiveUpWithError(
            trackId = trackId,
            positionMs = safePositionMs,
            knownDurationMs = durationMs,
            attemptsUsed = attemptsUsed,
            userMessage = "Playback ended early at ${posSec}s of ${durSec}s after $attemptsUsed retries. Clear cache and retry or inspect Diagnostics.",
        )
    }

    companion object {
        const val PREMATURE_END_TOLERANCE_MS = 3_000L
        const val MAX_RECOVERY_ATTEMPTS = 3
        const val PROGRESS_RESET_MARGIN_MS = 5_000L
        const val USER_ACTION_SUPPRESSION_WINDOW_MS = 1_500L
    }
}
