package com.example

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.example.playback.AudioEngineRoute
import com.example.playback.AudioOutputCapabilitiesSnapshot
import com.example.playback.DspSettings
import com.example.playback.PlaybackError
import com.example.ui.components.FullPlayerOverlay
import com.example.ui.model.RepeatMode
import com.example.ui.model.SearchCategory
import com.example.ui.model.UiTrack
import com.example.ui.screens.SearchScreen
import com.example.ui.theme.CadenceTheme
import com.example.ui.viewmodel.CadenceShellUiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SearchAndInAppPlaybackUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun searchScreenShowsMusicTabAndExcludesSongsTab() {
        val state = CadenceShellUiState(searchCategory = SearchCategory.YTDLP)
        composeRule.setContent {
            CadenceTheme {
                SearchScreen(
                    uiState = state,
                    onBack = {},
                    onQueryChange = {},
                    onSubmitQuery = {},
                    onSelectCategory = {},
                    onToggleHistoryPaused = {},
                    onClearHistory = {},
                    onVoiceSearch = {},
                    onPlayTrack = {},
                    onOpenAlbum = {},
                    onOpenArtist = {},
                    onOpenTrackDetail = {},
                )
            }
        }

        composeRule.onNodeWithTag("search_tab_ytdlp").assertIsDisplayed()
        composeRule.onNodeWithTag("search_tab_albums").assertIsDisplayed()
        composeRule.onNodeWithTag("search_tab_artists").assertIsDisplayed()
        composeRule.onNodeWithTag("search_tab_playlists").assertIsDisplayed()
        composeRule.onNodeWithTag("search_tab_songs").assertDoesNotExist()
    }

    @Test
    fun fullPlayerErrorAndMetadataBannersNeverShowExternalYouTubeRedirect() {
        val ytTrack = UiTrack(
            id = "yt:f0i95p5l67Y",
            title = "Sample Track",
            artistId = "yt_artist",
            artistName = "Artist",
            albumId = "yt_album",
            albumTitle = "YouTube Music",
            durationSeconds = 210,
            artworkRes = 0,
            isMetadataOnly = false,
            officialWatchUrl = "https://www.youtube.com/watch?v=f0i95p5l67Y",
        )
        val caps = AudioOutputCapabilitiesSnapshot(
            apiLevel = 35,
            hardwareSampleRateHz = 48_000,
            framesPerBuffer = 256,
            hasLowLatencyFeature = true,
            hasProAudioFeature = false,
            usbDacConnected = false,
            usbBitPerfectSupported = false,
            usbDeviceName = null,
            rustLibraryBundled = false,
        )

        composeRule.setContent {
            CadenceTheme {
                FullPlayerOverlay(
                    track = ytTrack,
                    queue = listOf(ytTrack, ytTrack.copy(id = "sample:t1")),
                    currentTrackIndex = 0,
                    isPlaying = false,
                    progressSeconds = 0,
                    isLiked = false,
                    repeatMode = RepeatMode.OFF,
                    accentColor = Color(0xFF3A7BD5),
                    isQueueSheetOpen = false,
                    isDspSheetOpen = false,
                    activeQualityLabel = "InnerTube",
                    activeTransportLabel = "Wi-Fi",
                    activeEngineRoute = AudioEngineRoute.EXOPLAYER_STREAM,
                    dspSettings = DspSettings(),
                    audioCapabilities = caps,
                    playbackError = PlaybackError.SourceUnavailable(
                        detail = "login_required",
                        userMessage = "YouTube blocked direct playback on this network (bot check).",
                        canRetry = false,
                    ),
                    retryAttempt = 0,
                    onCollapse = {},
                    onTogglePlayPause = {},
                    onPrevious = {},
                    onNext = {},
                    onSeek = {},
                    onToggleLike = {},
                    onCycleRepeat = {},
                    onToggleQueueSheet = {},
                    onToggleDspSheet = {},
                    onSelectQueueTrack = {},
                    onMoveQueueItem = { _, _ -> },
                    onRemoveQueueItem = {},
                    onClearQueue = {},
                    onOpenTrackDetail = {},
                    onOpenArtist = {},
                    onRetryPlayback = {},
                    onDismissError = {},
                    onToggleEq = {},
                    onSelectEqPreset = {},
                    onEqBandGainChange = { _, _ -> },
                    onBassBoostChange = {},
                    onPreampChange = {},
                    onToggleGapless = {},
                    onCrossfadeChange = {},
                    onToggleLoudnessNorm = {},
                    onToggleBitPerfectUsb = {},
                    reducedMotion = true,
                )
            }
        }

        composeRule.onNodeWithTag("full_player_error_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("full_player_error_skip_button").assertIsDisplayed()
        composeRule.onNodeWithTag("full_player_open_youtube_button").assertDoesNotExist()
        composeRule.onNodeWithTag("full_player_metadata_open_youtube").assertDoesNotExist()
    }
}
