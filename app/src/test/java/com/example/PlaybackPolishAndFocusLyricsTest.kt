package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.example.core.ffi.StudioCrossfadeSettings
import com.example.playback.DjTransitionStateMachine
import com.example.playback.SpatializerBusDecision
import com.example.ui.components.LyricsMotionSpec
import com.example.ui.components.StudioCrossfadeSettingsCard
import com.example.ui.theme.CadenceTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PlaybackPolishAndFocusLyricsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun lyricsMotionSpecComputesProgressiveFocusDepthAndRespectsReducedMotion() {
        val motion = LyricsMotionSpec.fromReducedMotion(reducedMotion = false)
        assertTrue(motion.scrollAnimationEnabled)
        assertTrue(motion.focusBlurEnabled)

        val active = motion.lineDepthStyle(distanceFromActive = 0, isSynced = true)
        val near = motion.lineDepthStyle(distanceFromActive = 1, isSynced = true)
        val far = motion.lineDepthStyle(distanceFromActive = 3, isSynced = true)

        assertEquals(1.0f, active.alpha, 1e-4f)
        assertEquals(1.0f, active.scale, 1e-4f)
        assertEquals(0f, active.blurRadiusDp, 1e-4f)

        assertTrue(near.alpha < active.alpha && near.alpha > far.alpha)
        assertTrue(near.scale < active.scale && near.scale > far.scale)
        assertTrue(near.blurRadiusDp > active.blurRadiusDp && far.blurRadiusDp > near.blurRadiusDp)

        val unsynced = motion.lineDepthStyle(distanceFromActive = 4, isSynced = false)
        assertEquals(0f, unsynced.blurRadiusDp, 1e-4f)
        assertEquals(1.0f, unsynced.scale, 1e-4f)

        val reduced = LyricsMotionSpec.fromReducedMotion(reducedMotion = true)
        assertFalse(reduced.scrollAnimationEnabled)
        assertFalse(reduced.focusBlurEnabled)
        assertEquals(0, reduced.screenTransitionMs)
        assertEquals(0, reduced.lineHighlightMs)
        assertEquals(0f, reduced.lineDepthStyle(distanceFromActive = 3, isSynced = true).blurRadiusDp, 1e-4f)
    }

    @Test
    fun djTransitionStateMachineResetsCleanlyAcrossPlaybackLifecycleEvents() {
        val machine = DjTransitionStateMachine()
        val active = machine.evaluateTick(
            outgoingTrackId = "local:track_1",
            incomingTrackId = "local:track_2",
            positionMs = 197_000L,
            durationMs = 200_000L,
            isPlaying = true,
            isPodcast = false,
            requestedMode = com.example.playback.DjTransitionMode.CROSSFADE,
            requestedDurationMs = 6_000L,
        )
        assertTrue(active is com.example.playback.DjTransitionState.Active)

        machine.onPause()
        val afterPause = machine.evaluateTick(
            outgoingTrackId = "local:track_1",
            incomingTrackId = "local:track_2",
            positionMs = 197_000L,
            durationMs = 200_000L,
            isPlaying = false,
            isPodcast = false,
            requestedMode = com.example.playback.DjTransitionMode.CROSSFADE,
            requestedDurationMs = 6_000L,
        )
        assertEquals(com.example.playback.DjTransitionState.Idle, afterPause)

        machine.onUserSeek()
        machine.onUserSkip()
        machine.onTrackChanged()
    }

    @Test
    fun unifiedStudioCrossfadeCardGuardsMetadataOnlyAndShowsActiveRouteBadge() {
        composeRule.setContent {
            CadenceTheme {
                StudioCrossfadeSettingsCard(
                    settings = StudioCrossfadeSettings(enabled = true, durationSeconds = 8),
                    spatialDecision = SpatializerBusDecision(
                        platformSpatializerActive = false,
                        statusLabel = "Standard Stereo Output",
                    ),
                    onSettingsChange = {},
                    onResetDefaults = {},
                    effectsDisabled = true,
                    reducedMotion = true,
                )
            }
        }

        composeRule.onNodeWithTag("studio_crossfade_card").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_crossfade_disabled_notice").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_crossfade_active_route_badge").assertIsDisplayed()
        composeRule.onNodeWithTag("studio_crossfade_enabled_switch").assertIsNotEnabled()
    }
}
