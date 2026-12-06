package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.SpeakerGroup
import androidx.compose.material.icons.rounded.SpatialAudioOff
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.playback.AudioEngineRoute
import com.example.playback.AudioOutputCapabilitiesSnapshot
import com.example.playback.DspSettings
import com.example.playback.EQ_BAND_LABELS
import com.example.playback.EqPreset
import com.example.playback.Spatial8dConfig
import kotlin.math.roundToInt

@Composable
fun AudioOutputRouteCard(
    activeRoute: AudioEngineRoute,
    activeQualityLabel: String,
    capabilities: AudioOutputCapabilitiesSnapshot,
    bitPerfectRequested: Boolean,
    onToggleBitPerfect: (Boolean) -> Unit,
    activeOutputDeviceLabel: String? = null,
    onOpenOutputPicker: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val canBitPerfect = capabilities.apiLevel >= 34 && capabilities.usbBitPerfectSupported
    Card(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.setting_audio_engine_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    text = "${activeRoute.displayLabel} · $activeQualityLabel",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag("audio_engine_route_badge"),
                )
            }
            Text(
                text = stringResource(
                    R.string.setting_audio_hal_summary,
                    capabilities.outputPathSummary(),
                    capabilities.framesPerBuffer,
                    if (capabilities.rustLibraryBundled) {
                        stringResource(R.string.rust_native_ready_short)
                    } else {
                        stringResource(R.string.rust_native_unbundled_short)
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.setting_bit_perfect_usb_title),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = if (capabilities.apiLevel < 34) {
                            stringResource(R.string.setting_bit_perfect_api_locked, capabilities.apiLevel)
                        } else if (!capabilities.usbDacConnected) {
                            stringResource(R.string.setting_bit_perfect_no_usb)
                        } else if (!capabilities.usbBitPerfectSupported) {
                            stringResource(
                                R.string.setting_bit_perfect_unsupported_dac,
                                capabilities.usbDeviceName ?: "USB DAC",
                            )
                        } else {
                            stringResource(
                                R.string.setting_bit_perfect_ready,
                                capabilities.usbDeviceName ?: "USB DAC",
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = bitPerfectRequested && canBitPerfect,
                    enabled = canBitPerfect,
                    onCheckedChange = onToggleBitPerfect,
                    modifier = Modifier.testTag("setting_bit_perfect_switch"),
                )
            }

            if (onOpenOutputPicker != null) {
                if (!activeOutputDeviceLabel.isNullOrBlank()) {
                    Text(
                        text = stringResource(R.string.output_picker_active_device_fmt, activeOutputDeviceLabel),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                OutlinedButton(
                    onClick = onOpenOutputPicker,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("open_audio_output_picker_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SpeakerGroup,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text(stringResource(R.string.output_picker_open_button))
                }
            }
        }
    }
}

@Composable
fun GaplessAndCrossfadeCard(
    dsp: DspSettings,
    onToggleGapless: (Boolean) -> Unit,
    onCrossfadeChange: (Int) -> Unit,
    onToggleLoudnessNorm: (Boolean) -> Unit,
    autoplayEnabled: Boolean = false,
    onToggleAutoplay: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.setting_mixing_title),
                style = MaterialTheme.typography.titleMedium,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.setting_gapless_title),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = stringResource(R.string.setting_gapless_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = dsp.gaplessEnabled,
                    onCheckedChange = onToggleGapless,
                    modifier = Modifier.testTag("setting_gapless_switch"),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.setting_crossfade_title),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = if (dsp.crossfadeSeconds == 0) {
                            stringResource(R.string.crossfade_off)
                        } else {
                            stringResource(R.string.crossfade_seconds_fmt, dsp.crossfadeSeconds)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("setting_crossfade_value"),
                    )
                }
                Slider(
                    value = dsp.crossfadeSeconds.toFloat(),
                    onValueChange = { onCrossfadeChange(it.roundToInt()) },
                    valueRange = 0f..12f,
                    steps = 11,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("setting_crossfade_slider"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.setting_loudness_norm_title),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = stringResource(R.string.setting_loudness_norm_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = dsp.loudnessNormalizationEnabled,
                    onCheckedChange = onToggleLoudnessNorm,
                    modifier = Modifier.testTag("setting_loudness_norm_switch"),
                )
            }

            if (onToggleAutoplay != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.setting_autoplay_title),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = stringResource(R.string.setting_autoplay_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = autoplayEnabled,
                        onCheckedChange = onToggleAutoplay,
                        modifier = Modifier.testTag("setting_autoplay_switch"),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpeedAndPitchCard(
    speed: Float,
    pitch: Float,
    onSpeedChange: (Float) -> Unit,
    onPitchChange: (Float) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val speedPresets = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    Card(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.setting_speed_pitch_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(R.string.setting_speed_pitch_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(
                    onClick = onReset,
                    enabled = speed != 1.0f || pitch != 1.0f,
                    modifier = Modifier.testTag("speed_pitch_reset_button"),
                ) {
                    Text(stringResource(R.string.action_reset_speed_pitch))
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                speedPresets.forEach { preset ->
                    FilterChip(
                        selected = kotlin.math.abs(speed - preset) < 0.03f,
                        onClick = { onSpeedChange(preset) },
                        label = { Text(stringResource(R.string.speed_pill_fmt, preset)) },
                        modifier = Modifier.testTag("speed_preset_${preset}"),
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.speed_label_fmt, speed),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Slider(
                    value = speed.coerceIn(0.5f, 2.0f),
                    onValueChange = { raw ->
                        val snapped = ((raw * 20f).roundToInt() / 20f).coerceIn(0.5f, 2.0f)
                        onSpeedChange(snapped)
                    },
                    valueRange = 0.5f..2.0f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("playback_speed_slider"),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.pitch_label_fmt, pitch),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Slider(
                    value = pitch.coerceIn(0.5f, 1.5f),
                    onValueChange = { raw ->
                        val snapped = ((raw * 20f).roundToInt() / 20f).coerceIn(0.5f, 1.5f)
                        onPitchChange(snapped)
                    },
                    valueRange = 0.5f..1.5f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("playback_pitch_slider"),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EqualizerDspCard(
    dsp: DspSettings,
    onToggleEq: (Boolean) -> Unit,
    onSelectPreset: (EqPreset) -> Unit,
    onBandGainChange: (Int, Float) -> Unit,
    onBassBoostChange: (Float) -> Unit,
    onPreampChange: (Float) -> Unit,
    eqStatusSummary: String? = null,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.setting_eq_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(R.string.setting_eq_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = dsp.eqEnabled,
                    onCheckedChange = onToggleEq,
                    modifier = Modifier.testTag("setting_eq_switch"),
                )
            }

            if (dsp.eqEnabled && !eqStatusSummary.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        text = eqStatusSummary,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .testTag("equalizer_status_badge"),
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                EqPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = dsp.eqPreset == preset,
                        onClick = { onSelectPreset(preset) },
                        label = { Text(preset.label) },
                        modifier = Modifier.testTag("eq_preset_${preset.serializedName}"),
                    )
                }
            }

            LabeledDbSlider(
                label = stringResource(R.string.setting_preamp_label),
                valueDb = dsp.preampDb,
                valueRange = -12f..12f,
                onValueChange = onPreampChange,
                testTag = "setting_preamp_slider",
            )

            LabeledDbSlider(
                label = stringResource(R.string.setting_bass_boost_label),
                valueDb = dsp.bassBoostDb,
                valueRange = 0f..12f,
                onValueChange = onBassBoostChange,
                testTag = "setting_bass_boost_slider",
            )

            Text(
                text = stringResource(R.string.setting_eq_bands_heading),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            EQ_BAND_LABELS.forEachIndexed { idx, bandLabel ->
                val gain = dsp.bandGainsDb.getOrElse(idx) { 0f }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "${bandLabel}Hz",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(44.dp),
                    )
                    Slider(
                        value = gain,
                        onValueChange = { onBandGainChange(idx, it) },
                        valueRange = -12f..12f,
                        enabled = dsp.eqEnabled,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("eq_band_slider_$idx"),
                    )
                    Text(
                        text = formatSignedDb(gain),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = if (dsp.eqEnabled) {
                            MaterialTheme.colorScheme.onBackground
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.width(54.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun Spatial8dCard(
    dsp: DspSettings,
    onToggleSpatial8d: (Boolean) -> Unit,
    onIntensityChange: (Float) -> Unit,
    onSpeedChange: (Float) -> Unit,
    onBypassReset: () -> Unit,
    effectsDisabled: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val controlsEnabled = !effectsDisabled && dsp.spatial8dEnabled
    Card(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SpatialAudioOff,
                    contentDescription = null,
                    tint = if (controlsEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.setting_spatial_8d_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = if (effectsDisabled) {
                            stringResource(R.string.metadata_only_effects_disabled_notice)
                        } else {
                            stringResource(R.string.setting_spatial_8d_desc)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = !effectsDisabled && dsp.spatial8dEnabled,
                    enabled = !effectsDisabled,
                    onCheckedChange = onToggleSpatial8d,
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
                        text = stringResource(R.string.setting_spatial_8d_headphones_note),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(
                        R.string.setting_spatial_8d_intensity_fmt,
                        (dsp.spatial8dIntensity * 100f).roundToInt(),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (controlsEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Slider(
                    value = dsp.spatial8dIntensity.coerceIn(0f, 1f),
                    onValueChange = onIntensityChange,
                    valueRange = 0f..1f,
                    enabled = controlsEnabled,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("setting_spatial_8d_intensity_slider"),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.setting_spatial_8d_speed_fmt, dsp.spatial8dSpeedHz),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (controlsEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Slider(
                    value = dsp.spatial8dSpeedHz.coerceIn(
                        Spatial8dConfig.MIN_SPEED_HZ,
                        Spatial8dConfig.MAX_SPEED_HZ,
                    ),
                    onValueChange = onSpeedChange,
                    valueRange = Spatial8dConfig.MIN_SPEED_HZ..Spatial8dConfig.MAX_SPEED_HZ,
                    enabled = controlsEnabled,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("setting_spatial_8d_speed_slider"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = onBypassReset,
                    enabled = !effectsDisabled && (
                        dsp.spatial8dEnabled ||
                            kotlin.math.abs(dsp.spatial8dIntensity - Spatial8dConfig.DEFAULT_INTENSITY) > 0.01f ||
                            kotlin.math.abs(dsp.spatial8dSpeedHz - Spatial8dConfig.DEFAULT_SPEED_HZ) > 0.01f
                        ),
                    modifier = Modifier.testTag("setting_spatial_8d_reset_button"),
                ) {
                    Text(stringResource(R.string.action_bypass_reset_8d))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DjTransitionsCard(
    dsp: DspSettings,
    onToggleDjMode: (Boolean) -> Unit,
    onDurationChange: (Int) -> Unit,
    onToggleBpmAware: (Boolean) -> Unit,
    onReset: () -> Unit,
    effectsDisabled: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val djActive = !effectsDisabled && dsp.djModeEnabled
    Card(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SwapHoriz,
                    contentDescription = null,
                    tint = if (djActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.setting_dj_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = if (effectsDisabled) {
                            stringResource(R.string.metadata_only_effects_disabled_notice)
                        } else {
                            stringResource(R.string.setting_dj_desc)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(
                    onClick = onReset,
                    enabled = !effectsDisabled && (
                        dsp.djModeEnabled ||
                            dsp.djTransitionDurationSeconds != 6 ||
                            !dsp.djBpmAwareEnabled
                        ),
                    modifier = Modifier.testTag("setting_dj_reset_button"),
                ) {
                    Text(stringResource(R.string.action_reset_dj))
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = !djActive,
                    enabled = !effectsDisabled,
                    onClick = { onToggleDjMode(false) },
                    label = { Text(stringResource(R.string.dj_mode_normal)) },
                    modifier = Modifier.testTag("dj_mode_normal_chip"),
                )
                FilterChip(
                    selected = djActive,
                    enabled = !effectsDisabled,
                    onClick = { onToggleDjMode(true) },
                    label = { Text(stringResource(R.string.dj_mode_enabled)) },
                    modifier = Modifier.testTag("dj_mode_enabled_chip"),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(
                        R.string.setting_dj_duration_fmt,
                        dsp.djTransitionDurationSeconds,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (djActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Slider(
                    value = dsp.djTransitionDurationSeconds.toFloat(),
                    onValueChange = { onDurationChange(it.roundToInt().coerceIn(2, 12)) },
                    valueRange = 2f..12f,
                    steps = 9,
                    enabled = djActive,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("setting_dj_duration_slider"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.setting_dj_bpm_title),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = stringResource(R.string.setting_dj_bpm_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = dsp.djBpmAwareEnabled,
                    enabled = djActive,
                    onCheckedChange = onToggleBpmAware,
                    modifier = Modifier.testTag("setting_dj_bpm_switch"),
                )
            }
        }
    }
}

@Composable
fun DspQuickSheetContent(
    dsp: DspSettings,
    activeRoute: AudioEngineRoute,
    activeQualityLabel: String,
    capabilities: AudioOutputCapabilitiesSnapshot,
    onToggleEq: (Boolean) -> Unit,
    onSelectPreset: (EqPreset) -> Unit,
    onBandGainChange: (Int, Float) -> Unit,
    onBassBoostChange: (Float) -> Unit,
    onPreampChange: (Float) -> Unit,
    onToggleGapless: (Boolean) -> Unit,
    onCrossfadeChange: (Int) -> Unit,
    onToggleLoudnessNorm: (Boolean) -> Unit,
    onToggleBitPerfect: (Boolean) -> Unit,
    autoplayEnabled: Boolean = false,
    onToggleAutoplay: ((Boolean) -> Unit)? = null,
    onSpeedChange: (Float) -> Unit = {},
    onPitchChange: (Float) -> Unit = {},
    onResetSpeedPitch: () -> Unit = {},
    onToggleSpatial8d: (Boolean) -> Unit = {},
    onSpatial8dIntensityChange: (Float) -> Unit = {},
    onSpatial8dSpeedChange: (Float) -> Unit = {},
    onResetSpatial8d: () -> Unit = {},
    onToggleDjMode: (Boolean) -> Unit = {},
    onDjDurationChange: (Int) -> Unit = {},
    onToggleDjBpmAware: (Boolean) -> Unit = {},
    onResetDjMode: () -> Unit = {},
    effectsDisabled: Boolean = false,
    activeOutputDeviceLabel: String? = null,
    onOpenOutputPicker: (() -> Unit)? = null,
    eqStatusSummary: String? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.dsp_sheet_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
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
        AudioOutputRouteCard(
            activeRoute = activeRoute,
            activeQualityLabel = activeQualityLabel,
            capabilities = capabilities,
            bitPerfectRequested = dsp.bitPerfectUsbRequested,
            onToggleBitPerfect = onToggleBitPerfect,
            activeOutputDeviceLabel = activeOutputDeviceLabel,
            onOpenOutputPicker = onOpenOutputPicker,
        )
        Spatial8dCard(
            dsp = dsp,
            onToggleSpatial8d = onToggleSpatial8d,
            onIntensityChange = onSpatial8dIntensityChange,
            onSpeedChange = onSpatial8dSpeedChange,
            onBypassReset = onResetSpatial8d,
            effectsDisabled = effectsDisabled,
        )
        DjTransitionsCard(
            dsp = dsp,
            onToggleDjMode = onToggleDjMode,
            onDurationChange = onDjDurationChange,
            onToggleBpmAware = onToggleDjBpmAware,
            onReset = onResetDjMode,
            effectsDisabled = effectsDisabled,
        )
        SpeedAndPitchCard(
            speed = dsp.playbackSpeed,
            pitch = dsp.playbackPitch,
            onSpeedChange = onSpeedChange,
            onPitchChange = onPitchChange,
            onReset = onResetSpeedPitch,
        )
        EqualizerDspCard(
            dsp = dsp,
            onToggleEq = onToggleEq,
            onSelectPreset = onSelectPreset,
            onBandGainChange = onBandGainChange,
            onBassBoostChange = onBassBoostChange,
            onPreampChange = onPreampChange,
            eqStatusSummary = eqStatusSummary,
        )
        GaplessAndCrossfadeCard(
            dsp = dsp,
            onToggleGapless = onToggleGapless,
            onCrossfadeChange = onCrossfadeChange,
            onToggleLoudnessNorm = onToggleLoudnessNorm,
            autoplayEnabled = autoplayEnabled,
            onToggleAutoplay = onToggleAutoplay,
        )
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun LabeledDbSlider(
    label: String,
    valueDb: Float,
    valueRange: ClosedFloatingPointRange<Float>,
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
                text = formatSignedDb(valueDb),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = valueDb,
            onValueChange = onValueChange,
            valueRange = valueRange,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag),
        )
    }
}

private fun formatSignedDb(db: Float): String {
    val rounded = ((db * 10f).roundToInt()) / 10f
    return if (rounded > 0f) "+$rounded dB" else "$rounded dB"
}
