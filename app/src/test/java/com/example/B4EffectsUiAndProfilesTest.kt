package com.example

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.PreferencesRepository
import com.example.playback.AUTO_EQ_LICENSE_NOTICE
import com.example.playback.AudioEffectsProfileState
import com.example.playback.AudioEngineRoute
import com.example.playback.AudioOutputCapabilitiesSnapshot
import com.example.playback.AudioOutputProfileRoute
import com.example.playback.AudioProfileContentKind
import com.example.playback.CadencePlaybackService
import com.example.playback.CustomEqPreset
import com.example.playback.DspProfilePreset
import com.example.playback.DspSettings
import com.example.playback.EqPreset
import com.example.playback.EqPresetPortability
import com.example.playback.PlaybackPreferencesStore
import com.example.playback.ReverbMode
import com.example.playback.SPATIAL_8D_HEADPHONES_NOTE
import com.example.ui.components.EffectsSheetCallbacks
import com.example.ui.components.FullPlayerEffectsSheet
import com.example.ui.licenses.LicensesCatalog
import com.example.ui.theme.CadenceTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class B4EffectsUiAndProfilesTest {

    @get:Rule
    val composeRule = createComposeRule()

    @After
    fun tearDown() {
        PlaybackPreferencesStore.replaceDspSettings(DspSettings())
        PlaybackPreferencesStore.replaceEffectsProfiles(AudioEffectsProfileState())
    }

    @Test
    fun eqPresetPortability_importsAutoEqJson_graphicEqText_andRoundTripsCustomJson() {
        assertTrue(AUTO_EQ_LICENSE_NOTICE.contains("MIT", ignoreCase = true))
        assertTrue(
            "LicensesCatalog must include verified AutoEq MIT attribution",
            LicensesCatalog.entries.any { it.name.contains("AutoEq", ignoreCase = true) && it.licenseName == "MIT" },
        )

        // 1) AutoEq JSON format
        val autoEqJson = """
            {
              "name": "Sennheiser HD 650",
              "preamp": -4.8,
              "bands": [
                {"frequency": 31, "gain": 4.2},
                {"frequency": 62, "gain": 2.5},
                {"frequency": 250, "gain": -1.5},
                {"frequency": 1000, "gain": 0.5},
                {"frequency": 4000, "gain": 3.0},
                {"frequency": 16000, "gain": 2.0}
              ]
            }
        """.trimIndent()
        val parsedAutoEq = EqPresetPortability.importPresetsOrAutoEq(autoEqJson).getOrThrow()
        assertEquals(1, parsedAutoEq.size)
        val hd650 = parsedAutoEq.first()
        assertEquals("Sennheiser HD 650", hd650.name)
        assertEquals("autoeq", hd650.source)
        assertEquals(10, hd650.bandGainsDb.size)
        assertEquals(4.2f, hd650.bandGainsDb[0], 0.05f)
        assertEquals(-4.8f, hd650.preampDb, 0.05f)

        // 2) AutoEq GraphicEQ text format
        val graphicEq = "GraphicEQ: 20 5.0; 100 2.0; 1000 0.0; 8000 3.0; 20000 1.0"
        val parsedGraphic = EqPresetPortability.importPresetsOrAutoEq(graphicEq, "Sony WH-1000XM5").getOrThrow()
        assertEquals("Sony WH-1000XM5", parsedGraphic.first().name)
        assertEquals(10, parsedGraphic.first().bandGainsDb.size)
        assertTrue("Safe preamp must attenuate positive boosts", parsedGraphic.first().preampDb <= -2.0f)

        // 3) Custom preset JSON export/import round-trip
        val exported = EqPresetPortability.exportCustomPresetsJson(listOf(hd650))
        val reimported = EqPresetPortability.importPresetsOrAutoEq(exported).getOrThrow()
        assertEquals(hd650.name, reimported.first().name)
        assertEquals(hd650.bandGainsDb, reimported.first().bandGainsDb)

        // 4) Invalid input returns clean failure
        assertTrue(EqPresetPortability.importPresetsOrAutoEq("").isFailure)
        assertTrue(EqPresetPortability.importPresetsOrAutoEq("{ \"foo\": 123 }").isFailure)
    }

    @Test
    fun musicVsPodcast_perDevice_andPerShowProfiles_autoSwitchDeterministically() {
        // Save Music profile with 8D + Hall Reverb on Bluetooth
        PlaybackPreferencesStore.setSpatial8dEnabled(true)
        PlaybackPreferencesStore.setReverbMode(ReverbMode.HALL)
        PlaybackPreferencesStore.saveCurrentAsContentProfile(AudioProfileContentKind.MUSIC)
        PlaybackPreferencesStore.saveCurrentAsDeviceProfile(AudioOutputProfileRoute.BLUETOOTH)

        // Save Podcast profile with Voice Clarity and no 8D/Reverb
        PlaybackPreferencesStore.replaceDspSettings(
            DspProfilePreset.defaultPodcastVoiceProfile().applyTo(DspSettings()),
        )
        PlaybackPreferencesStore.saveCurrentAsContentProfile(AudioProfileContentKind.PODCAST)

        // Save a per-show override for show "show_tech_daily" at 1.4x speed
        PlaybackPreferencesStore.setPlaybackSpeed(1.4f)
        PlaybackPreferencesStore.setVoiceClarityAmount(0.85f)
        PlaybackPreferencesStore.saveCurrentAsPodcastShowOverride("show_tech_daily", "Tech Daily")

        // Switch to Music on Bluetooth -> Music profile restored (8D + Hall Reverb, Voice Clarity off)
        PlaybackPreferencesStore.applyPlaybackContext(
            contentKind = AudioProfileContentKind.MUSIC,
            outputRoute = AudioOutputProfileRoute.BLUETOOTH,
            podcastShowId = null,
        )
        var dsp = PlaybackPreferencesStore.state.value.dsp
        assertTrue(dsp.spatial8dEnabled)
        assertEquals(ReverbMode.HALL, dsp.reverbMode)
        assertFalse(dsp.voiceClarityEnabled)

        // Switch to Podcast episode from "show_tech_daily" -> per-show override applies
        PlaybackPreferencesStore.applyPlaybackContext(
            contentKind = AudioProfileContentKind.PODCAST,
            outputRoute = AudioOutputProfileRoute.BLUETOOTH,
            podcastShowId = "show_tech_daily",
        )
        dsp = PlaybackPreferencesStore.state.value.dsp
        assertTrue(dsp.voiceClarityEnabled)
        assertEquals(0.85f, dsp.voiceClarityAmount, 0.01f)
        assertEquals(1.4f, dsp.playbackSpeed, 0.01f)
        assertFalse(dsp.spatial8dEnabled)
        assertEquals(ReverbMode.OFF, dsp.reverbMode)

        // A/B master toggle & MediaSession action ID sanity check
        assertTrue(CadencePlaybackService.CMD_TOGGLE_EFFECTS.isNotBlank())
        val afterToggleOff = PlaybackPreferencesStore.toggleEffectsMasterBypass()
        assertFalse(afterToggleOff)
        assertFalse(PlaybackPreferencesStore.state.value.dsp.effectsEnabled)
        val afterToggleOn = PlaybackPreferencesStore.toggleEffectsMasterBypass()
        assertTrue(afterToggleOn)
        assertTrue(PlaybackPreferencesStore.state.value.dsp.effectsEnabled)
    }

    @Test
    fun preferencesRepository_persistsAndRestoresEffectsProfilesAndCustomPresets() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = PreferencesRepository(context)

        val customPreset = CustomEqPreset(
            id = "custom_warm_studio",
            name = "Warm Studio",
            bandGainsDb = listOf(3f, 2f, 1f, 0f, -0.5f, 0f, 1f, 1.5f, 1f, 0.5f),
            preampDb = -2.5f,
            bassBoostDb = 2.0f,
        )
        val profiles = AudioEffectsProfileState(
            customPresets = listOf(customPreset),
            autoSwitchContentProfile = true,
            autoSwitchDeviceProfile = true,
            podcastProfile = DspProfilePreset.defaultPodcastVoiceProfile(),
        )
        repo.saveEffectsProfiles(profiles)

        val snapshot = repo.preferencesFlow.first()
        assertTrue(snapshot.effectsProfilesJson.contains("Warm Studio"))

        // Clear runtime store and restore from snapshot (same path used by DatabaseBackupManager).
        PlaybackPreferencesStore.replaceEffectsProfiles(AudioEffectsProfileState())
        repo.restoreFromSnapshot(snapshot)

        val restored = PlaybackPreferencesStore.state.value.effectsProfiles
        assertEquals(1, restored.customPresets.size)
        assertEquals("Warm Studio", restored.customPresets.first().name)
        assertTrue(restored.podcastProfile?.voiceClarityEnabled == true)
    }

    @Test
    fun fullPlayerEffectsSheet_rendersEqGraph_abToggle_tabs_8dNote_andAutoEqImport() {
        val fakeCaps = AudioOutputCapabilitiesSnapshot(
            apiLevel = 36,
            hardwareSampleRateHz = 48_000,
            framesPerBuffer = 192,
            hasLowLatencyFeature = true,
            hasProAudioFeature = false,
            usbDacConnected = false,
            usbBitPerfectSupported = false,
            usbDeviceName = null,
            rustLibraryBundled = false,
        )

        var importedPresetName: String? = null
        var resetInvoked = false

        composeRule.setContent {
            CadenceTheme(dynamicColor = false) {
                var dsp by remember { mutableStateOf(DspSettings(effectsEnabled = true, eqEnabled = true)) }
                var profiles by remember { mutableStateOf(AudioEffectsProfileState()) }
                FullPlayerEffectsSheet(
                    dsp = dsp,
                    profiles = profiles,
                    activeRoute = AudioEngineRoute.EXOPLAYER_STREAM,
                    activeQualityLabel = "Opus 160k · Processed",
                    capabilities = fakeCaps,
                    callbacks = EffectsSheetCallbacks(
                        onToggleMasterEffects = { dsp = dsp.copy(effectsEnabled = it) },
                        onResetAllEffects = {
                            resetInvoked = true
                            dsp = DspSettings()
                        },
                        onToggleEq = { dsp = dsp.copy(eqEnabled = it) },
                        onSelectPreset = { preset ->
                            dsp = dsp.copy(
                                eqEnabled = true,
                                eqPreset = preset,
                                bandGainsDb = preset.defaultGainsDb(),
                            )
                        },
                        onImportPresets = { list ->
                            profiles = profiles.copy(customPresets = profiles.customPresets + list)
                            importedPresetName = list.firstOrNull()?.name
                        },
                        onApplyCustomPreset = { preset ->
                            dsp = dsp.copy(bandGainsDb = preset.bandGainsDb, preampDb = preset.preampDb)
                            profiles = profiles.copy(activeCustomPresetId = preset.id)
                        },
                    ),
                    isPodcastEpisode = true,
                    currentShowId = "show_1",
                    currentShowTitle = "Engineering Deep Dive",
                    reducedMotion = true,
                )
            }
        }

        composeRule.waitForIdle()

        // 1) Interactive EQ graph & A/B status visible
        composeRule.onNodeWithTag("interactive_eq_graph").assertIsDisplayed()
        composeRule.onNodeWithTag("effects_ab_status_chip").assertTextContains("Processed", substring = true)

        // 2) Toggle A/B master bypass off -> chip reflects Bypassed
        composeRule.onNodeWithTag("effects_master_ab_toggle").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("effects_ab_status_chip").assertTextContains("Bypassed", substring = true)

        // Toggle back on & import an AutoEq JSON preset via dialog
        composeRule.onNodeWithTag("effects_master_ab_toggle").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("effects_import_autoeq_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("effects_autoeq_license_notice").assertIsDisplayed()
        composeRule.onNodeWithTag("effects_import_json_input").performTextInput(
            """{"name":"Moondrop Blessing 3","preamp":-3.2,"bands":[{"frequency":62,"gain":2.0},{"frequency":4000,"gain":3.2}]}""",
        )
        composeRule.onNodeWithTag("effects_import_confirm_button").performClick()
        composeRule.waitForIdle()
        assertEquals("Moondrop Blessing 3", importedPresetName)

        // 3) Switch to Spatial & Space tab -> 8D Headphones Recommended note displayed
        composeRule.onNodeWithTag("effects_tab_spatial").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("effects_8d_headphones_note")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains(SPATIAL_8D_HEADPHONES_NOTE, substring = true)

        // 4) Switch to Profiles & Output tab -> Podcast show override button displayed
        composeRule.onNodeWithTag("effects_tab_profiles").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("effects_save_show_override_button").performScrollTo().assertIsDisplayed()

        // 5) Reset All button works
        composeRule.onNodeWithTag("effects_reset_all_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertTrue(resetInvoked)
    }
}
