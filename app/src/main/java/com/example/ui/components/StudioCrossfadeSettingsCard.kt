package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.SurroundSound
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.ffi.LowBandModeOption
import com.example.core.ffi.StudioCrossfadeSettings
import com.example.playback.SpatializerBusDecision
import kotlin.math.roundToInt

/**
 * Material 3 settings card for Cadence Studio Crossfade (Deliverables 1–6).
 *
 * Exposes:
 * - Master enable toggle
 * - 3–12 s duration slider (planner adapts up to ±25% within 3–12 s)
 * - Beat-matched downbeat trigger toggle
 * - LR4 low-end policy chips (Auto / Bass swap / Simple delay / Full band)
 * - LR4 crossover frequency slider (100–200 Hz, default 150 Hz)
 * - Optional mono-below-crossover toggle
 * - Optional bounded ±6% WSOLA tempo ramp toggle (OFF by default)
 * - Live Android Spatializer / pre-spatializer bus badge
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudioCrossfadeSettingsCard(
    settings: StudioCrossfadeSettings,
    spatialDecision: SpatializerBusDecision,
    onSettingsChange: (StudioCrossfadeSettings) -> Unit,
    onResetDefaults: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clamped = settings.clamped()

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("studio_crossfade_card"),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = stringResource(R.string.cd_studio_crossfade_icon),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.studio_crossfade_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.studio_crossfade_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = clamped.enabled,
                    onCheckedChange = { enabled ->
                        onSettingsChange(clamped.copy(enabled = enabled))
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("studio_crossfade_enabled_switch"),
                )
            }

            // Spatializer / Pre-spatializer Bus Status Badge
            Surface(
                color = if (spatialDecision.platformSpatializerActive) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_crossfade_spatial_status_badge"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SurroundSound,
                        contentDescription = stringResource(R.string.cd_studio_crossfade_spatial_icon),
                        tint = if (spatialDecision.platformSpatializerActive) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(20.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.studio_crossfade_spatial_route_heading),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (spatialDecision.platformSpatializerActive) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        Text(
                            text = spatialDecision.statusLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (spatialDecision.platformSpatializerActive) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            }

            if (clamped.enabled) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // Duration Slider (3..12 s)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.studio_crossfade_duration_label),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = stringResource(
                                R.string.studio_crossfade_duration_fmt,
                                clamped.durationSeconds,
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("studio_crossfade_duration_value"),
                        )
                    }
                    Slider(
                        value = clamped.durationSeconds.toFloat(),
                        onValueChange = { raw ->
                            val sec = raw.roundToInt().coerceIn(
                                StudioCrossfadeSettings.MIN_DURATION_SECONDS,
                                StudioCrossfadeSettings.MAX_DURATION_SECONDS,
                            )
                            onSettingsChange(clamped.copy(durationSeconds = sec))
                        },
                        valueRange = StudioCrossfadeSettings.MIN_DURATION_SECONDS.toFloat()..
                            StudioCrossfadeSettings.MAX_DURATION_SECONDS.toFloat(),
                        steps = (StudioCrossfadeSettings.MAX_DURATION_SECONDS -
                            StudioCrossfadeSettings.MIN_DURATION_SECONDS) - 1,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("studio_crossfade_duration_slider"),
                    )
                    Text(
                        text = stringResource(R.string.studio_crossfade_duration_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // Beat-matched trigger toggle
                StudioCrossfadeToggleRow(
                    title = stringResource(R.string.studio_crossfade_beat_align_title),
                    description = stringResource(R.string.studio_crossfade_beat_align_desc),
                    checked = clamped.beatAlignEnabled,
                    onCheckedChange = { checked ->
                        onSettingsChange(clamped.copy(beatAlignEnabled = checked))
                    },
                    switchTag = "studio_crossfade_beat_match_switch",
                )

                // Low-band bass policy selector
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.studio_crossfade_low_band_heading),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val options = listOf(
                            Triple(
                                LowBandModeOption.AUTO,
                                stringResource(R.string.studio_crossfade_low_band_auto),
                                "studio_low_band_chip_auto",
                            ),
                            Triple(
                                LowBandModeOption.BASS_SWAP,
                                stringResource(R.string.studio_crossfade_low_band_bass_swap),
                                "studio_low_band_chip_bass_swap",
                            ),
                            Triple(
                                LowBandModeOption.SIMPLE_DELAY,
                                stringResource(R.string.studio_crossfade_low_band_simple_delay),
                                "studio_low_band_chip_simple_delay",
                            ),
                            Triple(
                                LowBandModeOption.FULL_BAND,
                                stringResource(R.string.studio_crossfade_low_band_full_band),
                                "studio_low_band_chip_full_band",
                            ),
                        )
                        options.forEach { (option, label, tag) ->
                            FilterChip(
                                selected = clamped.lowBandMode == option,
                                onClick = {
                                    onSettingsChange(clamped.copy(lowBandMode = option))
                                },
                                label = { Text(label) },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag(tag),
                            )
                        }
                    }
                }

                // LR4 Crossover Frequency Slider (100..200 Hz)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(
                            R.string.studio_crossfade_crossover_fmt,
                            clamped.crossoverHz.roundToInt(),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.testTag("studio_crossfade_crossover_value"),
                    )
                    Slider(
                        value = clamped.crossoverHz,
                        onValueChange = { hz ->
                            val snapped = (hz / 5f).roundToInt() * 5f
                            onSettingsChange(clamped.copy(crossoverHz = snapped))
                        },
                        valueRange = StudioCrossfadeSettings.MIN_CROSSOVER_HZ..
                            StudioCrossfadeSettings.MAX_CROSSOVER_HZ,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("studio_crossfade_crossover_slider"),
                    )
                }

                // Mono below crossover toggle
                StudioCrossfadeToggleRow(
                    title = stringResource(R.string.studio_crossfade_mono_bass_title),
                    description = stringResource(R.string.studio_crossfade_mono_bass_desc),
                    checked = clamped.monoBelowCrossover,
                    onCheckedChange = { checked ->
                        onSettingsChange(clamped.copy(monoBelowCrossover = checked))
                    },
                    switchTag = "studio_crossfade_mono_bass_switch",
                )

                // Optional +/-6% WSOLA tempo ramp toggle (off by default)
                StudioCrossfadeToggleRow(
                    title = stringResource(R.string.studio_crossfade_tempo_ramp_title),
                    description = stringResource(R.string.studio_crossfade_tempo_ramp_desc),
                    checked = clamped.tempoRampEnabled,
                    onCheckedChange = { checked ->
                        onSettingsChange(clamped.copy(tempoRampEnabled = checked))
                    },
                    switchTag = "studio_crossfade_tempo_ramp_switch",
                )

                OutlinedButton(
                    onClick = onResetDefaults,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("studio_crossfade_reset_button"),
                ) {
                    Text(stringResource(R.string.studio_crossfade_reset))
                }
            }
        }
    }
}

@Composable
private fun StudioCrossfadeToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    switchTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag(switchTag),
        )
    }
}
