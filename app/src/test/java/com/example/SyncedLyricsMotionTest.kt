package com.example

import com.example.data.lyrics.LyricsParser
import com.example.ui.components.LyricsMotionSpec
import com.example.ui.components.LyricsScrollMode
import com.example.ui.components.SyncedLyricsStateCoordinator
import com.example.ui.components.lyricLineOpacity
import com.example.ui.model.LyricsSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncedLyricsMotionTest {

    private val lineOnlyLrc = """
        [00:05.00]First line begins softly
        [00:10.00]Second line carries the beat
        [00:15.00]Third line opens the chorus
        [00:20.00]Fourth line fades into dark
    """.trimIndent()

    private val enhancedWordLrc = """
        [00:05.00]<00:05.00>Night <00:05.80>falls <00:06.50>slowly
        [00:10.00]Plain synced line without word tags
    """.trimIndent()

    private val unsyncedPlainLyrics = """
        Shadows drift across the skyline
        Every chord lingers in quiet air
        No timestamps anywhere in this file
    """.trimIndent()

    @Test
    fun syncedLineChanges_followMediaPositionStrictly_andNeverInventWordTiming() {
        val doc = LyricsParser.parseLrc(
            rawLrc = lineOnlyLrc,
            trackId = "local:track_a",
            title = "Midnight Echo",
            artistName = "Nadia Thorne",
            source = LyricsSource.LOCAL_LRC,
        )
        assertTrue(doc.isSynced)
        assertEquals(4, doc.lines.size)
        // Line-only LRC must never invent word-level timestamps.
        assertTrue(doc.lines.all { !it.hasWordTimestamps })

        val coordinator = SyncedLyricsStateCoordinator()
        coordinator.onDocumentChanged(doc.trackId, doc)

        val beforeStart = coordinator.onPlaybackPositionChanged(2_000L)
        assertEquals(-1, beforeStart.activeLineIndex)
        assertEquals(-1, beforeStart.activeWordIndex)

        val atLine0 = coordinator.onPlaybackPositionChanged(5_200L)
        assertEquals(0, atLine0.activeLineIndex)
        assertEquals(-1, atLine0.activeWordIndex)
        assertEquals(0, atLine0.autoScrollTargetIndex)

        val atLine2 = coordinator.onPlaybackPositionChanged(15_100L)
        assertEquals(2, atLine2.activeLineIndex)
        assertEquals(-1, atLine2.activeWordIndex)
        assertEquals(2, atLine2.autoScrollTargetIndex)

        // Seeking backward in player updates active line strictly to media position.
        val soughtBack = coordinator.onPlaybackPositionChanged(10_200L)
        assertEquals(1, soughtBack.activeLineIndex)
        assertEquals(1, soughtBack.autoScrollTargetIndex)
    }

    @Test
    fun enhancedWordLrc_highlightsWordsOnlyWhenSourceProvidesExplicitTimestamps() {
        val doc = LyricsParser.parseLrc(
            rawLrc = enhancedWordLrc,
            trackId = "local:track_enhanced",
            title = "Nightfall",
            artistName = "Cadence Ensemble",
            source = LyricsSource.LOCAL_LRC,
        )
        assertTrue(doc.isSynced)
        assertTrue(doc.lines[0].hasWordTimestamps)
        assertEquals(3, doc.lines[0].words.size)
        assertEquals("Night falls slowly", doc.lines[0].text)
        assertFalse(doc.lines[1].hasWordTimestamps)

        val coordinator = SyncedLyricsStateCoordinator()
        coordinator.onDocumentChanged(doc.trackId, doc)

        val w0 = coordinator.onPlaybackPositionChanged(5_100L)
        assertEquals(0, w0.activeLineIndex)
        assertEquals(0, w0.activeWordIndex)

        val w1 = coordinator.onPlaybackPositionChanged(5_900L)
        assertEquals(0, w1.activeLineIndex)
        assertEquals(1, w1.activeWordIndex)

        val w2 = coordinator.onPlaybackPositionChanged(6_700L)
        assertEquals(0, w2.activeLineIndex)
        assertEquals(2, w2.activeWordIndex)

        // Line 1 has no word tags -> word index must drop back to -1 (no fabricated timing).
        val line1 = coordinator.onPlaybackPositionChanged(10_500L)
        assertEquals(1, line1.activeLineIndex)
        assertEquals(-1, line1.activeWordIndex)
    }

    @Test
    fun unsynchronizedLyrics_renderWithoutFalseKaraokeHighlightingOrAutoScroll() {
        val doc = LyricsParser.parseLrc(
            rawLrc = unsyncedPlainLyrics,
            trackId = "local:track_unsynced",
            title = "Quiet Air",
            artistName = "Nadia Thorne",
            source = LyricsSource.EMBEDDED_TAG,
        )
        assertFalse(doc.isSynced)
        assertEquals(3, doc.lines.size)

        val coordinator = SyncedLyricsStateCoordinator()
        val initial = coordinator.onDocumentChanged(doc.trackId, doc)
        assertFalse(initial.isSynced)
        assertNull(initial.autoScrollTargetIndex)

        val tick = coordinator.onPlaybackPositionChanged(12_000L)
        assertFalse(tick.isSynced)
        assertEquals(-1, tick.activeLineIndex)
        assertEquals(-1, tick.activeWordIndex)
        assertNull(tick.autoScrollTargetIndex)
        assertFalse(tick.showResumeFollowAction)

        // Unsynchronized lines share uniform readable opacity.
        assertEquals(0.90f, lyricLineOpacity(0, tick.activeLineIndex, tick.isSynced), 1e-5f)
        assertEquals(0.90f, lyricLineOpacity(2, tick.activeLineIndex, tick.isSynced), 1e-5f)
    }

    @Test
    fun manualScroll_pausesFollowWithoutUnexpectedSnap_andResumesCleanly() {
        val doc = LyricsParser.parseLrc(
            rawLrc = lineOnlyLrc,
            trackId = "local:track_scroll",
            title = "Scroll Test",
            artistName = "Tester",
            source = LyricsSource.LRCLIB,
        )
        val coordinator = SyncedLyricsStateCoordinator()
        coordinator.onDocumentChanged(doc.trackId, doc)
        coordinator.onPlaybackPositionChanged(5_500L) // activeLine = 0
        coordinator.consumeAutoScrollTarget()

        // User starts dragging -> follow pauses immediately.
        val dragging = coordinator.onUserDragStarted()
        assertEquals(LyricsScrollMode.USER_PAUSED, dragging.scrollMode)
        assertTrue(dragging.isUserDragging)
        assertNull(dragging.autoScrollTargetIndex)

        // User releases drag -> stays USER_PAUSED (no unexpected snap back!), shows Resume sync button.
        val released = coordinator.onUserDragEnded()
        assertEquals(LyricsScrollMode.USER_PAUSED, released.scrollMode)
        assertFalse(released.isUserDragging)
        assertNull(released.autoScrollTargetIndex)
        assertTrue(released.showResumeFollowAction)

        // Playback advances by 1 line -> still stays paused so user can finish reading.
        val plusOne = coordinator.onPlaybackPositionChanged(10_500L)
        assertEquals(1, plusOne.activeLineIndex)
        assertEquals(LyricsScrollMode.USER_PAUSED, plusOne.scrollMode)
        assertNull(plusOne.autoScrollTargetIndex)

        // Explicit Resume sync button re-engages follow-scroll immediately.
        val resumed = coordinator.onResumeFollowRequested()
        assertEquals(LyricsScrollMode.FOLLOWING, resumed.scrollMode)
        assertEquals(1, resumed.autoScrollTargetIndex)
        assertFalse(resumed.showResumeFollowAction)

        // Pause again at line 1 and verify advancing >= 2 lines cleanly resumes without abrupt drag snap.
        coordinator.onUserDragStarted()
        coordinator.onUserDragEnded()
        val advancedTwoLines = coordinator.onPlaybackPositionChanged(20_500L) // activeLine = 3 (1 + 2)
        assertEquals(3, advancedTwoLines.activeLineIndex)
        assertEquals(LyricsScrollMode.FOLLOWING, advancedTwoLines.scrollMode)
        assertEquals(3, advancedTwoLines.autoScrollTargetIndex)
    }

    @Test
    fun reducedMotion_andTalkBackFocusSafety_areStrictlyEnforced() {
        val normalMotion = LyricsMotionSpec.fromReducedMotion(reducedMotion = false)
        assertFalse(normalMotion.reducedMotion)
        assertTrue(normalMotion.screenTransitionMs > 0)
        assertTrue(normalMotion.activeScale > 1.0f && normalMotion.activeScale <= 1.06f)
        assertTrue(normalMotion.animateScroll)

        val reduced = LyricsMotionSpec.fromReducedMotion(reducedMotion = true)
        assertTrue(reduced.reducedMotion)
        assertEquals(0, reduced.screenTransitionMs)
        assertEquals(0, reduced.lineEmphasisMs)
        assertEquals(1.0f, reduced.activeScale, 1e-6f)
        assertFalse(reduced.animateScroll)

        // Accessibility invariant: lyric updates never move TalkBack focus.
        val doc = LyricsParser.parseLrc(lineOnlyLrc, "local:a11y", "Title", "Artist", LyricsSource.LOCAL_LRC)
        val coordinator = SyncedLyricsStateCoordinator()
        assertFalse(coordinator.onDocumentChanged(doc.trackId, doc).shouldMoveAccessibilityFocusOnLyricUpdate)
        assertFalse(coordinator.onPlaybackPositionChanged(10_500L).shouldMoveAccessibilityFocusOnLyricUpdate)
        assertFalse(coordinator.onResumeFollowRequested().shouldMoveAccessibilityFocusOnLyricUpdate)
    }

    @Test
    fun trackChangeWhileLyricsViewOpen_resetsScrollPauseAndSyncsNewTrack() {
        val docA = LyricsParser.parseLrc(lineOnlyLrc, "local:track_a", "Track A", "Artist A", LyricsSource.LOCAL_LRC)
        val docB = LyricsParser.parseLrc(
            rawLrc = "[00:02.00]Fresh track line one\n[00:08.00]Fresh track line two",
            trackId = "local:track_b",
            title = "Track B",
            artistName = "Artist B",
            source = LyricsSource.LRCLIB,
        )

        val coordinator = SyncedLyricsStateCoordinator()
        coordinator.onDocumentChanged(docA.trackId, docA)
        coordinator.onPlaybackPositionChanged(10_500L)
        coordinator.onUserDragStarted()
        coordinator.onUserDragEnded()
        assertEquals(LyricsScrollMode.USER_PAUSED, coordinator.state.scrollMode)

        // Track changes to B while lyrics view remains open -> pause resets cleanly and syncs to B.
        val switched = coordinator.onDocumentChanged(docB.trackId, docB)
        assertEquals("local:track_b", switched.trackId)
        assertEquals(LyricsScrollMode.FOLLOWING, switched.scrollMode)
        assertFalse(switched.showResumeFollowAction)

        val posB = coordinator.onPlaybackPositionChanged(2_400L)
        assertEquals(0, posB.activeLineIndex)
        assertEquals(0, posB.autoScrollTargetIndex)
    }
}
