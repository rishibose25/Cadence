package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CompareArrows
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.SpatialAudioOff
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.playback.AUTO_EQ_LICENSE_NOTICE
import com.example.playback.AudioEffectsProfileState
import com.example.playback.AudioEngineRoute
import com.example.playback.AudioOutputCapabilitiesSnapshot
import com.example.playback.AudioOutputProfileRoute
import com.example.playback.AudioProfileContentKind
import com.example.playback.CustomEqPreset
import com.example.playback.DspSettings
import com.example.playback.EQ_BAND_LABELS
import com.example.playback.EqPreset
import com.example.playback.EqPresetPortability
import com.example.playback.ReverbMode
import com.example.playback.SPATIAL_8D_HEADPHONES_NOTE
import com.example.playback.Spatial8dDirection
import com.example.playback.SpatializerMonitor
import com.example.playback.StudioCrossfadeSettingsStore
import com.example.playback.SystemSpatializerController
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Callback bundle for `FullPlayerEffectsSheet` keeping call sites clean and maintainable.
 */
data class EffectsSheetCallbacks(
    val onToggleMasterEffects: (Boolean) -> Unit = {},
    val onResetAllEffects: () -> Unit = {},
    val onToggleEq: (Boolean) -> Unit = {},
    val onSelectPreset: (EqPreset) -> Unit = {},
    val onApplyCustomPreset: (CustomEqPreset) -> Unit = {},
    val onSaveCustomPreset: (String) -> Unit = {},
    val onDeleteCustomPreset: (String) -> Unit = {},
    val onImportPresets: (List<CustomEqPreset>) -> Unit = {},
    val onBandGainChange: (Int, Float) -> Unit = { _, _ -> },
    val onBassBoostChange: (Float) -> Unit = {},
    val onPreampChange: (Float) -> Unit = {},
    val onToggleAutoHeadroom: (Boolean) -> Unit = {},
    val onToggleLimiter: (Boolean) -> Unit = {},
    val onLimiterCeilingChange: (Float) -> Unit = {},
    val onToggleUseSystemEq: (Boolean) -> Unit = {},
    val onStereoWidthChange: (Float) -> Unit = {},
    val onBalanceChange: (Float) -> Unit = {},
    val onToggleSpatial8d: (Boolean) -> Unit = {},
    val onSpatial8dIntensityChange: (Float) -> Unit = {},
    val onSpatial8dPeriodChange: (Float) -> Unit = {},
    val onSpatial8dDirectionChange: (Spatial8dDirection) -> Unit = {},
    val onResetSpatial8d: () -> Unit = {},
    val onToggleSystemSpatializer: (Boolean) -> Unit = {},
    val onReverbModeChange: (ReverbMode) -> Unit = {},
    val onReverbParamsChange: (Float, Float, Float) -> Unit = { _, _, _ -> },
    val onToggleDelay: (Boolean) -> Unit = {},
    val onDelayParamsChange: (Float, Float, Float, Boolean) -> Unit = { _, _, _, _ -> },
    val onToggleVoiceClarity: (Boolean) -> Unit = {},
    val onVoiceClarityAmountChange: (Float) -> Unit = {},
    val onToggleCrossfeed: (Boolean) -> Unit = {},
    val onCrossfeedAmountChange: (Float) -> Unit = {},
    val onToggleLoudnessEnhancer: (Boolean) -> Unit = {},
    val onLoudnessEnhancerDbChange: (Float) -> Unit = {},
    val onToggleGapless: (Boolean) -> Unit = {},
    val onCrossfadeChange: (Int) -> Unit = {},
    val onToggleLoudnessNorm: (Boolean) -> Unit = {},
    val onToggleBitPerfect: (Boolean) -> Unit = {},
    val onToggleAutoplay: (Boolean) -> Unit = {},
    val onSpeedChange: (Float) -> Unit = {},
    val onPitchChange: (Float) -> Unit = {},
    val onResetSpeedPitch: () -> Unit = {},
    val onToggleDjMode: (Boolean) -> Unit = {},
    val onDjDurationChange: (Int) -> Unit = {},
    val onToggleDjBpmAware: (Boolean) -> Unit = {},
    val onResetDjMode: () -> Unit = {},
    val onToggleAutoSwitchContent: (Boolean) -> Unit = {},
    val onToggleAutoSwitchDevice: (Boolean) -> Unit = {},
    val onSaveContentProfile: (AudioProfileContentKind) -> Unit = {},
    val onSaveDeviceProfile: (AudioOutputProfileRoute) -> Unit = {},
    val onSaveShowOverride: (String, String) -> Unit = { _, _ -> },
    val onClearShowOverride: (String) -> Unit = {},
    val onOpenOutputPicker: () -> Unit = {},
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FullPlayerEffectsSheet(
    dsp: DspSettings,
    profiles: AudioEffectsProfileState,
    activeRoute: AudioEngineRoute,
    activeQualityLabel: String,
    capabilities: AudioOutputCapabilitiesSnapshot,
    callbacks: EffectsSheetCallbacks,
    autoplayEnabled: Boolean = false,
    effectsDisabled: Boolean = false,
    isPodcastEpisode: Boolean = false,
    currentShowId: String? = null,
    currentShowTitle: String = "",
    activeOutputDeviceLabel: String? = null,
    eqStatusSummary: String = "",
    reducedMotion: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showSavePresetDialog by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
    var showBandSliders by rememberSaveable { mutableStateOf(false) }

    val spatializerSnapshot = remember(context, capabilities.apiLevel) {
        SystemSpatializerController(context).inspect()
    }
    val controlsEnabled = !effectsDisabled && !dsp.useSystemEqualizer

    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header: Title + Global A/B Master Toggle + Reset All
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.effects_sheet_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = eqStatusSummary.ifBlank {
                        if (dsp.effectsEnabled) stringResource(R.string.effects_master_on)
                        else stringResource(R.string.effects_master_bypass)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (dsp.effectsEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TextButton(
                    onClick = callbacks.onResetAllEffects,
                    enabled = !effectsDisabled,
                    modifier = Modifier.testTag("effects_reset_all_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.RestartAlt,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.effects_reset_all))
                }
                val abLabel = stringResource(R.string.effects_ab_compare)
                Switch(
                    checked = dsp.effectsEnabled && !effectsDisabled,
                    enabled = !effectsDisabled,
                    onCheckedChange = callbacks.onToggleMasterEffects,
                    modifier = Modifier
                        .semantics { contentDescription = abLabel }
                        .testTag("effects_master_ab_toggle"),
                )
            }
        }

        // Active Profile Context Chips (Music/Podcast + Output Route + Show Override)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val contentKind = if (isPodcastEpisode) AudioProfileContentKind.PODCAST else AudioProfileContentKind.MUSIC
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = if (isPodcastEpisode) Icons.Rounded.Podcasts else Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Text(
                        text = "${contentKind.label} Profile",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Text(
                    text = activeOutputDeviceLabel ?: profiles.activeOutputRoute.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = if (dsp.effectsEnabled) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CompareArrows,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = if (dsp.effectsEnabled) "A · Processed" else "B · Bypassed",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.testTag("effects_ab_status_chip"),
                    )
                }
            }
        }

        if (effectsDisabled) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Text(
                    text = stringResource(R.string.metadata_only_effects_disabled_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                        .testTag("dsp_metadata_only_banner"),
                )
            }
        }

        // 4-section selector chips
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val tabs = listOf(
                Triple(0, stringResource(R.string.effects_tab_eq), "effects_tab_eq"),
                Triple(1, stringResource(R.string.effects_tab_spatial), "effects_tab_spatial"),
                Triple(2, stringResource(R.string.effects_tab_tone), "effects_tab_tone"),
                Triple(3, stringResource(R.string.effects_tab_profiles), "effects_tab_profiles"),
            )
            tabs.forEach { (idx, label, tag) ->
                FilterChip(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    label = { Text(label) },
                    modifier = Modifier.testTag(tag),
                )
            }
        }

        when (selectedTab) {
            0 -> EqAndPresetsSection(
                dsp = dsp,
                profiles = profiles,
                controlsEnabled = controlsEnabled,
                reducedMotion = reducedMotion,
                showBandSliders = showBandSliders,
                onToggleShowBandSliders = { showBandSliders = !showBandSliders },
                callbacks = callbacks,
                onOpenSaveCustom = { showSavePresetDialog = true },
                onOpenImport = { showImportDialog = true },
                onOpenExport = { showExportDialog = true },
            )

            1 -> SpatialAndSpaceSection(
                dsp = dsp,
                controlsEnabled = controlsEnabled,
                spatializerSnapshot = spatializerSnapshot,
                callbacks = callbacks,
            )

            2 -> ToneAndPodcastSection(
                dsp = dsp,
                controlsEnabled = controlsEnabled,
                autoplayEnabled = autoplayEnabled,
                effectsDisabled = effectsDisabled,
                callbacks = callbacks,
            )

            else -> ProfilesAndOutputSection(
                dsp = dsp,
                profiles = profiles,
                activeRoute = activeRoute,
                activeQualityLabel = activeQualityLabel,
                capabilities = capabilities,
                isPodcastEpisode = isPodcastEpisode,
                currentShowId = currentShowId,
                currentShowTitle = currentShowTitle,
                activeOutputDeviceLabel = activeOutputDeviceLabel,
                callbacks = callbacks,
            )
        }

        Spacer(modifier = Modifier.height(16.dp))
    }

    if (showSavePresetDialog) {
        SaveCustomPresetDialog(
            onDismiss = { showSavePresetDialog = false },
            onSave = { name ->
                callbacks.onSaveCustomPreset(name)
                showSavePresetDialog = false
            },
        )
    }

    if (showImportDialog) {
        ImportAutoEqDialog(
            onDismiss = { showImportDialog = false },
            onImported = { imported ->
                callbacks.onImportPresets(imported)
                imported.firstOrNull()?.let(callbacks.onApplyCustomPreset)
                showImportDialog = false
            },
        )
    }

    if (showExportDialog) {
        val exportJson = remember(profiles.customPresets, dsp) {
            val list = profiles.customPresets.ifEmpty {
                listOf(
                    CustomEqPreset(
                        id = "current_eq",
                        name = dsp.eqPreset.label,
                        bandGainsDb = dsp.bandGainsDb,
                        preampDb = dsp.preampDb,
                        bassBoostDb = dsp.bassBoostDb,
                    ),
                )
            }
            EqPresetPortability.exportCustomPresetsJson(list)
        }
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text(stringResource(R.string.effects_export_dialog_title)) },
            text = {
                OutlinedTextField(
                    value = exportJson,
                    onValueChange = {},
                    readOnly = true,
                    maxLines = 10,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("effects_export_json_field"),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Cadence EQ Presets", exportJson))
                        showExportDialog = false
                    },
                    modifier = Modifier.testTag("effects_export_copy_button"),
                ) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.effects_action_copy))
                }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = false }) {
                    Text(stringResource(R.string.effects_action_close))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EqAndPresetsSection(
    dsp: DspSettings,
    profiles: AudioEffectsProfileState,
    controlsEnabled: Boolean,
    reducedMotion: Boolean,
    showBandSliders: Boolean,
    onToggleShowBandSliders: () -> Unit,
    callbacks: EffectsSheetCallbacks,
    onOpenSaveCustom: () -> Unit,
    onOpenImport: () -> Unit,
    onOpenExport: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = stringResource(R.string.setting_eq_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                Switch(
                    checked = dsp.eqEnabled,
                    enabled = controlsEnabled,
                    onCheckedChange = callbacks.onToggleEq,
                    modifier = Modifier.testTag("setting_eq_switch"),
                )
            }

            InteractiveEqGraph(
                bandGainsDb = dsp.bandGainsDb,
                enabled = controlsEnabled && dsp.eqEnabled,
                reducedMotion = reducedMotion,
                onBandGainChange = callbacks.onBandGainChange,
            )

            // 10 Built-in Presets
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                EqPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = dsp.eqPreset == preset && profiles.activeCustomPresetId == null,
                        enabled = controlsEnabled,
                        onClick = { callbacks.onSelectPreset(preset) },
                        label = { Text(preset.label) },
                        modifier = Modifier.testTag("eq_preset_${preset.serializedName}"),
                    )
                }
            }

            // Custom & AutoEq Presets
            if (profiles.customPresets.isNotEmpty()) {
                Text(
                    text = "Custom & AutoEq Presets",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    profiles.customPresets.forEach { preset ->
                        FilterChip(
                            selected = profiles.activeCustomPresetId == preset.id,
                            enabled = controlsEnabled,
                            onClick = { callbacks.onApplyCustomPreset(preset) },
                            label = {
                                Text(
                                    if (preset.source == "autoeq") "${preset.name} (AutoEq)" else preset.name,
                                )
                            },
                            trailingIcon = {
                                IconButton(
                                    onClick = { callbacks.onDeleteCustomPreset(preset.id) },
                                    modifier = Modifier.size(20.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Delete ${preset.name}",
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            },
                            modifier = Modifier.testTag("custom_preset_${preset.id}"),
                        )
                    }
                }
            }

            // Save / Import AutoEq / Export JSON buttons
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = onOpenSaveCustom,
                    enabled = controlsEnabled,
                    modifier = Modifier.testTag("effects_save_custom_button"),
                ) {
                    Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.effects_save_custom_preset))
                }
                OutlinedButton(
                    onClick = onOpenImport,
                    enabled = controlsEnabled,
                    modifier = Modifier.testTag("effects_import_autoeq_button"),
                ) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.effects_import_json))
                }
                OutlinedButton(
                    onClick = onOpenExport,
                    modifier = Modifier.testTag("effects_export_json_button"),
                ) {
                    Icon(Icons.Rounded.FileDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.effects_export_json))
                }
            }

            // Accessible fine-tune band sliders toggle
            TextButton(
                onClick = onToggleShowBandSliders,
                modifier = Modifier.testTag("effects_toggle_band_sliders"),
            ) {
                Text(if (showBandSliders) "Hide 10-band fine sliders" else "Show 10-band fine sliders")
            }
            if (showBandSliders) {
                EQ_BAND_LABELS.forEachIndexed { idx, hz ->
                    val gain = dsp.bandGainsDb.getOrElse(idx) { 0f }
                    EffectsSliderRow(
                        label = "$hz Hz",
                        valueText = formatSignedDbVal(gain),
                        value = gain,
                        range = -12f..12f,
                        enabled = controlsEnabled && dsp.eqEnabled,
                        onValueChange = { callbacks.onBandGainChange(idx, it) },
                        testTag = "effects_eq_band_$idx",
                    )
                }
            }

            HorizontalDivider()

            // Preamp, Auto-Headroom, Brickwall Limiter
            EffectsSliderRow(
                label = stringResource(R.string.setting_preamp_label),
                valueText = formatSignedDbVal(dsp.preampDb),
                value = dsp.preampDb,
                range = -12f..12f,
                enabled = controlsEnabled,
                onValueChange = callbacks.onPreampChange,
                testTag = "setting_preamp_slider",
            )

            EffectsToggleRow(
                title = stringResource(R.string.effects_auto_headroom_title),
                subtitle = stringResource(R.string.effects_auto_headroom_desc),
                checked = dsp.autoHeadroomEnabled,
                enabled = controlsEnabled,
                onCheckedChange = callbacks.onToggleAutoHeadroom,
                testTag = "effects_auto_headroom_switch",
            )

            EffectsToggleRow(
                title = stringResource(R.string.effects_limiter_title),
                subtitle = stringResource(R.string.effects_limiter_ceiling_fmt, dsp.limiterCeilingDb),
                checked = dsp.limiterEnabled,
                enabled = controlsEnabled,
                onCheckedChange = callbacks.onToggleLimiter,
                testTag = "effects_limiter_switch",
            )
            if (dsp.limiterEnabled) {
                Slider(
                    value = dsp.limiterCeilingDb,
                    onValueChange = callbacks.onLimiterCeilingChange,
                    valueRange = -6.0f..-0.05f,
                    enabled = controlsEnabled,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("effects_limiter_ceiling_slider"),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpatialAndSpaceSection(
    dsp: DspSettings,
    controlsEnabled: Boolean,
    spatializerSnapshot: com.example.playback.SystemSpatializerSnapshot,
    callbacks: EffectsSheetCallbacks,
) {
    // 8D Spatial Movement Card
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SpatialAudioOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = stringResource(R.string.setting_spatial_8d_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                Switch(
                    checked = dsp.spatial8dEnabled,
                    enabled = controlsEnabled,
                    onCheckedChange = callbacks.onToggleSpatial8d,
                    modifier = Modifier.testTag("setting_spatial_8d_switch"),
                )
            }

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Headphones,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = SPATIAL_8D_HEADPHONES_NOTE,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("effects_8d_headphones_note"),
                    )
                }
            }

            val active8d = controlsEnabled && dsp.spatial8dEnabled
            EffectsSliderRow(
                label = "Depth / Radius",
                valueText = "${(dsp.spatial8dIntensity * 100f).roundToInt()}%",
                value = dsp.spatial8dIntensity,
                range = 0f..1f,
                enabled = active8d,
                onValueChange = callbacks.onSpatial8dIntensityChange,
                testTag = "setting_spatial_8d_intensity_slider",
            )
            EffectsSliderRow(
                label = stringResource(R.string.effects_8d_period_fmt, dsp.spatial8dPeriodSec),
                valueText = "${dsp.spatial8dPeriodSec.roundToInt()} s",
                value = dsp.spatial8dPeriodSec,
                range = 6.0f..30.0f,
                enabled = active8d,
                onValueChange = callbacks.onSpatial8dPeriodChange,
                testTag = "effects_8d_period_slider",
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = dsp.spatial8dDirection == Spatial8dDirection.CLOCKWISE,
                        enabled = active8d,
                        onClick = { callbacks.onSpatial8dDirectionChange(Spatial8dDirection.CLOCKWISE) },
                        label = { Text(stringResource(R.string.effects_8d_direction_cw)) },
                        modifier = Modifier.testTag("effects_8d_dir_cw"),
                    )
                    FilterChip(
                        selected = dsp.spatial8dDirection == Spatial8dDirection.COUNTER_CLOCKWISE,
                        enabled = active8d,
                        onClick = { callbacks.onSpatial8dDirectionChange(Spatial8dDirection.COUNTER_CLOCKWISE) },
                        label = { Text(stringResource(R.string.effects_8d_direction_ccw)) },
                        modifier = Modifier.testTag("effects_8d_dir_ccw"),
                    )
                }
                TextButton(
                    onClick = callbacks.onResetSpatial8d,
                    enabled = controlsEnabled,
                    modifier = Modifier.testTag("setting_spatial_8d_reset"),
                ) {
                    Text(stringResource(R.string.action_bypass_reset_8d))
                }
            }

            HorizontalDivider()

            EffectsToggleRow(
                title = stringResource(R.string.effects_system_spatializer_title),
                subtitle = spatializerSnapshot.statusSummary,
                checked = dsp.systemSpatializerEnabled && spatializerSnapshot.apiSupported,
                enabled = controlsEnabled && spatializerSnapshot.apiSupported,
                onCheckedChange = callbacks.onToggleSystemSpatializer,
                testTag = "effects_system_spatializer_switch",
            )
        }
    }

    // Room / Hall Reverb Card
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.effects_reverb_title),
                style = MaterialTheme.typography.titleMedium,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ReverbMode.entries.forEach { mode ->
                    FilterChip(
                        selected = dsp.reverbMode == mode,
                        enabled = controlsEnabled,
                        onClick = { callbacks.onReverbModeChange(mode) },
                        label = { Text(mode.label) },
                        modifier = Modifier.testTag("effects_reverb_${mode.serializedName}"),
                    )
                }
            }
            val revActive = controlsEnabled && dsp.reverbMode != ReverbMode.OFF
            EffectsSliderRow(
                label = stringResource(R.string.effects_reverb_mix_fmt, (dsp.reverbMix * 100f).roundToInt()),
                valueText = "${(dsp.reverbMix * 100f).roundToInt()}%",
                value = dsp.reverbMix,
                range = 0f..0.65f,
                enabled = revActive,
                onValueChange = { callbacks.onReverbParamsChange(it, dsp.reverbRoomSize, dsp.reverbDamping) },
                testTag = "effects_reverb_mix_slider",
            )
            EffectsSliderRow(
                label = stringResource(R.string.effects_reverb_size_fmt, (dsp.reverbRoomSize * 100f).roundToInt()),
                valueText = "${(dsp.reverbRoomSize * 100f).roundToInt()}%",
                value = dsp.reverbRoomSize,
                range = 0.15f..0.92f,
                enabled = revActive,
                onValueChange = { callbacks.onReverbParamsChange(dsp.reverbMix, it, dsp.reverbDamping) },
                testTag = "effects_reverb_size_slider",
            )
            EffectsSliderRow(
                label = stringResource(R.string.effects_reverb_damping_fmt, (dsp.reverbDamping * 100f).roundToInt()),
                valueText = "${(dsp.reverbDamping * 100f).roundToInt()}%",
                value = dsp.reverbDamping,
                range = 0.05f..0.90f,
                enabled = revActive,
                onValueChange = { callbacks.onReverbParamsChange(dsp.reverbMix, dsp.reverbRoomSize, it) },
                testTag = "effects_reverb_damping_slider",
            )
        }
    }

    // Stereo / Ping-Pong Delay Card
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EffectsToggleRow(
                title = stringResource(R.string.effects_delay_title),
                subtitle = if (dsp.delayPingPong) "Ping-pong stereo echo" else "Standard stereo echo",
                checked = dsp.delayEnabled,
                enabled = controlsEnabled,
                onCheckedChange = callbacks.onToggleDelay,
                testTag = "effects_delay_switch",
            )
            val delayActive = controlsEnabled && dsp.delayEnabled
            EffectsToggleRow(
                title = stringResource(R.string.effects_delay_ping_pong),
                subtitle = "Alternates echoes between left and right channels",
                checked = dsp.delayPingPong,
                enabled = delayActive,
                onCheckedChange = {
                    callbacks.onDelayParamsChange(dsp.delayTimeMs, dsp.delayFeedback, dsp.delayMix, it)
                },
                testTag = "effects_delay_ping_pong_switch",
            )
            EffectsSliderRow(
                label = stringResource(R.string.effects_delay_time_fmt, dsp.delayTimeMs),
                valueText = "${dsp.delayTimeMs.roundToInt()} ms",
                value = dsp.delayTimeMs,
                range = 40f..600f,
                enabled = delayActive,
                onValueChange = {
                    callbacks.onDelayParamsChange(it, dsp.delayFeedback, dsp.delayMix, dsp.delayPingPong)
                },
                testTag = "effects_delay_time_slider",
            )
            EffectsSliderRow(
                label = stringResource(R.string.effects_delay_feedback_fmt, (dsp.delayFeedback * 100f).roundToInt()),
                valueText = "${(dsp.delayFeedback * 100f).roundToInt()}%",
                value = dsp.delayFeedback,
                range = 0f..0.65f,
                enabled = delayActive,
                onValueChange = {
                    callbacks.onDelayParamsChange(dsp.delayTimeMs, it, dsp.delayMix, dsp.delayPingPong)
                },
                testTag = "effects_delay_feedback_slider",
            )
            EffectsSliderRow(
                label = stringResource(R.string.effects_delay_mix_fmt, (dsp.delayMix * 100f).roundToInt()),
                valueText = "${(dsp.delayMix * 100f).roundToInt()}%",
                value = dsp.delayMix,
                range = 0f..0.50f,
                enabled = delayActive,
                onValueChange = {
                    callbacks.onDelayParamsChange(dsp.delayTimeMs, dsp.delayFeedback, it, dsp.delayPingPong)
                },
                testTag = "effects_delay_mix_slider",
            )
        }
    }
}

@Composable
private fun ToneAndPodcastSection(
    dsp: DspSettings,
    controlsEnabled: Boolean,
    autoplayEnabled: Boolean,
    effectsDisabled: Boolean,
    callbacks: EffectsSheetCallbacks,
) {
    // Dedicated Bass Boost, Stereo Width, Balance
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Tone, Bass & Stereo Field",
                style = MaterialTheme.typography.titleMedium,
            )
            EffectsSliderRow(
                label = stringResource(R.string.setting_bass_boost_label),
                valueText = formatSignedDbVal(dsp.bassBoostDb),
                value = dsp.bassBoostDb,
                range = 0f..12f,
                enabled = controlsEnabled,
                onValueChange = callbacks.onBassBoostChange,
                testTag = "setting_bass_boost_slider",
            )
            EffectsSliderRow(
                label = stringResource(R.string.effects_stereo_width_fmt, (dsp.stereoWidth * 100f).roundToInt()),
                valueText = "${(dsp.stereoWidth * 100f).roundToInt()}%",
                value = dsp.stereoWidth,
                range = 0f..2f,
                enabled = controlsEnabled,
                onValueChange = callbacks.onStereoWidthChange,
                testTag = "effects_stereo_width_slider",
            )
            val balLabel = when {
                abs(dsp.balance) < 0.03f -> "Center"
                dsp.balance < 0f -> "L ${(abs(dsp.balance) * 100f).roundToInt()}%"
                else -> "R ${(dsp.balance * 100f).roundToInt()}%"
            }
            EffectsSliderRow(
                label = stringResource(R.string.effects_balance_fmt, balLabel),
                valueText = balLabel,
                value = dsp.balance,
                range = -1f..1f,
                enabled = controlsEnabled,
                onValueChange = callbacks.onBalanceChange,
                testTag = "effects_balance_slider",
            )
        }
    }

    // Tier 2: Voice Clarity, Crossfeed, Loudness Enhancer
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Rounded.AutoFixHigh, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(text = "Podcast & Headphone Enhancers", style = MaterialTheme.typography.titleMedium)
            }

            EffectsToggleRow(
                title = stringResource(R.string.effects_voice_clarity_title),
                subtitle = stringResource(R.string.effects_voice_clarity_desc),
                checked = dsp.voiceClarityEnabled,
                enabled = controlsEnabled,
                onCheckedChange = callbacks.onToggleVoiceClarity,
                testTag = "effects_voice_clarity_switch",
            )
            if (dsp.voiceClarityEnabled) {
                EffectsSliderRow(
                    label = stringResource(
                        R.string.effects_voice_clarity_fmt,
                        (dsp.voiceClarityAmount * 100f).roundToInt(),
                    ),
                    valueText = "${(dsp.voiceClarityAmount * 100f).roundToInt()}%",
                    value = dsp.voiceClarityAmount,
                    range = 0f..1f,
                    enabled = controlsEnabled,
                    onValueChange = callbacks.onVoiceClarityAmountChange,
                    testTag = "effects_voice_clarity_slider",
                )
            }

            HorizontalDivider()

            EffectsToggleRow(
                title = stringResource(R.string.effects_crossfeed_title),
                subtitle = stringResource(R.string.effects_crossfeed_desc),
                checked = dsp.crossfeedEnabled,
                enabled = controlsEnabled,
                onCheckedChange = callbacks.onToggleCrossfeed,
                testTag = "effects_crossfeed_switch",
            )
            if (dsp.crossfeedEnabled) {
                EffectsSliderRow(
                    label = stringResource(
                        R.string.effects_crossfeed_fmt,
                        (dsp.crossfeedAmount * 100f).roundToInt(),
                    ),
                    valueText = "${(dsp.crossfeedAmount * 100f).roundToInt()}%",
                    value = dsp.crossfeedAmount,
                    range = 0f..1f,
                    enabled = controlsEnabled && !dsp.spatial8dEnabled,
                    onValueChange = callbacks.onCrossfeedAmountChange,
                    testTag = "effects_crossfeed_slider",
                )
            }

            HorizontalDivider()

            EffectsToggleRow(
                title = stringResource(R.string.effects_loudness_enhancer_title),
                subtitle = stringResource(R.string.effects_loudness_enhancer_desc),
                checked = dsp.loudnessEnhancerEnabled,
                enabled = controlsEnabled,
                onCheckedChange = callbacks.onToggleLoudnessEnhancer,
                testTag = "effects_loudness_enhancer_switch",
            )
            if (dsp.loudnessEnhancerEnabled) {
                EffectsSliderRow(
                    label = stringResource(R.string.effects_loudness_enhancer_fmt, dsp.loudnessEnhancerDb),
                    valueText = "+${((dsp.loudnessEnhancerDb * 10f).roundToInt()) / 10f} dB",
                    value = dsp.loudnessEnhancerDb,
                    range = 0f..12f,
                    enabled = controlsEnabled,
                    onValueChange = callbacks.onLoudnessEnhancerDbChange,
                    testTag = "effects_loudness_enhancer_slider",
                )
            }
        }
    }

    SpeedAndPitchCard(
        speed = dsp.playbackSpeed,
        pitch = dsp.playbackPitch,
        onSpeedChange = callbacks.onSpeedChange,
        onPitchChange = callbacks.onPitchChange,
        onReset = callbacks.onResetSpeedPitch,
    )

    val effectsContext = LocalContext.current
    val studioSettings by StudioCrossfadeSettingsStore.state.collectAsStateWithLifecycle()
    val spatialMonitor = remember(effectsContext) {
        SpatializerMonitor(effectsContext)
    }
    val spatialDecision by spatialMonitor.decision.collectAsStateWithLifecycle()
    DisposableEffect(spatialMonitor) {
        spatialMonitor.startListening()
        onDispose { spatialMonitor.close() }
    }

    StudioCrossfadeSettingsCard(
        settings = studioSettings,
        spatialDecision = spatialDecision,
        effectsDisabled = effectsDisabled,
        onSettingsChange = { updated ->
            val prev = studioSettings
            StudioCrossfadeSettingsStore.set(updated)
            if (updated.enabled != prev.enabled) {
                callbacks.onToggleDjMode(updated.enabled)
                callbacks.onCrossfadeChange(if (updated.enabled) updated.durationSeconds else 0)
            }
            if (updated.durationSeconds != prev.durationSeconds) {
                callbacks.onDjDurationChange(updated.durationSeconds)
                if (updated.enabled) {
                    callbacks.onCrossfadeChange(updated.durationSeconds)
                }
            }
            if (updated.beatAlignEnabled != prev.beatAlignEnabled) {
                callbacks.onToggleDjBpmAware(updated.beatAlignEnabled)
            }
        },
        onResetDefaults = {
            StudioCrossfadeSettingsStore.resetDefaults()
            callbacks.onResetDjMode()
            callbacks.onCrossfadeChange(0)
        },
    )

    GaplessAndCrossfadeCard(
        dsp = dsp,
        onToggleGapless = callbacks.onToggleGapless,
        onCrossfadeChange = callbacks.onCrossfadeChange,
        onToggleLoudnessNorm = callbacks.onToggleLoudnessNorm,
        autoplayEnabled = autoplayEnabled,
        onToggleAutoplay = callbacks.onToggleAutoplay,
        showCrossfadeSlider = false,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfilesAndOutputSection(
    dsp: DspSettings,
    profiles: AudioEffectsProfileState,
    activeRoute: AudioEngineRoute,
    activeQualityLabel: String,
    capabilities: AudioOutputCapabilitiesSnapshot,
    isPodcastEpisode: Boolean,
    currentShowId: String?,
    currentShowTitle: String,
    activeOutputDeviceLabel: String?,
    callbacks: EffectsSheetCallbacks,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.effects_profiles_title),
                style = MaterialTheme.typography.titleMedium,
            )
            EffectsToggleRow(
                title = stringResource(R.string.effects_auto_content_title),
                subtitle = stringResource(R.string.effects_auto_content_desc),
                checked = profiles.autoSwitchContentProfile,
                enabled = true,
                onCheckedChange = callbacks.onToggleAutoSwitchContent,
                testTag = "effects_auto_content_switch",
            )
            EffectsToggleRow(
                title = stringResource(R.string.effects_auto_device_title),
                subtitle = stringResource(R.string.effects_auto_device_desc),
                checked = profiles.autoSwitchDeviceProfile,
                enabled = true,
                onCheckedChange = callbacks.onToggleAutoSwitchDevice,
                testTag = "effects_auto_device_switch",
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = { callbacks.onSaveContentProfile(AudioProfileContentKind.MUSIC) },
                    modifier = Modifier.testTag("effects_save_music_profile_button"),
                ) {
                    Text(stringResource(R.string.effects_save_music_profile))
                }
                OutlinedButton(
                    onClick = { callbacks.onSaveContentProfile(AudioProfileContentKind.PODCAST) },
                    modifier = Modifier.testTag("effects_save_podcast_profile_button"),
                ) {
                    Text(stringResource(R.string.effects_save_podcast_profile))
                }
                OutlinedButton(
                    onClick = { callbacks.onSaveDeviceProfile(profiles.activeOutputRoute) },
                    modifier = Modifier.testTag("effects_save_device_profile_button"),
                ) {
                    Text(
                        stringResource(
                            R.string.effects_save_device_profile_fmt,
                            profiles.activeOutputRoute.label,
                        ),
                    )
                }
            }

            if (isPodcastEpisode && !currentShowId.isNullOrBlank()) {
                val hasOverride = currentShowId in profiles.showOverrides
                HorizontalDivider()
                Text(
                    text = if (currentShowTitle.isNotBlank()) "Show: $currentShowTitle" else "Current Podcast Show",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { callbacks.onSaveShowOverride(currentShowId, currentShowTitle) },
                        modifier = Modifier.testTag("effects_save_show_override_button"),
                    ) {
                        Text(stringResource(R.string.effects_save_show_override))
                    }
                    if (hasOverride) {
                        TextButton(
                            onClick = { callbacks.onClearShowOverride(currentShowId) },
                            modifier = Modifier.testTag("effects_clear_show_override_button"),
                        ) {
                            Text(stringResource(R.string.effects_clear_show_override))
                        }
                    }
                }
            }

            HorizontalDivider()

            EffectsToggleRow(
                title = stringResource(R.string.effects_use_system_eq_title),
                subtitle = stringResource(R.string.effects_use_system_eq_desc),
                checked = dsp.useSystemEqualizer,
                enabled = true,
                onCheckedChange = callbacks.onToggleUseSystemEq,
                testTag = "effects_use_system_eq_switch",
            )
        }
    }

    AudioOutputRouteCard(
        activeRoute = activeRoute,
        activeQualityLabel = activeQualityLabel,
        capabilities = capabilities,
        bitPerfectRequested = dsp.bitPerfectUsbRequested,
        onToggleBitPerfect = callbacks.onToggleBitPerfect,
        activeOutputDeviceLabel = activeOutputDeviceLabel,
        onOpenOutputPicker = callbacks.onOpenOutputPicker,
    )
}

@Composable
private fun SaveCustomPresetDialog(
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.effects_save_custom_preset)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text(stringResource(R.string.effects_preset_name_hint)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("effects_custom_preset_name_input"),
            )
        },
        confirmButton = {
            Button(
                onClick = { onSave(name.trim().ifBlank { "My Custom EQ" }) },
                modifier = Modifier.testTag("effects_custom_preset_save_confirm"),
            ) {
                Text(stringResource(R.string.effects_action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.effects_action_close))
            }
        },
    )
}

@Composable
private fun ImportAutoEqDialog(
    onDismiss: () -> Unit,
    onImported: (List<CustomEqPreset>) -> Unit,
) {
    var rawText by remember { mutableStateOf("") }
    var presetName by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.effects_import_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = AUTO_EQ_LICENSE_NOTICE,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("effects_autoeq_license_notice"),
                )
                OutlinedTextField(
                    value = presetName,
                    onValueChange = { presetName = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.effects_preset_name_hint)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("effects_import_name_input"),
                )
                OutlinedTextField(
                    value = rawText,
                    onValueChange = {
                        rawText = it
                        errorMsg = null
                    },
                    minLines = 4,
                    maxLines = 8,
                    label = { Text(stringResource(R.string.effects_import_hint)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("effects_import_json_input"),
                )
                if (errorMsg != null) {
                    Text(
                        text = errorMsg ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("effects_import_error_text"),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val result = EqPresetPortability.importPresetsOrAutoEq(
                        rawInput = rawText,
                        fallbackName = presetName.trim().ifBlank { "AutoEq Profile" },
                    )
                    result.onSuccess { imported ->
                        onImported(imported)
                    }.onFailure { err ->
                        errorMsg = err.message ?: "Failed to parse preset."
                    }
                },
                modifier = Modifier.testTag("effects_import_confirm_button"),
            ) {
                Text(stringResource(R.string.effects_action_import))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.effects_action_close))
            }
        },
    )
}

@Composable
private fun EffectsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            modifier = Modifier
                .semantics { contentDescription = title }
                .testTag(testTag),
        )
    }
}

@Composable
private fun EffectsSliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onValueChange: (Float) -> Unit,
    testTag: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = label, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            enabled = enabled,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "$label, $valueText" }
                .testTag(testTag),
        )
    }
}

private fun formatSignedDbVal(db: Float): String {
    val rounded = ((db * 10f).roundToInt()) / 10f
    return if (rounded > 0f) "+$rounded dB" else "$rounded dB"
}
