package com.awd.teledrive.ui.screens.settings

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.awd.teledrive.R
import com.awd.teledrive.core.diagnostics.DiagnosticsPreviewInfo
import com.awd.teledrive.core.diagnostics.ExportScope
import com.awd.teledrive.core.diagnostics.FilenameMode
import java.util.Locale

/**
 * Diagnostics Preview Bottom Sheet (Section 8).
 * Lets the user inspect filename, date range, estimated size, counts, scope (Standard 14d / Full),
 * filename privacy mode (Excluded default / Hashed HMAC), and plain-language Privacy Manifest
 * before tapping Save to Downloads, Share, or Clear.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsPreviewSheet(
    preview: DiagnosticsPreviewInfo?,
    scope: ExportScope,
    filenameMode: FilenameMode,
    busy: Boolean,
    onScopeChange: (ExportScope) -> Unit,
    onFilenameModeChange: (FilenameMode) -> Unit,
    onSaveToDownloads: () -> Unit,
    onShare: () -> Unit,
    onClearDiagnostics: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showClearConfirm by remember { mutableStateOf(false) }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.diag_clear_confirm_title)) },
            text = { Text(stringResource(R.string.diag_clear_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onClearDiagnostics()
                    },
                    modifier = Modifier.testTag("diag_clear_confirm_button")
                ) {
                    Text(
                        stringResource(R.string.diag_clear_confirm_ok),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = stringResource(R.string.diag_preview_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )

            // Export scope selector (Q1: Standard 14 days default + Full toggle)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.diag_scope_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = scope == ExportScope.STANDARD_14D,
                        onClick = { onScopeChange(ExportScope.STANDARD_14D) },
                        enabled = !busy,
                        label = { Text(stringResource(R.string.diag_scope_standard)) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("diag_scope_standard")
                    )
                    FilterChip(
                        selected = scope == ExportScope.FULL,
                        onClick = { onScopeChange(ExportScope.FULL) },
                        enabled = !busy,
                        label = { Text(stringResource(R.string.diag_scope_full)) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("diag_scope_full")
                    )
                }
            }

            // Filename mode selector (Q2: Excluded default + Hashed HMAC option; no raw mode)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.diag_fn_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = filenameMode == FilenameMode.EXCLUDED,
                        onClick = { onFilenameModeChange(FilenameMode.EXCLUDED) },
                        enabled = !busy,
                        label = { Text(stringResource(R.string.diag_fn_excluded)) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("diag_fn_excluded")
                    )
                    FilterChip(
                        selected = filenameMode == FilenameMode.HASHED,
                        onClick = { onFilenameModeChange(FilenameMode.HASHED) },
                        enabled = !busy,
                        label = { Text(stringResource(R.string.diag_fn_hashed)) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("diag_fn_hashed")
                    )
                }
            }

            // Summary metrics card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (preview == null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(
                            text = stringResource(R.string.diag_preview_loading),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PreviewMetaRow(
                            label = stringResource(R.string.diag_file_label),
                            value = preview.fileName,
                            mono = true
                        )
                        PreviewMetaRow(
                            label = stringResource(R.string.diag_range_label),
                            value = "${preview.detailedDateFrom} .. ${preview.detailedDateTo}"
                        )
                        PreviewMetaRow(
                            label = stringResource(R.string.diag_crash_range_label),
                            value = preview.crashExitDateRange
                        )
                        PreviewMetaRow(
                            label = stringResource(R.string.diag_size_label),
                            value = formatBytesHuman(preview.estimatedSizeBytes)
                        )
                        PreviewMetaRow(
                            label = stringResource(R.string.diag_storage_label),
                            value = "${formatBytesHuman(preview.storageDirBytes)} / 5.0 MB"
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        Text(
                            text = stringResource(
                                R.string.diag_counts_summary,
                                preview.operationCount,
                                preview.timelineEventCount,
                                preview.crashCount,
                                preview.exitCount,
                                preview.aggregateDayCount
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (preview.corruptSegmentsNoted > 0) {
                            Text(
                                text = stringResource(R.string.diag_corrupt_notice, preview.corruptSegmentsNoted),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            // Plain-language Privacy Manifest summary
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .size(20.dp)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(R.string.diag_privacy_title),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Text(
                            text = preview?.privacySummaryPlain
                                ?: stringResource(R.string.diag_subtitle_honest),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                Text(
                    text = stringResource(R.string.diag_saf_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Primary action: Save to Downloads
            Button(
                onClick = onSaveToDownloads,
                enabled = !busy && preview != null,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("diag_save_downloads_button")
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                } else {
                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.diag_save_to_downloads))
            }

            // Secondary actions: Share + Clear local diagnostics
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onShare,
                    enabled = !busy && preview != null,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("diag_share_button")
                ) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.diag_share_action))
                }
                TextButton(
                    onClick = { showClearConfirm = true },
                    enabled = !busy,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("diag_clear_button")
                ) {
                    Icon(
                        Icons.Default.DeleteOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        stringResource(R.string.diag_clear_btn),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
private fun PreviewMetaRow(label: String, value: String, mono: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                fontWeight = FontWeight.Medium
            ),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

private fun formatBytesHuman(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
}
