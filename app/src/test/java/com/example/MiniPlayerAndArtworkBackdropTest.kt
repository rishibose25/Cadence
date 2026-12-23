package com.example.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.example.ui.model.LyricsDocument
import com.example.ui.model.LyricsLine
import com.example.ui.model.LyricsSource
import com.example.ui.model.UiTrack
import com.example.ui.theme.CadenceTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MiniPlayerAndArtworkBackdropTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleTrack() = UiTrack(
        id = "local:demo_track",
        title = "Midnight Echoes",
        artistId = "art_1",
        artistName = "Echo Collective",
        albumId = "alb_1",
        albumTitle = "Afterglow",
        durationSeconds = 210,
        artworkRes = 0,
    )

    @Test
    fun extractArtworkPaletteFindsDominantAndSecondaryHuesAndClampsLuminance() {
        val blue = Color(0xFF1D6FE2).toArgb()
        val amber = Color(0xFFF5A623).toArgb()
        val pixels = IntArray(100) { idx -> if (idx < 70) blue else amber }

        val palette = extractArtworkPalette(
            pixels = pixels,
            fallbackPrimary = Color(0xFF1E1E24),
            fallbackSecondary = Color(0xFF282430),
        )

        // Primary should be blue-dominant; secondary should reflect amber warmth.
        assertTrue("Primary tint should favor blue channel", palette.primaryTint.blue > palette.primaryTint.red)
        assertTrue("Secondary tint should favor warm red/green channel", palette.secondaryTint.red > palette.secondaryTint.blue)

        val primaryLum = 0.2126f * palette.primaryTint.red +
            0.7152f * palette.primaryTint.green +
            0.0722f * palette.primaryTint.blue
        assertTrue("Primary backdrop luminance must stay contrast-safe (<= 0.30): $primaryLum", primaryLum <= 0.30f)
    }

    @Test
    fun extractArtworkPaletteFallsBackCleanlyForEmptyOrExtremePixels() {
        val fallbackPrimary = Color(0xFF1C2330)
        val fallbackSecondary = Color(0xFF2A1F2D)

        val emptyResult = extractArtworkPalette(IntArray(0), fallbackPrimary, fallbackSecondary)
        assertEquals(clampBackdropLuminance(fallbackPrimary), emptyResult.primaryTint)
        assertEquals(clampBackdropLuminance(fallbackSecondary), emptyResult.secondaryTint)

        val allTransparent = IntArray(40) { 0x00000000 }
        val transparentResult = extractArtworkPalette(allTransparent, fallbackPrimary, fallbackSecondary)
        assertEquals(clampBackdropLuminance(fallbackPrimary), transparentResult.primaryTint)

        val allWhite = IntArray(40) { 0xFFFFFFFF.toInt() }
        val whiteResult = extractArtworkPalette(allWhite, fallbackPrimary, fallbackSecondary)
        val whiteLum = 0.2126f * whiteResult.primaryTint.red +
            0.7152f * whiteResult.primaryTint.green +
            0.0722f * whiteResult.primaryTint.blue
        assertTrue("White artwork must stay darkened for legible light text: $whiteLum", whiteLum <= 0.30f)
    }

    @Test
    fun miniPlayerGesturesClassifyDirectionAndApplyRubberBandResistance() {
        assertEquals(
            MiniPlayerSwipeAction.NEXT,
            MiniPlayerGestures.classifyHorizontalSwipe(totalDragPx = -80f, thresholdPx = 64f),
        )
        assertEquals(
            MiniPlayerSwipeAction.PREVIOUS,
            MiniPlayerGestures.classifyHorizontalSwipe(totalDragPx = 80f, thresholdPx = 64f),
        )
        assertEquals(
            MiniPlayerSwipeAction.NONE,
            MiniPlayerGestures.classifyHorizontalSwipe(totalDragPx = 30f, thresholdPx = 64f),
        )
        assertEquals(
            MiniPlayerSwipeAction.EXPAND,
            MiniPlayerGestures.classifyVerticalSwipe(totalDragPx = -60f, thresholdPx = 44f),
        )
        assertEquals(
            MiniPlayerSwipeAction.NONE,
            MiniPlayerGestures.classifyVerticalSwipe(totalDragPx = 60f, thresholdPx = 44f),
        )

        val positiveBand = MiniPlayerGestures.rubberBandOffset(rawDragPx = 500f, maxVisualOffsetPx = 52f)
        val negativeBand = MiniPlayerGestures.rubberBandOffset(rawDragPx = -500f, maxVisualOffsetPx = 52f)
        assertTrue(positiveBand in 0f..52f)
        assertTrue(negativeBand in -52f..0f)
        assertEquals(0f, MiniPlayerGestures.rubberBandOffset(0f, 52f), 1e-4f)
    }

    @Test
    fun miniPlayerBarShowsLikeToggleAndFiresCallbacks() {
        var likedClicks = 0
        var playPauseClicks = 0
        var nextClicks = 0

        composeRule.setContent {
            CadenceTheme {
                MiniPlayerBar(
                    track = sampleTrack(),
                    isPlaying = true,
                    progressSeconds = 42,
                    isLiked = true,
                    onExpand = {},
                    onTogglePlayPause = { playPauseClicks++ },
                    onNext = { nextClicks++ },
                    onPrevious = {},
                    onToggleLike = { likedClicks++ },
                    accentColor = Color(0xFF3A7BD5),
                    reducedMotion = true,
                )
            }
        }

        composeRule.onNodeWithTag("mini_player_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("mini_player_like").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("mini_player_play_pause").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("mini_player_next").assertIsDisplayed().performClick()

        assertEquals(1, likedClicks)
        assertEquals(1, playPauseClicks)
        assertEquals(1, nextClicks)
    }

    @Test
    fun syncedLyricsStageRendersOverDynamicArtworkBackdrop() {
        val doc = LyricsDocument(
            trackId = "local:demo_track",
            title = "Midnight Echoes",
            artistName = "Echo Collective",
            source = LyricsSource.LOCAL_LRC,
            isSynced = true,
            lines = listOf(
                LyricsLine(timestampMs = 0L, text = "First cinematic line"),
                LyricsLine(timestampMs = 4_000L, text = "Second glowing line"),
            ),
            plainText = "First cinematic line\nSecond glowing line",
        )

        composeRule.setContent {
            CadenceTheme {
                DynamicArtworkBackdrop(
                    palette = ArtworkPaletteColors(
                        primaryTint = Color(0xFF1A2842),
                        secondaryTint = Color(0xFF36222E),
                    ),
                )
                SyncedLyricsStage(
                    track = sampleTrack(),
                    lyricsDocument = doc,
                    isLoading = false,
                    isPlaying = true,
                    progressMs = 1_500L,
                    progressSeconds = 1,
                    durationSeconds = 210,
                    reducedMotion = true,
                    onCloseLyrics = {},
                    onRefreshLyrics = {},
                    onSeekToSeconds = {},
                    onTogglePlayPause = {},
                    onSkipPrevious = {},
                    onSkipNext = {},
                    ambientBackdropActive = true,
                )
            }
        }

        composeRule.onNodeWithTag("synced_lyrics_stage").assertIsDisplayed()
        composeRule.onNodeWithTag("lyrics_stage_list").assertIsDisplayed()
    }
}
