package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.diagnostics.DiagnosticsSnapshot

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsScreen(
    snapshot: DiagnosticsSnapshot?,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onClearLogs: () -> Unit,
    onExportBundle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("diagnostics_back_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.cd_back),
                )
            }

            Text(
                text = stringResource(R.string.diagnostics_title),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
            )
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 680.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.BugReport,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = stringResource(R.string.diagnostics_build_card_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                        Text(
                            text = stringResource(R.string.diagnostics_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (snapshot != null) {
                            Text(
                                text = buildString {
                                    appendLine("Version: v${snapshot.appVersion} (${snapshot.versionCode})")
                                    appendLine("Commit: ${snapshot.gitCommit} · Build: ${snapshot.buildId}")
                                    appendLine("Contract: v${snapshot.contractVersion} · Rules: v${snapshot.extractorRulesVersion}")
                                    appendLine("Device: ${snapshot.manufacturer} ${snapshot.model} (API ${snapshot.apiLevel} / Android ${snapshot.androidRelease})")
                                    append("ABIs: ${snapshot.supportedAbis.joinToString(", ")}")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.testTag("diagnostics_build_details_text"),
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = onExportBundle,
                                modifier = Modifier.testTag("diagnostics_export_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Upload,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp).padding(end = 4.dp),
                                )
                                Text(stringResource(R.string.diagnostics_action_export))
                            }
                            OutlinedButton(
                                onClick = onRefresh,
                                modifier = Modifier.testTag("diagnostics_refresh_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp).padding(end = 4.dp),
                                )
                                Text(stringResource(R.string.diagnostics_action_refresh))
                            }
                            OutlinedButton(
                                onClick = onClearLogs,
                                modifier = Modifier.testTag("diagnostics_clear_logs_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp).padding(end = 4.dp),
                                )
                                Text(stringResource(R.string.diagnostics_action_clear_logs))
                            }
                        }
                    }
                }
            }

            if (snapshot != null) {
                snapshot.dataApiStatus?.let { dataApi ->
                    item {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = 680.dp)
                                .testTag("diagnostics_data_api_card"),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.diagnostics_data_api_card_title),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = stringResource(R.string.diagnostics_data_api_card_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = buildString {
                                        appendLine(
                                            "Provider status: ${dataApi.providerStatus} · Enabled: ${dataApi.enabled} · Circuit: ${dataApi.circuitState}",
                                        )
                                        appendLine(
                                            "Search primary: ${dataApi.searchPrimary} · Server key configured: ${dataApi.configured}",
                                        )
                                        appendLine(
                                            "General quota: ${dataApi.generalUsed}/${dataApi.generalLimit} units (podcast reserve: ${dataApi.podcastJobReserved})",
                                        )
                                        appendLine(
                                            "Search bucket: ${dataApi.searchUsed}/${dataApi.searchLimit} calls (user reserve: ${dataApi.searchUserReserved})",
                                        )
                                        if (dataApi.windowDatePt != null || dataApi.resetsAtUtc != null) {
                                            appendLine(
                                                "Quota window (PT): ${dataApi.windowDatePt ?: "n/a"} · Resets UTC: ${dataApi.resetsAtUtc ?: "n/a"}",
                                            )
                                        }
                                        appendLine(
                                            "Metadata ages: newest=${
                                                com.example.diagnostics.DiagnosticsReportBuilder.formatAgeSeconds(
                                                    dataApi.metadataNewestAgeSeconds,
                                                )
                                            } · oldest=${
                                                com.example.diagnostics.DiagnosticsReportBuilder.formatAgeSeconds(
                                                    dataApi.metadataOldestAgeSeconds,
                                                )
                                            } (${dataApi.cachedEntriesCount} cached)",
                                        )
                                        val errLine = dataApi.lastError?.let { msg ->
                                            val codePrefix = dataApi.lastErrorCode?.let { "[$it] " }.orEmpty()
                                            val atSuffix = dataApi.lastErrorAt?.let { " @ $it" }.orEmpty()
                                            "$codePrefix$msg$atSuffix"
                                        } ?: "None"
                                        append("Last error: $errLine")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.testTag("diagnostics_data_api_details_text"),
                                )
                            }
                        }
                    }
                }

                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 680.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.diagnostics_audio_card_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = buildString {
                                    appendLine("Engine route: ${snapshot.activeEngineRoute} (${snapshot.activeQualityLabel})")
                                    appendLine("Transition: ${snapshot.activeTransitionLabel} · Bluetooth: ${if (snapshot.isBluetoothOutputActive) "Active (re-encoded)" else "Inactive"}")
                                    appendLine("Server Transcode: ${snapshot.allowServerTranscoding} · Rust All Formats: ${snapshot.experimentalRustAllFormats}")
                                    appendLine("Resolution Strategy: ${snapshot.resolutionStrategy} · S0 Coalescing: ${snapshot.rustInFlightDedupSupported}")
                                    appendLine("Rust FFI: ${snapshot.rustFfiStatus}")
                                    appendLine("Hardware SR: ${snapshot.hardwareSampleRateHz} Hz · ${snapshot.framesPerBuffer} frames/buf")
                                    appendLine("AAudio Low-Latency: ${snapshot.aaudioExclusiveSupported} · ProAudio: ${snapshot.proAudioFeature}")
                                    appendLine("USB DAC: ${snapshot.usbDacConnected} (bit-perfect=${snapshot.usbBitPerfectSupported}${snapshot.usbDeviceName?.let { ", $it" }.orEmpty()})")
                                    appendLine("Battery Exempt: ${snapshot.batteryOptimizationExempt}")
                                    append("Optional Sync: Scrobble=${snapshot.scrobblingEnabled}, YT Music=${snapshot.ytMusicSyncEnabled}")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("diagnostics_audio_details_text"),
                            )
                        }
                    }
                }

                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 680.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.diagnostics_capability_matrix_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = buildString {
                                    appendLine("accept_codecs: ${snapshot.acceptCodecs.ifBlank { "default" }}")
                                    append("Symphonia compiled: ${snapshot.symphoniaCompiledCodecs.joinToString(", ").ifBlank { "default" }}")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.testTag("diagnostics_capability_matrix_text"),
                            )
                            Text(
                                text = stringResource(R.string.diagnostics_codecs_card_title, snapshot.audioDecoders.size),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            snapshot.audioDecoders.take(18).forEach { codec ->
                                Text(
                                    text = "${codec.mimeType} · ${codec.name} (hw=${codec.isHardwareAccelerated}, ch<=${codec.maxChannels})",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 680.dp)
                            .testTag("diagnostics_playback_trace_card"),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.diagnostics_playback_trace_card_title,
                                    snapshot.playbackTraceEvents.size,
                                ),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(R.string.diagnostics_playback_trace_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (snapshot.playbackTraceEvents.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.diagnostics_playback_trace_empty),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                snapshot.playbackTraceEvents.takeLast(30).reversed().forEach { event ->
                                    Text(
                                        text = event.formatCompactLine(),
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 680.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.diagnostics_logs_card_title, snapshot.recentLogs.size),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            if (snapshot.recentLogs.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.diagnostics_logs_empty),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                snapshot.recentLogs.takeLast(40).reversed().forEach { line ->
                                    Text(
                                        text = line,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
