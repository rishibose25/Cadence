package com.example.ui.components

import com.example.data.lyrics.LyricsParser
import com.example.ui.model.LyricsDocument
import kotlin.math.abs

enum class LyricsScrollMode {
    FOLLOWING,
    USER_PAUSED,
}

/**
 * Restrained Material 3 motion specification for the lyrics view.
 *
 * Strictly honors system reduced-motion preferences (`ANIMATOR_DURATION_SCALE == 0f`)
 * by collapsing durations to 0ms, keeping scale at 1.0f, and disabling animated scroll.
 */
data class LyricsMotionSpec(
    val reducedMotion: Boolean,
    val screenTransitionMs: Int,
    val lineEmphasisMs: Int,
    val activeScale: Float,
    val animateScroll: Boolean,
) {
    companion object {
        fun fromReducedMotion(reducedMotion: Boolean): LyricsMotionSpec = if (reducedMotion) {
            LyricsMotionSpec(
                reducedMotion = true,
                screenTransitionMs = 0,
                lineEmphasisMs = 0,
                activeScale = 1.0f,
                animateScroll = false,
            )
        } else {
            LyricsMotionSpec(
                reducedMotion = false,
                screenTransitionMs = 280,
                lineEmphasisMs = 220,
                activeScale = 1.03f,
                animateScroll = true,
            )
        }
    }
}

data class SyncedLyricsViewportState(
    val trackId: String? = null,
    val isSynced: Boolean = false,
    val hasAnyWordTimestamps: Boolean = false,
    val activeLineIndex: Int = -1,
    val activeWordIndex: Int = -1,
    val scrollMode: LyricsScrollMode = LyricsScrollMode.FOLLOWING,
    val isUserDragging: Boolean = false,
    val autoScrollTargetIndex: Int? = null,
    val showResumeFollowAction: Boolean = false,
    /**
     * Accessibility invariant: lyric playback updates MUST NEVER steal or jump TalkBack focus.
     */
    val shouldMoveAccessibilityFocusOnLyricUpdate: Boolean = false,
)

/**
 * Pure Kotlin state coordinator for synced and unsynchronized lyrics.
 *
 * Guarantees:
 * - Active line & optional word index are computed strictly from player media position (`positionMs`),
 *   never from an animation clock.
 * - Word-level highlighting activates ONLY when the lyric source provides explicit word timestamps.
 * - Unsynchronized lyrics never trigger karaoke highlighting or auto-follow scroll.
 * - Manual user scrolling pauses automatic follow-scroll and does NOT snap back unexpectedly
 *   when the user releases the drag; follow-scroll resumes via an explicit control or cleanly
 *   when playback advances meaningfully past the paused line.
 * - Switching tracks while the lyrics view is open resets manual scroll pause cleanly.
 */
class SyncedLyricsStateCoordinator {
    private var document: LyricsDocument? = null
    private var pausedAtLineIndex: Int = -1
    private var lastAutoScrolledLineIndex: Int = -1

    var state: SyncedLyricsViewportState = SyncedLyricsViewportState()
        private set

    fun onDocumentChanged(trackId: String?, doc: LyricsDocument?): SyncedLyricsViewportState {
        val trackChanged = trackId != state.trackId
        document = doc
        val isSynced = doc?.isSynced == true
        val hasWords = doc?.lines?.any { it.hasWordTimestamps } == true
        if (trackChanged || !isSynced) {
            pausedAtLineIndex = -1
            lastAutoScrolledLineIndex = -1
            state = SyncedLyricsViewportState(
                trackId = trackId,
                isSynced = isSynced,
                hasAnyWordTimestamps = hasWords,
                activeLineIndex = -1,
                activeWordIndex = -1,
                scrollMode = LyricsScrollMode.FOLLOWING,
                isUserDragging = false,
                autoScrollTargetIndex = if (isSynced) 0 else null,
                showResumeFollowAction = false,
                shouldMoveAccessibilityFocusOnLyricUpdate = false,
            )
        } else {
            state = state.copy(
                isSynced = isSynced,
                hasAnyWordTimestamps = hasWords,
                shouldMoveAccessibilityFocusOnLyricUpdate = false,
            )
        }
        return state
    }

    fun onPlaybackPositionChanged(positionMs: Long): SyncedLyricsViewportState {
        val doc = document
        if (doc == null || !doc.isSynced || doc.lines.isEmpty()) {
            state = state.copy(
                isSynced = false,
                activeLineIndex = -1,
                activeWordIndex = -1,
                autoScrollTargetIndex = null,
                showResumeFollowAction = false,
                shouldMoveAccessibilityFocusOnLyricUpdate = false,
            )
            return state
        }

        val activeLine = LyricsParser.findActiveLineIndex(doc.lines, positionMs)
        val activeWord = if (activeLine in doc.lines.indices && doc.lines[activeLine].hasWordTimestamps) {
            LyricsParser.findActiveWordIndex(doc.lines[activeLine], positionMs)
        } else {
            -1
        }

        var nextScrollMode = state.scrollMode
        // If the user paused follow-scroll, do NOT snap on drag release; however, once playback
        // naturally advances at least 2 lines beyond where they paused (and they aren't dragging),
        // cleanly re-engage gentle follow-scroll.
        if (nextScrollMode == LyricsScrollMode.USER_PAUSED &&
            !state.isUserDragging &&
            activeLine >= 0 &&
            pausedAtLineIndex >= 0 &&
            activeLine >= pausedAtLineIndex + AUTO_RESUME_LINE_ADVANCE
        ) {
            nextScrollMode = LyricsScrollMode.FOLLOWING
            pausedAtLineIndex = -1
        }

        val scrollTarget = if (nextScrollMode == LyricsScrollMode.FOLLOWING &&
            activeLine >= 0 &&
            activeLine != lastAutoScrolledLineIndex
        ) {
            lastAutoScrolledLineIndex = activeLine
            activeLine
        } else {
            null
        }

        state = state.copy(
            isSynced = true,
            activeLineIndex = activeLine,
            activeWordIndex = activeWord,
            scrollMode = nextScrollMode,
            autoScrollTargetIndex = scrollTarget,
            showResumeFollowAction = nextScrollMode == LyricsScrollMode.USER_PAUSED && !state.isUserDragging,
            shouldMoveAccessibilityFocusOnLyricUpdate = false,
        )
        return state
    }

    fun onUserDragStarted(): SyncedLyricsViewportState {
        if (!state.isSynced) return state
        pausedAtLineIndex = state.activeLineIndex
        state = state.copy(
            scrollMode = LyricsScrollMode.USER_PAUSED,
            isUserDragging = true,
            autoScrollTargetIndex = null,
            showResumeFollowAction = false,
            shouldMoveAccessibilityFocusOnLyricUpdate = false,
        )
        return state
    }

    fun onUserDragEnded(): SyncedLyricsViewportState {
        if (!state.isSynced) return state
        // Keep USER_PAUSED on release so the viewport never snaps unexpectedly back to the active line.
        state = state.copy(
            isUserDragging = false,
            autoScrollTargetIndex = null,
            showResumeFollowAction = state.scrollMode == LyricsScrollMode.USER_PAUSED,
            shouldMoveAccessibilityFocusOnLyricUpdate = false,
        )
        return state
    }

    fun onResumeFollowRequested(): SyncedLyricsViewportState {
        if (!state.isSynced) return state
        pausedAtLineIndex = -1
        val target = state.activeLineIndex.takeIf { it >= 0 }
        if (target != null) {
            lastAutoScrolledLineIndex = target
        }
        state = state.copy(
            scrollMode = LyricsScrollMode.FOLLOWING,
            isUserDragging = false,
            autoScrollTargetIndex = target,
            showResumeFollowAction = false,
            shouldMoveAccessibilityFocusOnLyricUpdate = false,
        )
        return state
    }

    fun consumeAutoScrollTarget(): SyncedLyricsViewportState {
        if (state.autoScrollTargetIndex == null) return state
        state = state.copy(autoScrollTargetIndex = null)
        return state
    }

    companion object {
        const val AUTO_RESUME_LINE_ADVANCE = 2
    }
}

/**
 * Restrained readability opacity curve for lyric lines:
 * keeps the active line clear and surrounding lines comfortably legible without harsh dimming.
 */
fun lyricLineOpacity(lineIndex: Int, activeIndex: Int, isSynced: Boolean): Float {
    if (!isSynced || activeIndex < 0) return 0.90f
    return when (abs(lineIndex - activeIndex)) {
        0 -> 1.0f
        1 -> 0.68f
        2 -> 0.52f
        else -> 0.38f
    }
}
