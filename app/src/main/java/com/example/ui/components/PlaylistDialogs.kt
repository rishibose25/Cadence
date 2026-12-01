package com.example.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PlaylistAddCheck
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.playlist.MatchCandidate
import com.example.data.playlist.MatchTier
import com.example.data.playlist.MatchedPlaylistItem
import com.example.ui.model.UiPlaylist
import com.example.ui.viewmodel.PlaylistImportState
import kotlin.math.roundToInt

@Composable
fun CreateOrRenamePlaylistDialog(
    title: String,
    initialName: String = "",
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember(initialName) { mutableStateOf(initialName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text(stringResource(R.string.hint_playlist_name)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("playlist_name_input"),
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name) },
                enabled = name.trim().isNotEmpty(),
                modifier = Modifier.testTag("playlist_dialog_confirm_button"),
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
fun AddToPlaylistDialog(
    playlists: List<UiPlaylist>,
    onDismiss: () -> Unit,
    onSelectPlaylist: (UiPlaylist) -> Unit,
    onCreateNewPlaylist: (String) -> Unit,
) {
    var newName by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_add_to_playlist_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(playlists, key = { it.id }) { pl ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectPlaylist(pl) }
                                .testTag("pick_playlist_${pl.id}"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = pl.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = stringResource(R.string.track_count_label, pl.tracks.size),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.action_new_playlist)) },
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { onCreateNewPlaylist(newName) },
                        enabled = newName.trim().isNotEmpty(),
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
fun PlaylistImportDialog(
    importState: PlaylistImportState,
    linkInput: String,
    onLinkInputChange: (String) -> Unit,
    onResolveLink: () -> Unit,
    onPickFile: () -> Unit,
    onSelectCandidate: (itemId: String, candidate: MatchCandidate) -> Unit,
    onConfirmItem: (itemId: String) -> Unit,
    onRejectItem: (itemId: String) -> Unit,
    onSavePlaylist: (customTitle: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var customTitle by remember { mutableStateOf("") }
    LaunchedEffect(importState) {
        if (importState is PlaylistImportState.ReviewReady) {
            customTitle = importState.report.playlistTitle
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.import_sheet_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (importState) {
                    PlaylistImportState.Idle,
                    is PlaylistImportState.Error,
                    -> {
                        OutlinedTextField(
                            value = linkInput,
                            onValueChange = onLinkInputChange,
                            label = { Text(stringResource(R.string.import_link_hint)) },
                            leadingIcon = { Icon(Icons.Rounded.Link, contentDescription = null) },
                            maxLines = 3,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("import_link_input"),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = onResolveLink,
                                enabled = linkInput.trim().isNotEmpty(),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("import_resolve_link_button"),
                            ) {
                                Text(stringResource(R.string.action_resolve_and_match))
                            }
                            OutlinedButton(
                                onClick = onPickFile,
                                modifier = Modifier.testTag("import_pick_file_button"),
                            ) {
                                Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.size(4.dp))
                                Text("M3U/JSON")
                            }
                        }
                        if (importState is PlaylistImportState.Error) {
                            Text(
                                text = importState.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }

                    PlaylistImportState.ResolvingLink -> {
                        Text(
                            text = stringResource(R.string.import_resolving_link),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    is PlaylistImportState.Matching -> {
                        Text(
                            text = importState.title,
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = stringResource(
                                R.string.import_matching_progress_fmt,
                                importState.completed,
                                importState.total,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val fraction = if (importState.total > 0) {
                            importState.completed.toFloat() / importState.total.toFloat()
                        } else {
                            0f
                        }
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    is PlaylistImportState.ReviewReady -> {
                        val report = importState.report
                        OutlinedTextField(
                            value = customTitle,
                            onValueChange = { customTitle = it },
                            singleLine = true,
                            label = { Text(stringResource(R.string.hint_playlist_name)) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("import_review_title_input"),
                        )
                        Text(
                            text = stringResource(
                                R.string.import_summary_counts_fmt,
                                report.autoAcceptedCount,
                                report.reviewCount,
                                report.unmatchedCount,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .heightIn(max = 280.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(report.items, key = { it.id }) { item ->
                                ImportReviewItemCard(
                                    item = item,
                                    onSelectCandidate = { cand -> onSelectCandidate(item.id, cand) },
                                    onConfirm = { onConfirmItem(item.id) },
                                    onReject = { onRejectItem(item.id) },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (importState is PlaylistImportState.ReviewReady) {
                val saveCount = importState.report.autoAcceptedCount
                Button(
                    onClick = { onSavePlaylist(customTitle) },
                    enabled = saveCount > 0,
                    modifier = Modifier.testTag("import_save_playlist_button"),
                ) {
                    Text(stringResource(R.string.import_action_save_playlist, saveCount))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ImportReviewItemCard(
    item: MatchedPlaylistItem,
    onSelectCandidate: (MatchCandidate) -> Unit,
    onConfirm: () -> Unit,
    onReject: () -> Unit,
) {
    val tierColor = when (item.tier) {
        MatchTier.AUTO_ACCEPTED -> MaterialTheme.colorScheme.primary
        MatchTier.NEEDS_REVIEW -> MaterialTheme.colorScheme.tertiary
        MatchTier.UNMATCHED -> MaterialTheme.colorScheme.error
    }
    val tierLabel = when (item.tier) {
        MatchTier.AUTO_ACCEPTED -> stringResource(R.string.import_tier_auto)
        MatchTier.NEEDS_REVIEW -> stringResource(R.string.import_tier_review)
        MatchTier.UNMATCHED -> stringResource(R.string.import_tier_unmatched)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "${item.seed.title} — ${item.seed.artist}",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = when (item.tier) {
                        MatchTier.AUTO_ACCEPTED -> Icons.Rounded.CheckCircle
                        MatchTier.NEEDS_REVIEW -> Icons.Rounded.WarningAmber
                        MatchTier.UNMATCHED -> Icons.Rounded.Close
                    },
                    contentDescription = tierLabel,
                    tint = tierColor,
                    modifier = Modifier.size(18.dp),
                )
            }

            Text(
                text = "$tierLabel · ${(item.bestScore * 100).roundToInt()}%",
                style = MaterialTheme.typography.labelSmall,
                color = tierColor,
            )

            item.selectedCandidate?.let { selected ->
                Text(
                    text = "→ ${selected.track.title} · ${selected.track.artistName}",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (selected.isLocalLossless) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Text(
                                text = stringResource(R.string.import_badge_lossless),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (selected.isVideoResult) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Text(
                                text = stringResource(R.string.import_badge_video),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }

            if (item.tier == MatchTier.NEEDS_REVIEW && item.alternatives.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item.alternatives.take(3).forEach { alt ->
                        FilterChip(
                            selected = item.selectedCandidate?.track?.id == alt.track.id,
                            onClick = { onSelectCandidate(alt) },
                            label = {
                                Text(
                                    text = "${alt.track.title} (${(alt.score * 100).roundToInt()}%)",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onConfirm) {
                        Icon(Icons.Rounded.PlaylistAddCheck, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(4.dp))
                        Text(stringResource(R.string.action_confirm))
                    }
                    TextButton(onClick = onReject) {
                        Text(stringResource(R.string.action_skip))
                    }
                }
            }
        }
    }
}
